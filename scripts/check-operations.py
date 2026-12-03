"""018 product evidence. Uses the explicitly selected isolated stack; preserves source/history/volumes.

--preserved-017 audits the retained 017 failure manifest before terminating those controlled invalid
records. Other runs audit HTTP/security and persisted progress without changing existing sources.
Product processes, SQL fault triggers and fixture targets are opt-in with --lifecycle.
"""
import argparse
import base64
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import socket
import time
import urllib.request
import urllib.error
import uuid

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('operations_notification', ROOT / 'scripts/check-notification.py')
notification = importlib.util.module_from_spec(spec)
spec.loader.exec_module(notification)
Session, wait, member = notification.saga.Session, notification.wait, notification.saga.member


class Verification(notification.Verification):
    def __init__(self, args):
        super().__init__(args)
        self.actor = None
        for name in ('activation.json', 'notification-activation.json'):
            path = ROOT / '.tmp/017-baseline/product' / name
            if args.preserved_017:
                self.env.update(json.loads(path.read_text()))
        if args.current:
            self.env.update(json.loads((self.output/'activation.json').read_text()))
        self.env['NOTIFICATION_DELIVERY_ENABLED'] = 'false'

    def save(self, name, data):
        (self.output / name).write_text(json.dumps(data, indent=2, ensure_ascii=False), encoding='utf-8')

    def accounts(self):
        suffix = uuid.uuid4().hex[:10]
        self.sessions = {}
        self.credentials = {}
        for role in ('OPERATOR', 'BUYER', 'SELLER'):
            login, password = 'ops018_' + suffix + '_' + role.lower(), uuid.uuid4().hex + 'Ab7!'
            member.prepare(login, password, roles=role)
            self.sessions[role] = Session(self.args.gateway).login(login, password)
            self.credentials[role] = (login, password)
        self.operator = self.sessions['OPERATOR']
        self.passed('explicit operator/buyer/seller accounts and real session/CSRF prepared')

    def operation(self, service, suffix, method='GET', body=None, key=None, expected=200):
        result = self.operator.call('/api/operations/' + service + suffix, method, body, key)
        assert result[0] == expected, (service, suffix, result[0], result[2])
        return result[2]

    def security(self):
        for service in ('group-purchase', 'payment', 'notification'):
            path = '/api/operations/' + service + '/partitions'
            wait(lambda p=path: self.operator.call(p)[0] == 200, seconds=100, label='Gateway owner discovery: ' + service)
            assert Session(self.args.gateway).call(path)[0] == 401
            for role in ('BUYER', 'SELLER'):
                assert self.sessions[role].call(path)[0] == 403
            assert self.operator.call('/api/operations/' + service + '/requests', 'POST', {}, uuid.uuid4().hex, csrf=False)[0] == 403
            self.operation(service, '/partitions')
            assert self.operator.call('/api/operations/' + service + '/internal/auth/check')[0] == 404
            port = {'group-purchase': 8080, 'payment': 8083, 'notification': 8084}[service]
            req = urllib.request.Request(f'http://127.0.0.1:{port}{path}', headers={
                'X-Internal-Caller': 'api-gateway', 'X-Internal-Credential': 'forged',
                'X-Authenticated-Member-Id': self.operator.id, 'X-Authenticated-Roles': 'OPERATOR'})
            try:
                urllib.request.urlopen(req, timeout=10)
                raise AssertionError('forged direct call accepted')
            except urllib.error.HTTPError as e:
                assert e.code == 403
        self.passed('real Gateway to all three owners: session CSRF current roles direct forgery and private routes')
        for service in ('group-purchase', 'payment', 'notification'):
            number = {'group-purchase': 8080, 'payment': 8083, 'notification': 8084}[service]
            for alias in ('oper%61tions', '%6fperations'):
                try:
                    urllib.request.urlopen(f'http://127.0.0.1:{number}/api/{alias}/{service}/partitions', timeout=8)
                    raise AssertionError('Encoded owner path bypassed authorization')
                except urllib.error.HTTPError as error:
                    assert error.code in (400, 403, 404), error.code
        assert self.sessions['BUYER'].call('/api/group-purchases')[0] == 200
        assert self.sessions['SELLER'].call('/api/group-purchases/mine')[0] == 200
        self.passed('resolved owner MVC mapping rejects encoded aliases; existing public and seller routes still work')

    def source_command(self, service, partition, action, producer, reconciliation, producer_sha=None, reconciliation_sha=None):
        f = self.operation(service, '/failures/' + partition['failure_id'])
        source = self.operation(service, '/failures/' + partition['failure_id'] + '/source')
        self.save(service + '-' + f['failure_id'] + '-source.json', source)
        evidence = dict(kind='CONTROLLED_TEST_RECORD' if action == 'TERMINATE_SOURCE' else 'CAUSE_FIXED',
                        sourceSha256=f['sourceSha256'], producerReference=producer,
                        producerSha256=producer_sha or hashlib.sha256(producer.encode()).hexdigest(),
                        reconciliationReference=reconciliation,
                        reconciliationSha256=reconciliation_sha or hashlib.sha256(reconciliation.encode()).hexdigest(),
                        invalidConfirmed=action == 'TERMINATE_SOURCE', noOmittedEffects=True,
                        checkedAt=time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime()))
        target = dict(kind='SOURCE', id=f['failure_id'], consumerGroup=f['consumer_group'], consumerRole=f['consumer_role'],
                      topic=f['topic'], topicId=f['topic_id'], partition=f['partition'], offset=f['offset_value'],
                      holdVersion=partition['hold_version'])
        return dict(action=action, target=target, expectedVersion=partition['hold_version'], reasonCode='CONTROLLED_VERIFICATION' if action == 'TERMINATE_SOURCE' else 'CAUSE_FIXED',
                    reason='018 verified source provenance and local/external business reconciliation', evidence=evidence), source

    def finish(self, service, accepted):
        def result():
            row = self.operation(service, '/requests/' + accepted['requestId'])
            if row['status'] in ('SUSPENDED', 'REJECTED_STALE'):
                raise AssertionError((service, row['status'], row['error_code'], row['phase']))
            return row if row['status'] == 'COMPLETED' else None
        row = wait(result, seconds=100, label=service + ' operation completed')
        self.save(service + '-' + accepted['requestId'] + '-request.json', row)
        return row

    def preserved_sources(self):
        manifest = json.loads((ROOT / '.tmp/017-baseline/final-inbox.json').read_text())
        for service in ('notification', 'payment'):
            expected = {f['failure_id'] for f in manifest[service]['failures']}
            if not any(p['state'] == 'HALTED' and p['failure_id'] in expected for p in self.operation(service, '/partitions')['items']):
                raise RuntimeError('Original source already resolved or changed; preserve original evidence and use --current for new fixtures')
        producer = ROOT / 'scripts/check-notification.py'
        assert b"path.write_bytes(b'{\"broken\":true}')" in producer.read_bytes()
        producer_sha = hashlib.sha256(producer.read_bytes()).hexdigest()
        business = self.business_snapshot()
        original_receipts, original_pg = self.ledger(), self.pg_snapshot()
        self.save('preserved-business-before.json', business)
        self.save('preserved-receipts-before.json', original_receipts)
        self.save('preserved-pg-before.json', original_pg)
        self.save('preserved-reconciliation.json', dict(business=business, receipts=original_receipts, pg=original_pg))
        for service in ('notification', 'payment'):
            partitions = self.operation(service, '/partitions')['items']
            target = next(p for p in partitions if p['partition'] == 2 and p['state'] == 'HALTED')
            baseline = next(p for p in manifest[service]['partitions'] if p['partition'] == 2)
            assert all(target[k] == baseline[k] for k in ('topic_id', 'failure_offset'))
            original_failure = next(f for f in manifest[service]['failures'] if f['failure_id'] == target['failure_id'])
            command, source = self.source_command(service, target, 'TERMINATE_SOURCE',
                'scripts/check-notification.py sha256=' + producer_sha + ' dlt_checks; retained final-inbox.json',
                str((self.output / 'preserved-reconciliation.json').relative_to(ROOT)), producer_sha,
                hashlib.sha256((self.output / 'preserved-reconciliation.json').read_bytes()).hexdigest())
            assert base64.b64decode(source['record']['value']) == b'{"broken":true}'
            assert source['record']['value'] == original_failure['raw_value']
            assert source['record']['key'] == original_failure['raw_key']
            assert len(uuid.UUID(base64.b64decode(source['record']['key']).decode()).bytes) == 16
            key = uuid.uuid4().hex
            accepted = self.operation(service, '/requests', 'POST', command, key, 202)
            assert accepted == self.operation(service, '/requests', 'POST', command, key, 202)
            row = self.finish(service, accepted)
            assert row['result_code'] == 'SOURCE_TERMINATED'
            f = self.operation(service, '/failures/' + target['failure_id'])
            assert len(f['dispositions']) == 1 and f['recovery_state'] == 'UNRESOLVED'
            assert self.operation(service, '/failures/' + target['failure_id'] + '/source')['record'] == source['record']
            self.passed('retained 017 controlled source terminated with provenance, separate disposition and original bytes: ' + service,
                        failureId=f['failure_id'], requestId=accepted['requestId'], sourceSha256=f['sourceSha256'])
        assert business == self.business_snapshot()
        assert original_receipts == self.ledger()
        assert original_pg == self.pg_snapshot()
        self.passed('retained business quantities/deadlines PG ledger and every SQLite receipt unchanged by source termination')

    def pg_snapshot(self):
        script = 'export PGPASSWORD="$(cat /run/secrets/pg_mock_password)"\npsql -X -w -h 127.0.0.1 -U mock_pg_app -d pg_mock -At -c "SELECT coalesce(json_agg(row_to_json(q)),\'[]\') FROM (SELECT * FROM pg_ledger ORDER BY operation_id) q"\n'
        return json.loads(self.compose('exec', '-T', 'pg-mock-postgres', 'sh', '-s', input=script.encode()).stdout)

    def reprocess_notification(self, dependencies=True, following=False):
        # A scoped verification trigger fails this new notification only, after decoder acceptance.
        ident, group, part, round_id, buyer = [str(uuid.uuid4()) for _ in range(5)]
        fixture = dict(schemaVersion=1, messageType='NotificationRequested', messageId=str(uuid.uuid4()), correlationId=group,
                       occurredAt=time.strftime('%Y-%m-%dT%H:%M:%S.000000Z', time.gmtime()),
                       context=dict(groupPurchaseId=group, participationId=part),
                       payload=dict(notificationId=ident, groupPurchaseId=group, roundId=round_id, participationId=part, buyerId=buyer,
                                    notificationType='BUYER_CANCELLED', amount=100, currency='KRW', openedAt=None, approvalDeadline=None,
                                    detailPath='/api/participations/mine/' + part))
        file = self.output / ('valid-notification-' + ident + '.json')
        file.write_text(json.dumps(fixture), encoding='utf-8')
        self.sql("CREATE OR REPLACE FUNCTION app.operations_verification_fail() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.id='" + ident + "'::uuid THEN RAISE EXCEPTION '018 isolated handler fault'; END IF; RETURN NEW; END $$; CREATE TRIGGER operations_verification_fail BEFORE INSERT ON app.notifications FOR EACH ROW EXECUTE FUNCTION app.operations_verification_fail()", 'notification')
        try:
            ack = self.kafka('send', 'gp.notification.requests.v1', '--file', str(file), '--key', group, '--partition', '2')[0]
            target = wait(lambda: next((p for p in self.operation('notification', '/partitions')['items'] if p['partition'] == 2 and p['state'] == 'HALTED' and p['failure_offset'] == ack['offset']), None), seconds=70)
        finally:
            self.sql('DROP TRIGGER operations_verification_fail ON app.notifications; DROP FUNCTION app.operations_verification_fail()', 'notification')
        following_id = None
        if following:
            following_id, following_part = str(uuid.uuid4()), str(uuid.uuid4())
            next_record = json.loads(json.dumps(fixture))
            next_record['messageId'] = str(uuid.uuid4())
            next_record['context']['participationId'] = following_part
            next_record['payload'].update(notificationId=following_id, participationId=following_part, detailPath='/api/participations/mine/' + following_part)
            following_file = self.output/('valid-following-notification-' + following_id + '.json')
            following_file.write_text(json.dumps(next_record), encoding='utf-8')
            following_ack = self.kafka('send', 'gp.notification.requests.v1', '--file', str(following_file), '--key', group, '--partition', '2')[0]
            assert following_ack['offset'] > ack['offset']
            assert self.sql(f"SELECT count(*) FROM app.notifications WHERE id='{following_id}'", 'notification') == '0'
        reconciliation_file = 'reprocess-reconciliation-' + ident + '.json'
        self.save(reconciliation_file, dict(id=ident, notificationRows=self.rows(f"SELECT id FROM app.notifications WHERE id='{ident}'", 'notification'),
                                                       receipts=[r for r in self.ledger() if r['notification_id'] == ident], faultRemoved=True))
        command, source = self.source_command('notification', target, 'REPROCESS_SOURCE', str(file.relative_to(ROOT)), str((self.output/reconciliation_file).relative_to(ROOT)),
                                             hashlib.sha256(file.read_bytes()).hexdigest(), hashlib.sha256((self.output/reconciliation_file).read_bytes()).hexdigest())
        # Persist reception while the broker is really down, then also take the shared DB down.
        # No offset reset or source/attempt rewrite is involved.
        if dependencies:
            self.compose('stop', 'kafka')
        try:
            accepted = self.operation('notification', '/requests', 'POST', command, uuid.uuid4().hex, 202)
            if dependencies:
                time.sleep(5)
                waiting = self.operation('notification', '/requests/' + accepted['requestId'])
                assert waiting['phase'] == 'PENDING' and waiting['status'] != 'COMPLETED'
                assert self.sql(f"SELECT count(*) FROM app.notifications WHERE id='{ident}'", 'notification') == '0'
                self.compose('stop', 'postgres')
                try:
                    time.sleep(5)
                    status = self.operator.call('/api/operations/notification/requests/' + accepted['requestId'])[0]
                    assert status in (503, 504), status  # Existing Gateway auth timeout remains 504.
                finally:
                    self.compose('up', '-d', '--no-deps', '--wait', 'postgres')
                wait(lambda: self.operator.call('/api/operations/notification/requests/' + accepted['requestId'])[0] == 200, seconds=100, label='same processes after DB recovery')
                assert self.operation('notification', '/requests/' + accepted['requestId'])['phase'] == 'PENDING'
        finally:
            if dependencies:
                self.compose('up', '-d', '--no-deps', '--wait', 'kafka')
        if dependencies:
            # During the Kafka outage the instance reports DOWN to Eureka; the Gateway answers 503
            # "No servers available" until its cache sees UP again (PR #22 CI run 47216776734).
            wait(lambda: self.operator.call('/api/operations/notification/requests/' + accepted['requestId'])[0] == 200,
                 seconds=100, label='Gateway notification route after Kafka recovery')
        row = self.finish('notification', accepted)
        assert row['result_code'] == 'SOURCE_REPROCESSED'
        assert self.sql(f"SELECT count(*) FROM app.inbox_attempts WHERE operation_request_id IS NULL AND topic_id='{target['topic_id']}' AND partition=2 AND offset_value={ack['offset']} AND budget_charged", 'notification') == '5'
        assert self.sql(f"SELECT count(*) FROM app.notifications WHERE id='{ident}'", 'notification') == '1'
        assert self.operation('notification', '/failures/' + target['failure_id'] + '/source')['record'] == source['record']
        self.passed('real product handler failure exhausts five ordinary attempts then reprocesses original bytes/IDs once', notificationId=ident, requestId=accepted['requestId'])
        if dependencies:
            self.passed('actual Kafka/DB outage preserves accepted source request, rejects unavailable HTTP and resumes from persisted phase', requestId=accepted['requestId'])
        if following:
            wait(lambda: self.sql(f"SELECT count(*) FROM app.notifications WHERE id='{following_id}'", 'notification') == '1')
            assert row['safe_offset'] == ack['offset'] + 1
            assert self.sql(f"SELECT count(*) FROM app.inbox_processed_messages WHERE business_id='{following_id}'", 'notification') == '1'
            self.passed('actual failed and following Kafka records: request commits exactly F+1 then normal poll processes following once', requestId=accepted['requestId'], failedOffset=ack['offset'], followingOffset=following_ack['offset'], safeOffset=row['safe_offset'])
        return ident

    def reschedule_notification(self, ident):
        # New fixture only. Force a durable uncertain lookup, retaining request and next_action.
        self.delivery_switch(False)
        self.sql(f"UPDATE app.notification_deliveries SET state='SUSPENDED',error_code='VERIFICATION_INTERRUPTED',next_action='LOOKUP' WHERE notification_id='{ident}' AND state='READY'", 'notification')
        work = self.operation('notification', '/work-items/NOTIFICATION/' + ident)
        command = dict(action='RESUME_NOTIFICATION', target=dict(kind='NOTIFICATION', id=ident), expectedVersion=work['recovery_version'], reasonCode='CAUSE_FIXED', reason='018 resume existing delivery and reconcile receiver receipt')
        accepted = self.operation('notification', '/requests', 'POST', command, uuid.uuid4().hex, 202)
        assert self.finish('notification', accepted)['result_code'] == 'RETRY_SCHEDULED'
        assert self.operation('notification', '/work-items/NOTIFICATION/' + ident)['next_action'] == 'LOOKUP'
        self.post_control(ident, dropOnce=True)
        self.delivery_switch(True)
        wait(lambda: self.sql(f"SELECT state FROM app.notification_deliveries WHERE notification_id='{ident}'", 'notification') == 'ACCEPTED', seconds=90)
        rows = [r for r in self.ledger() if r['notification_id'] == ident]
        assert len(rows) == 1
        self.passed('operator rescheduling preserves LOOKUP/request and actual EOF recovers one SQLite receipt', notificationId=ident)

    def native_products(self):
        ports = {}
        def port():
            with socket.socket() as s:
                s.bind(('127.0.0.1', 0))
                return s.getsockname()[1]
        for service in ('group-purchase', 'payment', 'notification'):
            ports[service] = port()
            env = dict(os.environ, SPRING_DATASOURCE_PASSWORD=(ROOT / ('secrets/' + service.replace('-', '_') + '_password')).read_text().strip(),
                       APP_AUTH_INTERNAL_CREDENTIAL=(ROOT / ('secrets/' + service.replace('-', '_') + '_internal_credential')).read_text().strip(),
                       APP_PG_API_CREDENTIAL=(ROOT/'secrets/pg_mock_api_credential').read_text().strip(), APP_RECEIVER_API_CREDENTIAL=self.api)
            jar = ROOT / f'services/{service}-service/build/libs/{service}-service-0.0.1-SNAPSHOT.jar'
            stream = (self.output / ('native-' + service + '.log')).open('wb')
            self.streams.append(stream)
            argv = [self.java, '-jar', str(jar), '--spring.profiles.active=local', '--eureka.client.enabled=false', '--server.port=' + str(ports[service]),
                    '--app.inbox.enabled=false', '--app.outbox.enabled=false', '--app.worker.enabled=false', '--app.delivery.enabled=false', '--app.saga.enabled=false']
            process = subprocess.Popen(argv, cwd=ROOT, env=env, stdout=stream, stderr=subprocess.STDOUT,
                                       creationflags=subprocess.CREATE_NO_WINDOW if os.name == 'nt' else 0)
            self.processes.append(process)
        for service, native_port in ports.items():
            wait(lambda: urllib.request.urlopen(f'http://127.0.0.1:{native_port}/actuator/health/readiness', timeout=3).status == 200, seconds=100, label='native ' + service)
        gateway_port = port()
        env = dict(os.environ)
        for name in ('member', 'group_purchase', 'payment', 'notification'):
            env['APP_AUTH_' + name.upper() + '_INTERNAL_CREDENTIAL'] = (ROOT/'secrets'/(name + '_internal_credential')).read_text().strip()
        argv = [self.java, '-jar', str(ROOT/'infrastructure/api-gateway/build/libs/api-gateway-0.0.1-SNAPSHOT.jar'), '--spring.profiles.active=local',
                '--eureka.client.enabled=false', '--server.port=' + str(gateway_port), '--management.server.port=0',
                '--spring.cloud.discovery.client.simple.instances.member[0].uri=http://127.0.0.1:8081']
        argv += ['--spring.cloud.discovery.client.simple.instances.' + name + '[0].uri=http://127.0.0.1:' + str(number) for name, number in ports.items()]
        stream = (self.output/'native-gateway.log').open('wb')
        self.streams.append(stream)
        process = subprocess.Popen(argv, cwd=ROOT, env=env, stdout=stream, stderr=subprocess.STDOUT,
                                   creationflags=subprocess.CREATE_NO_WINDOW if os.name == 'nt' else 0)
        self.processes.append(process)
        wait(lambda: Session(gateway_port).call('/api/auth/csrf')[0] == 200, seconds=100, label='native Gateway')
        session = Session(gateway_port).login(*self.credentials['OPERATOR'])
        for service in ports:
            status, _, body = session.call('/api/operations/' + service + '/partitions')
            assert status == 200 and body['consumerStatus'] == 'DISABLED', (service, status, body)
            try:
                urllib.request.urlopen(f'http://127.0.0.1:{ports[service]}/api/oper%61tions/{service}/partitions', timeout=8)
                raise AssertionError('Native owner encoded authorization bypass')
            except urllib.error.HTTPError as error:
                assert error.code in (400, 403, 404), error.code
        self.passed('actual native product Gateway and all three service JARs: operator routing and explicit DISABLED state')
        for process in self.processes:
            if process.poll() is None:
                self.kill(process)

    def persistence_018(self):
        for service in ('group-purchase', 'payment', 'notification'):
            wait(lambda s=service: self.operator.call('/api/operations/' + s + '/requests')[0] == 200, seconds=100, label='Gateway discovery before snapshot: ' + service)
        receipt, pg = self.ledger(), self.pg_snapshot()
        requests = {s: self.operation(s, '/requests')['items'] for s in ('group-purchase', 'payment', 'notification')}
        self.compose('down')
        self.compose('up', '-d', '--wait', '--wait-timeout', '240')
        for service in requests:
            wait(lambda s=service: self.operator.call('/api/operations/' + s + '/requests')[0] == 200, seconds=100, label='Gateway after restart: ' + service)
        assert receipt == self.ledger() and pg == self.pg_snapshot()
        for service, rows in requests.items():
            assert rows == self.operation(service, '/requests')['items']
        self.passed('full Compose down/up preserves operation requests cycles dispositions PG and SQLite ledgers')

    def run(self):
        if self.args.current:
            for variable, topic in [('PAYMENT_COMMAND_TOPIC_ID', 'gp.payment.commands.v1'), ('PURCHASE_RESULT_TOPIC_ID', 'gp.payment.results.v1'), ('NOTIFICATION_REQUEST_TOPIC_ID', 'gp.notification.requests.v1')]:
                assert self.kafka('metadata', topic)[0]['topicId'] == self.env[variable], 'Pinned topic changed; preserve and investigate'
        elif not self.args.preserved_017:
            self.activate()
            self.enable()
        self.accounts()
        self.security()
        if self.args.preserved_017:
            self.preserved_sources()
        if self.args.lifecycle:
            ident = self.reprocess_notification()
            self.reschedule_notification(ident)
            self.native_products()
            self.persistence_018()
        self.save('final-business.json', self.business_snapshot())
        self.save('final-receipts.json', self.ledger())
        self.save('final-pg.json', self.pg_snapshot())
        self.save('activation.json', {k: v for k, v in self.env.items() if k.startswith(('PAYMENT_INBOX_', 'PURCHASE_INBOX_', 'NOTIFICATION_INBOX_', 'NOTIFICATION_REQUEST_', 'PAYMENT_COMMAND_', 'PURCHASE_RESULT_', 'NOTIFICATION_DELIVERY_'))})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--project', required=True)
    parser.add_argument('--output', type=Path, default=ROOT / '.tmp/018-baseline/product')
    parser.add_argument('--gateway', type=int, default=8000)
    parser.add_argument('--bootstrap', default='localhost:9092')
    parser.add_argument('--pg', default='http://127.0.0.1:8082')
    parser.add_argument('--receiver', default='http://127.0.0.1:8085')
    parser.add_argument('--preserved-017', action='store_true')
    parser.add_argument('--current', action='store_true', help='Reuse the saved 018 activation after verifying actual topic IDs; no source reset')
    parser.add_argument('--lifecycle', action='store_true')
    args = parser.parse_args()
    if args.current and args.preserved_017:
        parser.error('select current activation or first preserved-source recovery')
    if args.preserved_017 and args.project != 'group-purchase-017':
        parser.error('retained manifest belongs to group-purchase-017 only')
    if args.lifecycle and not args.project.startswith(('group-purchase-017', 'group-purchase-018')):
        parser.error('lifecycle requires an explicitly isolated 017/018 project')
    v = Verification(args)
    try:
        v.run()
    finally:
        for p in v.processes:
            if p.poll() is None:
                v.kill(p)
        for stream in v.streams:
            stream.close()


if __name__ == '__main__':
    main()

