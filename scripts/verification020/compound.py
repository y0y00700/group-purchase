"""B8..B12: actual owner APIs and bounded, journalled compound interruptions."""
import base64
import json
import time
import uuid
from datetime import datetime
from urllib.parse import quote

from .runtime import ROOT, digest, http, now, saga


def retained_rows(table,rows):
    # The Saga driver legitimately advances only this scheduling clock every poll.
    # Preserve both raw snapshots; all business fields and deadlines still compare.
    return [{k:v for k,v in row.items() if not (table=='group_purchases' and k=='saga_next_at')} for row in rows]


def retained_kafka(topics):
    return {topic:dict(data,records=sorted(data['records'],key=lambda r:(r['partition'],r['offset'])))
            for topic,data in topics.items()}


class CompoundFaults:
    def restored_state(self,service,label):
        stopped=self.v.read('b/'+self.case_name+'/stopped-'+service+'.json')['state']
        state=self.container(service)['State']
        assert state['Status']=='running'
        duration=(datetime.fromisoformat(state['StartedAt'].replace('Z','+00:00'))-
            datetime.fromisoformat(stopped['FinishedAt'].replace('Z','+00:00'))).total_seconds()
        self.save(label,dict(at=now(),stopped=stopped,state=state,actualContainerStoppedSeconds=duration))

    def pg_facts(self,attempt):
        return self.v.db_snapshot('pg_mock',dict(
            operations=f"SELECT * FROM pg_operation WHERE payment_attempt_id='{attempt}' ORDER BY operation_id",
            ledger=f"SELECT l.* FROM pg_ledger l JOIN pg_operation o USING(operation_id) WHERE o.payment_attempt_id='{attempt}' ORDER BY operation_id"))

    def recover_existing_b9(self):
        """Repair only this failed run's proven suspended publication via 018."""
        attempts=self.v.read('b/B9/case.json',{}).get('attempts',[])
        self.gateway(); self.operator_account()
        for attempt in attempts:
            for out in self.v.rows(f"SELECT *,encode(envelope,'base64') original_envelope FROM app.outbox_messages WHERE payment_attempt_id='{attempt}' AND status='SUSPENDED'",'payment'):
                assert out['last_error_code'] in ('KafkaException','KAFKA_BOOTSTRAP_UNAVAILABLE')
                pg=self.pg_facts(attempt)
                assert len(pg['operations'])==len(pg['ledger'])==1 and pg['operations'][0]['status']=='SUCCEEDED'
                self.save('producer-bootstrap-suspended',dict(at=now(),outbox=out,pg=pg))
                work=self.op('/work-items/OUTBOX/'+out['message_id'],service='payment')
                command=dict(action='RESUME_OUTBOX',target=dict(kind='OUTBOX',id=out['message_id']),expectedVersion=work['recovery_version'],
                    reasonCode='KAFKA_RESTORED',reason='020 B9 broker DNS restored; original result and successful PG ledger verified; resume same publication')
                key=uuid.uuid4().hex
                accepted=self.op('/requests','POST',command,key,202,service='payment')
                assert accepted==self.op('/requests','POST',command,key,202,service='payment')
                result=self.finish_operation(accepted,service='payment')
                saga.wait(lambda:self.v.sql(f"SELECT progress FROM app.saga_payment_attempts WHERE id='{attempt}'")=='APPLIED',seconds=180)
                after=self.v.rows(f"SELECT *,encode(envelope,'base64') original_envelope FROM app.outbox_messages WHERE message_id='{out['message_id']}'",'payment')[0]
                assert after['original_envelope']==out['original_envelope'] and after['status']=='PUBLISHED'
                self.save('explicit-018-outbox-recovery',dict(at=now(),command=command,request=result,before=out,after=after,pg=self.pg_facts(attempt)))

    def recover_existing_b8(self):
        """Only repair a proven real producer record; never auto-terminate a source.

        Preserve the original failure and finish any accepted request before a new fixture.
        """
        self.operator_account()
        self.gateway()
        for p in self.op('/partitions')['items']:
            if p['state']!='HALTED':
                continue
            failure=self.op('/failures/'+p['failure_id'])
            source=self.op('/failures/'+p['failure_id']+'/source')
            raw=base64.b64decode(source['record']['value'])
            message=json.loads(raw)
            assert message.get('messageType')=='NotificationRequested', 'Uncertain/invalid source remains held; no automatic termination'
            ident=message['messageId']
            produced=self.v.rows(f"SELECT encode(envelope,'base64') envelope FROM app.outbox_messages WHERE message_id='{ident}'")
            assert len(produced)==1 and base64.b64decode(produced[0]['envelope'])==raw
            assert message['context']['groupPurchaseId'] in self.v.fixture['purchases']
            assert self.v.sql("SELECT count(*) FROM pg_trigger WHERE tgname='verification020_fail'",'notification')=='0'
            requests=failure.get('requests',[])
            pending=[r for r in requests if r['status'] not in ('COMPLETED','WITHDRAWN','REJECTED_STALE')]
            if pending:
                assert len(pending)==1
                self.finish_operation(dict(requestId=pending[0]['id']))
                continue
            suffix='interrupted-source-'+uuid.uuid4().hex[:8]
            proof=self.root/'B8'/(suffix+'-proof.json')
            producer=self.root/'B8'/(suffix+'-original.json')
            producer.write_bytes(raw)
            self.save(suffix+'-proof',dict(at=now(),causeRemoved=True,originalOutboxVerified=True,
                source=source,failure=failure,business=self.v.business_snapshot(),receipts=self.v.ledger(),
                pg=self.v.db_snapshot('pg_mock',dict(ledger='SELECT * FROM pg_ledger ORDER BY operation_id'))))
            command,_=self.source_command(p,'REPROCESS_SOURCE',producer,proof)
            accepted=self.op('/requests','POST',command,uuid.uuid4().hex,202)
            self.save(suffix+'-completed',self.finish_operation(accepted))

    def review_compound(self, checks):
        recovered=self.v.read('b/B8/reprocessed-by-current-owner.json')
        assert recovered['oldOwner']!=recovered['newOwner']
        self.current_execution_contract(recovered['request'],recovered['oldOwner'],recovered['newOwner'])
        terminated=self.v.read('b/B8/terminated-with-disposition.json')
        assert terminated['request']['result_code']=='SOURCE_TERMINATED' and terminated['failure']['recovery_state']=='UNRESOLVED'
        for name in ('recoverable-halted-dlt','invalid-halted-dlt'):
            row=self.v.read('b/B8/'+name+'.json')
            assert row['failure']['dlt_state']=='DLT_STORED' and row['committed']<=row['partition']['failure_offset']
        checks.append('B8 DLT never advanced held source; current owner replayed original; justified invalid disposition separate from Inbox success')
        assert self.v.read('b/B9/case.json')['outages']['kafka']['actualOutageSeconds']>=120
        exited=self.v.read('b/B9/forced-product-exit.json')
        first=self.v.read('b/B9/product-first.json')
        assert exited['state']['ExitCode']==137 and first['stoppedAt']==exited['state']['FinishedAt']
        assert first['after']['startedAt']>first['stoppedAt']
        same=self.v.read('b/B9/same-product-through-recovery.json')
        assert same['before']==same['after']==first['after']
        for mode in ('success-before-save','response-timeout'):
            assert self.v.read('b/B10/case.json')[mode]['actualOutageSeconds']>=120
            row=self.v.read('b/B10/'+mode+'-recovered.json')
            assert row['before']['approval_deadline']==row['after']['approval_deadline']
            assert any(e['action']=='LOOKUP' and e['outcome']=='FINISHED' for e in row['executions'])
            failure=self.v.read('b/B10/'+mode+'-actual-storage-failure.json')
            assert failure['point']=='save-failed' and failure['result']==('APPROVED' if mode=='success-before-save' else 'UNKNOWN')
            restored=self.v.read('b/B10/'+mode+'-postgres-recovered-state.json')
            assert restored['actualContainerStoppedSeconds']>=120
            if mode=='response-timeout':
                operation=row['pg']['operations'][0]
                assert operation['first_response_delay_ms']==8000
                parse=lambda value:datetime.fromisoformat(value.replace('Z','+00:00'))
                assert parse(restored['stopped']['FinishedAt'])<parse(operation['completed_at'])<parse(restored['state']['StartedAt'])
        checks.append('B9 Kafka outage and forced product kill; B10 PG success/response timeout while DB down; original key/deadline recovered')
        row=self.v.read('b/B11/resolved-commit-before-ack.json')
        assert row['identities'] and all(c['beforeAck'] and c['independentCommittedRead'] for c in row['commits'])
        assert self.v.read('b/B11/case.json')['outages']['kafka']['actualOutageSeconds']>=150
        assert self.v.read('b/B11/receiver-recovered-state.json')['actualContainerStoppedSeconds']>=150
        baseline=self.v.read('b/B11/alertmanager-before.json')['metrics']
        firing=self.v.read('b/B11/firing-redelivered.json')['metrics']
        failed=lambda metrics:sum(float(line.split()[-1]) for line in metrics.splitlines() if line.startswith('alertmanager_notifications_failed_total{') and 'integration="webhook"' in line)
        assert failed(firing)>failed(baseline)
        checks.append('B11 actual Alertmanager failures, firing redelivery, independent SQLite commit read before ACK and same logical resolved receipts')
        down=self.v.read('b/B12/fully-down.json'); up=self.v.read('b/B12/same-storage-after-up.json')
        before=self.v.read('b/B12/pre-down.json')
        assert down['containers']==[] and down['observationFiles'] and down['volumes']==up['volumes']
        assert up['bootstrap']=='disabled' and self.v.read('b/B12/new-work-after-up.json')['pg']
        assert up['grafanaRows']==before['grafanaRows'] and any(r['id']==before['grafanaAnnotationId'] for r in up['grafanaRows'])
        checks.append('B12 controlled full down/up preserved volumes, ledgers, Kafka IDs/committed and historical TSDB query; fresh work completed')

    def op(self, suffix, method='GET', body=None, key=None, expected=200,service='notification'):
        prefix='/api/operations/'+service
        response = self.operator.call(prefix + suffix, method, body, key)
        if method=='GET' and response[0] in (502,503,504):
            response=saga.wait(lambda: (r if (r:=self.operator.call(prefix+suffix))[0] not in (502,503,504) else None),seconds=100,label='Gateway owner discovery after restart')
        assert response[0] == expected, (suffix, response[0], response[2])
        return response[2]

    @staticmethod
    def current_execution_contract(request,old_owner,new_owner):
        assert old_owner!=new_owner and request['executions']
        assert any(e['owner_token']==new_owner and e['outcome']=='COMPLETED' for e in request['executions'])
        for execution in request['executions']:
            assert execution['ended_at'] is not None
            if execution['owner_token']!=new_owner:
                assert execution['owner_token']==old_owner and execution['outcome'] in ('INTERRUPTED','REVOKED','WAITING_DEPENDENCY')

    def operator_account(self):
        login, password = 'b020_ops_' + uuid.uuid4().hex, uuid.uuid4().hex + 'Aa8!'
        saga.member.prepare(login, password, roles='OPERATOR')
        self.operator = saga.Session(20000).login(login, password)

    def held_source(self, partition=None, offset=None):
        return next((p for p in self.op('/partitions')['items'] if p['state'] == 'HALTED'
                     and (partition is None or p['partition'] == partition)
                     and (offset is None or p['failure_offset'] == offset)), None)

    def source_command(self, p, action, producer, reconciliation):
        failure = self.op('/failures/' + p['failure_id'])
        source = self.op('/failures/' + p['failure_id'] + '/source')
        invalid = action == 'TERMINATE_SOURCE'
        evidence = dict(kind='CONTROLLED_TEST_RECORD' if invalid else 'CAUSE_FIXED',
            sourceSha256=failure['sourceSha256'], producerReference=str(producer.relative_to(ROOT)),
            producerSha256=digest(producer.read_bytes()), reconciliationReference=str(reconciliation.relative_to(ROOT)),
            reconciliationSha256=digest(reconciliation.read_bytes()), invalidConfirmed=invalid,
            noOmittedEffects=True, checkedAt=now())
        target = dict(kind='SOURCE', id=p['failure_id'], consumerGroup=p['consumer_group'],
            consumerRole=p['consumer_role'], topic=p['topic'], topicId=p['topic_id'], partition=p['partition'],
            offset=p['failure_offset'], holdVersion=p['hold_version'])
        return dict(action=action, target=target, expectedVersion=p['hold_version'], reasonCode='CONTROLLED_VERIFICATION' if invalid else 'CAUSE_FIXED',
            reason='020 exact source provenance, scoped cause removed, business and external ledger reconciliation checked', evidence=evidence), source

    def finish_operation(self, accepted,service='notification'):
        def finished():
            row = self.op('/requests/' + accepted['requestId'],service=service)
            assert row['status'] not in ('SUSPENDED', 'REJECTED_STALE'), row
            return row if row['status'] == 'COMPLETED' else None
        return saga.wait(finished, seconds=180, label='actual 018 operation completion')

    def source_facts(self, p):
        k = self.v.kafka('metadata', p['topic'], '--group', p['consumer_group'])
        committed = next(r['committed'] for r in k if r.get('partition') == p['partition'] and 'committed' in r)
        current = next(r for r in self.op('/partitions')['items'] if r['partition'] == p['partition'])
        failure = self.op('/failures/' + p['failure_id'])
        assert current['failure_offset'] == p['failure_offset'] and current['next_offset'] <= p['failure_offset']
        assert committed <= p['failure_offset'] and current['state'] == 'HALTED'
        assert failure['dlt_state'] == 'DLT_STORED', 'Wait for actual DLT persistence'
        records = self.v.kafka('read', 'gp.notification.requests.dlt.v1', '--seconds', '20')
        assert any(r['partition'] == failure['dlt_partition'] and r['offset'] == failure['dlt_offset'] for r in records)
        return dict(at=now(), partition=current, failure=failure, committed=committed, dltRecords=records)

    def B8(self):
        self.gateway()
        self.operator_account()
        prior=self.v.read('b/B8/accepted-durable-before-owner-change.json')
        if prior:
            assert not self.v.read('b/B8/invalid-pre-state.json'), 'Interrupted invalid source requires explicit proof review; no automatic reinjection/termination'
            p=prior['partition']; accepted=dict(requestId=prior['request']['id'])
            source=self.op('/failures/'+p['failure_id']+'/source')
            self.complete_recoverable_b8(p,accepted,source)
            self.v.stable_reconcile('b/B8/reprocess-reconciliation',False)
            case=self.journal()
            self.invalid_b8(case['purchase'],case['parts'])
            return
        self.save('pre-state', self.v.snapshot())
        g, parts = self.seed(3)
        # Only this real producer notification fails; no invented business/Outbox rows.
        self.v.sql("CREATE OR REPLACE FUNCTION app.verification020_fail() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.group_purchase_id='" + g + "'::uuid AND NEW.participation_id='" + parts[0] + "'::uuid THEN RAISE EXCEPTION '020 scoped recoverable handler fault'; END IF; RETURN NEW; END $$; CREATE TRIGGER verification020_fail BEFORE INSERT ON app.notifications FOR EACH ROW EXECUTE FUNCTION app.verification020_fail()", 'notification')
        self.journal(scopedTrigger=True)
        try:
            self.v.cancel(parts, 0)
            ident = self.v.sql(f"SELECT id FROM app.saga_notifications WHERE participation_id='{parts[0]}'")
            p = saga.wait(self.held_source, seconds=150, label='five real handler failures and HALTED')
            saga.wait(lambda: self.op('/failures/' + p['failure_id'])['dlt_state'] == 'DLT_STORED', seconds=120)
            facts = self.source_facts(p)
            assert self.v.sql(f"SELECT count(*) FROM app.notifications WHERE id='{ident}'", 'notification') == '0'
            assert self.v.sql(f"SELECT count(*) FROM app.inbox_attempts WHERE topic_id='{p['topic_id']}' AND partition={p['partition']} AND offset_value={p['failure_offset']} AND budget_charged AND operation_request_id IS NULL", 'notification') == '5'
            self.save('recoverable-halted-dlt', facts)
        finally:
            self.v.sql('DROP TRIGGER IF EXISTS verification020_fail ON app.notifications; DROP FUNCTION IF EXISTS app.verification020_fail()', 'notification')
            self.journal(scopedTrigger=False)
        # Queue a real following producer on the same business key/partition.
        self.v.cancel(parts, 1)
        following = self.v.sql(f"SELECT id FROM app.saga_notifications WHERE participation_id='{parts[1]}'")
        saga.wait(lambda: self.v.sql(f"SELECT count(*) FROM app.outbox_messages WHERE group_purchase_id='{g}' AND status<>'PUBLISHED'") == '0', seconds=120)
        assert self.v.sql(f"SELECT count(*) FROM app.notifications WHERE id='{following}'", 'notification') == '0'
        reconciliation = self.root / 'B8/reprocess-proof.json'
        self.save('reprocess-proof', dict(at=now(), notificationId=ident, following=following, faultRemoved=True,
            business=self.v.business_snapshot(), receipts=self.v.ledger(), pg=self.v.db_snapshot('pg_mock', dict(ledger='SELECT * FROM pg_ledger ORDER BY operation_id'))))
        producer = self.root / 'B8/producer-original.json'
        # Source API bytes, not a reconstructed envelope, own the provenance file.
        command, source = self.source_command(p, 'REPROCESS_SOURCE', reconciliation, reconciliation)
        producer.write_bytes(base64.b64decode(source['record']['value']))
        assert json.loads(producer.read_bytes())['payload']['notificationId'] == ident
        command, source = self.source_command(p, 'REPROCESS_SOURCE', producer, reconciliation)
        self.down('kafka')
        key = uuid.uuid4().hex
        accepted = self.op('/requests', 'POST', command, key, 202)
        assert accepted == self.op('/requests', 'POST', command, key, 202)
        assert self.v.buyers[0].call('/api/operations/notification/requests', 'POST', command, uuid.uuid4().hex)[0] == 403
        assert saga.Session(20000).call('/api/operations/notification/requests')[0] == 401
        pending = self.op('/requests/' + accepted['requestId'])
        assert pending['phase'] == 'PENDING' and pending['status'] != 'COMPLETED'
        old_owner = p['owner_token']
        self.save('accepted-durable-before-owner-change', dict(request=pending, partition=p, key=key, command=command))
        self.v.compose('kill', '-s', 'SIGKILL', 'notification-service')
        self.changed.add('notification-service')
        self.v.compose('up', '-d', '--no-deps', '--wait', '--wait-timeout', '180', 'notification-service')
        pending=self.v.rows(f"SELECT * FROM app.operation_requests WHERE id='{accepted['requestId']}'",'notification')[0]
        assert pending['phase'] == 'PENDING' and pending['status']!='COMPLETED'
        product_first=self.identity('notification-service')
        self.save('new-process-before-kafka',dict(at=now(),identity=product_first,request=pending))
        self.restore()
        self.gateway()
        self.complete_recoverable_b8(p,accepted,source)
        self.v.stable_reconcile('b/B8/reprocess-reconciliation', False)
        self.invalid_b8(g,parts)

    def complete_recoverable_b8(self,p,accepted,source):
        completed = self.finish_operation(accepted)
        original=self.v.read('b/B8/accepted-durable-before-owner-change.json')
        assert self.op('/failures/'+p['failure_id'])['sourceSha256']==original['command']['evidence']['sourceSha256']
        assert base64.b64decode(source['record']['value'])==(self.root/'B8/producer-original.json').read_bytes()
        product_first=self.v.read('b/B8/new-process-before-kafka.json')['identity']
        assert self.identity('notification-service')==product_first, 'Consumer recovery required another application restart'
        # The 018 partitions endpoint intentionally lists only held partitions.
        # A successfully ACTIVE partition must be read from its owner ledger.
        new_owner=self.v.rows(f"SELECT owner_token FROM app.inbox_partition_states WHERE partition={p['partition']}",'notification')[0]['owner_token']
        old_owner=p['owner_token']
        assert old_owner != new_owner
        self.current_execution_contract(completed,old_owner,new_owner)
        assert completed['result_code'] == 'SOURCE_REPROCESSED' and completed['safe_offset'] == p['failure_offset'] + 1
        proof=self.v.read('b/B8/reprocess-proof.json')
        ident,following=proof['notificationId'],proof['following']
        saga.wait(lambda: self.v.sql(f"SELECT count(*) FROM app.notifications WHERE id IN ('{ident}','{following}')", 'notification') == '2', seconds=120)
        assert self.op('/failures/' + p['failure_id'] + '/source')['record'] == source['record']
        self.save('reprocessed-by-current-owner', dict(oldOwner=old_owner, newOwner=new_owner, request=completed, source=source,
            attempts=self.v.rows(f"SELECT * FROM app.inbox_attempts WHERE operation_request_id='{accepted['requestId']}'", 'notification')))
        logs=self.v.compose('logs','--no-color','notification-service').stdout.decode(errors='replace')
        self.save('bootstrap-retry-log',dict(at=now(),lines=[line for line in logs.splitlines() if 'inbox_bootstrap_unavailable' in line]))
    def invalid_b8(self,g,parts):
        # Deliberate invalid original has no business ID and cannot authorize PG/work effects.
        before = self.v.snapshot()
        self.save('invalid-pre-state', before)
        file = self.root / 'B8/controlled-invalid.json'
        file.write_bytes(b'{"broken":true}')
        rawkey = str(uuid.uuid4())
        partition=self.v.rows(f"SELECT kafka_partition FROM app.outbox_messages WHERE group_purchase_id='{g}' AND topic='gp.notification.requests.v1' LIMIT 1")[0]['kafka_partition']
        ack = self.v.kafka('send', 'gp.notification.requests.v1', '--partition', str(partition), '--key', rawkey, '--file', str(file))[0]
        p = saga.wait(lambda: self.held_source(partition, ack['offset']), seconds=120)
        saga.wait(lambda: self.op('/failures/' + p['failure_id'])['dlt_state'] == 'DLT_STORED', seconds=120)
        self.save('invalid-halted-dlt', self.source_facts(p))
        self.v.cancel(parts, 2)
        following = self.v.sql(f"SELECT id FROM app.saga_notifications WHERE participation_id='{parts[2]}'")
        saga.wait(lambda: self.v.sql(f"SELECT count(*) FROM app.outbox_messages WHERE group_purchase_id='{g}' AND status<>'PUBLISHED'")=='0',seconds=120)
        following_records=[r for r in self.v.kafka('read',p['topic'],'--seconds','20')
            if following in base64.b64decode(r['value']).decode()]
        assert len(following_records)==1 and following_records[0]['partition']==partition and following_records[0]['offset']>ack['offset']
        assert self.v.sql(f"SELECT count(*) FROM app.notifications WHERE id='{following}'",'notification')=='0'
        self.save('invalid-following-blocked',dict(at=now(),followingId=following,record=following_records[0],held=self.source_facts(p)))
        # Persist full provenance and the absence of effects before accepting termination.
        failure = self.op('/failures/' + p['failure_id'])
        source = self.op('/failures/' + p['failure_id'] + '/source')
        assert base64.b64decode(source['record']['value']) == file.read_bytes()
        assert failure['message_id'] is None and failure['business_id'] is None
        assert not self.v.rows(f"SELECT * FROM app.inbox_processed_messages WHERE topic_id='{p['topic_id']}' AND partition={partition} AND offset_value={ack['offset']}", 'notification')
        self.save('termination-proof', dict(at=now(), invalidConfirmed=True, noOmittedEffects=True,
            explanation='Exact tool-produced broken JSON, no message/business identity; every existing payment/PG/receipt accounted for before injection; following real producer stays queued.',
            beforeReference='invalid-pre-state.json', business=self.v.business_snapshot(), pg=self.v.db_snapshot('pg_mock', dict(ledger='SELECT * FROM pg_ledger ORDER BY operation_id')),
            failure=failure, source=source))
        proof = self.root / 'B8/termination-proof.json'
        command, source = self.source_command(p, 'TERMINATE_SOURCE', file, proof)
        bad = json.loads(json.dumps(command)); bad['evidence']['invalidConfirmed'] = False
        assert self.operator.call('/api/operations/notification/requests', 'POST', bad, uuid.uuid4().hex)[0] in (400, 409)
        key = uuid.uuid4().hex
        accepted = self.op('/requests', 'POST', command, key, 202)
        assert accepted == self.op('/requests', 'POST', command, key, 202)
        completed = self.finish_operation(accepted)
        assert completed['result_code'] == 'SOURCE_TERMINATED'
        self.v.fixture.setdefault('controlledSources', []).append(dict(topic=p['topic'], topicId=p['topic_id'], partition=partition,
            offset=ack['offset'], key=source['record']['key'], value=source['record']['value'], failureId=p['failure_id'],
            requestId=accepted['requestId'], sourceSha256=failure['sourceSha256']))
        self.v.save('fixture.json', self.v.fixture)
        assert self.op('/failures/' + p['failure_id'] + '/source')['record'] == source['record']
        assert self.op('/failures/' + p['failure_id'])['recovery_state'] == 'UNRESOLVED'
        assert not self.v.rows(f"SELECT * FROM app.inbox_processed_messages WHERE topic_id='{p['topic_id']}' AND partition={partition} AND offset_value={ack['offset']}", 'notification')
        saga.wait(lambda:self.v.sql(f"SELECT count(*) FROM app.inbox_processed_messages WHERE business_id='{following}'",'notification')=='1',seconds=120)
        self.save('terminated-with-disposition', dict(request=completed, failure=self.op('/failures/' + p['failure_id']), source=source))
        self.save('operations-history', self.v.rows('SELECT * FROM app.operation_audit_events ORDER BY id', 'notification'))

    def B9(self):
        self.probe('payment-service')
        g, parts = self.seed()
        self.save('pre-state', self.v.snapshot())
        cursor=max((r['id'] for r in self.receipts()),default=0)
        marker = self.arm('before-pg', behavior='hold')
        attempt = self.request(parts, 0)
        self.reached(marker,'payment-service',False)
        self.down('kafka'); started = time.monotonic(); at = now()
        stored = self.v.rows(f"SELECT * FROM app.saga_payment_attempts WHERE id='{attempt}'")[0]
        self.save('durable-before-kill',self.v.rows(f"SELECT * FROM app.payment_operations WHERE payment_attempt_id='{attempt}'",'payment'))
        old = self.identity('payment-service')
        self.changed.add('payment-service')
        self.v.save('b/active-fault.json', dict(at=now(), services=sorted(self.changed)))
        self.v.compose('kill', '-s', 'SIGKILL', 'payment-service')
        exit_state=self.container('payment-service')['State']
        assert exit_state['ExitCode'] == 137
        self.save('forced-product-exit',dict(at=now(),state=exit_state,identity=old))
        self.disarm()
        self.v.compose('up', '-d', '--no-deps', '--wait', '--wait-timeout', '180', 'payment-service')
        assert self.container('kafka')['State']['Status'] == 'exited'
        self.save('product-first', dict(at=now(), before=old, after=self.identity('payment-service'), attempt=stored,
            stoppedAt=exit_state['FinishedAt'],
            payment=self.v.db_snapshot('payment', dict(operations='SELECT * FROM app.payment_operations', partitions='SELECT * FROM app.inbox_partition_states'))))
        while time.monotonic() - started < 120:
            self.save('outage-latest', self.observe()); time.sleep(min(10, max(0,120-(time.monotonic()-started))))
        def delivered():
            return [r for r in self.receipts() if r['id']>cursor and any(a['labels']['alertname']=='KafkaUnavailable' and a['status']=='firing' for a in json.loads(r['payload'])['alerts'])]
        while not delivered() and time.monotonic()-started<180:
            time.sleep(5)
        assert delivered(), 'Independent operational firing receipt absent during compound outage'
        held=self.v.rows(f"SELECT * FROM app.saga_payment_attempts WHERE id='{attempt}'")[0]
        assert held['reservation']=='HELD' and held['approval_deadline']==stored['approval_deadline']
        self.save('before-kafka-recovery',dict(at=now(),attempt=held,alerts=delivered(),operations=self.v.rows(f"SELECT * FROM app.payment_operations WHERE payment_attempt_id='{attempt}'",'payment')))
        self.journal(outages=dict(kafka=dict(startedAt=at, actualOutageSeconds=time.monotonic()-started, recoveryStartedAt=now())), recoveryOrder=['payment-service','kafka'])
        self.restore(); self.v.paid(parts, 0)
        after = self.v.rows(f"SELECT * FROM app.saga_payment_attempts WHERE id='{attempt}'")[0]
        assert after['approval_deadline'] == stored['approval_deadline']
        assert len(self.v.rows(f"SELECT * FROM pg_operation WHERE business_id='{attempt}'", 'pg_mock')) == 1
        executions=self.v.rows(f"SELECT e.* FROM app.payment_executions e JOIN app.payment_operations o USING(kind,business_id) WHERE o.payment_attempt_id='{attempt}'",'payment')
        assert any(e['outcome']=='EXPIRED' for e in executions) and any(e['action']=='LOOKUP' and e['outcome']=='FINISHED' for e in executions)
        self.save('same-key-recovered', dict(before=stored, after=after, pg=self.pg_facts(attempt),executions=executions))
        following=self.request(parts,1)
        self.v.paid(parts,1)
        self.save('new-command-after-recovery',dict(attempt=following,partitions=self.v.rows('SELECT * FROM app.inbox_partition_states','payment'),pg=self.pg_facts(following)))
        first=self.v.read('b/B9/product-first.json')['after']; recovered=self.identity('payment-service')
        assert first==recovered
        self.save('same-product-through-recovery',dict(at=now(),before=first,after=recovered))

    def B10(self):
        # Each boundary has its own fixture and stable reconciliation.
        self.pg_control(); self.probe('payment-service')
        for mode in ('success-before-save', 'response-timeout'):
            g, parts = self.seed()
            self.save(mode + '-pre-state', self.v.snapshot())
            gate = self.arm('before-pg', behavior='hold')
            attempt = self.request(parts, 0)
            self.reached(gate, 'payment-service', False)
            before = self.v.rows(f"SELECT * FROM app.saga_payment_attempts WHERE id='{attempt}'")[0]
            assert before['reservation'] == 'HELD'
            if mode == 'success-before-save':
                previous = gate
                gate = self.arm('pg-before-save', target=attempt, behavior='hold')
                type(previous)(str(previous)+'.release').touch()
                # before-pg may still be releasing; pg-before-save observes the real committed success.
                self.reached(gate, 'payment-service', False)
            else:
                assert self.v.pg.scenario(attempt, response=8000)[0] == 200
            self.down('postgres'); started = time.monotonic(); at = now()
            previous=gate
            failed=self.arm('save-failed',target=attempt,behavior='hold')
            type(previous)(str(previous)+'.release').touch()
            pg = saga.wait(lambda: (r if (r := self.v.pg.get(attempt)[2]).get('status') == 'SUCCEEDED' else None), seconds=45)
            save_failure=self.reached(failed,'payment-service',False)
            assert 'Transaction' in save_failure['errorClass'] or 'DataAccess' in save_failure['errorClass']
            assert save_failure['result']==('APPROVED' if mode=='success-before-save' else 'UNKNOWN')
            self.save(mode+'-actual-storage-failure',save_failure)
            self.disarm()
            self.save(mode + '-external-committed-db-down', dict(at=now(), before=before, pg=pg,
                independentLedger=self.v.db_snapshot('pg_mock', dict(ledger=f"SELECT * FROM pg_ledger WHERE operation_id='{pg['operationId']}'"))))
            samples=[]
            while time.monotonic()-started < 120:
                samples.append(self.observe()); self.save(mode+'-db-outage', samples)
                time.sleep(min(15,max(0,120-(time.monotonic()-started))))
            logs=self.v.compose('logs','--no-color','payment-service').stdout.decode(errors='replace')
            self.save(mode+'-storage-failure-log', dict(at=now(), lines=[line for line in logs.splitlines() if any(word in line for word in ('PSQLException','Connection','JDBC','database','PG_TIMEOUT'))][-160:]))
            self.journal(**{mode:dict(startedAt=at, actualOutageSeconds=time.monotonic()-started, recoveryStartedAt=now())})
            self.v.compose('up','-d','--no-deps','--wait','postgres')
            self.restored_state('postgres',mode+'-postgres-recovered-state')
            self.v.paid(parts,0)
            executions=self.v.rows(f"SELECT e.* FROM app.payment_executions e JOIN app.payment_operations o USING(kind,business_id) WHERE o.payment_attempt_id='{attempt}'",'payment')
            assert any(e['action']=='POST' and e['outcome']=='EXPIRED' for e in executions)
            assert any(e['action']=='LOOKUP' and e['outcome']=='FINISHED' for e in executions)
            after=self.v.rows(f"SELECT * FROM app.saga_payment_attempts WHERE id='{attempt}'")[0]
            assert after['approval_deadline']==before['approval_deadline'] and after['pg_operation_id']==pg['operationId']
            assert len(self.v.rows(f"SELECT * FROM pg_operation WHERE business_id='{attempt}'",'pg_mock'))==1
            self.save(mode+'-recovered',dict(before=before,after=after,executions=executions,pg=self.pg_facts(attempt)))
            if mode=='response-timeout':
                self.restore()
            self.v.stable_reconcile('b/B10/'+mode+'-reconciliation',False)
        return 'b/B10/response-timeout-reconciliation'

    def alert_metrics(self):
        status, body, _=http(20993,'/metrics'); assert status==200
        return body.decode()

    def B11(self):
        g, parts=self.seed()
        self.save('pre-state',self.v.snapshot())
        cursor=max((r['id'] for r in self.receipts()),default=0)
        baseline=self.alert_metrics(); self.save('alertmanager-before',dict(at=now(),metrics=baseline))
        self.down('operations-alert-receiver'); receiver_at=now(); receiver_start=time.monotonic()
        self.down('kafka'); at=now(); started=time.monotonic()
        attempt=self.request(parts,0)
        while time.monotonic()-started<150:
            status, raw, _=http(20990,'/api/v1/alerts'); assert status==200
            self.save('firing-receiver-down',dict(at=now(),prometheus=json.loads(raw),alertmanagerMetrics=self.alert_metrics()))
            time.sleep(min(10,max(0,150-(time.monotonic()-started))))
        metrics=self.alert_metrics()
        def failures(text):
            return sum(float(line.split()[-1]) for line in text.splitlines() if line.startswith('alertmanager_notifications_failed_total{') and 'integration="webhook"' in line)
        assert failures(metrics)>failures(baseline),'No actual Alertmanager webhook failure'
        self.save('alertmanager-failed-before-receiver-recovery',dict(at=now(),metrics=metrics))
        # Observer wraps only the receiver commit return and reads from another SQLite connection.
        self.compose_override({'operations-alert-receiver':dict(command=['python','/receiver-probe.py'],volumes=[
            dict(type='bind',source=str(ROOT/'scripts/verification020/receiver_probe.py'),target='/receiver-probe.py',read_only=True),
            dict(type='bind',source=str(self.control),target='/verification020')])})
        self.restored_state('operations-alert-receiver','receiver-recovered-state')
        self.journal(receiverOutage=dict(startedAt=receiver_at,actualOutageSeconds=time.monotonic()-receiver_start,recoveryStartedAt=now()))
        def firing():
            rows=[r for r in self.receipts() if r['id']>cursor and any(a['labels']['alertname']=='KafkaUnavailable' and a['status']=='firing' for a in json.loads(r['payload'])['alerts'])]
            services={a['labels']['service'] for r in rows for a in json.loads(r['payload'])['alerts'] if a['labels']['alertname']=='KafkaUnavailable' and a['status']=='firing'}
            return rows if services=={'group-purchase','payment','notification'} else None
        delivered=saga.wait(firing,seconds=180,label='Alertmanager actual redelivery while Kafka still down')
        assert self.container('kafka')['State']['Status']=='exited'
        self.save('firing-redelivered',dict(at=now(),receipts=delivered,metrics=self.alert_metrics()))
        self.journal(outages=dict(kafka=dict(startedAt=at,actualOutageSeconds=time.monotonic()-started,recoveryStartedAt=now())))
        self.v.compose('up','-d','--no-deps','--wait','kafka')
        identities={(a['fingerprint'],a['startsAt']) for r in delivered for a in json.loads(r['payload'])['alerts'] if a['labels']['alertname']=='KafkaUnavailable' and a['status']=='firing'}
        def resolved():
            rows=self.receipts()
            found={(a['fingerprint'],a['startsAt']) for r in rows if r['id']>cursor for a in json.loads(r['payload'])['alerts'] if a['status']=='resolved'}
            return rows if identities<=found else None
        rows=saga.wait(resolved,seconds=240,label='same logical Kafka alerts resolved receipts')
        commits=[json.loads(line) for line in (self.control/'receiver-commits.jsonl').read_text().splitlines()]
        assert all(any(c['receiptId']==r['id'] and c['beforeAck'] and c['independentCommittedRead'] for c in commits) for r in delivered)
        self.save('resolved-commit-before-ack',dict(at=now(),identities=sorted(identities),receipts=[r for r in rows if r['id']>cursor],commits=commits,metrics=self.alert_metrics()))
        self.v.paid(parts,0)

    def persistence_files(self):
        # Hash stable storage files while every container is down; no secret reads.
        result={}
        for suffix in ('prometheus-data','alertmanager-data','grafana-data'):
            volume=self.v.args.project+'_'+suffix
            output=self.v.command(['docker','run','--rm','--network','none','--mount','type=volume,src='+volume+',dst=/preserved,readonly',
                '--entrypoint','python',self.receiver_image,'-c',
                "import hashlib,json,pathlib; print(json.dumps({str(p.relative_to('/preserved')):hashlib.sha256(p.read_bytes()).hexdigest() for p in pathlib.Path('/preserved').rglob('*') if p.is_file()}))"]).stdout
            result[suffix]=json.loads(output)
            assert result[suffix], 'Empty observation storage'
        return result

    def B12(self):
        self.v.stable_reconcile('b/B12/before-down-reconciliation',False)
        before=self.v.read('b/B12/before-down-reconciliation-final.json')['snapshot']
        receipts=self.receipts(); volumes=self.v.volumes()
        activation=(self.v.output/'activation.json').read_bytes()
        # An exact historical query must survive the TSDB restart.
        query='/api/v1/query?query='+quote('sum(up{target_type="app"})')+'&time='+str(time.time()-30)
        historical=json.loads(http(20990,query)[1]); assert historical['status']=='success' and historical['data']['result']
        # A non-provisioned Grafana row distinguishes persistent data from reloadable dashboards.
        auth=base64.b64encode(('admin:'+(ROOT/'secrets/grafana_admin_password').read_text().strip()).encode()).decode()
        headers={'Authorization':'Basic '+auth,'Content-Type':'application/json'}
        annotation=dict(time=int(time.time()*1000),tags=['verification020',self.v.run],text='B12 storage witness '+uuid.uuid4().hex)
        status,raw,_=http(20300,'/api/annotations',method='POST',body=json.dumps(annotation).encode(),headers=headers)
        assert status==200
        annotation_id=json.loads(raw)['id']
        annotation_path='/api/annotations?from='+str(annotation['time']-1000)+'&to='+str(annotation['time']+1000)+'&limit=100'
        annotation_before=json.loads(http(20300,annotation_path,headers=headers)[1])
        assert any(a['id']==annotation_id and a['text']==annotation['text'] for a in annotation_before)
        stack_before=self.v.capture_stack('B12-before-down')
        self.save('pre-down',dict(at=now(),volumes=volumes,operationsReceipts=receipts,activationSha256=digest(activation),historicalQuery=query,historical=historical,
            grafanaAnnotation=annotation,grafanaAnnotationId=annotation_id,grafanaRows=annotation_before,stack=stack_before))
        self.receiver_image=self.container('operations-alert-receiver')['Image']
        self.v.save('b/active-fault.json',dict(at=now(),case='B12',services=[],fullStackDown=True))
        self.v.compose('down','--timeout','30'); down_at=now(); started=time.monotonic()
        assert not self.v.compose('ps','-aq').stdout.strip()
        assert self.v.volumes()==volumes
        # Capture exact storage twice before up, so this is a controlled full down/up.
        # Use the existing receiver image ID rather than relying on Compose tag spelling.
        files=self.persistence_files()
        self.save('fully-down',dict(at=now(),containers=[],volumes=self.v.volumes(),observationFiles=files))
        assert self.persistence_files()==files
        self.v.resume()
        self.v.save('b/active-fault.json',dict(at=now(),services=[],restored=True,fullStackDown=False))
        after=self.v.snapshot()
        stack_after=self.v.capture_stack('B12-after-up')
        assert {r['service']:(r['image'],r['effectiveEnvironment']) for r in stack_before}=={r['service']:(r['image'],r['effectiveEnvironment']) for r in stack_after}
        assert self.v.volumes()==volumes and (self.v.output/'activation.json').read_bytes()==activation
        for db in ('group_purchase','payment','notification'):
            for table in ('outbox_messages','inbox_processed_messages'):
                assert before[db][table]==after[db][table],(db,table)
        for table in ('group_purchases','participations','saga_payment_attempts','saga_refunds','saga_notifications','purchase_rounds','idempotency'):
            assert retained_rows(table,before['group_purchase'][table])==retained_rows(table,after['group_purchase'][table]),table
        assert before['pg']==after['pg'] and before['receipts']==after['receipts']
        assert before['notification']['deliveries']==after['notification']['deliveries']
        for table in ('source_dispositions','failures'):
            assert before['notification'][table]==after['notification'][table],table
        for owner in ('group_purchase','payment','notification'):
            for table in ('operation_requests','operation_executions','operation_audit'):
                assert before[owner][table]==after[owner][table],(owner,table)
        assert self.receipts()[:len(receipts)]==receipts
        assert retained_kafka(before['kafka'])==retained_kafka(after['kafka'])
        assert json.loads(http(20990,query)[1])['data']==historical['data']
        annotation_after=json.loads(http(20300,annotation_path,headers=headers)[1])
        assert annotation_before==annotation_after
        self.save('same-storage-after-up',dict(at=now(),actualFullDownSeconds=time.monotonic()-started,downAt=down_at,
            volumes=self.v.volumes(),bootstrap='disabled',snapshot=after,operationsReceipts=self.receipts(),historical=json.loads(http(20990,query)[1]),grafanaRows=annotation_after,
            observationFilesAfterUp=self.persistence_files(),stack=stack_after))
        g,parts=self.seed(); attempt=self.request(parts,0); self.v.paid(parts,0)
        self.save('new-work-after-up',dict(attempt=attempt,pg=self.pg_facts(attempt),purchase=self.v.reconcile(g)))
