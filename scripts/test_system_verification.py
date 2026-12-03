"""Corrupt real ledger relationships; require actionable reconciliation failures."""
import base64
import copy
import hashlib
import json
import unittest
import tempfile
from pathlib import Path

from verification020.reconcile import TOPICS, inbox_fingerprint, validate, controlled_source
from verification020.runtime import Verification, identity
from verification020.faults import Faults, boundary_contract
from verification020.compound import retained_rows, retained_kafka
from verification020 import load


def encoded(value):
    return base64.b64encode(value).decode()


def healthy():
    g = dict(id='g', base_quantity=100, unit_price=100, paid_quantity=1, reserved_quantity=0)
    attempt = dict(id='a', payment_attempt_id='a', group_purchase_id='g', participation_id='p', amount=100, currency='KRW',
                   result='APPROVED', pg_operation_id='op', progress='APPLIED', reservation='CONVERTED', quantity=1, result_applied_at='2026-12-02')
    snapshot = dict(observedAt='now', group_purchase=dict(group_purchases=[g], participations=[dict(id='p', group_purchase_id='g', quantity=1, status='PAID')],
        saga_payment_attempts=[attempt], saga_refunds=[], saga_notifications=[dict(id='n', round_id='r', participation_id='p', notification_type='PAYMENT_OPENED')],
        idempotency=[dict(buyer_id='b', idempotency_key='k', participation_id='p', payment_attempt_id='a')]),
        payment=dict(payment_attempts=[dict(attempt)], payment_refunds=[]), notification={},
        httpAdmissions=[dict(buyer='b', key='k', participation='p', attempt='a', status=202)],
        pg=dict(operations=[dict(operation_id='op', kind='APPROVAL', business_id='a', payment_attempt_id='a',
            amount=100, currency='KRW', approval_operation_id=None, status='SUCCEEDED', idempotency_key='approval:a')],
            ledger=[dict(operation_id='op', amount=100, kind='APPROVAL')]), receipts=[], kafka={})
    request = dict(notificationId='n', notificationType='PAYMENT_OPENED', groupPurchaseId='g', roundId='r', participationId='p', buyerId='b', channel='TEST_HTTP')
    raw = json.dumps(request).encode()
    receipt = json.dumps(dict(request, state='ACCEPTED', requestSha256=hashlib.sha256(raw).hexdigest()))
    snapshot['notification']['deliveries'] = [dict(id='n', notification_type='PAYMENT_OPENED', request=encoded(raw), state='ACCEPTED', receipt=receipt)]
    snapshot['receipts'] = [dict(notification_id='n', channel='TEST_HTTP', fingerprint=hashlib.sha256(raw).hexdigest(), state='ACCEPTED', receipt=receipt)]
    for db in ('group_purchase', 'payment', 'notification'):
        snapshot[db].update(outbox_messages=[], inbox_processed_messages=[], inbox_partition_states=[], unfinished=[])
    activation = dict(topics={})
    for i, (topic, (source, target, group, role)) in enumerate(TOPICS.items()):
        mid = 'msg' + str(i)
        raw = json.dumps(dict(messageId=mid, messageType='type', sequence=1, context=dict(groupPurchaseId='g', paymentAttemptId='a'))).encode()
        record = dict(partition=0, offset=0, key=encoded(b'key'), value=encoded(raw))
        snapshot[source]['outbox_messages'].append(dict(message_id=mid, topic=topic, message_key='key', envelope=encoded(raw),
                                                      message_type='type', sequence=1, group_purchase_id='g', payment_attempt_id='a',
                                                      status='PUBLISHED', kafka_partition=0, kafka_offset=0))
        snapshot[target]['inbox_processed_messages'].append(dict(message_id=mid, consumer_role=role, topic_id='topic' + str(i), partition=0,
            offset_value=0, fingerprint=inbox_fingerprint(record)))
        snapshot['kafka'][topic] = dict(metadata=dict(topicId='topic' + str(i), partitions=3), records=[record],
            committed={'0': 1, '1': 0, '2': 0}, ends={'0': 1, '1': 0, '2': 0})
        activation['topics'][topic] = dict(snapshot['kafka'][topic]['metadata'])
        for p in range(3):
            snapshot[target]['inbox_partition_states'].append(dict(consumer_group=group, partition=p, topic_id='topic' + str(i),
                next_offset=int(p == 0), state='ACTIVE', failure_offset=None))
    fixture = dict(purchases=['g'], attempts=['a'], complete=True, minimumAttempts=1, minimumNotifications=1)
    return snapshot, fixture, activation


class ReconciliationTests(unittest.TestCase):
    def setUp(self):
        self.s, self.f, self.a = healthy()

    def rejects(self, ledger):
        errors = validate(self.s, self.f, self.a)
        self.assertTrue(any(e['ledger'] == ledger for e in errors), errors)
        self.assertTrue(all('id' in e and 'observedAt' in e and 'expected' in e and 'actual' in e for e in errors))

    def test_complete_linked_ledgers_pass(self):
        self.assertEqual([], validate(self.s, self.f, self.a))

    def test_empty_fixture_is_failure(self):
        self.f['attempts'] = []
        self.rejects('fixture')

    def test_duplicate_fixture_is_failure(self):
        self.f['attempts'] *= 2
        self.rejects('fixture duplicates')

    def test_unfinished_fixture_is_failure(self):
        self.f['complete'] = False
        self.rejects('fixture')

    def test_duplicate_internal_notification_is_failure(self):
        self.s['notification']['deliveries'] *= 2
        self.rejects('internal notifications')

    def test_duplicate_sqlite_is_failure(self):
        self.s['receipts'] *= 2
        self.rejects('SQLite receipts')

    def test_missing_sqlite_is_failure(self):
        self.s['receipts'] = []
        self.rejects('notification coverage')

    def test_orphan_sqlite_is_failure(self):
        self.s['receipts'].append(dict(self.s['receipts'][0], notification_id='orphan'))
        self.rejects('notification coverage')

    def test_wrong_payload_fingerprint_is_failure(self):
        self.s['receipts'][0]['fingerprint'] = 'wrong'
        self.rejects('notification fingerprint')

    def test_receipt_identity_mismatch_is_failure(self):
        wrong = json.loads(self.s['receipts'][0]['receipt'])
        wrong['buyerId'] = 'another'
        self.s['receipts'][0]['receipt'] = self.s['notification']['deliveries'][0]['receipt'] = json.dumps(wrong)
        self.rejects('notification receipt links')

    def test_quantity_details_cannot_hide_overcount(self):
        self.s['group_purchase']['group_purchases'][0]['paid_quantity'] = 99
        self.rejects('quantity details')

    def test_consistent_but_wrong_order_amount_is_failure(self):
        self.s['group_purchase']['group_purchases'][0]['unit_price'] = 101
        self.rejects('attempt purchase facts')

    def test_missing_pg_transaction_is_failure(self):
        self.s['pg']['operations'] = []
        self.rejects('PG expected transactions')

    def test_orphan_pg_transaction_is_failure(self):
        self.s['pg']['operations'].append(dict(self.s['pg']['operations'][0], operation_id='orphan', payment_attempt_id='unknown', business_id='unknown'))
        self.rejects('PG ownership')

    def test_duplicate_pg_transaction_is_failure(self):
        self.s['pg']['operations'].append(dict(self.s['pg']['operations'][0], operation_id='duplicate'))
        self.rejects('PG duplicate business')

    def test_pg_wrong_amount_is_failure(self):
        self.s['pg']['operations'][0]['amount'] = 101
        self.rejects('PG expected transactions')

    def test_pg_operation_uses_original_business_key(self):
        self.s['pg']['operations'][0]['idempotency_key'] = 'new-key'
        self.rejects('PG idempotency key')

    def test_refund_must_match_full_original_approval(self):
        self.s['group_purchase']['saga_refunds'].append(dict(id='refund', payment_attempt_id='a', amount=99,
            currency='KRW', approval_operation_id='op', progress='REQUESTED', pg_operation_id=None))
        self.rejects('refund original approval')

    def test_missing_payment_row_is_failure(self):
        self.s['payment']['payment_attempts'] = []
        self.rejects('attempt ownership')

    def test_missing_http_admission_is_failure(self):
        self.s['httpAdmissions'] = []
        self.rejects('HTTP attempt coverage')

    def test_rejected_http_created_attempt_is_failure(self):
        self.s['httpAdmissions'][0]['status'] = 409
        self.rejects('rejected admission')

    def test_http_idempotency_binding_is_checked(self):
        self.s['group_purchase']['idempotency'][0]['payment_attempt_id'] = 'other'
        self.rejects('HTTP admission binding')

    def test_lost_response_resolved_by_committed_key_counts_as_admission(self):
        self.s['httpAdmissions'][0]['status'] = 'RESOLVED'
        self.assertEqual([], validate(self.s, self.f, self.a))

    def test_resolved_admission_still_requires_exact_key_binding(self):
        self.s['httpAdmissions'][0]['status'] = 'RESOLVED'
        self.s['group_purchase']['idempotency'][0]['participation_id'] = 'other'
        self.rejects('HTTP admission binding')

    def test_missing_kafka_original_is_failure(self):
        self.s['kafka']['gp.payment.commands.v1']['records'] = []
        self.rejects('Outbox Kafka coverage')

    def test_missing_inbox_row_is_failure(self):
        self.s['payment']['inbox_processed_messages'] = []
        self.rejects('Inbox coverage')

    def test_topic_recreation_is_failure(self):
        self.s['kafka']['gp.payment.commands.v1']['metadata']['topicId'] = 'new-topic'
        self.rejects('Kafka identity')

    def test_committed_past_durable_state_is_failure(self):
        self.s['kafka']['gp.payment.commands.v1']['committed']['0'] = 2
        self.rejects('committed durable bound')

    def test_held_source_cannot_be_committed_past(self):
        self.s['payment']['inbox_partition_states'][0].update(failure_offset=0, state='HALTED')
        self.rejects('held commit boundary')

    def test_physical_redelivery_is_distinct_from_business_duplicate(self):
        k = self.s['kafka']['gp.payment.commands.v1']
        k['records'].append(dict(k['records'][0], offset=1))
        k['ends']['0'] = k['committed']['0'] = 2
        self.s['payment']['inbox_partition_states'][0]['next_offset'] = 2
        self.assertEqual([], validate(self.s, self.f, self.a))

    def test_legacy_and_path_escape_run_names_rejected(self):
        for run in ('../017', 'UPPER', '', 'a/b', 'a' * 41):
            with self.assertRaises(ValueError):
                identity(run)
        self.assertEqual('group-purchase-020-a-test', identity('a-test'))

    def test_finishing_partial_run_requires_business_evidence(self):
        verification = Verification.__new__(Verification)
        verification.require = lambda: None
        verification.evidence = []
        with self.assertRaisesRegex(AssertionError, 'Cannot finish incomplete core scenario'):
            verification.finish_functional()

    def test_snapshot_reads_multiline_json_without_truncation(self):
        verification = Verification.__new__(Verification)
        verification.sql = lambda query, db: '{"rows": [{"id":1},\n {"id":2}]}\n'
        self.assertEqual({'rows': [{'id': 1}, {'id': 2}]}, verification.db_snapshot('db', {'rows': 'SELECT id FROM rows'}))


class BoundaryEvidenceTests(unittest.TestCase):
    def test_restart_history_compares_positions_and_bytes_independent_of_fetch_order(self):
        original=dict(t=dict(committed={'0':1,'1':1},records=[dict(partition=0,offset=0,value='a'),dict(partition=1,offset=0,value='b')]))
        after=copy.deepcopy(original);after['t']['records'].reverse()
        self.assertEqual(retained_kafka(original),retained_kafka(after))
        for changed in ('value','offset'):
            broken=copy.deepcopy(after);broken['t']['records'][0][changed]='different'
            self.assertNotEqual(retained_kafka(original),retained_kafka(broken))
        after['t']['records'].pop()
        self.assertNotEqual(retained_kafka(original),retained_kafka(after))
    def test_restart_preservation_excludes_only_the_saga_poll_clock(self):
        original=[dict(id='g',saga_next_at='before',paid_quantity=10,approval_deadline='fixed')]
        after=copy.deepcopy(original);after[0]['saga_next_at']='after'
        self.assertEqual(retained_rows('group_purchases',original),retained_rows('group_purchases',after))
        for field in ('paid_quantity','approval_deadline'):
            changed=copy.deepcopy(after);changed[0][field]='different'
            self.assertNotEqual(retained_rows('group_purchases',original),retained_rows('group_purchases',changed))
        self.assertNotEqual(retained_rows('purchase_rounds',original),retained_rows('purchase_rounds',after))

    def test_old_interrupted_execution_is_retained_but_cannot_complete(self):
        request=dict(executions=[dict(owner_token='old',outcome='INTERRUPTED',ended_at='t'),dict(owner_token='new',outcome='COMPLETED',ended_at='t')])
        Faults.current_execution_contract(request,'old','new')
        for invalid in (dict(owner_token='old',outcome='COMPLETED',ended_at='t'),dict(owner_token='old',outcome='INTERRUPTED',ended_at=None)):
            broken=copy.deepcopy(request);broken['executions'][0]=invalid
            with self.assertRaises(AssertionError): Faults.current_execution_contract(broken,'old','new')

    def controlled(self):
        record=dict(partition=0,offset=1,key=encoded(b'key'),value=encoded(b'{"broken":true}'))
        fixture=dict(controlledSources=[dict(topic='t',topicId='tid',**record,failureId='f',requestId='r',sourceSha256='sha')])
        owner=dict(failures=[dict(failure_id='f',source_key=record['key'],source_value=record['value'],recovery_state='UNRESOLVED')],
            source_dispositions=[dict(failure_id='f',disposition='TERMINATED',source_sha256='sha',request_id='r',topic_id='tid',partition=0,offset_value=1,
                evidence=json.dumps(dict(invalidConfirmed=True,noOmittedEffects=True)))],
            operation_requests=[dict(id='r',action='TERMINATE_SOURCE',status='COMPLETED',result_code='SOURCE_TERMINATED',safe_offset=2)])
        return record,fixture,owner

    def test_exact_terminated_invalid_source_is_separate_disposition(self):
        record,fixture,owner=self.controlled()
        self.assertTrue(controlled_source(record,'t',fixture,owner))
        self.assertFalse(controlled_source(record,'other',fixture,owner))

    def test_termination_cannot_hide_omitted_effects_or_uncommitted_request(self):
        record,fixture,owner=self.controlled()
        for key,value in [('status','RUNNING'),('safe_offset',3),('action','REPROCESS_SOURCE')]:
            broken=copy.deepcopy(owner); broken['operation_requests'][0][key]=value
            with self.assertRaises(AssertionError): controlled_source(record,'t',fixture,broken)
        owner['source_dispositions'][0]['evidence']=json.dumps(dict(invalidConfirmed=True,noOmittedEffects=False))
        with self.assertRaises(AssertionError): controlled_source(record,'t',fixture,owner)

    def test_saved_operation_without_phase_history_fails_reconciliation(self):
        s,f,a=healthy(); s['notification']['operation_requests']=[dict(id='r',status='COMPLETED',phase='COMPLETED')]
        self.assertTrue(any(e['ledger']=='operation phase audit' for e in validate(s,f,a)))

    def test_work_resumption_requires_its_own_phases_in_every_owner(self):
        for name in ('group_purchase','payment','notification'):
            s,f,a=healthy()
            s[name]['operation_requests']=[dict(id='r',action='RESUME_OUTBOX',status='COMPLETED',phase='COMPLETED')]
            s[name]['operation_audit']=[dict(request_id='r',event=e) for e in ('ACCEPTED','CLAIMED','COMPLETED')]
            self.assertEqual([],validate(s,f,a))
            s[name]['operation_audit'].pop()
            self.assertTrue(any(e['ledger']=='operation phase audit' for e in validate(s,f,a)))

    def test_nested_current_state_preserves_prior_bytes(self):
        with tempfile.TemporaryDirectory() as directory:
            v=Verification.__new__(Verification); v.output=Path(directory)
            v.save('b/state.json',dict(version=1))
            original=(v.output/'b/state.json').read_bytes()
            v.save('b/state.json',dict(version=2))
            files=list((v.output/'evidence-history/b/state.json').glob('*.json'))
            self.assertEqual([original],[p.read_bytes() for p in files])

    def test_dlt_alone_never_authorizes_source_skip(self):
        record=dict(partition=0,offset=1,key=encoded(b'key'),value=encoded(b'{"broken":true}'))
        fixture=dict(controlledSources=[dict(topic='t',**record,failureId='f')])
        with self.assertRaisesRegex(AssertionError,'Missing retained failure/disposition'):
            controlled_source(record,'t',fixture,dict(failures=[dict(failure_id='f',dlt_state='DLT_STORED')]))

    def test_unregistered_invalid_source_fails_full_reconciliation(self):
        s,f,a=healthy()
        s['kafka']['gp.notification.requests.v1']['records'].append(dict(partition=2,offset=0,key=encoded(b'k'),value=encoded(b'{"broken":true}')))
        self.assertTrue(any(e['ledger']=='Kafka producer ownership' for e in validate(s,f,a)))

    def test_controlled_exception_cannot_cover_valid_business_source(self):
        record=dict(partition=0,offset=1,key=encoded(b'key'),value=encoded(b'{"messageId":"real"}'))
        with self.assertRaisesRegex(AssertionError,'Only the deliberately invalid'):
            controlled_source(record,'t',dict(controlledSources=[dict(topic='t',**record)]),{})

    def test_controlled_exception_requires_original_bytes(self):
        record=dict(partition=0,offset=1,key=encoded(b'key'),value=encoded(b'{"broken":true}'))
        f=dict(controlledSources=[dict(topic='t',**record)])
        record['key']=encoded(b'changed')
        with self.assertRaisesRegex(AssertionError,'bytes changed'):
            controlled_source(record,'t',f,{})

    def test_current_resume_evidence_keeps_previous_exact_bytes(self):
        with tempfile.TemporaryDirectory() as directory:
            v = Verification.__new__(Verification)
            v.output = Path(directory)
            original = b'{"version":1,\n "raw":"preserved"}\n'
            (v.output / 'resume-audit.json').write_bytes(original)
            v.save('resume-audit.json', dict(version=2))
            archived = list((v.output / 'evidence-history/resume-audit.json').glob('*.json'))
            self.assertEqual(1, len(archived))
            self.assertEqual(original, archived[0].read_bytes())
            self.assertEqual({'version': 2}, v.read('resume-audit.json'))

    def test_completed_reuse_is_not_blocked_by_a_later_failed_case(self):
        faults = Faults.__new__(Faults)
        class Cases:
            def read(self, name):
                return {'state': 'PASS'} if name == 'b/B1/case.json' else {'state': 'FAILED'}
        faults.v = Cases()
        faults.accounts = lambda: None
        faults.run('B1', retry_failed=True)

    def test_audit_cannot_complete_missing_scenarios(self):
        faults = Faults.__new__(Faults)
        class MissingCases:
            def read(self, name):
                return None
        faults.v = MissingCases()
        with self.assertRaisesRegex(AssertionError, 'B1..B7 must have completed'):
            faults.review()

    def outbox(self, point='before-send'):
        marker = dict(point=point, target='a', messageId='m', sequence=1, partition=0, offset=9)
        row = dict(message_id='m', sequence=1, status='IN_FLIGHT')
        records = [dict(partition=0, offset=9, value=encoded(b'{"messageId":"m"}'))]
        return marker, row, records

    def test_pre_send_requires_no_physical_original(self):
        m, row, records = self.outbox()
        boundary_contract('before-send', m, row, [])
        with self.assertRaises(AssertionError):
            boundary_contract('before-send', m, row, records)

    def test_ack_requires_exact_durable_position(self):
        m, row, records = self.outbox('after-ack')
        boundary_contract('after-ack', m, row, records)
        for invalid in ([], [dict(records[0], offset=10)]):
            with self.assertRaises(AssertionError):
                boundary_contract('after-ack', m, row, invalid)

    def test_already_published_is_not_ack_before_completion(self):
        m, row, records = self.outbox('after-ack')
        row['status'] = 'PUBLISHED'
        with self.assertRaises(AssertionError):
            boundary_contract('after-ack', m, row, records)

    def test_inbox_marker_requires_committed_db_and_uncommitted_kafka(self):
        m = dict(point='after-inbox', target='a', partition=0, offset=9)
        k, rows, states = dict(committed={'0': 9}), [dict(partition=0, offset_value=9)], [dict(partition=0, next_offset=10)]
        boundary_contract('after-inbox', m, kafka=k, inbox=rows, states=states)
        for changed in (dict(kafka=dict(committed={'0': 10}), inbox=rows, states=states),
                        dict(kafka=k, inbox=[], states=states),
                        dict(kafka=k, inbox=rows, states=[dict(partition=0, next_offset=9)])):
            with self.assertRaises(AssertionError):
                boundary_contract('after-inbox', m, **changed)


class LoadJudgementTests(unittest.TestCase):
    def rows(self, n, warm, **changes):
        rows = [dict(s=i, c='warmup' if i < warm else 'measure', st=202, a='a' + str(i), ok=True, ms=100.0) for i in range(n)]
        for i, change in changes.items():
            rows[int(i[1:])].update(change)
        return rows

    def test_cell_plans_match_agreed_matrix_and_never_exhaust(self):
        expected = {'dist-2': 840, 'conc-2': 840, 'dist-5': 2100, 'conc-5': 2100, 'dist-10': 4200, 'conc-10': 4200}
        for cell, requests in expected.items():
            p = load.plan(cell)
            self.assertEqual(requests, p['requests'])
            self.assertEqual(p['rate'] * 120, p['warmCount'])
            self.assertEqual(p['purchases'] * p['base'], {2: 1000, 5: 2400, 10: 4800}[p['rate']])
            self.assertEqual(p['purchases'], 20 if cell.startswith('dist') else 1)

    def test_improved_cells_repeat_the_same_conditions(self):
        for cell in load.ORDER:
            self.assertEqual(load.plan(cell), load.plan('i-' + cell))
        self.assertEqual('MET', load.evaluate('i-dist-2', load.admission_verdict(self.rows(10, 4), 4, 10),
                         load.error_summary(self.rows(10, 4)), dict(p95=1.0, unfinished=0), 0, 0)['verdict'])

    def test_distributed_assignment_is_round_robin_with_distinct_slots(self):
        pairs = load.assign('dist-2', ['g%d' % i for i in range(20)])
        self.assertEqual((0, 0), pairs[0]); self.assertEqual((19, 0), pairs[19]); self.assertEqual((0, 1), pairs[20])
        self.assertEqual(len(pairs), len(set(pairs)))
        self.assertTrue(all(slot < load.target(50) for _, slot in pairs))

    def test_initial_target_is_ceil_of_120_percent(self):
        self.assertEqual([60, 144, 288, 1200, 2880, 5760, 12, 14], [load.target(b) for b in (50, 120, 240, 1000, 2400, 4800, 10, 11)])

    def test_generator_detects_duplicate_missing_and_exhausted_sequences(self):
        ok = load.admission_verdict(self.rows(10, 4), 4, 10)
        self.assertEqual((0, 0, 0), (ok['duplicates'], ok['missingCount'], ok['exhausted']))
        broken = self.rows(10, 4)
        broken[9] = dict(broken[9], s=8)
        broken.append(dict(s=3, c='warmup', exhausted=True))
        v = load.admission_verdict(broken, 4, 10)
        self.assertEqual((1, 1, 1), (v['duplicates'], v['missingCount'], v['exhausted']))
        self.assertEqual([9], v['missing'])

    def test_unsent_boundary_iterations_are_not_exhaustion(self):
        rows = self.rows(10, 4) + [dict(s=4, c='warmup', beyond=True), dict(s=10, c='measure', beyond=True)]
        v = load.admission_verdict(rows, 4, 10)
        self.assertEqual((0, 2, 10, 4, 6), (v['exhausted'], v['beyondPlanUnsent'], v['issued'], v['warmup'], v['measure']))
        err = load.error_summary(rows)
        self.assertEqual('MET', load.evaluate('dist-2', v, err, dict(p95=1.0, unfinished=0), 0, 0)['verdict'])

    def test_unexpected_errors_exclude_warmup_and_classify_failures(self):
        rows = self.rows(10, 4, s0=dict(st=0, a=None, ok=False), s5=dict(st=0, a=None, ok=False),
                         s6=dict(st=503, a=None, ok=False), s7=dict(st=409, a=None, ok=False, code='PAYMENT_IN_PROGRESS'),
                         s8=dict(ok=False))
        e = load.error_summary(rows)
        self.assertEqual(6, e['measured'])
        self.assertEqual(4, e['unexpected'])
        self.assertEqual({'timeout/network': 1, '5xx': 1, '4xx PAYMENT_IN_PROGRESS': 1, 'contract': 1}, e['kinds'])

    def test_base_cell_goals_and_invalid_load_are_never_reported_as_met(self):
        gen = load.admission_verdict(self.rows(10, 4), 4, 10)
        err = load.error_summary(self.rows(10, 4))
        done = dict(p95=60.0, unfinished=0)
        self.assertEqual('MET', load.evaluate('dist-2', gen, err, done, 0, 0)['verdict'])
        self.assertEqual('NOT_MET', load.evaluate('dist-2', gen, err, dict(p95=121.0, unfinished=0), 0, 0)['verdict'])
        self.assertEqual('NOT_MET', load.evaluate('dist-2', gen, err, dict(p95=10.0, unfinished=1), 0, 0)['verdict'])
        self.assertEqual('NOT_MET', load.evaluate('dist-2', gen, err, done, 1, 0)['verdict'])
        self.assertEqual('INVALID_LOAD', load.evaluate('dist-2', gen, err, done, 0, 3)['verdict'])
        self.assertEqual('INVARIANTS_HELD', load.evaluate('conc-10', gen, err, dict(p95=900.0, unfinished=0), 0, 0)['verdict'])
        self.assertEqual('INVARIANT_OR_DRAIN_FAILURE', load.evaluate('conc-10', gen, err, done, 2, 0)['verdict'])

    def test_percentile_uses_nearest_rank(self):
        values = list(range(1, 101))
        self.assertEqual((50, 95, 99), (load.percentile(values, 50), load.percentile(values, 95), load.percentile(values, 99)))
        self.assertIsNone(load.percentile([], 95))

    def test_ledger_parser_reads_only_json_lines(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / 'ledger.jsonl'
            path.write_text('noise\n{"s":1}\n\n{"s":2}\n', encoding='utf-8')
            self.assertEqual([1, 2], [r['s'] for r in load.ledger_lines(path)])
            self.assertEqual([], load.ledger_lines(Path(d) / 'missing'))


if __name__ == '__main__':
    unittest.main()
