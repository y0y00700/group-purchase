"""020 B1..B7. Real product applications, persisted boundaries, no offset reset.

Every case has its own fixture and evidence. Completed cases are never replayed.
An interrupted case is preserved for recovery and explicit investigation.
"""
import base64
import concurrent.futures
import json
import shutil
import time
import uuid
from datetime import datetime
from pathlib import Path

from .runtime import ROOT, digest, http, now, saga
from .reconcile import validate
from .compound import CompoundFaults


def boundary_contract(point, marker, outbox=None, kafka=None, inbox=None, states=None):
    """Fail closed on a marker without the corresponding durable facts."""
    assert marker['point'] == point and marker['target'], 'Wrong/missing boundary marker'
    assert point in ('before-send', 'after-ack', 'after-inbox'), 'Unsupported boundary'
    if point in ('before-send', 'after-ack'):
        assert outbox and outbox['message_id'] == marker['messageId']
        assert outbox['sequence'] == marker['sequence'] and outbox['status'] != 'PUBLISHED'
        matches = [r for r in kafka if json.loads(base64.b64decode(r['value']))['messageId'] == marker['messageId']]
        assert (not matches) if point == 'before-send' else any(
            r['partition'] == marker['partition'] and r['offset'] == marker['offset'] for r in matches), 'Boundary lacks Kafka evidence'
    elif point == 'after-inbox':
        assert any(r['partition'] == marker['partition'] and r['offset_value'] == marker['offset'] for r in inbox), 'Inbox commit missing'
        state = next(r for r in states if r['partition'] == marker['partition'])
        assert state['next_offset'] > marker['offset'], 'DB progress did not commit'
        assert kafka['committed'].get(str(marker['partition']), 0) <= marker['offset'], 'Offset already committed'


class Faults(CompoundFaults):
    def __init__(self, v):
        self.v = v
        v.require()
        assert v.fixture.get('complete') and v.read('activation.json', {}).get('state') == 'active', 'Complete A and resume first'
        # Keep A's original final/first snapshots, failures and admission/fixture bytes.
        preserved = v.output / 'session-a-preserved'
        preserved.mkdir(exist_ok=True)
        for file in v.output.iterdir():
            if file.is_file() and not (preserved / file.name).exists():
                shutil.copy2(file, preserved / file.name)
        activation = v.read('activation.json')
        v.env.update(activation['environment'])
        for key in list(v.env):
            if key.endswith('_INBOX_BOOTSTRAP_MODE'):
                v.env[key] = 'disabled'
        self.root = v.output / 'b'
        self.root.mkdir(exist_ok=True)
        self.control = self.root / 'barriers'
        self.control.mkdir(exist_ok=True)
        self.changed = set()
        self.case_name = None
        stamp = uuid.uuid4().hex[:12]
        sources = [*Path(ROOT / 'scripts/verification020').glob('*.py')]
        sources += list((ROOT / 'services').glob('*/src/main/java/com/example/*/infrastructure/messaging/InboxConsumerLoop.java'))
        sources += list((ROOT / 'services').glob('*/src/main/java/com/example/**/DeliveryFailure.java'))
        for service in ('group-purchase-service', 'payment-service'):
            sources += [ROOT / f'services/{service}/build.gradle',
                        ROOT / f'services/{service}/src/systemProbe/java/com/example/verification020/SystemProbe.java',
                        ROOT / f'services/{service}/build/libs/{service}-0.0.1-SNAPSHOT-system-probe.jar']
        v.save('b/session-manifest-' + stamp + '.json', dict(at=now(), project=v.args.project,
            baseManifest='manifest.json', activation='activation.json', resumeAudit='resume-audit.json',
            sourceHashes={str(p.relative_to(ROOT)): digest(p.read_bytes()) for p in sources if p.exists()},
            volumes=v.volumes(), bootstrap='disabled', productOutboxPollMs=10000, productOutboxMaximum=50,
            preservedA={p.name: digest(p.read_bytes()) for p in preserved.iterdir() if p.is_file()}))

    def save(self, name, value):
        self.v.save('b/' + self.case_name + '/' + name + '.json', value)

    def journal(self, **fields):
        path = 'b/' + self.case_name + '/case.json'
        row = self.v.read(path, {})
        row.update(fields, updatedAt=now())
        self.v.save(path, row)
        return row

    def accounts(self):
        path = 'b/accounts.local.json'
        accounts = self.v.read(path, [])
        for i in range(len(accounts), 13):
            login, password = 'b020_' + uuid.uuid4().hex, uuid.uuid4().hex + 'aA7!'
            saga.member.prepare(login, password, roles='SELLER' if i == 12 else 'BUYER')
            accounts.append(dict(login=login, password=password))
            self.v.save(path, accounts)  # ignored local secrets; never console/command args
        sessions = [saga.Session(20000).login(a['login'], a['password']) for a in accounts]
        self.v.buyers, self.v.seller = sessions[:12], sessions[12]

    def seed(self, count=12):
        g, parts = self.v.seed(count)
        fixtures = self.journal().get('fixtures', [])
        self.journal(purchase=g, parts=parts, fixtures=fixtures + [dict(purchase=g, parts=parts)])
        return g, parts

    def request(self, parts, index):
        response = self.v.request(parts, index)
        row = self.journal()
        self.journal(attempts=row.get('attempts', []) + [response['paymentAttemptId']])
        return response['paymentAttemptId']

    def compose_override(self, services, extra_files=()):
        path = self.root / (self.case_name + '-compose-' + uuid.uuid4().hex[:10] + '.json')
        path.write_text(json.dumps(dict(services=services)), encoding='utf-8')
        self.save('override-' + path.stem, dict(at=now(), file=str(path), sha256=digest(path.read_bytes()), extraFiles=list(extra_files)))
        argv = list(self.v.prefix)
        for file in extra_files:
            argv += ['-f', file]
        argv += ['-f', str(path), 'up', '-d', '--no-deps', '--wait', '--wait-timeout', '180', *services]
        self.changed.update(services)
        self.v.save('b/active-fault.json', dict(at=now(), case=self.case_name, services=sorted(self.changed), override=str(path)))
        self.v.command(argv)

    def probe(self, service):
        jar = ROOT / f'services/{service}/build/libs/{service}-0.0.1-SNAPSHOT-system-probe.jar'
        assert jar.exists(), 'Build systemProbeJar first'
        sha = digest(jar.read_bytes())
        artifact = self.root / 'artifacts' / (sha + '.jar')
        artifact.parent.mkdir(exist_ok=True)
        if not artifact.exists():
            shutil.copy2(jar, artifact)
        self.save('probe-' + service, dict(at=now(), service=service, sha256=sha, artifact=str(artifact), containerBefore=self.identity(service)))
        self.compose_override({service: dict(entrypoint=['java', '-jar', '/verification020-probe.jar'], volumes=[
            dict(type='bind', source=str(jar), target='/verification020-probe.jar', read_only=True),
            dict(type='bind', source=str(self.control), target='/verification020')])})
        if service == 'group-purchase-service':
            self.gateway()

    def gateway(self):
        self.v.compose('restart', 'api-gateway')
        self.v.compose('up', '-d', '--no-deps', '--wait', '--wait-timeout', '180', 'api-gateway')
        saga.wait(lambda: saga.Session(20000).call('/api/group-purchases/ping')[0] == 200, label='Gateway current application route')

    def arm(self, point, target='*', behavior='halt', match=''):
        nonce = self.case_name + '-' + uuid.uuid4().hex[:10]
        content = f'point={point}\ntarget={target}\nnonce={nonce}\nbehavior={behavior}\nmatch={match}\n'
        tmp = self.control / 'control.pending'
        tmp.write_text(content, encoding='ascii')
        tmp.replace(self.control / 'control.properties')
        self.journal(injection=dict(point=point, target=target, nonce=nonce, behavior=behavior, match=match, armedAt=now()))
        return self.control / (nonce + '.reached.json')

    def reached(self, marker, service, halted=True):
        saga.wait(marker.exists, seconds=150, label='actual ' + self.case_name + ' boundary')
        facts = json.loads(marker.read_text())
        if halted:
            def exited():
                state = self.container(service)
                return state if state['State']['Status'] == 'exited' else None
            state = saga.wait(exited, seconds=30, label='abrupt product exit')
            assert state['State']['ExitCode'] == 86, 'Unexpected product exit'
            facts['exitCode'] = 86
        self.save('boundary', facts)
        return facts

    def disarm(self):
        path = self.control / 'control.properties'
        if path.exists():
            path.unlink()
        for marker in self.control.glob('*.reached.json'):
            Path(str(marker) + '.release').touch()

    def container(self, service):
        ident = self.v.compose('ps', '-aq', service).stdout.decode().strip()
        return json.loads(self.v.command(['docker', 'inspect', ident]).stdout)[0]

    def identity(self, service):
        c = self.container(service)
        return dict(id=c['Id'], startedAt=c['State']['StartedAt'], pid=c['State']['Pid'], restartCount=c['RestartCount'])

    def restore(self):
        self.disarm()
        self.v.env.pop('NOTIFICATION_DELIVERY_ENABLED', None)
        # Idempotent, persisted cleanup: recover dependencies before application overrides.
        active = self.v.read('b/active-fault.json', {})
        if active.get('fullStackDown'):
            self.v.resume()
        services = set(active.get('services', [])) | self.changed
        for service in ('postgres', 'kafka', 'pg-mock', 'notification-mock', 'operations-alert-receiver', 'payment-service', 'group-purchase-service', 'notification-service'):
            if service in services:
                self.v.compose('up', '-d', '--no-deps', '--wait', '--wait-timeout', '180', service)
                stopped=self.v.read('b/'+self.case_name+'/stopped-'+service+'.json',{})
                if stopped:
                    state=self.container(service)['State']
                    self.save('restored-'+service,dict(at=now(),stopped=stopped['state']['FinishedAt'],
                        started=state['StartedAt'],readyObservedAt=now(),
                        containerStoppedSeconds=(datetime.fromisoformat(state['StartedAt'].replace('Z','+00:00'))-
                            datetime.fromisoformat(stopped['state']['FinishedAt'].replace('Z','+00:00'))).total_seconds()))
        if 'group-purchase-service' in services:
            self.gateway()
        if self.v.read('b/B8/case.json', {}).get('scopedTrigger'):
            self.v.sql('DROP TRIGGER IF EXISTS verification020_fail ON app.notifications; DROP FUNCTION IF EXISTS app.verification020_fail()', 'notification')
        self.changed.clear()
        self.v.save('b/active-fault.json', dict(at=now(), services=[], restored=True))

    def down(self, service):
        self.changed.add(service)
        self.v.save('b/active-fault.json', dict(at=now(), case=self.case_name, services=sorted(self.changed)))
        self.v.compose('stop', service)
        state = self.container(service)
        assert state['State']['Status'] == 'exited'
        self.save('stopped-' + service, dict(at=now(), id=state['Id'], state=state['State']))

    def recover(self):
        self.case_name = 'recovery-' + uuid.uuid4().hex[:8]
        self.restore()
        self.v.stable_reconcile('b/' + self.case_name + '/reconciliation', False)
        self.v.passed('B injections cleared and current original ledgers reconciled; interrupted case not marked passed')

    def review(self):
        """Read-only cross-check of saved boundaries, final contract and real outage attempts."""
        cases = {name: self.v.read('b/' + name + '/case.json') for name in ('B1', 'B2', 'B3', 'B4', 'B5', 'B6', 'B7')}
        assert all(c and c['state'] == 'PASS' for c in cases.values()), 'B1..B7 must have completed; audit cannot turn an incomplete case into PASS'
        latest = self.v.read('b/state.json', {}).get('lastReconciliation', 'b/B7/reconciliation-final.json')
        final = self.v.read(latest)
        assert final and final['errors'] == [] and final['stableSeconds'] >= 30
        errors = validate(final['snapshot'], self.v.fixture, self.v.read('activation.json'))
        assert errors == [], 'Current final snapshot/manifest contract failed'
        checks, outages = [], {}
        for point in ('before-send', 'after-ack'):
            raw = self.v.read('b/B1/' + point + '-committed-original.json')
            boundary_contract(point, raw['boundary'], raw['outbox'], raw['records'])
            recovered = self.v.read('b/B1/' + point + '-recovered.json')
            assert recovered['status'] == 'PUBLISHED' and recovered['claim_count'] >= 2
            assert all(recovered[k] == raw['outbox'][k] for k in ('message_id', 'sequence', 'envelope'))
            if point == 'after-ack':
                assert recovered['kafka_offset'] > raw['boundary']['offset']
            checks.append('B1 ' + point + ' same original reclaimed')
        raw = self.v.read('b/B2/commit-before-offset.json')
        s = raw['snapshot']
        boundary_contract('after-inbox', raw['boundary'], kafka=s['kafka']['gp.payment.results.v1'],
            inbox=s['group_purchase']['inbox_processed_messages'], states=s['group_purchase']['inbox_partition_states'])
        replay = self.v.read('b/B2/original-replayed-by-new-owner.json')
        assert replay and all(e['duplicate'] and e['ownerToken'] != raw['boundary']['owner'] for e in replay)
        final_inbox = {r['message_id'] for r in final['snapshot']['group_purchase']['inbox_processed_messages']}
        assert raw['unhandledFollowing'] and all(r['message_id'] in final_inbox for r in raw['unhandledFollowing'])
        checks.append('B2 same source replayed by new owner; following original consumed')
        for kind in ('APPROVAL', 'REFUND'):
            raw = self.v.read('b/B3/' + kind + '-pg-commit-product-exit.json')
            facts = raw['boundary']
            assert facts['exitCode'] == 86 and len(raw['ledger']) == len(raw['operations']) == 1
            operations = [o for o in final['snapshot']['pg']['operations'] if o['kind'] == kind and o['business_id'] == facts['businessId']]
            assert len(operations) == 1 and operations[0]['operation_id'] == facts['operationId']
            assert any(e['kind'] == kind and e['action'] == 'LOOKUP' and e['observation'] == 'SUCCEEDED'
                       for e in self.v.read('b/B3/' + kind + '-recovered-executions.json'))
            checks.append('B3 ' + kind + ' same PG operation via LOOKUP')
        late = self.v.read('b/B4/deadline-late-result.json')['attempt']
        assert late['approved_at'] >= late['approval_deadline'] and late['reservation'] == 'RELEASED'
        contention = self.v.read('b/B4/confirm-cancel-contention.json')
        assert contention['waiting'] and all(r['wait_event_type'] == 'Lock' for r in contention['waiting'])
        assert self.v.read('b/B4/cancel-first.json')['quantities']['paid_quantity'] == 90
        checks.append('B4 actual late completion, HELD/release/refund and concurrent DB lock')
        for name, service in [('B5', 'kafka'), ('B6', 'postgres'), ('B7', 'pg-mock'), ('B7', 'notification-mock')]:
            case = cases[name]
            if service == 'pg-mock':
                case = self.v.read('b/B7/pg-mock-outage-case.json', case)
            timing = case.get('outages', {}).get(service, case)
            assert timing['actualOutageSeconds'] >= 120, 'Outage too short: ' + service
            outages[service] = timing['actualOutageSeconds']
            scoped = self.root / name / (service + '-outage-observations.json')
            legacy = self.root / name / 'outage-observations.json'
            if not scoped.exists() and legacy.exists():
                shutil.copy2(legacy, scoped)  # retain original legacy filename and its identical bytes
            assert scoped.exists() and json.loads(scoped.read_text(encoding='utf-8')), 'Missing actual outage observations: ' + service
        alerts = self.v.read('b/B5/outage-durable-work.json')['alerts']
        services = {a['labels']['service'] for r in alerts for a in json.loads(r['payload'])['alerts'] if a['labels']['alertname'] == 'KafkaUnavailable'}
        assert services == {'group-purchase', 'payment', 'notification'}
        checks.append('B5 independent KafkaUnavailable receipts for all three services while Kafka down')
        same = self.v.read('b/B6/same-process-reconnection.json')
        assert same['before'] == same['after'] and same['outageHTTP']['response'] >= 500
        checks.append('B6 same application processes, failed outage HTTP and recovered admission')
        attempt = cases['B7']['attempts'][0]
        executions = self.v.rows(f"SELECT e.* FROM app.payment_executions e JOIN app.payment_operations o USING(kind,business_id) WHERE o.payment_attempt_id='{attempt}'", 'payment')
        assert any(e['error_code'] in ('PG_TRANSPORT', 'PG_TIMEOUT', 'PG_UNAVAILABLE') for e in executions), 'No actual PG retry during outage'
        receipt = self.v.read('b/B7/sqlite-commit-response-loss.json')
        assert any(e['outcome'] == 'HTTP_TRANSPORT' for e in receipt['attempts'])
        assert sum(r['notification_id'] == receipt['receipt']['notification_id'] for r in final['snapshot']['receipts']) == 1
        checks.append('B7 actual PG transport retries and SQLite commit/HTTP EOF with one receipt')
        if self.v.read('b/B8/case.json'):
            for i in range(8,13):
                name='B'+str(i)
                case=self.v.read('b/'+name+'/case.json')
                assert case and case['state']=='PASS', 'B8..B12 incomplete; audit cannot grant PASS'
                cases[name]=case
            self.review_compound(checks)
            outages['B8']=dict(kafkaContainerStoppedSeconds=self.v.read('b/B8/restored-kafka.json')['containerStoppedSeconds'])
            outages['B9']=dict(observed=cases['B9']['outages'],kafkaContainerStoppedSeconds=self.v.read('b/B9/restored-kafka.json')['containerStoppedSeconds'])
            outages['B10']={mode:dict(observed=cases['B10'][mode],containerStoppedSeconds=self.v.read('b/B10/'+mode+'-postgres-recovered-state.json')['actualContainerStoppedSeconds'])
                for mode in ('success-before-save','response-timeout')}
            outages['B11']=dict(observed=cases['B11']['outages'],receiverObserved=cases['B11']['receiverOutage'],
                kafkaContainerStoppedSeconds=self.v.read('b/B11/restored-kafka.json')['containerStoppedSeconds'],
                receiverContainerStoppedSeconds=self.v.read('b/B11/receiver-recovered-state.json')['actualContainerStoppedSeconds'])
            outages['B12']=dict(fullDownToReadyAndSnapshotSeconds=self.v.read('b/B12/same-storage-after-up.json')['actualFullDownSeconds'])
        for filename in ('reconciliation-first.json', 'reconciliation-final.json', 'negative-contracts.json'):
            assert digest((self.v.output / filename).read_bytes()) == digest((self.v.output / 'session-a-preserved' / filename).read_bytes()), 'A original evidence overwritten'
        assert not list(self.control.glob('control*.properties')) and not self.v.read('b/active-fault.json', {}).get('services')
        self.v.save('b/evidence-review.json', dict(at=now(), errors=[], checks=checks, outages=outages,
            finalReconciliation=latest, pgOutageExecutions=executions, aOriginalsUnchanged=True))
        self.v.save('b/final-manifest.json', dict(at=now(), run=self.v.run, project=self.v.args.project,
            overall020='IN_PROGRESS', completed=['A', *cases], nextSession='4/C-measurement' if 'B12' in cases else '3/B8-B12', stack='up',
            finalReconciliation=latest, evidenceReview='b/evidence-review.json', volumes=self.v.volumes(),
            codeSha=self.v.command(['git', 'rev-parse', 'HEAD']).stdout.decode().strip(),
            dirtyDiffSha256=digest(self.v.command(['git', 'diff', 'HEAD']).stdout),
            productSourceHashes={str(p.relative_to(ROOT)):digest(p.read_bytes()) for p in (ROOT/'services').rglob('*.java')
                if '/src/main/' in p.as_posix() and p.name in ('InboxConsumerLoop.java','DeliveryFailure.java')},
            sourceHashes={str(p.relative_to(ROOT)): digest(p.read_bytes()) for p in (ROOT / 'scripts/verification020').glob('*.py')}))
        if 'B12' in cases:
            state=self.v.read('b/state.json'); state.update(nextSession='4/C-measurement')
            self.v.save('b/state.json',state)
        self.v.passed(('B1..B12' if 'B12' in cases else 'B1..B7')+' saved boundaries and final manifest audited; A originals unchanged; scoped outage durations retained')

    def run(self, selected=None, retry_failed=False):
        self.accounts()
        names = [selected] if selected else ['B' + str(i) for i in range(1, 13)]
        for name in names:
            prior = self.v.read('b/' + name + '/case.json')
            if prior and prior.get('state') == 'PASS':
                print('REUSE completed', name, flush=True)
                continue
            incomplete = [n for n in ['B' + str(i) for i in range(1, 13)]
                          if (row := self.v.read('b/' + n + '/case.json')) and row.get('state') != 'PASS' and n != name]
            assert not incomplete, 'Finish/recover the previous case before another injection: ' + ','.join(incomplete)
            if prior:
                assert retry_failed, 'Interrupted case retained: use recover-faults to inspect, or --retry-failed for a reconciled new-ID retry'
                self.case_name = name
                self.restore()
                if (name == 'B1' and self.v.read('b/B1/after-ack-committed-original.json')) or (name=='B8' and self.v.read('b/B8/accepted-durable-before-owner-change.json')):
                    self.save('failure-before-continuation-' + uuid.uuid4().hex[:8], prior)
                else:
                    if name=='B8':
                        self.recover_existing_b8()
                    if name=='B9':
                        self.recover_existing_b9()
                    self.v.stable_reconcile('b/' + name + '/interrupted-recovery', False)
                    source = (self.root / name).resolve()
                    destination = (self.root / 'failed' / (name + '-' + uuid.uuid4().hex[:10])).resolve()
                    assert source.parent == self.root.resolve() and destination.is_relative_to(self.root.resolve())
                    destination.parent.mkdir(exist_ok=True)
                    source.rename(destination)  # preserve every failed boundary, original and reconciliation
            self.case_name = name
            self.journal(state='RUNNING', startedAt=now(), scope=name)
            print('RUN', name, flush=True)
            try:
                last_stable = getattr(self, name)()
                self.restore()
                if last_stable:
                    result = self.v.read(last_stable + '-final.json')
                    assert result and result['errors'] == [] and result['stableSeconds'] >= 30
                    self.save('reconciliation-final', dict(result, reusedFrom=last_stable + '-final.json'))
                else:
                    self.v.stable_reconcile('b/' + name + '/reconciliation', False)
                self.journal(state='PASS', completedAt=now(), reconciliation='reconciliation-final.json')
                self.v.passed(name + ' boundary recovered same identifiers and stable full reconciliation')
            except BaseException as failure:
                self.journal(state='FAILED', failureType=type(failure).__name__)
                raise
            finally:
                self.restore()

    def outbox_boundary(self, point):
        if self.v.read('b/B1/' + point + '-reconciliation-final.json'):
            print('REUSE completed B1 boundary', point, flush=True)
            return
        prior = self.v.read('b/B1/' + point + '-committed-original.json')
        if prior:
            facts, outbox, original = prior['boundary'], prior['outbox'], prior['records']
            attempt = facts['target']
            assert attempt in self.v.fixture['attempts']
            boundary_contract(point, facts, outbox, original)
            print('CONTINUE same B1 original', point, attempt, flush=True)
        else:
            self.probe('group-purchase-service')
            g, parts = self.seed()
            marker = self.arm(point)
            attempt = self.request(parts, 0)
            facts = self.reached(marker, 'group-purchase-service')
            assert facts['target'] == attempt
            outbox = self.v.rows(f"SELECT * FROM app.outbox_messages WHERE message_id='{facts['messageId']}'")[0]
            original = self.v.kafka('read', 'gp.payment.commands.v1', '--seconds', '20')
            boundary_contract(point, facts, outbox, original)
            self.save(point + '-committed-original', dict(boundary=facts, outbox=outbox, records=original,
                attempt=self.v.rows(f"SELECT * FROM app.saga_payment_attempts WHERE id='{attempt}'")[0]))
        self.restore()
        # After ACK, downstream payment can finish before the publisher's lease expires.
        # Its completion is not evidence that the original Outbox was marked PUBLISHED.
        saga.wait(lambda: self.v.sql(f"SELECT status FROM app.outbox_messages WHERE message_id='{facts['messageId']}'") == 'PUBLISHED', seconds=150, label='same original reclaimed and publication completion committed')
        saga.wait(lambda: self.v.sql(f"SELECT progress FROM app.saga_payment_attempts WHERE id='{attempt}'") == 'APPLIED', seconds=150)
        after = self.v.rows(f"SELECT * FROM app.outbox_messages WHERE message_id='{facts['messageId']}'")[0]
        assert after['message_id'] == outbox['message_id'] and after['sequence'] == outbox['sequence']
        assert after['envelope'] == outbox['envelope'] and after['claim_count'] >= 2
        if point == 'after-ack':
            assert after['kafka_partition'] == facts['partition'] and after['kafka_offset'] > facts['offset'], 'Physical re-publication of same original missing'
        self.save(point + '-recovered', after)
        # Each injection, including B1's second boundary, gets an independent stable reconciliation.
        self.v.stable_reconcile('b/B1/' + point + '-reconciliation', False)

    def B1(self):
        self.outbox_boundary('before-send')
        self.outbox_boundary('after-ack')
        return 'b/B1/after-ack-reconciliation'

    def pg_control(self):
        self.compose_override({'pg-mock': {}}, ['infrastructure/pg-mock/compose-verification.yml'])

    def B2(self):
        # A cancelled pending approval creates the refund Outbox in the SAME result Inbox transaction.
        self.pg_control()
        self.probe('payment-service')
        self.probe('group-purchase-service')
        g, parts = self.seed()
        gate = self.arm('before-pg', behavior='hold')
        attempt = self.request(parts, 0)
        self.reached(gate, 'payment-service', False)
        second = self.request(parts, 1)  # queued while the single payment worker is at the barrier
        assert self.v.pg.scenario(attempt, processing=8000)[0] == 200
        assert self.v.pg.scenario(second, processing=30000)[0] == 200
        self.disarm()
        saga.wait(lambda: self.v.pg.get(attempt)[2].get('status') == 'PENDING', label='PG approval pending')
        self.v.cancel(parts, 0)
        # Both full applications were started before the pending approval; no startup timing assumption.
        marker = self.arm('after-inbox', attempt, match='APPROVED')
        facts = self.reached(marker, 'group-purchase-service')
        # Keep the receiver down until a DIFFERENT terminal original is durably queued.
        # The recovery must replay the first and then consume this previously unhandled original.
        saga.wait(lambda: self.v.sql(f"SELECT EXISTS(SELECT 1 FROM app.payment_attempts a WHERE payment_attempt_id='{second}' AND result='APPROVED' AND NOT EXISTS(SELECT 1 FROM app.outbox_messages m WHERE m.payment_attempt_id=a.payment_attempt_id AND m.status<>'PUBLISHED'))", 'payment') == 't', seconds=150, label='next original queued behind interrupted consumer')
        s = self.v.snapshot()
        k = s['kafka']['gp.payment.results.v1']
        boundary_contract('after-inbox', facts, kafka=k, inbox=s['group_purchase']['inbox_processed_messages'], states=s['group_purchase']['inbox_partition_states'])
        refunds = [r for r in s['group_purchase']['saga_refunds'] if r['payment_attempt_id'] == attempt]
        follow = [r for r in s['group_purchase']['outbox_messages'] if r['payment_attempt_id'] == attempt and r['message_type'] == 'PaymentRefundRequested']
        assert len(refunds) == len(follow) == 1, 'Follow-up refund and Outbox must commit atomically with Inbox'
        processed = {r['message_id'] for r in s['group_purchase']['inbox_processed_messages']}
        following = [r for r in s['payment']['outbox_messages'] if r['payment_attempt_id'] == second and r['message_id'] not in processed]
        assert following, 'No genuinely unhandled following original; do not claim skip coverage'
        self.save('commit-before-offset', dict(boundary=facts, snapshot=s, followup=follow, refunds=refunds, nextAttempt=second, unhandledFollowing=following))
        self.restore()
        self.v.paid(parts, 0, 'REFUNDED')
        self.v.paid(parts, 1)
        owners = self.v.rows("SELECT * FROM app.inbox_partition_states")
        assert next(r for r in owners if r['partition'] == facts['partition'])['owner_token'] != facts['owner'], 'Ownership was not reacquired'
        self.save('new-owner', owners)
        ident = self.container('group-purchase-service')['Id']
        raw = self.v.command(['docker', 'logs', ident]).stdout.decode()
        events = [json.loads(line) for line in raw.splitlines() if line.startswith('{')]
        replay = [e for e in events if e.get('message') == 'inbox_db_completed' and str(e.get('duplicate')).lower() == 'true'
                  and int(e.get('partition', -1)) == facts['partition'] and int(e.get('offset', -1)) == facts['offset']]
        assert replay, 'Actual replay of the uncommitted original was not observed'
        self.save('original-replayed-by-new-owner', replay)

    def B3(self):
        for kind in ('APPROVAL', 'REFUND'):
            self.probe('payment-service')
            if kind == 'APPROVAL':
                g, parts = self.seed()
                marker = self.arm('pg-before-save')
                attempt = self.request(parts, 0)
            else:
                marker = self.arm('pg-before-save')
                self.v.cancel(parts, 0)
            facts = self.reached(marker, 'payment-service')
            assert facts['paymentAttemptId'] == attempt and facts['kind'] == kind
            operations = self.v.rows(f"SELECT * FROM pg_operation WHERE operation_id='{facts['operationId']}'", 'pg_mock')
            ledger = self.v.rows(f"SELECT * FROM pg_ledger WHERE operation_id='{facts['operationId']}'", 'pg_mock')
            assert len(operations) == len(ledger) == 1 and operations[0]['status'] == 'SUCCEEDED'
            self.save(kind + '-pg-commit-product-exit', dict(boundary=facts, operations=operations, ledger=ledger,
                payment=self.v.rows(f"SELECT * FROM app.payment_attempts WHERE payment_attempt_id='{attempt}'", 'payment'),
                executions=self.v.rows(f"SELECT e.* FROM app.payment_executions e JOIN app.payment_operations o USING(kind,business_id) WHERE o.payment_attempt_id='{attempt}'", 'payment')))
            self.restore()
            self.v.paid(parts, 0, 'PAID' if kind == 'APPROVAL' else 'REFUNDED')
            assert self.v.rows(f"SELECT operation_id FROM pg_operation WHERE kind='{kind}' AND business_id='{facts['businessId']}'", 'pg_mock') == [dict(operation_id=facts['operationId'])]
            executions = self.v.rows(f"SELECT e.* FROM app.payment_executions e JOIN app.payment_operations o USING(kind,business_id) WHERE o.payment_attempt_id='{attempt}'", 'payment')
            assert any(e['kind'] == kind and e['action'] == 'LOOKUP' and e['outcome'] != 'IN_FLIGHT' for e in executions), 'Same-key lookup recovery missing'
            self.save(kind + '-recovered-executions', executions)
            self.v.stable_reconcile('b/B3/' + kind + '-reconciliation', False)
        return 'b/B3/REFUND-reconciliation'

    def B4(self):
        # Deterministic order witnesses: cancel while PG PENDING; expiry with HELD;
        # confirm then cancel rejected; cancel then remaining approvals cannot confirm.
        self.pg_control()
        self.probe('payment-service')
        for mode in ('cancel-pending', 'deadline-late'):
            g, parts = self.seed()
            marker = self.arm('before-pg', behavior='hold')
            if mode == 'deadline-late':
                sql = f"UPDATE app.purchase_rounds SET approval_deadline=clock_timestamp()+interval '25 seconds' WHERE group_purchase_id='{g}' AND state='PAYMENT_OPEN'"
                self.v.sql(sql)
                self.save(mode + '-clock-fixture', dict(at=now(), sql=sql))
            attempt = self.request(parts, 0)
            self.reached(marker, 'payment-service', False)
            assert self.v.pg.scenario(attempt, processing=30000)[0] == 200
            self.disarm()
            pending = saga.wait(lambda: (r if (r := self.v.pg.get(attempt)[2]).get('status') == 'PENDING' else None), label='actual PG pending')
            before = self.v.rows(f"SELECT * FROM app.saga_payment_attempts WHERE id='{attempt}'")[0]
            if mode == 'cancel-pending':
                self.v.cancel(parts, 0)
            else:
                saga.wait(lambda: self.v.sql(f"SELECT clock_timestamp()>=approval_deadline FROM app.saga_payment_attempts WHERE id='{attempt}'") == 't', seconds=50)
            held = self.v.rows(f"SELECT * FROM app.saga_payment_attempts WHERE id='{attempt}'")[0]
            assert held['reservation'] == 'HELD', 'Unknown external result released reservation early'
            self.save(mode + '-held', dict(pg=pending, before=before, held=held))
            self.v.paid(parts, 0, 'REFUNDED')
            after = self.v.rows(f"SELECT * FROM app.saga_payment_attempts WHERE id='{attempt}'")[0]
            assert after['reservation'] == 'RELEASED' and after['result'] == 'APPROVED'
            if mode == 'deadline-late':
                assert after['approved_at'] >= after['approval_deadline'], 'PG completion must actually be late'
            self.save(mode + '-result', dict(attempt=after, pg=self.v.pg.reconcile(attempt), purchase=self.v.reconcile(g)))
            self.v.stable_reconcile('b/B4/' + mode + '-reconciliation', False)
        self.restore()
        for order in ('confirm-first', 'cancel-first'):
            g, parts = self.seed()
            for i in range(9):
                self.request(parts, i)
            saga.wait(lambda: self.v.sql(f"SELECT paid_quantity FROM app.group_purchases WHERE id='{g}'") == '90')
            if order == 'cancel-first':
                self.v.cancel(parts, 0)
                self.v.paid(parts, 0, 'REFUNDED')
            if order == 'confirm-first':
                self.probe('group-purchase-service')
                gate = self.arm('before-inbox-commit', behavior='hold', match='APPROVED')
                self.request(parts, 9)
                facts = self.reached(gate, 'group-purchase-service', False)
                # The final approval transaction has written confirmation but still holds
                # its purchase lock. Observe the actual cancelling transaction waiting.
                with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
                    future = pool.submit(self.v.buyers[0].call, '/api/participations/' + parts[0] + '/cancel', 'POST', None, uuid.uuid4().hex)
                    try:
                        waiting = saga.wait(lambda: self.v.rows("SELECT pid,wait_event_type,wait_event,query FROM pg_stat_activity WHERE datname=current_database() AND usename=current_user AND wait_event_type='Lock'"), seconds=2, label='cancellation contends on final approval transaction')
                        self.save('confirm-cancel-contention', dict(boundary=facts, waiting=waiting))
                    finally:
                        self.disarm()
                    reply = future.result(timeout=15)
                assert reply[0] == 409
                self.v.paid(parts, 9, 'CONFIRMED')
                self.restore()
            else:
                self.request(parts, 9)
                self.v.paid(parts, 9)
                assert self.v.status(g) == 'PAYMENT_OPEN' and self.v.reconcile(g)['paid_quantity'] == 90
            self.save(order, dict(purchase=g, quantities=self.v.reconcile(g), status=self.v.status(g)))
            self.v.stable_reconcile('b/B4/' + order + '-reconciliation', False)
        return 'b/B4/cancel-first-reconciliation'

    def receipts(self):
        token = (ROOT / 'secrets/operations_alert_read_credential').read_text().strip()
        rows, cursor = [], 0
        while True:
            status, raw, _ = http(20090, f'/receipts?after={cursor}&limit=100', token)
            assert status == 200
            batch = json.loads(raw)
            if not batch:
                return rows
            rows.extend(batch)
            cursor = batch[-1]['id']

    def observe(self):
        result = dict(at=now(), scrapes={})
        for name, port in [('group_purchase', 20080), ('payment', 20083), ('notification', 20084)]:
            token = (ROOT / 'secrets' / ('scrape_' + name)).read_text().strip()
            started = time.monotonic()
            status, raw, _ = http(port, '/actuator/prometheus', token)
            assert status == 200 and b'jvm_memory_used_bytes' in raw
            result['scrapes'][name] = dict(status=status, elapsedSeconds=time.monotonic() - started,
                metrics=[line for line in raw.decode().splitlines() if line.startswith(('observation_snapshot_', 'messaging_kafka_', 'work_items', 'outbox_'))])
        result['operationsReceipts'] = self.receipts()
        return result

    def outage(self, service, during, until=None):
        self.down(service)
        started = time.monotonic()
        self.journal(outageStartedAt=now(), requestedOutageSeconds=120)
        started_at = now()
        during()
        samples = []
        while time.monotonic() - started < 120:
            samples.append(self.observe())
            self.save(service + '-outage-observations', samples)
            remaining = 120 - (time.monotonic() - started)
            if remaining > 0:
                time.sleep(min(15, remaining))
        samples.append(self.observe())
        self.save(service + '-outage-observations', samples)
        # 120s is the outage floor, not a notification latency SLO. Preserve product
        # probe/evaluation/for/group_wait settings and wait boundedly for a real receipt.
        if until is not None:
            while not until() and time.monotonic() - started < 180:
                time.sleep(5)
                samples.append(self.observe())
                self.save(service + '-outage-observations', samples)
            assert until(), 'Independent receipt absent after bounded extended observation'
        assert self.container(service)['State']['Status'] == 'exited', 'Dependency restarted before outage observation completed'
        completed = dict(startedAt=started_at, actualOutageSeconds=time.monotonic() - started, recoveryStartedAt=now())
        outages = self.journal().get('outages', {})
        outages[service] = completed
        self.journal(actualOutageSeconds=completed['actualOutageSeconds'], recoveryStartedAt=completed['recoveryStartedAt'], outages=outages)
        return samples

    def B5(self):
        g, parts = self.seed()
        cursor = max((r['id'] for r in self.receipts()), default=0)
        holder = {}
        def during():
            holder['attempt'] = self.request(parts, 0)
        def delivered():
            return any(r['id'] > cursor and any(a['labels']['alertname'] == 'KafkaUnavailable' and a['status'] == 'firing'
                for a in json.loads(r['payload'])['alerts']) for r in self.receipts())
        samples = self.outage('kafka', during, delivered)
        attempt = holder['attempt']
        stored = self.v.rows(f"SELECT * FROM app.saga_payment_attempts WHERE id='{attempt}'")[0]
        assert stored['reservation'] == 'HELD'
        outbox = self.v.rows(f"SELECT * FROM app.outbox_messages WHERE payment_attempt_id='{attempt}'")
        assert outbox and all(r['status'] != 'PUBLISHED' for r in outbox)
        alerts = [r for s in samples for r in s['operationsReceipts'] if r['id'] > cursor
            and any(a['labels']['alertname'] == 'KafkaUnavailable' and a['status'] == 'firing' for a in json.loads(r['payload'])['alerts'])]
        assert alerts, 'Independent durable KafkaUnavailable notification missing during Kafka outage'
        self.save('outage-durable-work', dict(attempt=stored, outbox=outbox, alerts=alerts))
        self.restore()
        self.v.paid(parts, 0)
        self.save('post-recovery-observation', self.observe())

    def B6(self):
        g, parts = self.seed()
        apps = ('group-purchase-service', 'payment-service', 'notification-service', 'member-service', 'api-gateway')
        before = {s: self.identity(s) for s in apps}
        holder = {}
        def during():
            holder['response'] = self.v.buyers[0].call('/api/participations/' + parts[0] + '/payment-attempts', 'POST', key='db-down-' + g)[0]
            assert holder['response'] >= 500, 'DB outage request must not be counted as a successful admission'
        samples = self.outage('postgres', during)
        assert any(any('observation_snapshot_success{source="db"} 0' in line or ('source="db"' in line and line.endswith(' 0.0'))
            for line in s['scrapes']['group_purchase']['metrics']) for s in samples), 'DB scrape failure observation missing'
        self.restore()
        after = {s: self.identity(s) for s in apps}
        assert before == after, 'Application restarted during DB reconnection test'
        saga.wait(lambda: self.v.buyers[0].call('/api/participations/mine/' + parts[0])[0] == 200, seconds=90, label='same Gateway and DB pools reconnected')
        self.request(parts, 0)
        self.v.paid(parts, 0)
        self.save('same-process-reconnection', dict(before=before, after=after, outageHTTP=holder, observation=self.observe()))

    def notification_control(self):
        self.v.args.receiver = 'http://127.0.0.1:20085'
        self.compose_override({'notification-mock': {}}, ['infrastructure/notification-mock/compose-verification.yml'])

    def B7(self):
        # PG and receiver failures are independent subcases, with full reconciliation between them.
        g, parts = self.seed()
        before = self.v.business_snapshot()
        holder = {}
        def during():
            holder['attempt'] = self.request(parts, 0)
        self.outage('pg-mock', during)
        attempt = holder['attempt']
        unknown = self.v.rows(f"SELECT * FROM app.saga_payment_attempts WHERE id='{attempt}'")[0]
        assert unknown['reservation'] == 'HELD' and unknown['result'] == 'UNKNOWN'
        self.save('pg-down-unknown', unknown)
        self.restore()
        self.v.paid(parts, 0)
        assert self.v.rows(f"SELECT approval_deadline FROM app.saga_payment_attempts WHERE id='{attempt}'")[0]['approval_deadline'] == unknown['approval_deadline']
        self.v.stable_reconcile('b/B7/pg-reconciliation', False)
        g, parts = self.seed(1)
        business = self.v.business_snapshot()
        def cancel_during():
            self.v.cancel(parts, 0)
        self.outage('notification-mock', cancel_during)
        ident = self.v.sql(f"SELECT n.id FROM app.saga_notifications n JOIN app.participations p ON p.id=n.participation_id WHERE p.group_purchase_id='{g}'")
        pending = self.v.notification_rows()
        assert any(r['id'] == ident and r['state'] == 'RETRY_WAIT' for r in pending)
        invariant = self.v.business_snapshot()
        self.save('receiver-down-pending', dict(notification=ident, deliveries=pending, business=invariant))
        self.restore()
        saga.wait(lambda: any(r['id'] == ident and r['state'] == 'ACCEPTED' for r in self.v.notification_rows()), seconds=180)
        assert invariant == self.v.business_snapshot(), 'Delivery recovery changed business facts/deadlines'
        self.v.stable_reconcile('b/B7/receiver-reconciliation', False)
        self.notification_control()
        # Disable only delivery during fixture/control preparation; product intervals stay unchanged.
        self.v.env['NOTIFICATION_DELIVERY_ENABLED'] = 'false'
        self.changed.add('notification-service')
        self.v.save('b/active-fault.json', dict(at=now(), case=self.case_name, services=sorted(self.changed)))
        self.v.compose('up', '-d', '--no-deps', '--wait', 'notification-service')
        g, parts = self.seed(1)
        self.v.cancel(parts, 0)
        ident = self.v.sql(f"SELECT n.id FROM app.saga_notifications n JOIN app.participations p ON p.id=n.participation_id WHERE p.group_purchase_id='{g}'")
        saga.wait(lambda: any(r['id'] == ident for r in self.v.notification_rows()))
        self.v.post_control(ident, dropOnce=True)
        invariant = self.v.business_snapshot()
        self.v.env['NOTIFICATION_DELIVERY_ENABLED'] = 'true'
        self.v.compose('up', '-d', '--no-deps', '--wait', 'notification-service')
        saga.wait(lambda: self.v.sql(f"SELECT count(*) FROM app.notification_delivery_attempts WHERE notification_id='{ident}' AND outcome='HTTP_TRANSPORT'", 'notification') != '0', seconds=150, label='real HTTP response lost after SQLite commit')
        receipts = [r for r in self.v.ledger() if r['notification_id'] == ident]
        assert len(receipts) == 1
        original = receipts[0]
        saga.wait(lambda: any(r['id'] == ident and r['state'] == 'ACCEPTED' for r in self.v.notification_rows()), seconds=150)
        assert [r for r in self.v.ledger() if r['notification_id'] == ident] == [original]
        assert invariant == self.v.business_snapshot()
        self.save('sqlite-commit-response-loss', dict(receipt=original,
            attempts=self.v.rows(f"SELECT * FROM app.notification_delivery_attempts WHERE notification_id='{ident}'", 'notification'), business=invariant))
