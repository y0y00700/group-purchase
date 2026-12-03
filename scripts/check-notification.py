"""017 isolated product audit. Requires 017 Compose plus both verification overrides.

Preserves all original inputs, receipts, offsets and volumes. Never resets offsets.
Only use --lifecycle in an explicitly isolated group-purchase-017[-suffix] project.
"""
import argparse
import base64
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import shlex
import subprocess
import time
import urllib.error
import urllib.request
import uuid

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('notification_saga', ROOT / 'scripts/check-saga.py')
saga = importlib.util.module_from_spec(spec)
spec.loader.exec_module(saga)
wait = saga.wait


def uncommitted_source(metadata, partition, offset):
    # Range rows and consumer-group commit rows are separate KafkaTool records.
    ranges = {r['partition']: r for r in metadata if 'begin' in r and 'end' in r}
    committed = {r['partition']: r['committed'] for r in metadata if 'committed' in r}
    assert partition in ranges, 'Missing Kafka range for committed Inbox source'
    source = ranges[partition]
    assert source['begin'] <= offset < source['end'], 'Committed Inbox source is outside retained Kafka history'
    position = committed.get(partition)
    assert position is None or position <= offset, 'Kafka committed beyond the Inbox crash source'
    return dict(partition=partition, sourceOffset=offset, begin=source['begin'], end=source['end'], committed=position)


class Verification(saga.Verification):
    def __init__(self, args):
        super().__init__(args)
        self.prefix += ['-f', 'infrastructure/notification-mock/compose-verification.yml']
        self.probe = ROOT / 'services/notification-service/build/libs/notification-service-0.0.1-SNAPSHOT-notification-probe.jar'
        self.api = (ROOT / 'secrets/notification_mock_api_credential').read_text().strip()
        self.control_secret = (ROOT / 'secrets/notification_mock_control_credential').read_text().strip()

    def sql(self, query, db='group_purchase'):
        if db != 'notification':
            return super().sql(query, db)
        script = 'export PGPASSWORD="$(cat /run/secrets/notification_password)"\npsql -X -w -h 127.0.0.1 -U notification_app -d notification -v ON_ERROR_STOP=1 -At -c ' + shlex.quote(query) + '\n'
        return self.compose('exec', '-T', 'postgres', 'sh', '-s', input=script.encode()).stdout.decode().strip()

    def kafka(self, mode, topic='gp.notification.requests.v1', *extra):
        r = self.command([self.java, '-jar', str(self.probe), 'kafka-' + mode, '--bootstrap', self.args.bootstrap, '--topic', topic, *extra])
        return [json.loads(line) for line in r.stdout.decode().splitlines() if line.startswith('{')]

    def ledger(self):
        script = "import sqlite3,json; db=sqlite3.connect('/data/receipts.sqlite'); db.row_factory=sqlite3.Row; print(json.dumps([dict(r) for r in db.execute('SELECT notification_id,channel,business,fingerprint,receipt,state,decided_at FROM deliveries')]))"
        return json.loads(self.compose('exec', '-T', 'notification-mock', 'python', '-c', script).stdout)

    def notification_rows(self):
        return self.rows("SELECT n.id,n.notification_type,n.group_purchase_id,encode(n.request,'base64') AS request,d.state,d.receipt,d.next_action,d.attempts FROM app.notifications n JOIN app.notification_deliveries d ON d.notification_id=n.id ORDER BY n.created_at", 'notification')

    def business_snapshot(self):
        return {
            'purchases': self.rows('SELECT id,status,paid_quantity,reserved_quantity,final_deadline FROM app.group_purchases ORDER BY id'),
            'rounds': self.rows('SELECT id,state,opened_at,approval_deadline FROM app.purchase_rounds ORDER BY id'),
            'participations': self.rows('SELECT id,status,quantity FROM app.participations ORDER BY id'),
            'payments': self.rows('SELECT id,result,reservation,approval_deadline FROM app.saga_payment_attempts ORDER BY id'),
            'refunds': self.rows('SELECT id,refunded_at FROM app.saga_refunds ORDER BY id'),
        }

    def audit(self, label):
        last = {}

        def reconciled():
            # Producers, Inbox and HTTP delivery advance independently. Validate the
            # same observations that passed the readiness check, without rereading.
            produced = {r['id'] for r in self.rows('SELECT id FROM app.saga_notifications')}
            internal, external = self.notification_rows(), self.ledger()
            last.update(produced=sorted(produced), internal=internal, external=external)
            by_id = {r['notification_id']: r for r in external}
            assert len(external) == len(by_id), 'Duplicate receiver notification IDs'
            assert len(internal) == len({r['id'] for r in internal}), 'Duplicate internal notification IDs'
            if not internal or any(r['state'] not in ('ACCEPTED', 'EXPIRED') for r in internal):
                return None
            if produced != {r['id'] for r in internal} or produced != set(by_id):
                return None
            for r in internal:
                ledger = by_id[r['id']]
                assert r['state'] == ledger['state']
                assert hashlib.sha256(base64.b64decode(r['request'])).hexdigest() == ledger['fingerprint']
                assert json.loads(r['receipt']) == json.loads(ledger['receipt'])
            return internal, external

        try:
            internal, external = wait(reconciled, seconds=150, label=label)
        except AssertionError:
            (self.output / 'notification-audit-pending.json').write_text(json.dumps(last, indent=2))
            raise
        (self.output / 'notification-rows.json').write_text(json.dumps(internal, indent=2))
        (self.output / 'receipt-ledger.json').write_text(json.dumps(external, indent=2))
        self.passed(label, notifications=len(internal), receipts=len(external))

    def enable(self):
        # Audit producer history before opting in. Fresh project is not an offset-reset workaround.
        produced = {r['id'] for r in self.rows('SELECT id FROM app.saga_notifications')}
        for record in self.kafka('read'):
            n = json.loads(base64.b64decode(record['value']))
            assert n['payload']['notificationId'] in produced, 'Unknown history; preserve for 018'
        meta = self.kafka('metadata')[0]
        assert meta['partitions'] == 3
        self.env.update(NOTIFICATION_INBOX_ENABLED='true', NOTIFICATION_INBOX_BOOTSTRAP_MODE='from-origin',
                        NOTIFICATION_REQUEST_TOPIC_ID=meta['topicId'], NOTIFICATION_REQUEST_PARTITIONS='3')
        self.compose('up', '-d', '--no-deps', '--wait', 'notification-service')
        wait(lambda: self.sql("SELECT count(*) FROM app.inbox_partition_states WHERE state='ACTIVE'", 'notification') == '3')
        self.passed('notification history audited; explicit from-origin with pinned topic ID', **meta)

    def normal_notifications(self):
        self.normal()  # Actual Gateway -> Saga -> Outbox -> Kafka, real payment/PG.
        g, parts = self.seed(3)
        self.cancel(parts, 0)  # unopened cancellation has null T0/D
        self.sql(f"UPDATE app.group_purchases SET published_at=created_at,final_deadline=created_at+interval '1 millisecond' WHERE id='{g}'")
        wait(lambda: self.status(g) == 'EXPIRED')
        wait(lambda: self.sql(f"SELECT count(*) FROM app.saga_tasks WHERE group_purchase_id='{g}' AND state<>'FINISHED'") == '0',
             label='expiry notification producer tasks finished')
        self.audit('four actual 016 producer kinds decoder handler DB HTTP receipt')
        rows = self.notification_rows()
        types = {r['notification_type'] for r in rows}
        assert types == {'PAYMENT_OPENED', 'BUYER_CANCELLED', 'PURCHASE_CONFIRMED', 'PURCHASE_EXPIRED'}
        for r in rows:
            n = json.loads(base64.b64decode(r['request']))
            if n['notificationType'] in ('PURCHASE_CONFIRMED', 'PURCHASE_EXPIRED'):
                assert '본인' in n['text'] and '상세' in n['text']
                assert '환불 완료' not in n['text'] and '본인의 구매가 확정' not in n['text']
        assert any(json.loads(base64.b64decode(r['request']))['openedAt'] is None for r in rows)
        assert self.sql('SELECT count(*) FROM app.inbox_processed_messages WHERE sequence IS NOT NULL', 'notification') == '0'

    def post_control(self, ident, **fields):
        data = json.dumps(dict(id=ident, **fields)).encode()
        req = urllib.request.Request(self.args.receiver + '/__control', data=data, headers={'Authorization': 'Bearer ' + self.control_secret, 'Content-Type': 'application/json'})
        with urllib.request.urlopen(req, timeout=5) as response: assert response.status == 200

    def delivery_switch(self, enabled):
        self.env['NOTIFICATION_DELIVERY_ENABLED'] = str(enabled).lower()
        self.compose('up', '-d', '--no-deps', '--wait', 'notification-service')

    def one_new_cancel(self):
        g, parts = self.seed(1)
        self.cancel(parts, 0)
        ident = wait(lambda: self.rows(f"SELECT s.id FROM app.saga_notifications s JOIN app.participations p ON p.id=s.participation_id WHERE p.group_purchase_id='{g}'"))[0]['id']
        wait(lambda: self.rows(f"SELECT id FROM app.notifications WHERE id='{ident}'", 'notification'))
        return ident

    def notification_host(self, name, enabled=True, wait_start=True):
        env = dict(self.env, SPRING_DATASOURCE_PASSWORD=(ROOT / 'secrets/notification_password').read_text().strip(),
                   APP_RECEIVER_API_CREDENTIAL=self.api)
        jar = ROOT / 'services/notification-service/build/libs/notification-service-0.0.1-SNAPSHOT.jar'
        stream = (self.output / (name + '.log')).open('wb'); self.streams.append(stream)
        argv = [self.java, '-jar', str(jar), '--server.port=0', '--spring.profiles.active=local', '--eureka.client.enabled=false',
                '--app.inbox.enabled=true', '--app.inbox.bootstrap-mode=from-origin', '--app.inbox.expected-topic-id=' + self.env['NOTIFICATION_REQUEST_TOPIC_ID'],
                '--app.messaging.kafka.bootstrap-servers=' + self.args.bootstrap, '--app.receiver.base-url=' + self.args.receiver,
                '--app.delivery.enabled=' + str(enabled).lower()]
        p = subprocess.Popen(argv, cwd=ROOT, env=env, stdout=stream, stderr=subprocess.STDOUT,
                             creationflags=subprocess.CREATE_NO_WINDOW if os.name == 'nt' else 0)
        self.processes.append(p)
        if wait_start:
            wait(lambda: b'Started NotificationApplication' in (self.output / (name + '.log')).read_bytes(), seconds=90, label=name)
        return p

    def dependency_checks(self):
        self.delivery_switch(False)
        ident = self.one_new_cancel()
        self.compose('stop', 'notification-mock')
        self.delivery_switch(True)
        wait(lambda: self.sql(f"SELECT state FROM app.notification_deliveries WHERE notification_id='{ident}'", 'notification') == 'RETRY_WAIT')
        # Inbox has completed although the receiver is down.
        assert self.sql(f"SELECT count(*) FROM app.inbox_processed_messages WHERE business_id='{ident}'", 'notification') == '1'
        self.compose('up', '-d', '--no-deps', '--wait', 'notification-mock')
        self.audit('receiver process failure leaves Inbox complete and original delivery retryable')
        self.delivery_switch(False)
        ident = self.one_new_cancel()
        self.compose('stop', 'kafka')
        self.delivery_switch(True)
        wait(lambda: self.sql(f"SELECT state FROM app.notification_deliveries WHERE notification_id='{ident}'", 'notification') == 'ACCEPTED')
        self.compose('up', '-d', '--no-deps', '--wait', 'kafka')
        self.passed('already accepted notification delivers while Kafka is stopped', id=ident)
        self.db_recovery()

    def db_recovery(self):
        self.delivery_switch(False)
        row = next(r for r in self.notification_rows() if r['notification_type'] == 'BUYER_CANCELLED' and r['state'] == 'ACCEPTED')
        ident = row['id']
        (self.output / 'db-recovery-original-receipt.json').write_text(row['receipt'])
        self.sql(f"UPDATE app.notification_deliveries SET state='READY',next_action='POST',receipt=NULL,next_at=clock_timestamp() WHERE notification_id='{ident}'", 'notification')
        self.post_control(ident, beforeMs=30000, lookupMs=30000)
        host = self.notification_host('windows-product-db-recovery-fixed')
        wait(lambda: self.sql(f"SELECT state FROM app.notification_deliveries WHERE notification_id='{ident}'", 'notification') == 'IN_FLIGHT')
        self.compose('stop', 'postgres')
        time.sleep(8)
        assert host.poll() is None
        self.compose('up', '-d', '--no-deps', '--wait', 'postgres')
        self.post_control(ident, beforeMs=0, lookupMs=0)
        wait(lambda: self.sql(f"SELECT state FROM app.notification_deliveries WHERE notification_id='{ident}'", 'notification') == 'ACCEPTED', seconds=150)
        assert self.sql(f"SELECT receipt FROM app.notification_deliveries WHERE notification_id='{ident}'", 'notification') == row['receipt']
        log = (self.output / 'windows-product-db-recovery-fixed.log').read_text(encoding='utf-8')
        assert 'notification_round_failed' in log or 'inbox_database_unavailable_unpersisted' in log
        self.kill(host)
        self.delivery_switch(True)
        self.audit('real DB outage with in-flight HTTP and Windows product JVM recovery')

    def response_loss_and_two_products(self):
        self.delivery_switch(False)
        ident = self.one_new_cancel()
        self.post_control(ident, dropOnce=True)
        snapshot = self.business_snapshot()
        host = self.notification_host('windows-product-eof')
        wait(lambda: self.sql(f"SELECT count(*) FROM app.notification_delivery_attempts WHERE notification_id='{ident}' AND outcome='HTTP_TRANSPORT'", 'notification') == '1')
        self.audit('actual product EOF after SQLite commit recovers fixed key')
        assert snapshot == self.business_snapshot(), 'Notification must not change business facts'
        (self.output / 'business-invariance.json').write_text(json.dumps(snapshot, indent=2))
        self.kill(host)
        ident = self.one_new_cancel()
        self.post_control(ident, afterMs=30000)
        host = self.notification_host('windows-product-receiver-kill')
        wait(lambda: any(r['notification_id'] == ident for r in self.ledger()), label='SQLite commit before delayed response')
        self.compose('kill', '-s', 'SIGKILL', 'notification-mock')
        self.compose('up', '-d', '--no-deps', '--wait', 'notification-mock')
        self.audit('receiver SIGKILL after durable commit before HTTP response preserves original receipt')
        self.kill(host)
        # Run two real product JVMs; use multiple ready tasks to exercise ownership.
        ids = [self.one_new_cancel() for _ in range(3)]
        a = self.notification_host('windows-product-one', wait_start=False)
        b = self.notification_host('windows-product-two', wait_start=False)
        for name in ('windows-product-one', 'windows-product-two'):
            wait(lambda: b'Started NotificationApplication' in (self.output / (name + '.log')).read_bytes(), seconds=90, label=name)
        self.audit('two actual product notification JVMs share persisted deliveries and consumer ownership')
        self.kill(a); self.kill(b)
        self.delivery_switch(True)

    def inbox_commit_crash(self):
        self.compose('stop', 'notification-service')
        g, parts = self.seed(1)
        self.cancel(parts, 0)
        ident = wait(lambda: self.rows(f"SELECT s.id,s.message_id FROM app.saga_notifications s JOIN app.participations p ON p.id=s.participation_id WHERE p.group_purchase_id='{g}'"))[0]['id']
        marker = self.output / ('inbox-commit-' + uuid.uuid4().hex)
        argv = [self.java, '-jar', str(self.probe), 'consume', '--url', 'jdbc:postgresql://localhost:5432/notification?currentSchema=app&connectTimeout=3&socketTimeout=5',
                '--user', 'notification_app', '--password-file', str(ROOT / 'secrets/notification_password'),
                '--bootstrap', self.args.bootstrap, '--topic-id', self.env['NOTIFICATION_REQUEST_TOPIC_ID'],
                '--boundary', 'after-inbox', '--marker', str(marker), '--seconds', '60']
        stream = (self.output / 'inbox-commit-crash.log').open('wb'); self.streams.append(stream)
        child = subprocess.Popen(argv, cwd=ROOT, env=self.env, stdout=stream, stderr=subprocess.STDOUT,
                                 creationflags=subprocess.CREATE_NO_WINDOW if os.name == 'nt' else 0)
        self.processes.append(child)
        wait(lambda: marker.exists(), seconds=90, label='DB committed before Kafka commit')
        assert child.wait(timeout=20) == 71
        record = self.rows(f"SELECT partition,offset_value FROM app.inbox_processed_messages WHERE business_id='{ident}'", 'notification')[0]
        metadata = self.kafka('metadata', 'gp.notification.requests.v1', '--group', 'notification-service.requests.v1')
        boundary = uncommitted_source(metadata, record['partition'], record['offset_value'])
        (self.output / 'inbox-offset-before-commit.json').write_text(json.dumps(boundary, indent=2))
        self.delivery_switch(True)
        self.audit('actual Kafka consumer JVM halts after Inbox commit before offset commit then replays once')
        assert self.sql(f"SELECT count(*) FROM app.notifications WHERE id='{ident}'", 'notification') == '1'

    def dlt_checks(self):
        for topic, db in [('gp.notification.requests.v1', 'notification'), ('gp.payment.commands.v1', 'payment')]:
            dlt = topic.replace('.v1', '.dlt.v1')
            meta = self.kafka('metadata', dlt)[0]
            assert meta['partitions'] == 3 and meta['maxBytes'] == '4194304' and meta['retentionMs'] == '604800000'
            path = self.output / ('poison-' + db + '.json'); path.write_bytes(b'{"broken":true}')
            ack = self.kafka('send', topic, '--file', str(path), '--key', str(uuid.uuid4()), '--partition', '2')[0]
            failure = wait(lambda: self.rows(f"SELECT failure_id,dlt_state FROM app.inbox_failures WHERE topic='{topic}' AND partition=2 AND offset_value={ack['offset']} AND dlt_state='DLT_STORED'", db))[0]
            received = [json.loads(base64.b64decode(r['value'])) for r in self.kafka('read', dlt)]
            assert any(r['failureId'] == failure['failure_id'] and base64.b64decode(r['valueBase64']) == path.read_bytes() for r in received)
            assert self.sql(f"SELECT state FROM app.inbox_partition_states WHERE topic='{topic}' AND partition=2", db) == 'HALTED'
            self.passed('actual DLT publish and held source ' + dlt, metadata=meta, failureId=failure['failure_id'])

    def invariance(self):
        self.delivery_switch(False)
        row = next(r for r in self.notification_rows() if r['notification_type'] == 'BUYER_CANCELLED' and r['state'] == 'ACCEPTED')
        ident, original = row['id'], row['receipt']
        (self.output / 'original-receipt.json').write_text(original)
        before = self.business_snapshot()
        # Isolated verification fixture: replay a completed local delivery, retaining original evidence.
        # No Kafka offset, source fact, immutable request or receiver ledger is changed.
        self.sql(f"UPDATE app.notification_deliveries SET state='READY',next_action='POST',receipt=NULL,next_at=clock_timestamp() WHERE notification_id='{ident}'", 'notification')
        self.post_control(ident, dropOnce=True)
        host = self.notification_host('windows-business-invariance')
        wait(lambda: self.sql(f"SELECT state FROM app.notification_deliveries WHERE notification_id='{ident}'", 'notification') == 'ACCEPTED')
        after = self.business_snapshot()
        assert before == after
        assert self.sql(f"SELECT receipt FROM app.notification_deliveries WHERE notification_id='{ident}'", 'notification') == original
        assert int(self.sql(f"SELECT attempts FROM app.notification_deliveries WHERE notification_id='{ident}'", 'notification')) >= row['attempts'] + 2
        (self.output / 'business-invariance.json').write_text(json.dumps(dict(before=before, after=after), indent=2))
        self.kill(host)
        self.delivery_switch(True)
        self.audit('notification replay with actual EOF changes no T0 D quantity payment refund or source status')

    def persistence(self):
        before = self.ledger()
        states = self.rows('SELECT consumer_group,partition,topic_id,next_offset,state FROM app.inbox_partition_states ORDER BY partition', 'notification')
        self.compose('down')  # No -v. Ledger and all original service volumes survive.
        self.compose('up', '-d', '--wait', '--wait-timeout', '240')
        after = self.ledger()
        assert before == after
        assert states == self.rows('SELECT consumer_group,partition,topic_id,next_offset,state FROM app.inbox_partition_states ORDER BY partition', 'notification')
        self.passed('full Compose down/up preserves SQLite receipts topic IDs DB progress and HALTED source', receipts=len(after))


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--project', default='group-purchase-017'); p.add_argument('--gateway', type=int, default=8000)
    p.add_argument('--pg', default='http://127.0.0.1:8082'); p.add_argument('--receiver', default='http://127.0.0.1:8085')
    p.add_argument('--bootstrap', default='localhost:9092'); p.add_argument('--output', type=Path, default=ROOT / '.tmp/017-baseline/product')
    p.add_argument('--lifecycle', action='store_true'); args = p.parse_args()
    if args.project != 'group-purchase-017' and not args.project.startswith('group-purchase-017-'):
        p.error('Dependency audit requires isolated group-purchase-017[-suffix]; volumes are preserved.')
    v = Verification(args)
    try:
        for db in ('group_purchase', 'payment', 'notification'):
            if v.sql("SELECT count(*) FROM app.inbox_partition_states WHERE state IN ('HALTED','OFFSET_GAP')", db) != '0':
                raise RuntimeError('Held source history is preserved for 018. Use a separately named fresh verification project; never reset offsets or delete volumes.')
        v.activate(); v.enable(); v.accounts(); v.normal_notifications()
        if args.lifecycle:
            v.inbox_commit_crash(); v.response_loss_and_two_products(); v.dependency_checks(); v.invariance(); v.dlt_checks(); v.persistence()
    finally:
        v.close()
        (v.output / 'notification-activation.json').write_text(json.dumps({k: value for k, value in v.env.items() if k.startswith('NOTIFICATION_')}, indent=2))


if __name__ == '__main__': main()
