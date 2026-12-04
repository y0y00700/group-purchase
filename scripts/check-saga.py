"""016 isolated product Gateway -> Kafka -> payment -> PG -> Saga verification.

Creates real local-tool accounts and API participations within each buyer's 10% limit.
Preserves all accounts, messages, DB rows and volumes. Never skips unknown results.
Use a dedicated Compose project; --lifecycle adds EOF, dependency and restart checks.
"""
import argparse
import concurrent.futures
from http.cookiejar import CookieJar
import importlib.util
import json
import os
from pathlib import Path
import shlex
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid

ROOT = Path(__file__).resolve().parents[1]


def module(name, filename):
    spec = importlib.util.spec_from_file_location(name, ROOT / 'scripts' / filename)
    result = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(result)
    return result


member = module('saga_member_tool', 'member-tool.py')
pg_module = module('saga_pg', 'check-pg-mock.py')
discovery = module('saga_discovery', 'check-discovery.py')


def wait(check, seconds=100, label='condition'):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        try:
            value = check()
            if value:
                return value
        except (OSError, subprocess.CalledProcessError):
            pass
        time.sleep(.3)
    raise AssertionError('Timed out: ' + label)


def gateway_routes_ready(port, seconds=100):
    # A restarted Gateway resolves each service from its own Eureka cache. One routed
    # service answering does not prove the member route is ready (main CI 47202604817:
    # purchase ping 200, then /api/auth/csrf 503 "No servers available for service: member").
    wait(lambda: Session(port).call('/api/group-purchases/ping')[0] == 200
         and Session(port).call('/api/auth/csrf')[0] == 200, seconds=seconds, label='Gateway purchase and member routes')


class Session:
    def __init__(self, port=8000):
        self.port = port
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(CookieJar()))
        self.token = None

    def call(self, path, method='GET', body=None, key=None, csrf=True):
        headers = {}
        if key:
            headers['Idempotency-Key'] = key
        if csrf and self.token:
            headers['X-CSRF-TOKEN'] = self.token
        if body is not None:
            headers['Content-Type'] = 'application/json'
        req = urllib.request.Request(f'http://127.0.0.1:{self.port}{path}', method=method, headers=headers,
                                     data=None if body is None else json.dumps(body).encode())
        try:
            response = self.opener.open(req, timeout=12)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            raw = response.read()
            return response.status, response.headers, json.loads(raw) if raw else None

    def login(self, login, password):
        self.token = self.call('/api/auth/csrf')[2]['token']
        result = self.call('/api/auth/login', 'POST', {'loginId': login, 'password': password})
        assert result[0] == 200, result[0]
        self.id = result[2]['memberId']
        self.token = self.call('/api/auth/csrf')[2]['token']
        return self


class Verification:
    def __init__(self, args):
        self.args = args
        self.output = args.output.resolve()
        self.output.mkdir(parents=True, exist_ok=True)
        self.env = dict(os.environ, COMPOSE_PROJECT_NAME=args.project)
        self.prefix = ['docker', 'compose', '-p', args.project, '-f', 'compose.yml', '-f', 'infrastructure/pg-mock/compose-verification.yml']
        self.java = member.java()
        self.pg = pg_module.PgClient(args.pg)
        self.processes, self.streams, self.evidence = [], [], []

    def command(self, argv, **kwargs):
        return subprocess.run(argv, cwd=ROOT, env=self.env, check=True, capture_output=True, timeout=180, **kwargs)

    def compose(self, *argv, **kwargs):
        return self.command(self.prefix + list(argv), **kwargs)

    def sql(self, query, db='group_purchase'):
        user, secret = {'group_purchase': ('group_purchase_app', 'group_purchase_password'),
                        'payment': ('payment_app', 'payment_password')}[db]
        script = f'export PGPASSWORD="$(cat /run/secrets/{secret})"\npsql -X -w -h 127.0.0.1 -U {user} -d {db} -v ON_ERROR_STOP=1 -At -c ' + shlex.quote(query) + '\n'
        return self.compose('exec', '-T', 'postgres', 'sh', '-s', input=script.encode()).stdout.decode().strip()

    def rows(self, query, db='group_purchase'):
        return json.loads(self.sql("SELECT coalesce(json_agg(row_to_json(q)),'[]'::json) FROM (" + query + ') q', db))

    def tool(self, mode, *args):
        jar = ROOT / 'services/payment-service/build/libs/payment-service-0.0.1-SNAPSHOT-payment-probe.jar'
        raw = self.command([self.java, '-jar', str(jar), mode, '--bootstrap', self.args.bootstrap, *args]).stdout.decode()
        return [json.loads(line) for line in raw.splitlines() if line.startswith('{')]

    def passed(self, name, **evidence):
        self.evidence.append(dict(check=name, **evidence))
        (self.output / 'results.json').write_text(json.dumps(self.evidence, indent=2), encoding='utf-8')
        print('PASS', name, flush=True)

    def wait_for_purchase_restart(self, session, path, seconds=180):
        def published_url(service, port):
            address = self.compose('port', service, str(port)).stdout.decode().strip().splitlines()[0]
            return 'http://127.0.0.1:' + address.rsplit(':', 1)[1]

        readiness = published_url('group-purchase-service', 8080) + '/actuator/health/readiness'
        registry = published_url('eureka-server', 8761) + '/eureka/apps/GROUP-PURCHASE'
        hostname = self.compose('exec', '-T', 'group-purchase-service', 'hostname').stdout.decode().strip()
        identity = f'group-purchase:docker:{hostname}:8080'
        started = time.monotonic()
        observations = []
        evidence = self.output / 'restart-route-recovery.json'
        # Readiness, Eureka's response cache, the Gateway registry and its load-balancer
        # cache recover independently. Use the existing discovery-check bound (180s),
        # require the current instance and the real protected response; never restart
        # the Gateway or accept an error response as successful recovery.
        while time.monotonic() - started < seconds:
            sample = dict(elapsedSeconds=round(time.monotonic() - started, 3), instanceId=identity)
            complete = False
            try:
                try:
                    with urllib.request.urlopen(readiness, timeout=3) as response:
                        sample['readiness'] = json.load(response).get('status')
                except urllib.error.HTTPError as error:
                    sample['readiness'] = error.code
                instances = discovery.registration(registry)
                sample['registry'] = [dict(instanceId=i.get('instanceId'), status=i.get('status')) for i in instances]
                registered = any(i.get('instanceId') == identity and i.get('status') == 'UP' for i in instances)
                if sample.get('readiness') == 'UP' and registered:
                    status, _, detail = session.call(path)
                    sample['gateway'] = status
                    if status == 200:
                        sample['participationStatus'] = detail.get('status')
                        assert sample['participationStatus'] == 'REFUNDED', 'Restart changed the refunded participation'
                        complete = True
                    else:
                        assert status in (502, 503, 504), f'Unexpected protected recovery response: {status}'
            except OSError as error:
                sample['transportError'] = type(error).__name__
            finally:
                observations.append(sample)
                evidence.write_text(json.dumps(observations, indent=2), encoding='utf-8')
            if complete:
                return sample
            time.sleep(1)
        raise AssertionError(f'Timed out: restarted purchase readiness/current registration/protected route; evidence: {evidence}')

    def activate(self):
        local = {r['id'] for r in self.rows('SELECT id FROM app.saga_payment_attempts')}
        for topic in ('gp.payment.commands.v1', 'gp.payment.results.v1'):
            for message in self.tool('receive', '--topic', topic, '--seconds', '2'):
                assert message['context']['paymentAttemptId'] in local, 'Unowned historical payment message; preserve and investigate before activation'
        for row in self.rows('SELECT payment_attempt_id FROM app.payment_attempts', 'payment'):
            assert row['payment_attempt_id'] in local, 'Unowned payment DB history'
        for name, topic in [('PAYMENT_COMMAND_TOPIC_ID', 'gp.payment.commands.v1'), ('PURCHASE_RESULT_TOPIC_ID', 'gp.payment.results.v1')]:
            self.env[name] = self.tool('topic-id', '--topic', topic)[0]['topicId']
        self.env.update(PAYMENT_INBOX_ENABLED='true', PAYMENT_INBOX_BOOTSTRAP_MODE='from-origin',
                        PURCHASE_INBOX_ENABLED='true', PURCHASE_INBOX_BOOTSTRAP_MODE='from-origin',
                        PURCHASE_RESULT_PARTITIONS='3', PAYMENT_COMMAND_PARTITIONS='3',
                        PURCHASE_OUTBOX_POLL_MS='1000', PAYMENT_OUTBOX_POLL_MS='1000')
        self.compose('up', '-d', '--no-deps', '--wait', '--wait-timeout', '150', 'payment-service', 'group-purchase-service')
        wait(lambda: self.sql("SELECT count(*) FROM app.inbox_partition_states WHERE state='ACTIVE'") == '3', label='three purchase partitions')
        # App recreation can change Docker addresses cached by the Gateway's HTTP client.
        self.compose('restart', 'api-gateway')
        gateway_routes_ready(self.args.gateway)
        self.passed('audited history and enabled both consumers with pinned topic IDs',
                    commandTopicId=self.env['PAYMENT_COMMAND_TOPIC_ID'], resultTopicId=self.env['PURCHASE_RESULT_TOPIC_ID'])

    def accounts(self):
        suffix = uuid.uuid4().hex[:10]
        self.buyers = []
        def prepare(i):
            login, password = f'saga016_{suffix}_{i}', uuid.uuid4().hex + uuid.uuid4().hex[:8]
            member.prepare(login, password, roles='SELLER' if i == 12 else 'BUYER')
            session = Session(self.args.gateway).login(login, password)
            return session
        with concurrent.futures.ThreadPoolExecutor(max_workers=3) as pool:
            sessions = list(pool.map(prepare, range(13)))
        self.buyers, self.seller = sessions[:12], sessions[12]
        self.passed('prepared twelve distinct buyers and one seller through local member tool and real Gateway login')

    def seed(self, count=12):
        status, _, created = self.seller.call('/api/group-purchases', 'POST',
            dict(productName='Saga verification', productDescription='Isolated 016 fixture', unitPrice=100, baseQuantity=100, finalDeadline='2090-01-01T00:00:00Z'), uuid.uuid4().hex)
        assert status == 201, (status, created)
        g = created['id']
        assert self.seller.call('/api/group-purchases/' + g + '/publish', 'POST', {'draftVersion': 1}, uuid.uuid4().hex)[0] == 200
        parts = []
        for buyer in self.buyers[:count]:
            status, _, part = buyer.call('/api/group-purchases/' + g + '/participations', 'POST', {'quantity': 10}, uuid.uuid4().hex)
            assert status == 201, (status, part)
            parts.append(part['id'])
        return g, parts

    def request(self, parts, index, key=None):
        response = self.buyers[index].call('/api/participations/' + parts[index] + '/payment-attempts', 'POST', key=key or uuid.uuid4().hex)
        assert response[0] == 202, response
        assert response[1]['Location'] == response[2]['detailPath'] and response[1]['Cache-Control'] == 'no-store'
        return response[2]

    def status(self, g):
        return self.sql(f"SELECT status FROM app.group_purchases WHERE id='{g}'")

    def detail(self, parts, i):
        return self.buyers[i].call('/api/participations/mine/' + parts[i])[2]

    def paid(self, parts, i, state='PAID'):
        return wait(lambda: (d if (d := self.detail(parts, i))['status'] == state else None), label=state)

    def cancel(self, parts, i):
        response = self.buyers[i].call('/api/participations/' + parts[i] + '/cancel', 'POST', key=uuid.uuid4().hex)
        assert response[0] == 200, response

    def reconcile(self, g):
        row = self.rows(f"SELECT paid_quantity,reserved_quantity,base_quantity FROM app.group_purchases WHERE id='{g}'")[0]
        assert row['paid_quantity'] + row['reserved_quantity'] <= row['base_quantity']
        assert row['paid_quantity'] == int(self.sql(f"SELECT coalesce(sum(quantity),0) FROM app.participations WHERE group_purchase_id='{g}' AND status IN ('PAID','CONFIRMED')"))
        assert row['reserved_quantity'] == int(self.sql(f"SELECT coalesce(sum(quantity),0) FROM app.saga_payment_attempts WHERE group_purchase_id='{g}' AND reservation='HELD'"))
        for attempt in self.rows(f"SELECT a.id,a.amount,a.result,r.id AS refund_id,r.progress AS refund_progress FROM app.saga_payment_attempts a LEFT JOIN app.saga_refunds r ON r.payment_attempt_id=a.id WHERE a.group_purchase_id='{g}'"):
            pg_state = self.pg.reconcile(attempt['id'])
            ledger = pg_state['ledger']
            expected = int(attempt['result'] == 'APPROVED') + int(attempt['refund_progress'] == 'REFUNDED')
            assert len(ledger) == expected, (attempt, ledger)
            assert all(entry['amount'] == attempt['amount'] for entry in ledger)
            assert all(entry['amount'] == attempt['amount'] and entry['currency'] == 'KRW' for entry in pg_state['operations'])
        return row

    def normal(self):
        g, parts = self.seed()
        rounds = self.rows(f"SELECT * FROM app.purchase_rounds WHERE group_purchase_id='{g}'")
        assert len(rounds) == 1 and rounds[0]['opened_at'] and rounds[0]['approval_deadline']
        first = self.request(parts, 0, 'same_' + g)
        assert self.request(parts, 0, 'same_' + g) == first
        assert self.request(parts, 0) == first
        for i in range(1, 10):
            self.request(parts, i)
        wait(lambda: self.status(g) == 'CONFIRMED')
        wait(lambda: self.sql(f"SELECT count(*) FROM app.saga_tasks WHERE group_purchase_id='{g}' AND state<>'FINISHED'") == '0')
        assert self.request(parts, 0, 'same_' + g) == first
        assert self.seller.call(first['detailPath'])[0] == 403
        assert self.buyers[1].call(first['detailPath'])[0] == 404
        assert Session(self.args.gateway).call(first['detailPath'])[0] == 401
        assert self.buyers[0].call(first['detailPath'], 'HEAD')[0] == 200
        assert self.buyers[0].call(first['detailPath'], 'HEAD')[2] is None
        assert self.buyers[0].call('/api/participations/' + parts[0] + '/payment-attempts', 'POST', key=uuid.uuid4().hex, csrf=False)[0] == 403
        assert self.buyers[0].call(first['detailPath'], 'POST', key=uuid.uuid4().hex)[0] in (404, 405)
        assert self.buyers[0].call('/api/payment-attempts/mine/not-a-uuid')[0] == 404
        self.passed('A real Gateway Kafka PG confirmation replay ownership CSRF HEAD and method boundaries', purchase=g, **self.reconcile(g))

    def cancellation(self):
        g, parts = self.seed()
        attempt = self.request(parts, 0)['paymentAttemptId']
        self.paid(parts, 0)
        self.cancel(parts, 0)
        self.paid(parts, 0, 'REFUNDED')
        self.passed('B paid cancellation completed one full PG refund', purchase=g, attempt=attempt, **self.reconcile(g))
        self.compose('stop', 'payment-service')
        g, parts = self.seed()
        attempt = self.request(parts, 0)['paymentAttemptId']
        assert self.pg.scenario(attempt, processing=5000)[0] == 200
        worker = self.host('payment', 'late-approval', ['--app.pg.base-url=' + self.args.pg])
        wait(lambda: self.rows(f"SELECT business_id FROM app.payment_operations WHERE business_id='{attempt}' AND external_started", 'payment'))
        self.cancel(parts, 0)
        assert self.sql(f"SELECT reservation FROM app.saga_payment_attempts WHERE id='{attempt}'") == 'HELD'
        self.paid(parts, 0, 'REFUNDED')
        assert self.sql(f"SELECT a.approved_at>p.cancelled_at FROM app.saga_payment_attempts a JOIN app.participations p ON p.id=a.participation_id WHERE a.id='{attempt}'") == 't'
        self.kill(worker)
        self.compose('up', '-d', '--no-deps', '--wait', 'payment-service')
        self.passed('B actual PG approval after accepted cancellation compensates once and preserves HELD until fact', purchase=g, **self.reconcile(g))
        return g, parts

    def deadline(self):
        g, parts = self.seed()
        self.request(parts, 0)
        self.paid(parts, 0)
        self.compose('stop', 'payment-service')
        attempt = self.request(parts, 1)['paymentAttemptId']
        # The command may already be in Kafka. First let the payment service durably accept it
        # while its worker is disabled, then move both stored deadlines in the isolated fixture.
        self.env['PAYMENT_WORKER_ENABLED'] = 'false'
        self.compose('up', '-d', '--no-deps', '--wait', 'payment-service')
        wait(lambda: self.rows(f"SELECT payment_attempt_id FROM app.payment_attempts WHERE payment_attempt_id='{attempt}'", 'payment'))
        self.compose('stop', 'payment-service')
        deadline = self.sql("SELECT to_char((clock_timestamp()-interval '1 second') AT TIME ZONE 'UTC','YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"')")
        self.sql(f"BEGIN; UPDATE app.purchase_rounds SET opened_at='{deadline}'::timestamptz-interval '1 second',approval_deadline='{deadline}' WHERE group_purchase_id='{g}'; UPDATE app.saga_payment_attempts SET approval_deadline='{deadline}' WHERE id='{attempt}'; COMMIT;")
        self.sql(f"UPDATE app.payment_attempts SET approval_deadline='{deadline}' WHERE payment_attempt_id='{attempt}'", 'payment')
        # The live CLOSE worker cancels unpaid participations. Pin the post-close
        # state before the HTTP call; C02 tests the expired but still APPLIED state.
        wait(lambda: self.detail(parts, 2)['status'] == 'CANCELLED', label='round close cancels unpaid participation')
        status, _, body = self.buyers[2].call('/api/participations/' + parts[2] + '/payment-attempts', 'POST', key=uuid.uuid4().hex)
        assert (status, body.get('code')) == (409, 'PARTICIPATION_NOT_PAYABLE'), (status, body)
        assert self.sql(f"SELECT count(*) FROM app.saga_payment_attempts WHERE participation_id='{parts[2]}'") == '0'
        self.env['PAYMENT_WORKER_ENABLED'] = 'true'
        self.compose('up', '-d', '--no-deps', '--wait', 'payment-service')
        wait(lambda: self.status(g) == 'RECRUITING')
        r = self.rows(f"SELECT * FROM app.purchase_rounds WHERE group_purchase_id='{g}' ORDER BY number DESC")[0]
        assert r['number'] == 2 and r['target_quantity'] == 90 and self.detail(parts, 0)['status'] == 'PAID'
        assert not self.pg.reconcile(attempt)['ledger']
        self.cancel(parts, 0)
        self.paid(parts, 0, 'REFUNDED')
        assert self.sql(f"SELECT target_quantity FROM app.purchase_rounds WHERE id='{r['id']}'") == '100'
        self.sql(f"UPDATE app.group_purchases SET published_at=created_at,final_deadline=created_at+interval '1 millisecond' WHERE id='{g}'")
        wait(lambda: self.status(g) == 'EXPIRED')
        self.passed('C expired new PG start blocked previous paid retained shortfall recruitment then final failure', purchase=g, **self.reconcile(g))
        g, parts = self.seed()
        self.request(parts, 0)
        self.paid(parts, 0)
        self.sql(f"BEGIN; UPDATE app.group_purchases SET published_at=created_at,final_deadline=created_at+interval '1 millisecond' WHERE id='{g}'; UPDATE app.purchase_rounds SET opened_at=clock_timestamp()-interval '2s',approval_deadline=clock_timestamp()-interval '1s' WHERE group_purchase_id='{g}' AND state='PAYMENT_OPEN'; COMMIT;")
        wait(lambda: self.status(g) == 'EXPIRED')
        self.paid(parts, 0, 'REFUNDED')
        self.passed('C final failure refunds previously paid quantity through actual PG', purchase=g, **self.reconcile(g))
        g, parts = self.seed(3)
        self.sql(f"UPDATE app.group_purchases SET published_at=created_at,final_deadline=created_at+interval '1 millisecond' WHERE id='{g}'")
        wait(lambda: self.status(g) == 'EXPIRED')
        self.passed('C final failure directly from recruitment', purchase=g, **self.reconcile(g))

    def host(self, kind, name, extra=()):
        is_purchase = kind == 'group-purchase'
        service = 'group-purchase-service' if is_purchase else 'payment-service'
        env = dict(self.env, SPRING_DATASOURCE_PASSWORD=(ROOT / 'secrets' / ('group_purchase_password' if is_purchase else 'payment_password')).read_text().strip())
        if is_purchase:
            env['APP_AUTH_INTERNAL_CREDENTIAL'] = (ROOT / 'secrets/group_purchase_internal_credential').read_text().strip()
        else:
            env['APP_PG_API_CREDENTIAL'] = (ROOT / 'secrets/pg_mock_api_credential').read_text().strip()
        jar = ROOT / f'services/{service}/build/libs/{service}-0.0.1-SNAPSHOT.jar'
        topic = self.env['PURCHASE_RESULT_TOPIC_ID' if is_purchase else 'PAYMENT_COMMAND_TOPIC_ID']
        argv = [self.java, '-jar', str(jar), '--spring.profiles.active=local', '--server.port=0', '--eureka.client.enabled=false',
                '--app.inbox.enabled=true', '--app.inbox.expected-topic-id=' + topic, '--app.inbox.bootstrap-mode=from-origin',
                '--app.messaging.kafka.bootstrap-servers=' + self.args.bootstrap, '--app.outbox.poll-ms=1000', *extra]
        stream = (self.output / (name + '.log')).open('wb')
        self.streams.append(stream)
        process = subprocess.Popen(argv, cwd=ROOT, env=env, stdout=stream, stderr=subprocess.STDOUT,
                                   creationflags=subprocess.CREATE_NO_WINDOW if os.name == 'nt' else 0)
        self.processes.append(process)
        return process

    def kill(self, process):
        if process.poll() is None:
            process.kill()
            process.wait(timeout=20)

    def eof(self):
        self.compose('stop', 'payment-service')
        g, parts = self.seed()
        attempt = self.request(parts, 0)['paymentAttemptId']
        for kind, business in [('APPROVAL', attempt), ('REFUND', None)]:
            if kind == 'REFUND':
                self.cancel(parts, 0)
                business = wait(lambda: self.rows(f"SELECT id FROM app.saga_refunds WHERE payment_attempt_id='{attempt}'"))[0]['id']
            diag = self.output / ('eof-' + kind + '.json')
            stream = (self.output / ('proxy-' + kind + '.log')).open('wb')
            self.streams.append(stream)
            proxy = subprocess.Popen([sys.executable, str(ROOT / 'scripts/pg-mock-fault-proxy.py'), '--port', '0', '--backend', self.args.pg,
                                      '--' + kind.lower() + '-id', business, '--diagnostics', str(diag)], stdout=stream, stderr=subprocess.STDOUT,
                                     creationflags=subprocess.CREATE_NO_WINDOW if os.name == 'nt' else 0)
            self.processes.append(proxy)
            port = wait(lambda: json.loads(diag.read_text())['port'] if diag.exists() else None)
            worker = self.host('payment', 'eof-worker-' + kind, ['--app.pg.base-url=http://127.0.0.1:' + str(port)])
            wait(lambda: len(json.loads(diag.read_text())['drops']) == 1, label='actual successful PG response lost')
            self.paid(parts, 0, 'PAID' if kind == 'APPROVAL' else 'REFUNDED')
            self.kill(worker)
            self.kill(proxy)
        self.compose('up', '-d', '--no-deps', '--wait', 'payment-service')
        self.passed('actual approval and refund EOF recovered same PG keys and one full refund', purchase=g, **self.reconcile(g))

    def lifecycle(self):
        other = self.host('group-purchase', 'second-purchase')
        wait(lambda: b'Started GroupPurchaseApplication' in (self.output / 'second-purchase.log').read_bytes(), label='second product JVM')
        g, parts = self.seed()
        with concurrent.futures.ThreadPoolExecutor(max_workers=10) as pool:
            list(pool.map(lambda i: self.request(parts, i), range(10)))
        wait(lambda: self.status(g) == 'CONFIRMED')
        self.kill(other)
        wait(lambda: self.sql(f"SELECT count(*) FROM app.saga_tasks WHERE group_purchase_id='{g}' AND state<>'FINISHED'") == '0')
        self.passed('two actual purchase product JVMs share result ownership recovery and capacity', purchase=g, **self.reconcile(g))
        self.eof()
        g, parts = self.seed()
        self.compose('stop', 'kafka')
        attempt = self.request(parts, 0)['paymentAttemptId']
        assert self.sql(f"SELECT reservation FROM app.saga_payment_attempts WHERE id='{attempt}'") == 'HELD'
        self.compose('up', '-d', '--no-deps', '--wait', 'kafka')
        self.paid(parts, 0)
        self.cancel(parts, 0)
        self.paid(parts, 0, 'REFUNDED')
        self.passed('Kafka outage still durably accepts HTTP and recovers original attempt', purchase=g, **self.reconcile(g))
        g, parts = self.seed()
        self.compose('stop', 'pg-mock')
        attempt = self.request(parts, 0)['paymentAttemptId']
        wait(lambda: self.sql(f"SELECT result FROM app.saga_payment_attempts WHERE id='{attempt}'") == 'UNKNOWN', label='PG failure remains unknown')
        assert self.sql(f"SELECT reservation FROM app.saga_payment_attempts WHERE id='{attempt}'") == 'HELD'
        self.compose('up', '-d', '--no-deps', '--wait', 'pg-mock')
        self.paid(parts, 0)
        self.cancel(parts, 0)
        self.paid(parts, 0, 'REFUNDED')
        self.passed('PG outage retains unknown reservation and recovers one approval refund', purchase=g, **self.reconcile(g))
        self.compose('stop', 'payment-service')
        g, parts = self.seed()
        attempt = self.request(parts, 0)['paymentAttemptId']
        self.compose('stop', 'postgres')
        assert self.buyers[0].call('/api/participations/mine/' + parts[0])[0] >= 500
        self.compose('up', '-d', '--no-deps', '--wait', 'postgres')
        self.compose('up', '-d', '--no-deps', '--wait', 'payment-service')
        self.paid(parts, 0)
        self.cancel(parts, 0)
        self.paid(parts, 0, 'REFUNDED')
        self.passed('DB outage preserves committed acceptance and same attempt recovers', purchase=g, **self.reconcile(g))
        self.compose('restart', 'group-purchase-service')
        recovery = self.wait_for_purchase_restart(self.buyers[0], '/api/participations/mine/' + parts[0])
        self.passed('product restart preserves refund state and pinned topic progress', purchase=g,
                    recovery=recovery, **self.reconcile(g))

    def close(self):
        for process in self.processes:
            self.kill(process)
        for stream in self.streams:
            stream.close()
        # Preserve intentional enabled identity for subsequent restarts. Never reset a held partition.
        (self.output / 'activation.json').write_text(json.dumps({k: v for k, v in self.env.items() if k.startswith(('PAYMENT_INBOX_', 'PAYMENT_COMMAND_TOPIC_', 'PURCHASE_INBOX_', 'PURCHASE_RESULT_')) or k == 'PAYMENT_COMMAND_PARTITIONS'}, indent=2))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--project', required=True)
    parser.add_argument('--gateway', type=int, default=8000)
    parser.add_argument('--pg', default='http://127.0.0.1:8082')
    parser.add_argument('--bootstrap', default='localhost:9092')
    parser.add_argument('--output', type=Path, default=ROOT / '.tmp/016-baseline/product')
    parser.add_argument('--lifecycle', action='store_true')
    args = parser.parse_args()
    verification = Verification(args)
    try:
        verification.activate()
        verification.accounts()
        verification.normal()
        verification.cancellation()
        verification.deadline()
        if args.lifecycle:
            verification.lifecycle()
    finally:
        verification.close()


if __name__ == '__main__':
    main()
