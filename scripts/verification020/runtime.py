import argparse
import base64
import concurrent.futures
import copy
from datetime import datetime, timezone
import hashlib
import importlib.util
import json
import os
import platform
from pathlib import Path
import re
import shlex
import socket
import subprocess
import time
import urllib.error
import urllib.request
import uuid

from .reconcile import TOPICS, validate

ROOT = Path(__file__).resolve().parents[2]
FILES = ['compose.yml', 'infrastructure/verification/compose-020.yml']
PORTS = {'postgres': 20432, 'pg-mock-postgres': 20433, 'config-server': 20888, 'eureka-server': 20761,
         'member-service': 20081, 'group-purchase-service': 20080, 'payment-service': 20083,
         'notification-service': 20084, 'pg-mock': 20082, 'notification-mock': 20085,
         'prometheus': 20990, 'alertmanager': 20993, 'grafana': 20300,
         'operations-alert-receiver': 20090, 'api-gateway': 20000, 'kafka': 20092}
ACTIVATION = ('PAYMENT_INBOX_ENABLED', 'PAYMENT_INBOX_BOOTSTRAP_MODE', 'PAYMENT_COMMAND_TOPIC_ID', 'PAYMENT_COMMAND_PARTITIONS',
              'PURCHASE_INBOX_ENABLED', 'PURCHASE_INBOX_BOOTSTRAP_MODE', 'PURCHASE_RESULT_TOPIC_ID', 'PURCHASE_RESULT_PARTITIONS',
              'NOTIFICATION_INBOX_ENABLED', 'NOTIFICATION_INBOX_BOOTSTRAP_MODE', 'NOTIFICATION_REQUEST_TOPIC_ID', 'NOTIFICATION_REQUEST_PARTITIONS')


def load(name, filename):
    spec = importlib.util.spec_from_file_location(name, ROOT / 'scripts' / filename)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


notification = load('system020_notification', 'check-notification.py')
saga = notification.saga


def now():
    return datetime.now(timezone.utc).isoformat()


def digest(value):
    return hashlib.sha256(value).hexdigest()


def host_resources():
    if os.name == 'nt':
        import ctypes
        class Memory(ctypes.Structure):
            _fields_ = [('length', ctypes.c_ulong), ('load', ctypes.c_ulong)] + [(n, ctypes.c_ulonglong) for n in (
                'total', 'available', 'pageTotal', 'pageAvailable', 'virtualTotal', 'virtualAvailable', 'extended')]
        memory = Memory()
        memory.length = ctypes.sizeof(Memory)
        assert ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(memory)), 'Host memory query failed'
        physical = memory.total
    else:
        physical = os.sysconf('SC_PAGE_SIZE') * os.sysconf('SC_PHYS_PAGES')
    return dict(os=platform.platform(), cpu=platform.processor(), logicalCPUs=os.cpu_count(), physicalMemoryBytes=physical)


def http(port, path, token=None, method='GET', body=None, headers=None):
    supplied = dict(headers or {})
    if token:
        supplied['Authorization'] = 'Bearer ' + token
    request = urllib.request.Request(f'http://127.0.0.1:{port}{path}', method=method, data=body, headers=supplied)
    try:
        response = urllib.request.urlopen(request, timeout=8)
    except urllib.error.HTTPError as error:
        response = error
    with response:
        return response.status, response.read(), dict(response.headers)


def identity(run):
    if not re.fullmatch(r'[a-z0-9][a-z0-9-]{0,39}', run):
        raise ValueError('Run must be a lowercase slug (1..40 characters)')
    return 'group-purchase-020-' + run


class Verification(notification.Verification):
    def __init__(self, run):
        project = identity(run)
        output = ROOT / '.tmp/020' / run
        super().__init__(argparse.Namespace(project=project, output=output, gateway=20000,
                                           pg='http://127.0.0.1:20082', bootstrap='127.0.0.1:20092'))
        self.prefix = ['docker', 'compose', '-p', project]
        for file in FILES:
            self.prefix += ['-f', file]
        self.env = dict(os.environ)
        # Ambient legacy verifier settings must not leak into a new or resumed run.
        for key in list(self.env):
            if key.startswith(('COMPOSE_', 'PURCHASE_', 'PAYMENT_', 'NOTIFICATION_')) or key in (
                    'APP_OUTBOX_POLL_MS', 'PG_BASE_URL', 'POSTGRES_PORT', 'PG_MOCK_POSTGRES_PORT', 'KAFKA_PORT'):
                del self.env[key]
        self.env['COMPOSE_PROJECT_NAME'] = project
        self.run = run
        self.manifest = self.read('manifest.json', {})
        if self.manifest:
            assert self.manifest['project'] == project and self.manifest['composeFiles'] == FILES, 'Run identity mismatch'
        self.evidence = self.read('results.json', [])
        self.fixture = self.read('fixture.json', dict(purchases=[], attempts=[], minimumAttempts=1, minimumNotifications=1, complete=False))
        original = saga.member.environment

        def environment():
            env = original()
            env.update(CONFIG_SERVER_URL='http://127.0.0.1:20888', POSTGRES_PORT='20432',
                       SPRING_DATASOURCE_URL='jdbc:postgresql://127.0.0.1:20432/member?currentSchema=app&connectTimeout=3&socketTimeout=5',
                       SPRING_DATASOURCE_USERNAME='member_app')
            return env
        saga.member.environment = environment

    def read(self, name, default=None):
        path = self.output / name
        return json.loads(path.read_text(encoding='utf-8')) if path.exists() else default

    def save(self, name, value):
        path = self.output / name
        path.parent.mkdir(parents=True, exist_ok=True)
        if path.exists() and path.suffix == '.json':
            # Current-state filenames remain convenient, but never replace their only bytes.
            archive = self.output / 'evidence-history' / name / (datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S') + '-' + uuid.uuid4().hex[:8] + '.json')
            archive.parent.mkdir(parents=True, exist_ok=True)
            archive.write_bytes(path.read_bytes())
        pending = path.with_suffix(path.suffix + '.pending')
        pending.write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding='utf-8')
        pending.replace(path)

    def command(self, argv, **kwargs):
        # No credentials or captured exception output enter this journal.
        with (self.output / 'commands.jsonl').open('a', encoding='utf-8') as stream:
            stream.write(json.dumps(dict(at=now(), argv=argv), ensure_ascii=False) + '\n')
        timeout = kwargs.pop('timeout', 300)
        return subprocess.run(argv, cwd=ROOT, env=self.env, check=True, capture_output=True, timeout=timeout, **kwargs)

    def sql(self, query, db='group_purchase'):
        service, user, secret = ('pg-mock-postgres', 'mock_pg_app', 'pg_mock_password') if db == 'pg_mock' else (
            'postgres', db + '_app', db + '_password')
        script = f'export PGPASSWORD="$(cat /run/secrets/{secret})"\npsql -X -q -w -h 127.0.0.1 -U {user} -d {db} -v ON_ERROR_STOP=1 -At -c ' + shlex.quote(query) + '\n'
        return self.compose('exec', '-T', service, 'sh', '-s', input=script.encode()).stdout.decode().strip()

    def require(self, check_config=True):
        assert self.manifest, 'Prepare a new run first'
        current = {str(p.relative_to(ROOT)): digest(p.read_bytes()) for p in (ROOT / 'config-repo').glob('*.yml')}
        if check_config:
            assert current == self.manifest['configFiles'], 'Product configuration changed since prepare; investigate before continuing'
        expected = self.manifest.get('volumes')
        if expected:
            actual = self.volumes()
            assert actual == expected, 'Volume identity changed; preserve and investigate'

    def volumes(self):
        names = self.command(['docker', 'volume', 'ls', '--filter', 'label=com.docker.compose.project=' + self.args.project, '--format', '{{.Name}}']).stdout.decode().split()
        if not names:
            return []
        data = json.loads(self.command(['docker', 'volume', 'inspect', *sorted(names)]).stdout)
        return [dict(name=r['Name'], createdAt=r['CreatedAt'], driver=r['Driver']) for r in data]

    def kafka_snapshot(self):
        result = {}
        for topic, (_, _, group, _) in TOPICS.items():
            meta = self.kafka('metadata', topic, '--group', group)
            result[topic] = dict(metadata=meta[0], ends={str(r['partition']): r['end'] for r in meta if 'end' in r},
                                 begins={str(r['partition']): r['begin'] for r in meta if 'begin' in r},
                                 committed={str(r['partition']): r['committed'] for r in meta if 'committed' in r},
                                 records=self.kafka('read', topic, '--seconds', '90'))  # upper bound; an incomplete read still fails
        return result

    def db_snapshot(self, db, queries):
        # All tables of one owner share one repeatable-read, read-only transaction.
        items = ','.join("'" + name + "', (SELECT coalesce(json_agg(q),'[]'::json) FROM (" + query + ') q)' for name, query in queries.items())
        return json.loads(self.sql('BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY; SELECT json_build_object(' + items + '); COMMIT;', db))

    def snapshot(self):
        common = dict(outbox_messages="SELECT message_id,message_type,payment_attempt_id,group_purchase_id,topic,message_key,sequence,status,kafka_partition,kafka_offset,encode(envelope,'base64') envelope FROM app.outbox_messages ORDER BY message_id",
                      inbox_processed_messages="SELECT consumer_role,message_id,message_type,business_id,sequence,topic_id,partition,offset_value,encode(fingerprint,'hex') fingerprint FROM app.inbox_processed_messages ORDER BY message_id",
                      inbox_partition_states='SELECT consumer_group,consumer_role,topic_id,partition,state,next_offset,failure_offset FROM app.inbox_partition_states ORDER BY consumer_group,partition')
        gp = dict(common, **{t: 'SELECT * FROM app.' + t + ' ORDER BY id' for t in ('group_purchases', 'participations', 'saga_payment_attempts', 'saga_refunds', 'saga_notifications', 'purchase_rounds')},
                  idempotency='SELECT buyer_id,idempotency_key,participation_id,payment_attempt_id FROM app.saga_payment_idempotency ORDER BY buyer_id,idempotency_key',
                  unfinished="SELECT 'task' kind,id::text FROM app.saga_tasks WHERE state<>'FINISHED' UNION ALL SELECT 'saga',id::text FROM app.group_purchases WHERE saga_suspended UNION ALL SELECT 'outbox',message_id::text FROM app.outbox_messages WHERE status<>'PUBLISHED'")
        pay = dict(common, payment_attempts='SELECT * FROM app.payment_attempts ORDER BY payment_attempt_id',
                   payment_refunds='SELECT * FROM app.payment_refunds ORDER BY refund_id',
                   unfinished="SELECT kind,business_id::text FROM app.payment_operations WHERE state<>'FINISHED' UNION ALL SELECT 'outbox',message_id::text FROM app.outbox_messages WHERE status<>'PUBLISHED'")
        nt = dict(common, deliveries="SELECT n.id,n.notification_type,encode(n.request,'base64') request,d.state,d.receipt FROM app.notifications n JOIN app.notification_deliveries d ON d.notification_id=n.id ORDER BY n.id",
                  unfinished="SELECT 'delivery' kind,notification_id::text FROM app.notification_deliveries WHERE state NOT IN ('ACCEPTED','EXPIRED')")
        # Notification owns HTTP delivery tasks, not a Kafka Outbox table.
        nt['outbox_messages'] = 'SELECT NULL::text message_id WHERE false'
        nt.update(source_dispositions='SELECT * FROM app.inbox_source_dispositions ORDER BY partition,offset_value',
                  failures="SELECT *,encode(raw_key,'base64') source_key,encode(raw_value,'base64') source_value FROM app.inbox_failures ORDER BY failure_id",
                  operation_requests='SELECT * FROM app.operation_requests ORDER BY id',
                  operation_executions='SELECT * FROM app.operation_executions ORDER BY claimed_at,id',
                  operation_audit='SELECT * FROM app.operation_audit_events ORDER BY id')
        for owner in (gp,pay):
            owner.update({name:nt[name] for name in ('operation_requests','operation_executions','operation_audit')})
        admissions = self.output / 'admissions.jsonl'
        return dict(observedAt=now(), httpAdmissions=[json.loads(line) for line in admissions.read_text().splitlines()] if admissions.exists() else [],
                    group_purchase=self.db_snapshot('group_purchase', gp), payment=self.db_snapshot('payment', pay),
                    notification=self.db_snapshot('notification', nt), receipts=self.ledger(),
                    pg=self.db_snapshot('pg_mock', dict(operations='SELECT * FROM pg_operation ORDER BY operation_id', ledger='SELECT * FROM pg_ledger ORDER BY operation_id')),
                    kafka=self.kafka_snapshot())

    def history_audit(self, label):
        s = self.snapshot()
        self.save(label + '.json', s)
        owned = {r['id'] for r in s['group_purchase']['saga_payment_attempts']}
        produced = {r['id'] for r in s['group_purchase']['saga_notifications']}
        assert {r['payment_attempt_id'] for r in s['payment']['payment_attempts']} <= owned, 'Unowned payment history'
        assert {r['payment_attempt_id'] for r in s['pg']['operations']} <= owned, 'Unowned PG history'
        assert {r['id'] for r in s['notification']['deliveries']} <= produced, 'Unowned notification history'
        assert {r['notification_id'] for r in s['receipts']} <= produced, 'Unowned receipt history'
        for topic, (source, target, _, _) in TOPICS.items():
            k = s['kafka'][topic]
            assert k['metadata']['partitions'] == 3 and all(v == 0 for v in k['begins'].values()), 'Missing retained origin'
            out = {r['message_id']: r for r in s[source]['outbox_messages'] if r['topic'] == topic}
            messages = {}
            for r in k['records']:
                from .reconcile import controlled_source
                if controlled_source(r, topic, self.fixture, s[target]):
                    continue
                ident = json.loads(base64.b64decode(r['value']))['messageId']
                assert ident in out and base64.b64decode(out[ident]['envelope']) == base64.b64decode(r['value']), 'Unowned or conflicting Kafka history'
                messages[ident] = r
            assert all(r['message_id'] in messages for r in out.values() if r['status'] == 'PUBLISHED'), 'Published history missing in Kafka'
            assert all(r['message_id'] in out for r in s[target]['inbox_processed_messages']), 'Unowned Inbox history'
        self.passed(label + ' ownership retained origin topics committed captured')
        return s

    def prepare(self, build):
        assert not self.manifest and not self.volumes(), 'Use resume for existing runs; never replace their identity'
        for port in list(PORTS.values()) + [20900]:
            with socket.socket() as sock:
                sock.bind(('127.0.0.1', port))
        before = self.command(['docker', 'volume', 'ls', '--format', '{{.Name}}']).stdout.decode().splitlines()
        self.save('preserved-volumes-before.json', before)
        config = json.loads(self.compose('config', '--format', 'json').stdout)
        actual_ports = sorted(int(p['published']) for s in config['services'].values() for p in s.get('ports', []))
        assert actual_ports == sorted(list(PORTS.values()) + [20900]), 'Incomplete host port override'
        safe_config = {name: dict(ports=s.get('ports', []), environment={k: v for k, v in s.get('environment', {}).items()
                       if k in ACTIVATION or k in ('APP_OUTBOX_POLL_MS', 'APP_PAYMENT_WORKER_ENABLED', 'NOTIFICATION_DELIVERY_ENABLED')}) for name, s in config['services'].items()}
        self.manifest = dict(run=self.run, project=self.args.project, composeFiles=FILES, createdAt=now(),
            codeSha=self.command(['git', 'rev-parse', 'HEAD']).stdout.decode().strip(),
            dirtyDiffSha256=digest(self.command(['git', 'diff', 'HEAD']).stdout),
            sourceHashes={str(p.relative_to(ROOT)): digest(p.read_bytes()) for folder in ('scripts/verification020', 'infrastructure/verification') for p in (ROOT / folder).rglob('*') if p.is_file() and '__pycache__' not in str(p)},
            effectiveCompose=safe_config, configFiles={str(p.relative_to(ROOT)): digest(p.read_bytes()) for p in (ROOT / 'config-repo').glob('*.yml')})
        self.save('manifest.json', self.manifest)
        self.compose('--parallel', '2', 'up', '-d', *(['--build'] if build else []), '--wait', '--wait-timeout', '300', timeout=1800)
        self.manifest['volumes'] = self.volumes()
        info = json.loads(self.command(['docker', 'info', '--format', '{{json .}}']).stdout)
        self.manifest['dockerResources'] = {k: info[k] for k in ('NCPU', 'MemTotal', 'ServerVersion', 'OSType')}
        self.manifest['host'] = host_resources()
        self.manifest['versions'] = {name: self.command(cmd).stdout.decode().strip() for name, cmd in {
            'python': ['python', '--version'], 'jdk': [self.java, '--version'], 'compose': ['docker', 'compose', 'version'],
            'postgres': self.prefix + ['exec', '-T', 'postgres', 'postgres', '--version'],
            'kafka': self.prefix + ['exec', '-T', 'kafka', '/opt/kafka/bin/kafka-topics.sh', '--version']}.items()}
        self.capture_stack('prepared')
        self.save('manifest.json', self.manifest)
        self.readiness()
        self.history_audit('before-activation')

    def capture_stack(self, label):
        ids = self.compose('ps', '-aq').stdout.decode().split()
        containers = json.loads(self.command(['docker', 'inspect', *ids]).stdout) if ids else []
        safe = [dict(service=c['Config']['Labels']['com.docker.compose.service'], image=c['Image'], state=c['State']['Status'],
                     effectiveEnvironment={k: v for k, v in (entry.split('=', 1) for entry in c['Config'].get('Env', []))
                        if k in ACTIVATION or k in ('APP_OUTBOX_POLL_MS', 'APP_PAYMENT_WORKER_ENABLED', 'NOTIFICATION_DELIVERY_ENABLED')},
                     health=c['State'].get('Health', {}).get('Status'), exitCode=c['State']['ExitCode']) for c in containers]
        self.save('stack-' + label + '.json', safe)
        images = sorted({c['image'] for c in safe})
        data = json.loads(self.command(['docker', 'image', 'inspect', *images]).stdout) if images else []
        self.save('images-' + label + '.json', [dict(id=i['Id'], tags=i['RepoTags'], digests=i['RepoDigests']) for i in data])
        return safe

    def readiness(self):
        init_id = self.compose('ps', '-aq', 'kafka-init').stdout.decode().strip()
        assert init_id and self.command(['docker', 'wait', init_id], timeout=180).stdout.decode().strip() == '0', 'kafka-init failed'
        state = self.capture_stack('ready')
        assert len(state) == 17 and all((c['exitCode'] == 0 and c['state'] == 'exited') if c['service'] == 'kafka-init'
                                      else c['state'] == 'running' and c['health'] == 'healthy' for c in state), state
        for name in ('member', 'group_purchase', 'payment', 'notification'):
            assert self.sql("SELECT NOT (rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls) FROM pg_roles WHERE rolname=current_user", name) == 't'
        for name, port in {'config_server': 20888, 'eureka_server': 20761, 'api_gateway': 20900, 'member': 20081,
                           'group_purchase': 20080, 'payment': 20083, 'notification': 20084, 'pg_mock': 20082}.items():
            token = (ROOT / 'secrets' / ('scrape_' + name)).read_text().strip()
            status, body, headers = http(port, '/actuator/prometheus', token)
            assert status == 200 and b'jvm_memory_used_bytes' in body and 'Set-Cookie' not in headers
            for method, path, credential in [('GET', '/actuator/prometheus', None), ('POST', '/actuator/prometheus', token),
                    ('HEAD', '/actuator/prometheus', token), ('GET', '/actuator/%70rometheus', token),
                    ('GET', '/actuator/prometheus', 'wrong')]:
                assert http(port, path, credential, method)[0] in (400, 401, 403, 404, 405)
        saga.wait(lambda: json.loads(http(20990, '/api/v1/query?query=sum(up%7Btarget_type%3D%22app%22%7D)')[1])['data']['result'][0]['value'][1] == '8', seconds=100, label='8 scrape targets')
        assert http(20300, '/api/health')[0] == 200 and http(20090, '/health')[0] == 200
        self.passed('whole stack healthy kafka-init exit 0 owner roles eight scrapes and protected management')

    def activate(self):
        self.require()
        existing = self.read('activation.json')
        assert not existing or existing['state'] == 'intent', 'Use resume after activation'
        s = self.history_audit('activation-audit')
        assert not s['group_purchase']['group_purchases'] and not s['pg']['operations']
        assert all(not k['records'] and not k['committed'] for k in s['kafka'].values()), 'First activation must be fresh'
        env = {}
        for topic, prefix, id_key, part_key in [
            ('gp.payment.commands.v1', 'PAYMENT', 'PAYMENT_COMMAND_TOPIC_ID', 'PAYMENT_COMMAND_PARTITIONS'),
            ('gp.payment.results.v1', 'PURCHASE', 'PURCHASE_RESULT_TOPIC_ID', 'PURCHASE_RESULT_PARTITIONS'),
            ('gp.notification.requests.v1', 'NOTIFICATION', 'NOTIFICATION_REQUEST_TOPIC_ID', 'NOTIFICATION_REQUEST_PARTITIONS')]:
            env.update({prefix + '_INBOX_ENABLED': 'true', prefix + '_INBOX_BOOTSTRAP_MODE': 'from-origin',
                        id_key: s['kafka'][topic]['metadata']['topicId'], part_key: '3'})
        activation = dict(project=self.args.project, at=now(), audit='activation-audit.json',
                          topics={t: s['kafka'][t]['metadata'] for t in TOPICS}, environment=env, state='intent')
        if existing:
            assert activation['topics'] == existing['topics'], 'Interrupted activation topic mismatch'
        self.save('activation.json', activation)  # Durable intent precedes recreation; resume handles interruption.
        self.env.update(env)
        self.compose('up', '-d', '--no-deps', '--wait', '--wait-timeout', '180', 'payment-service', 'group-purchase-service', 'notification-service')
        activation['state'] = 'active'
        self.save('activation.json', activation)
        self.compose('restart', 'api-gateway')
        saga.wait(lambda: saga.Session(20000).call('/api/group-purchases/ping')[0] == 200, seconds=100)
        self.passed('explicit consumer activation pinned topic IDs with unchanged product settings')

    def resume(self):
        self.require()
        activation = self.read('activation.json')
        if not activation:
            self.compose('up', '-d', '--wait', '--wait-timeout', '240')
            self.readiness()
            self.history_audit('resume-before-activation')
            self.manifest['volumes'] = self.volumes()
            self.save('manifest.json', self.manifest)
            self.passed('resumed preparation with consumers still disabled')
            return
        assert activation['project'] == self.args.project
        # Start only dependencies before auditing. Existing DB partition bootstrap evidence is mandatory.
        self.compose('up', '-d', '--wait', '--wait-timeout', '180', 'postgres', 'pg-mock-postgres', 'kafka', 'notification-mock')
        s = self.history_audit('resume-audit')
        for topic, (_, target, group, _) in TOPICS.items():
            assert s['kafka'][topic]['metadata'] == activation['topics'][topic], 'Topic identity/config changed'
            states = [r for r in s[target]['inbox_partition_states'] if r['consumer_group'] == group]
            assert len(states) == 3, 'Missing bootstrap ownership; do not repeat from-origin'
            for r in states:
                assert r['topic_id'] == activation['topics'][topic]['topicId']
                committed = s['kafka'][topic]['committed'].get(str(r['partition']), 0)
                assert committed <= r['next_offset'] and (r['failure_offset'] is None or committed <= r['failure_offset']), 'Unsafe committed boundary'
        self.env.update(activation['environment'])
        for key in ACTIVATION:
            if key.endswith('_BOOTSTRAP_MODE'):
                self.env[key] = 'disabled'
        self.compose('up', '-d', '--wait', '--wait-timeout', '240')
        self.compose('restart', 'api-gateway')
        # restart returns before the Gateway healthcheck; audit readiness only after it settles.
        self.compose('up', '-d', '--no-deps', '--wait', '--wait-timeout', '180', 'api-gateway')
        self.readiness()
        # Recreated products reach the Gateway only after its Eureka cache refresh (020 C: 503 "No servers available").
        saga.wait(lambda: saga.Session(20000).call('/api/group-purchases/ping')[0] == 200, seconds=100)
        activation['state'] = 'active'
        self.save('activation.json', activation)
        self.passed('audited same volumes topics owners committed; resumed without bootstrap reset')

    def seed(self, count=12):
        g, parts = super().seed(count)
        self.fixture['purchases'].append(g)
        self.save('fixture.json', self.fixture)
        return g, parts

    def request(self, parts, index, key=None):
        key = key or uuid.uuid4().hex
        response = super().request(parts, index, key)
        ident = response['paymentAttemptId']
        if ident not in self.fixture['attempts']:
            self.fixture['attempts'].append(ident)
        self.save('fixture.json', self.fixture)
        with (self.output / 'admissions.jsonl').open('a', encoding='utf-8') as stream:
            stream.write(json.dumps(dict(at=now(), buyer=self.buyers[index].id, participation=parts[index], key=key, attempt=ident, status=202)) + '\n')
        return response

    def reconcile(self, g):
        # The inherited normal API scenario invokes this narrow local assertion.
        row = self.rows(f"SELECT paid_quantity,reserved_quantity,base_quantity FROM app.group_purchases WHERE id='{g}'")[0]
        assert 0 <= row['paid_quantity'] + row['reserved_quantity'] <= row['base_quantity']
        return row

    def shift_deadline(self, g, final=False):
        queries = [f"UPDATE app.purchase_rounds SET opened_at=clock_timestamp()-interval '2s',approval_deadline=clock_timestamp()-interval '1s' WHERE group_purchase_id='{g}' AND state='PAYMENT_OPEN'"]
        if final:
            queries.append(f"UPDATE app.group_purchases SET published_at=created_at,final_deadline=created_at+interval '1 millisecond' WHERE id='{g}'")
        with (self.output / 'fixture-mutations.jsonl').open('a', encoding='utf-8') as stream:
            stream.write(json.dumps(dict(at=now(), purpose='fixture clock shortening only; product performs transition', sql=queries)) + '\n')
        self.sql('BEGIN; ' + ';'.join(queries) + '; COMMIT;')

    def functional(self):
        self.require()
        assert self.read('activation.json', {}).get('state') == 'active', 'Activate first'
        assert not self.fixture['purchases'], 'Partial functional run preserved; use a new run for a clean retry'
        self.accounts()
        self.normal()
        g, parts = self.seed()
        self.cancel(parts, 11)
        self.request(parts, 0)
        self.paid(parts, 0)
        self.cancel(parts, 0)
        self.paid(parts, 0, 'REFUNDED')
        self.passed('cancellation before payment and full real PG refund after payment', purchase=g)
        g, parts = self.seed()
        self.request(parts, 0)
        self.paid(parts, 0)
        self.shift_deadline(g)
        assert self.buyers[1].call('/api/participations/' + parts[1] + '/payment-attempts', 'POST', key=uuid.uuid4().hex)[0] == 409
        saga.wait(lambda: self.status(g) == 'RECRUITING', seconds=120)
        assert self.sql(f"SELECT target_quantity FROM app.purchase_rounds WHERE group_purchase_id='{g}' AND number=2") == '90'
        assert self.detail(parts, 0)['status'] == 'PAID'
        self.shift_deadline(g, final=True)
        saga.wait(lambda: self.status(g) == 'EXPIRED', seconds=120)
        self.paid(parts, 0, 'REFUNDED')
        self.passed('deadline product transition shortfall recruitment final expiry and refund', purchase=g)
        g, parts = self.seed(3)
        self.shift_deadline(g, final=True)
        saga.wait(lambda: self.status(g) == 'EXPIRED', seconds=120)
        self.passed('final expiry directly from recruitment', purchase=g)
        self.race()
        self.finish_functional()

    def finish_functional(self):
        self.require()
        completed = {r['check'] for r in self.evidence}
        for stage in ('A real Gateway Kafka PG confirmation replay ownership CSRF HEAD and method boundaries',
                      'cancellation before payment and full real PG refund after payment',
                      'deadline product transition shortfall recruitment final expiry and refund',
                      'final expiry directly from recruitment',
                      '98 paid plus two concurrent 2-unit requests: one accepted one rejected; confirmed cancellation denied'):
            assert stage in completed, 'Cannot finish incomplete core scenario: ' + stage
        assert len(self.fixture['purchases']) == 5 and len(set(self.fixture['attempts'])) == len(self.fixture['attempts'])
        self.security()
        self.replay_results()
        self.fixture.update(complete=True, minimumAttempts=15, minimumNotifications=4)
        self.save('fixture.json', self.fixture)
        self.stable_reconcile()

    def replay_results(self):
        records = self.kafka('read', 'gp.payment.results.v1', '--seconds', '20')
        approved = [r for r in records if json.loads(base64.b64decode(r['value']))['messageType'] == 'PaymentApprovalResultReported']
        assert approved, 'No result originals to replay'
        refunded = {r['payment_attempt_id'] for r in self.rows('SELECT payment_attempt_id FROM app.saga_refunds')}
        old_refunded = next(r for r in approved if json.loads(base64.b64decode(r['value']))['context']['paymentAttemptId'] in refunded)
        for index, record in enumerate((approved[0], old_refunded)):
            path = self.output / ('replayed-result-' + str(index) + '.json')
            path.write_bytes(base64.b64decode(record['value']))
            ack = self.kafka('send', 'gp.payment.results.v1', '--partition', str(record['partition']),
                            '--key', base64.b64decode(record['key']).decode(), '--file', str(path))
            self.save('replayed-result-' + str(index) + '-ack.json', dict(original=record, ack=ack))
        self.passed('original approval result replay after terminal confirmation/refund; final ledgers must remain identical')

    def race(self):
        # Distinct buyers stay within 10%; 98 paid followed by two concurrent 2-unit requests.
        g, _ = self.seed(0)
        parts = []
        for i, quantity in enumerate([10] * 9 + [8, 2, 2]):
            status, _, part = self.buyers[i].call('/api/group-purchases/' + g + '/participations', 'POST', {'quantity': quantity}, uuid.uuid4().hex)
            assert status == 201
            parts.append(part['id'])
        # Recruitment requires 120, so fill the remaining 18 with new buyers via the same local tool.
        for quantity in (10, 8):
            login, password = 'system020_' + uuid.uuid4().hex[:12], uuid.uuid4().hex + 'Aa9!'
            saga.member.prepare(login, password)
            buyer = saga.Session(20000).login(login, password)
            assert buyer.call('/api/group-purchases/' + g + '/participations', 'POST', {'quantity': quantity}, uuid.uuid4().hex)[0] == 201
        saga.wait(lambda: self.status(g) == 'PAYMENT_OPEN', seconds=120)
        normal_purchase = self.fixture['purchases'][0]
        conflict = self.buyers[0].call('/api/participations/' + parts[0] + '/payment-attempts', 'POST', key='same_' + normal_purchase)
        assert conflict[0] == 409 and conflict[2]['code'] == 'IDEMPOTENCY_KEY_CONFLICT'
        assert self.buyers[0].call('/api/participations/' + parts[0] + '/payment-attempts', 'POST', {'unexpected': 1}, uuid.uuid4().hex)[0] == 400
        for i in range(10):
            self.request(parts, i)
        saga.wait(lambda: self.sql(f"SELECT paid_quantity FROM app.group_purchases WHERE id='{g}'") == '98', seconds=180)
        keys = [uuid.uuid4().hex, uuid.uuid4().hex]
        def send(i):
            return self.buyers[i].call('/api/participations/' + parts[i] + '/payment-attempts', 'POST', key=keys[i-10])
        with concurrent.futures.ThreadPoolExecutor(2) as pool:
            responses = list(pool.map(send, (10, 11)))
        assert sorted(r[0] for r in responses) == [202, 409], [r[0] for r in responses]
        accepted = [r[2]['paymentAttemptId'] for r in responses if r[0] == 202]
        with (self.output / 'admissions.jsonl').open('a', encoding='utf-8') as stream:
            for i, r in enumerate(responses):
                stream.write(json.dumps(dict(at=now(), buyer=self.buyers[i+10].id, participation=parts[i+10], key=keys[i],
                    attempt=r[2].get('paymentAttemptId'), status=r[0])) + '\n')
        self.fixture['attempts'].extend(accepted)
        self.save('fixture.json', self.fixture)
        self.save('race.json', dict(purchase=g, beforePaid=98, responses=[dict(status=r[0], body=r[2]) for r in responses]))
        saga.wait(lambda: self.status(g) == 'CONFIRMED', seconds=150)
        # A confirmed participant cannot initiate cancellation; final outcome is unchanged.
        assert self.buyers[0].call('/api/participations/' + parts[0] + '/cancel', 'POST', key=uuid.uuid4().hex)[0] == 409
        self.passed('98 paid plus two concurrent 2-unit requests: one accepted one rejected; confirmed cancellation denied', purchase=g)

    def security(self):
        def prepare(role):
            login, password = 'system020_' + role.lower() + '_' + uuid.uuid4().hex[:10], uuid.uuid4().hex + 'Aa9!'
            saga.member.prepare(login, password, roles=role)
            return saga.Session(20000).login(login, password), login, password
        with concurrent.futures.ThreadPoolExecutor(3) as pool:
            accounts = list(pool.map(prepare, ('OPERATOR', 'BUYER', 'SELLER')))
        (operator, operator_login, password), (buyer, _, _), (seller, _, _) = accounts
        for service in ('group-purchase', 'payment', 'notification'):
            path = '/api/operations/' + service + '/partitions'
            assert operator.call(path)[0] == 200
            assert buyer.call(path)[0] == 403 and seller.call(path)[0] == 403
            assert saga.Session(20000).call(path)[0] == 401
            assert operator.call('/api/operations/' + service + '/requests', 'POST', {}, uuid.uuid4().hex, csrf=False)[0] == 403
        assert http(20080, '/api/group-purchases/mine')[0] == 403
        assert http(20000, '/internal/auth/check', method='POST')[0] == 404
        assert http(20000, '/api/group-purchases/mine', headers={'X-Authenticated-Roles': 'SELLER', 'X-Authenticated-Member-Id': seller.id,
                    'X-Internal-Caller': 'api-gateway', 'X-Internal-Credential': 'forged'})[0] == 401
        assert saga.Session(20000).call('/api/group-purchases')[0] == 200
        assert operator.call('/api/auth/logout', 'POST')[0] in (200, 204)
        assert operator.call('/api/operations/payment/partitions')[0] == 401
        # Expire only this dedicated member's newly created test session; keep rows as evidence.
        expired = saga.Session(20000).login(operator_login, password)
        query = f"UPDATE app.spring_session SET last_access_time=0,expiry_time=0 WHERE principal_name='{expired.id}'"
        self.sql(query, 'member')
        self.save('session-expiry-fixture.json', dict(at=now(), member=expired.id, sql=query))
        assert expired.call('/api/operations/payment/partitions')[0] == 401, 'Persisted session expiry must deny protected access'
        self.passed('operator buyer seller anonymous CSRF forged identity direct internal public and logout boundaries')

    def stable_reconcile(self, prefix='reconciliation', run_negative=True):
        self.require()
        assert self.fixture.get('complete'), 'Functional fixture is incomplete; preserve it and investigate before final reconciliation'
        activation = self.read('activation.json')
        assert activation, 'No activation manifest'
        self.save(prefix + '-fixture.json', copy.deepcopy(self.fixture))
        self.save(prefix + '-activation.json', activation)
        deadline = time.monotonic() + 900
        previous = None
        while time.monotonic() < deadline:
            snapshot = self.snapshot()
            errors = validate(snapshot, self.fixture, activation)
            self.save(prefix + '-latest.json', dict(snapshot=snapshot, errors=errors))
            immutable = {'quantity capacity', 'fixture duplicates', 'PG duplicate business', 'SQLite receipts',
                         'internal notifications', 'notification fingerprint', 'Kafka original bytes/key',
                         'Kafka identity', 'Inbox fingerprint', 'PG ledger facts'}
            assert not any(e['ledger'] in immutable for e in errors), 'Immutable reconciliation violation; see reconciliation-latest.json'
            if not errors:
                # Exclude observation time, ownership leases and volatile task times from stability signature.
                signature = digest(json.dumps(dict(
                    purchases=[(g['id'], g['status'], g['paid_quantity'], g['reserved_quantity']) for g in snapshot['group_purchase']['group_purchases']],
                    attempts=[(a['id'], a['result'], a['reservation']) for a in snapshot['group_purchase']['saga_payment_attempts']],
                    pg=snapshot['pg'], receipts=snapshot['receipts'], kafka=snapshot['kafka']), sort_keys=True).encode())
                if signature == previous:
                    self.save(prefix + '-final.json', dict(snapshot=snapshot, errors=[], stableSeconds=30, signature=signature))
                    if prefix.startswith('b/'):
                        self.save('b/state.json', dict(at=now(), lastReconciliation=prefix + '-final.json',
                            fixture=prefix + '-fixture.json', overall020='IN_PROGRESS', nextSession='3/B8-B12'))
                    self.passed('two stable read-only DB PG SQLite Outbox Inbox Kafka committed reconciliations',
                                purchases=len(self.fixture['purchases']), attempts=len(self.fixture['attempts']), receipts=len(snapshot['receipts']))
                    if run_negative:
                        self.negative_checks(snapshot, activation)
                    return
                self.save(prefix + '-first.json', dict(snapshot=snapshot, errors=[], signature=signature))
                previous = signature
            else:
                previous = None
                print('DRAIN', len(errors), 'differences; see reconciliation-latest.json', flush=True)
            time.sleep(30)
        raise AssertionError('Drain exceeded 15 minutes; all pending evidence preserved')

    def negative_checks(self, snapshot, activation):
        checks = []
        for name in ('missing PG transaction', 'missing receipt', 'orphan receipt', 'duplicate receipt', 'empty fixture', 'duplicate fixture', 'missing Kafka original', 'committed beyond durable'):
            broken, fixture = copy.deepcopy(snapshot), copy.deepcopy(self.fixture)
            if name == 'missing PG transaction':
                broken['pg']['operations'].pop()
            elif name == 'missing receipt':
                broken['receipts'].pop()
            elif name == 'orphan receipt':
                broken['receipts'].append(dict(broken['receipts'][0], notification_id='unowned'))
            elif name == 'duplicate receipt':
                broken['receipts'].append(copy.deepcopy(broken['receipts'][0]))
            elif name == 'empty fixture':
                fixture['attempts'] = []
            elif name == 'duplicate fixture':
                fixture['attempts'].append(fixture['attempts'][0])
            elif name == 'missing Kafka original':
                broken['kafka']['gp.payment.commands.v1']['records'].pop()
            else:
                broken['kafka']['gp.payment.commands.v1']['committed']['0'] += 1
            errors = validate(broken, fixture, activation)
            assert errors, 'Negative reconciliation passed: ' + name
            checks.append(dict(corruption=name, errors=errors))
        self.save('negative-contracts.json', dict(source='reconciliation-final.json (in-memory copies; no ledger mutation)', checks=checks))
        self.passed('eight corrupt copies of actual final evidence rejected: missing orphan duplicate empty Kafka committed')

    def stop(self):
        self.require(check_config=False)
        # A forced Python exit may leave a verification control file on the bind mount.
        # Disarm it even when the stack will be stopped rather than reconciled first.
        controls = self.output / 'b' / 'barriers'
        if controls.exists():
            for control in controls.glob('control*.properties'):
                control.unlink()
            for marker in controls.glob('*.reached.json'):
                Path(str(marker) + '.release').touch()
        before = self.volumes()
        self.capture_stack('before-stop')
        self.compose('down', timeout=300)
        assert self.volumes() == before
        preserved = self.read('preserved-volumes-before.json', [])
        all_names = self.command(['docker', 'volume', 'ls', '--format', '{{.Name}}']).stdout.decode().splitlines()
        assert set(preserved) <= set(all_names), 'A preexisting volume disappeared'
        self.save('stopped.json', dict(at=now(), volumes=before, preexistingVolumesPreserved=len(preserved), containers=self.capture_stack('stopped')))
        if (self.output / 'b').exists():
            self.save('b/active-fault.json', dict(at=now(), services=[], restored=True, stack='down', controlsArmed=False))
            final = self.read('b/final-manifest.json')
            if final:
                final.update(stack='down', stoppedAt=now(), volumes=before)
                self.save('b/final-manifest.json', final)
        self.passed('dedicated stack stopped; current and preexisting named volumes preserved')

    def close(self):
        for process in self.processes:
            self.kill(process)
        for stream in self.streams:
            stream.close()


def main():
    parser = argparse.ArgumentParser(description='020 dedicated persisted run verification')
    parser.add_argument('action', choices=('prepare', 'activate', 'functional', 'finish-functional', 'reconcile', 'resume', 'stop', 'faults', 'recover-faults', 'audit-faults', 'load'))
    parser.add_argument('--run', required=True)
    parser.add_argument('--scenario', choices=tuple('B' + str(i) for i in range(1, 13)), help='B1..B12, omitted: all unfinished scenarios')
    parser.add_argument('--cell', choices=('pre', 'dist-2', 'conc-2', 'dist-5', 'conc-5', 'dist-10', 'conc-10',
                                           'i-dist-2', 'i-conc-2', 'i-dist-5', 'i-conc-5', 'i-dist-10', 'i-conc-10'),
                        help='C load cell; pre = short generator check; omitted: all unfinished base/increase cells')
    parser.add_argument('--improved', action='store_true', help='C: run the six i-* cells (same conditions after an improvement)')
    parser.add_argument('--retry-failed', action='store_true', help='Recover and reconcile an interrupted B case, archive its evidence, retry with new business IDs')
    parser.add_argument('--build', action='store_true', help='Build all images during prepare')
    args = parser.parse_args()
    v = Verification(args.run)
    try:
        v.save('execution-' + args.action + '-' + datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S') + '.json',
               dict(at=now(), action=args.action, codeSha=v.command(['git', 'rev-parse', 'HEAD']).stdout.decode().strip(),
                    host=host_resources(),
                    dirtyDiffSha256=digest(v.command(['git', 'diff', 'HEAD']).stdout),
                    sourceHashes={str(p.relative_to(ROOT)): digest(p.read_bytes()) for p in [
                        *(ROOT / 'scripts/verification020').glob('*.py'), ROOT / 'scripts/k6/payment-admission.js', ROOT / 'scripts/check-system.py', ROOT / 'scripts/test_system_verification.py',
                        ROOT / FILES[1], ROOT / 'services/notification-service/src/notificationProbe/java/com/example/notificationprobe/KafkaTool.java']},
                    probeJarSha256=digest(v.probe.read_bytes()) if v.probe.exists() else None))
        if args.action == 'prepare':
            v.prepare(args.build)
        elif args.action == 'reconcile':
            # Preserve A's original filenames after B starts; manual audits get a new evidence prefix.
            if (v.output / 'b').exists():
                prefix = 'b/manual-' + datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S') + '/reconciliation'
                print('EVIDENCE', str(v.output / (prefix + '-final.json')), flush=True)
                v.stable_reconcile(prefix, False)
            else:
                v.stable_reconcile()
        elif args.action == 'finish-functional':
            v.finish_functional()
        elif args.action == 'load':
            from .load import Load
            Load(v).run(args.cell, args.retry_failed, args.improved)
        elif args.action in ('faults', 'recover-faults', 'audit-faults'):
            from .faults import Faults
            faults = Faults(v)
            if args.action == 'recover-faults':
                faults.recover()
            elif args.action == 'audit-faults':
                faults.review()
            else:
                faults.run(args.scenario, args.retry_failed)
        else:
            getattr(v, args.action)()
    except (Exception, KeyboardInterrupt) as error:
        v.save('failure-' + args.action + '-' + datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S') + '.json', dict(at=now(), type=type(error).__name__,
               message=str(error) if isinstance(error, (AssertionError, ValueError)) else 'Command/transport failed; captured output excluded to protect credentials',
               resume='python scripts/check-system.py resume --run ' + args.run,
               stop='python scripts/check-system.py stop --run ' + args.run))
        # No A action injects a fault, proxy or child JVM. Preserve the stack for diagnosis.
        raise
    finally:
        v.close()
