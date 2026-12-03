"""Read-only snapshot contract. Errors identify the ledger and the offending ID."""
import base64
import hashlib
import json
import struct

TOPICS = {
    'gp.payment.commands.v1': ('group_purchase', 'payment', 'payment-commands-v1', 'payment-command-handler-v1'),
    'gp.payment.results.v1': ('payment', 'group_purchase', 'group-purchase-service.payment-results.v1', 'purchase-payment-result-handler'),
    'gp.notification.requests.v1': ('group_purchase', 'notification', 'notification-service.requests.v1', 'notification-request-handler'),
}


def inbox_fingerprint(record):
    parts = [base64.b64decode(record[k]) for k in ('key', 'value')]
    return hashlib.sha256(b''.join(struct.pack('>i', len(p)) + p for p in parts)).hexdigest()


def controlled_source(record, topic, fixture, owner):
    """Only an exact retained, deliberately invalid source with a durable disposition.

    DLT storage alone never grants this exception. It is not a processed Inbox message.
    """
    matches = [r for r in fixture.get('controlledSources', []) if r['topic'] == topic
               and (r['partition'], r['offset']) == (record['partition'], record['offset'])]
    if not matches:
        return False
    assert len(matches) == 1
    r = matches[0]
    assert r['value'] == record['value'] and r['key'] == record['key'], 'Controlled source bytes changed'
    assert base64.b64decode(r['value']) == b'{"broken":true}', 'Only the deliberately invalid fixture can be terminated'
    failures = [f for f in owner.get('failures', []) if f['failure_id'] == r['failureId']]
    dispositions = [d for d in owner.get('source_dispositions', []) if d['failure_id'] == r['failureId']]
    assert len(failures) == len(dispositions) == 1, 'Missing retained failure/disposition'
    f, d = failures[0], dispositions[0]
    assert f['source_key'] == r['key'] and f['source_value'] == r['value']
    assert f['recovery_state'] == 'UNRESOLVED' and d['disposition'] == 'TERMINATED'
    assert d['source_sha256'] == r['sourceSha256'] and d['request_id'] == r['requestId']
    assert (d['topic_id'], d['partition'], d['offset_value']) == (r['topicId'], r['partition'], r['offset'])
    request = next(q for q in owner.get('operation_requests', []) if q['id'] == r['requestId'])
    assert request['action'] == 'TERMINATE_SOURCE' and request['status'] == 'COMPLETED'
    assert request['result_code'] == 'SOURCE_TERMINATED' and request['safe_offset'] == r['offset'] + 1
    evidence = json.loads(d['evidence'])
    assert evidence['invalidConfirmed'] and evidence['noOmittedEffects']
    return True


def validate(s, fixture, activation, final=True):
    errors = []

    def check(ok, ledger, ident, expected, actual):
        if not ok:
            errors.append(dict(ledger=ledger, id=str(ident), expected=expected, actual=actual,
                               observedAt=s['observedAt']))

    def index(rows, key, ledger):
        result = {r[key]: r for r in rows}
        check(len(result) == len(rows), ledger, 'duplicates', len(rows), len(result))
        return result

    gp, pay, notif = (s[n] for n in ('group_purchase', 'payment', 'notification'))
    if final:
        for owner in (gp,pay,notif):
            for request in owner.get('operation_requests', []):
                check(request['status']=='COMPLETED' and request['phase']=='COMPLETED', 'unfinished operation', request['id'],
                      'COMPLETED durable request and phase', request)
                events={e['event'] for e in owner.get('operation_audit',[]) if e['request_id']==request['id']}
                required={'ACCEPTED','CLAIMED','COMPLETED'}
                if request.get('action','REPROCESS_SOURCE') in ('REPROCESS_SOURCE','TERMINATE_SOURCE'):
                    required|={'DB_APPLIED','OFFSET_CONFIRMED','RESUMED'}
                check(required<=events,'operation phase audit',request['id'],sorted(required),sorted(events))
            for execution in owner.get('operation_executions',[]):
                check(execution['ended_at'] is not None, 'unfinished operation execution',execution['id'],'closed execution',execution)
    purchases = index(gp['group_purchases'], 'id', 'purchases')
    attempts = index(gp['saga_payment_attempts'], 'id', 'saga attempts')
    refunds = index(gp['saga_refunds'], 'id', 'saga refunds')
    payments = index(pay['payment_attempts'], 'payment_attempt_id', 'payment attempts')
    payment_refunds = index(pay['payment_refunds'], 'refund_id', 'payment refunds')
    if final:
        for name, key, actual in [('purchases', 'purchases', purchases), ('attempts', 'attempts', attempts)]:
            wanted = set(fixture.get(key, []))
            check(len(wanted) == len(fixture.get(key, [])), 'fixture duplicates', name, len(wanted), len(fixture.get(key, [])))
            check(bool(wanted), 'fixture', name, 'nonempty target', sorted(wanted))
            check(wanted == set(actual), 'fixture', name, sorted(wanted), sorted(actual))
        check(len(attempts) >= fixture.get('minimumAttempts', 1), 'fixture', 'minimumAttempts',
              fixture.get('minimumAttempts', 1), len(attempts))
        check(fixture.get('complete') is True, 'fixture', 'functional', True, fixture.get('complete'))
    parts = gp['participations']
    by_part = index(parts, 'id', 'participations')
    if final:
        idempotency = {(r['buyer_id'], r['idempotency_key']): r for r in gp['idempotency']}
        admitted = set()
        for request in s['httpAdmissions']:
            ident = request['attempt']
            stored = idempotency.get((request['buyer'], request['key']))
            # RESOLVED: the HTTP response was lost, but the committed idempotency row proves admission.
            if request['status'] in (202, 'RESOLVED'):
                admitted.add(ident)
                check(ident in attempts and stored is not None and stored['payment_attempt_id'] == ident and
                      stored['participation_id'] == request['participation'], 'HTTP admission binding', request['key'], request, stored)
            else:
                check(stored is None, 'rejected admission', request['key'], 'no committed idempotency/attempt', stored)
        check(admitted == set(attempts), 'HTTP attempt coverage', 'all', sorted(attempts), sorted(admitted))
    for ident, g in purchases.items():
        paid = sum(p['quantity'] for p in parts if p['group_purchase_id'] == ident and p['status'] in ('PAID', 'CONFIRMED'))
        held = sum(a['quantity'] for a in attempts.values() if a['group_purchase_id'] == ident and a['reservation'] == 'HELD')
        check(0 <= g['paid_quantity'] + g['reserved_quantity'] <= g['base_quantity'], 'quantity capacity', ident,
              [0, g['base_quantity']], g['paid_quantity'] + g['reserved_quantity'])
        check([paid, held] == [g['paid_quantity'], g['reserved_quantity']], 'quantity details', ident,
              [paid, held], [g['paid_quantity'], g['reserved_quantity']])
    if final:
        check(set(attempts) == set(payments), 'attempt ownership', 'all', sorted(attempts), sorted(payments))
        check(set(refunds) == set(payment_refunds), 'refund ownership', 'all', sorted(refunds), sorted(payment_refunds))
    for ident, a in attempts.items():
        part, purchase = by_part.get(a['participation_id']), purchases.get(a['group_purchase_id'])
        check(part is not None and purchase is not None and part['group_purchase_id'] == a['group_purchase_id'] and
              part['quantity'] == a['quantity'] and a['amount'] == a['quantity'] * purchase['unit_price'] and a['currency'] == 'KRW',
              'attempt purchase facts', ident, dict(participation=part, purchase=purchase), a)
        if ident in payments:
            fields = ('group_purchase_id', 'participation_id', 'amount', 'currency', 'result', 'pg_operation_id')
            check(all(a[k] == payments[ident][k] for k in fields), 'payment facts', ident,
                  {k: a[k] for k in fields}, {k: payments[ident][k] for k in fields})
        if final:
            check(a['progress'] == 'APPLIED' and a['reservation'] != 'HELD' and a.get('result_applied_at'),
                  'unfinished attempt', ident, 'APPLIED with time and released/converted', a)
    expected_pg = {}
    for a in attempts.values():
        if a['result'] == 'APPROVED':
            expected_pg[('APPROVAL', a['id'])] = (a['amount'], a['currency'], a['pg_operation_id'], None)
    for ident, r in refunds.items():
        original = attempts.get(r['payment_attempt_id'], {})
        check(r['amount'] == original.get('amount') and r['currency'] == original.get('currency') and
              r['approval_operation_id'] == original.get('pg_operation_id'),
              'refund original approval', ident, original, r)
        if final:
            check(r['progress'] == 'REFUNDED', 'unfinished refund', ident, 'REFUNDED', r['progress'])
        if r['progress'] == 'REFUNDED':
            expected_pg[('REFUND', ident)] = (r['amount'], r['currency'], r['pg_operation_id'], r['approval_operation_id'])
        p = payment_refunds.get(ident, {})
        check(all(r[k] == p.get(k) for k in ('payment_attempt_id', 'amount', 'currency', 'pg_operation_id')),
              'refund facts', ident, r, p)
        if final:
            check(p.get('result') == 'REFUNDED', 'payment refund terminal', ident, 'REFUNDED', p.get('result'))
    operations = index(s['pg']['operations'], 'operation_id', 'PG operations')
    ledger = index(s['pg']['ledger'], 'operation_id', 'PG ledger')
    actual_pg = {}
    for op in operations.values():
        check(op['payment_attempt_id'] in attempts, 'PG ownership', op['operation_id'], 'owned attempt', op['payment_attempt_id'])
        expected_key = ('approval:' if op['kind'] == 'APPROVAL' else 'refund:') + op['business_id']
        check(op['idempotency_key'] == expected_key, 'PG idempotency key', op['operation_id'], expected_key, op['idempotency_key'])
        if op['status'] == 'SUCCEEDED':
            key = (op['kind'], op['business_id'])
            check(key not in actual_pg, 'PG duplicate business', key, 'one transaction', op)
            actual_pg[key] = (op['amount'], op['currency'], op['operation_id'], op['approval_operation_id'])
        if final:
            check(op['status'] in ('SUCCEEDED', 'DECLINED'), 'PG unfinished', op['operation_id'], 'terminal', op['status'])
    check(expected_pg == actual_pg, 'PG expected transactions', 'all', sorted(map(str, expected_pg.items())), sorted(map(str, actual_pg.items())))
    successful = {o['operation_id'] for o in operations.values() if o['status'] == 'SUCCEEDED'}
    check(set(ledger) == successful, 'PG ledger coverage', 'all', sorted(successful), sorted(ledger))
    for ident, row in ledger.items():
        op = operations.get(ident, {})
        check((row['amount'], row['kind']) == (op.get('amount'), op.get('kind')), 'PG ledger facts', ident, op, row)

    produced = index(gp['saga_notifications'], 'id', 'produced notifications')
    internal = index(notif['deliveries'], 'id', 'internal notifications')
    external = index(s['receipts'], 'notification_id', 'SQLite receipts')
    if final:
        check(len(produced) >= fixture.get('minimumNotifications', 1), 'notification minimum', 'all',
              fixture.get('minimumNotifications', 1), len(produced))
        check(set(produced) == set(internal) == set(external), 'notification coverage', 'all',
              sorted(produced), dict(internal=sorted(internal), external=sorted(external)))
    for ident in set(internal) & set(external):
        n, receipt = internal[ident], external[ident]
        raw = base64.b64decode(n['request'])
        request = json.loads(raw)
        check(hashlib.sha256(raw).hexdigest() == receipt['fingerprint'], 'notification fingerprint', ident,
              hashlib.sha256(raw).hexdigest(), receipt['fingerprint'])
        check(n['state'] == receipt['state'] and n['state'] in ('ACCEPTED', 'EXPIRED') and
              json.loads(n['receipt']) == json.loads(receipt['receipt']), 'notification receipt', ident, n, receipt)
        check(request['notificationType'] == n['notification_type'], 'notification type', ident, n['notification_type'], request['notificationType'])
        producer = produced.get(ident)
        check(producer is not None and all(producer[k] == request[field] for k, field in (
            ('round_id', 'roundId'), ('participation_id', 'participationId'), ('notification_type', 'notificationType'))),
            'notification producer facts', ident, producer, request)
        accepted = json.loads(receipt['receipt'])
        fields = ('notificationId', 'groupPurchaseId', 'roundId', 'participationId', 'buyerId', 'notificationType', 'channel')
        check(all(request[k] == accepted.get(k) for k in fields) and receipt['channel'] == request['channel'],
              'notification receipt links', ident, {k: request[k] for k in fields}, accepted)
        deadline = request.get('approvalDeadline')
        if request['notificationType'] == 'PAYMENT_OPENED' and deadline:
            from datetime import datetime
            decided = datetime.fromisoformat(accepted['decidedAt'].replace('Z', '+00:00'))
            due = datetime.fromisoformat(deadline.replace('Z', '+00:00'))
            check((decided < due) == (accepted['state'] == 'ACCEPTED'), 'notification deadline', ident, deadline, accepted)

    for topic, (source, target, group, role) in TOPICS.items():
        out = {r['message_id']: r for r in s[source]['outbox_messages'] if r['topic'] == topic}
        records = s['kafka'][topic]['records']
        meta = s['kafka'][topic]['metadata']
        check(meta['topicId'] == activation['topics'][topic]['topicId'] and meta['partitions'] == 3,
              'Kafka identity', topic, activation['topics'][topic], meta)
        by_id, by_position = {}, {}
        for record in records:
            try:
                if controlled_source(record, topic, fixture, s[target]):
                    continue
            except (AssertionError, KeyError, StopIteration, ValueError) as error:
                check(False, 'controlled source disposition', topic, 'exact invalid source and completed justified termination', str(error))
                continue
            try:
                message = json.loads(base64.b64decode(record['value']))
                ident = message['messageId']
            except (KeyError, ValueError, TypeError):
                check(False, 'Kafka producer ownership', topic + ':' + str((record['partition'],record['offset'])),
                      'owned producer or exact controlled terminated source', record)
                continue
            by_id.setdefault(ident, []).append(record)
            by_position[(record['partition'], record['offset'])] = (ident, record)
            original = out.get(ident)
            check(original is not None, 'Kafka producer ownership', ident, 'owned Outbox', dict(topic=topic, **record))
            if original:
                check(base64.b64decode(record['value']) == base64.b64decode(original['envelope']) and
                      base64.b64decode(record['key']).decode() == original['message_key'],
                      'Kafka original bytes/key', ident, original, record)
                check(message['messageType'] == original['message_type'] and message.get('sequence') == original['sequence'] and
                      message['context']['groupPurchaseId'] == original['group_purchase_id'] and
                      message['context'].get('paymentAttemptId') == original['payment_attempt_id'],
                      'Outbox envelope facts', ident, original, message)
        if final:
            check(set(out) == set(by_id), 'Outbox Kafka coverage', topic, sorted(out), sorted(by_id))
        inbox = index([r for r in s[target]['inbox_processed_messages'] if r['consumer_role'] == role], 'message_id', 'Inbox ' + role)
        if final:
            check(set(inbox) == set(out), 'Inbox coverage', topic, sorted(out), sorted(inbox))
        for ident, row in out.items():
            if final:
                check(row['status'] == 'PUBLISHED' and (row['kafka_partition'], row['kafka_offset']) in by_position and
                      by_position.get((row['kafka_partition'], row['kafka_offset']), (None,))[0] == ident,
                      'Outbox ack position', ident, 'PUBLISHED at original position', row)
        for ident, row in inbox.items():
            record = by_position.get((row['partition'], row['offset_value']))
            check(row['topic_id'] == meta['topicId'] and record is not None and record[0] == ident,
                  'Inbox original position', ident, dict(topic=topic, topicId=meta['topicId']), row)
            if record:
                check(row['fingerprint'] == inbox_fingerprint(record[1]),
                      'Inbox fingerprint', ident, 'original bytes SHA256', row['fingerprint'])
        states = [r for r in s[target]['inbox_partition_states'] if r['consumer_group'] == group]
        check(len(states) == 3, 'partition ownership', group, 3, len(states))
        for state in states:
            p = str(state['partition'])
            committed = s['kafka'][topic]['committed'].get(p)
            end = s['kafka'][topic]['ends'][p]
            check(state['topic_id'] == meta['topicId'], 'partition topic identity', group + ':' + p, meta['topicId'], state['topic_id'])
            check(committed is not None and committed <= state['next_offset'] <= end,
                  'committed durable bound', group + ':' + p, [committed, end], state['next_offset'])
            if state['failure_offset'] is not None:
                check(committed is not None and committed <= state['failure_offset'], 'held commit boundary', group + ':' + p,
                      state['failure_offset'], committed)
            if final:
                check(state['state'] == 'ACTIVE' and committed == end and state['next_offset'] == end,
                      'partition drained', group + ':' + p, end, dict(committed=committed, state=state))
    if final:
        for name in ('group_purchase', 'payment', 'notification'):
            check(not s[name]['unfinished'], 'unfinished work', name, [], s[name]['unfinished'])
    return errors
