"""020 C: fixed-arrival k6 cells on product defaults, observation, drain, reconciliation and verdict.

Each cell uses new purchases, participations and idempotency keys. Nothing here changes product
settings. Every admitted attempt joins the run's HTTP admission ledger so the integrated contract
keeps covering A, B and C together.
"""
import concurrent.futures
import copy
import gzip
import json
import math
import socket
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from datetime import datetime, timezone
from pathlib import Path

from .reconcile import TOPICS, validate
from .runtime import ROOT, digest, host_resources, now, saga

BUYERS = 120
UNIT_PRICE = 1000
WARMUP_S, MEASURE_S = 120, 300
K6_IMAGE = 'grafana/k6:2.3.0'
CELLS = {
    'pre': dict(rate=10, purchases=1, base=400, warmup=10, measure=20),
    'dist-2': dict(rate=2, purchases=20, base=50), 'conc-2': dict(rate=2, purchases=1, base=1000),
    'dist-5': dict(rate=5, purchases=20, base=120), 'conc-5': dict(rate=5, purchases=1, base=2400),
    'dist-10': dict(rate=10, purchases=20, base=240), 'conc-10': dict(rate=10, purchases=1, base=4800),
}
ORDER = ('dist-2', 'conc-2', 'dist-5', 'conc-5', 'dist-10', 'conc-10')
# Session 5: the same six conditions after a product change, as new cells beside the preserved baseline.
IMPROVED = tuple('i-' + c for c in ORDER)
CELLS.update({'i-' + c: dict(CELLS[c]) for c in ORDER})
PHASES = ('PREPARING', 'PREPARED', 'LOADING', 'LOADED', 'INGESTED', 'DRAINED', 'PASS')
IMMUTABLE = {'quantity capacity', 'fixture duplicates', 'PG duplicate business', 'SQLite receipts',
             'internal notifications', 'notification fingerprint', 'Kafka original bytes/key',
             'Kafka identity', 'Inbox fingerprint', 'PG ledger facts'}


def target(base):
    """Product rule: initial recruitment target is ceil(1.2 * base)."""
    return (base * 6 + 4) // 5


def plan(cell):
    spec = CELLS[cell]
    warm, measure = spec.get('warmup', WARMUP_S), spec.get('measure', MEASURE_S)
    requests = spec['rate'] * (warm + measure)
    per_purchase = target(spec['base'])
    assert spec['purchases'] * per_purchase >= requests, 'Fixture would be exhausted'
    assert math.ceil(requests / spec['purchases']) <= spec['base'], 'Load would exhaust purchase capacity'
    assert math.ceil(per_purchase / BUYERS) <= spec['base'] // 10, 'Buyer 10% limit would reject participation'
    return dict(spec, warmup=warm, measure=measure, warmCount=spec['rate'] * warm, requests=requests,
                participationsPerPurchase=per_purchase)


def assign(cell, purchases):
    """Sequence -> (purchase index, slot). Distributed: round-robin across purchases."""
    p = plan(cell)
    n = len(purchases)
    return [(i % n, i // n) for i in range(p['requests'])]


def percentile(values, q):
    if not values:
        return None
    ordered = sorted(values)
    rank = max(0, math.ceil(q / 100 * len(ordered)) - 1)
    return ordered[rank]


def distribution(values):
    return dict(count=len(values), p50=percentile(values, 50), p95=percentile(values, 95),
                p99=percentile(values, 99), max=max(values) if values else None)


def ledger_lines(path):
    if not path.exists():
        return []
    rows = []
    for line in path.read_text(encoding='utf-8').splitlines():
        line = line.strip()
        if line.startswith('{'):
            rows.append(json.loads(line))
    return rows


def admission_verdict(rows, warm_count, requests):
    """Pure generator-side validity: every planned sequence issued exactly once, no exhaustion."""
    # Unsent iterations past a cohort's planned bound are k6 boundary starts, not data exhaustion.
    unsent = [r for r in rows if r.get('exhausted') or r.get('beyond')]
    bound = lambda r: warm_count if r.get('c') == 'warmup' else requests
    seen = [r['s'] for r in rows if r not in unsent]
    return dict(planned=requests, issued=len(seen), unique=len(set(seen)),
                duplicates=len(seen) - len(set(seen)), missing=sorted(set(range(requests)) - set(seen))[:20],
                missingCount=len(set(range(requests)) - set(seen)),
                exhausted=sum(1 for r in unsent if r['s'] < bound(r)),
                beyondPlanUnsent=sum(1 for r in unsent if r['s'] >= bound(r)),
                warmup=sum(1 for r in rows if r.get('c') == 'warmup' and r not in unsent),
                measure=sum(1 for r in rows if r.get('c') == 'measure' and r not in unsent),
                warmCount=warm_count)


def error_summary(rows):
    measure = [r for r in rows if r.get('c') == 'measure' and 'st' in r]
    unexpected = [r for r in measure if not (r['st'] == 202 and r['ok'])]
    kinds = {}
    for r in unexpected:
        key = 'timeout/network' if r['st'] == 0 else ('5xx' if r['st'] >= 500 else
              ('4xx ' + str(r.get('code')) if r['st'] >= 400 else ('contract' if r['st'] == 202 else str(r['st']))))
        kinds[key] = kinds.get(key, 0) + 1
    return dict(measured=len(measure), unexpected=len(unexpected),
                rate=(len(unexpected) / len(measure)) if measure else None, kinds=kinds,
                latencyMs=distribution([r['ms'] for r in measure]))


def evaluate(cell, generator, errors, completion, invariants, dropped):
    """Base 2 RPS cells carry the agreed goals; increased cells must keep validity and invariants."""
    validity = (generator['duplicates'] == 0 and generator['missingCount'] == 0 and generator['exhausted'] == 0
                and generator['issued'] == generator['planned'] and dropped == 0)
    goals = dict(admissionP95Below500=errors['latencyMs']['p95'] is not None and errors['latencyMs']['p95'] < 500,
                 unexpectedBelow1Percent=errors['rate'] is not None and errors['rate'] < 0.01,
                 completionP95AtMost120s=completion['p95'] is not None and completion['p95'] <= 120
                 and completion['unfinished'] == 0,
                 invariantsZero=invariants == 0)
    base = CELLS[cell]['rate'] == 2
    return dict(validLoad=validity, goals=goals, baseCell=base,
                verdict=('INVALID_LOAD' if not validity else
                         ('MET' if all(goals.values()) else 'NOT_MET') if base else
                         ('INVARIANTS_HELD' if invariants == 0 and completion['unfinished'] == 0 else 'INVARIANT_OR_DRAIN_FAILURE')))


class LoadSession(saga.Session):
    def cookie_header(self):
        jar = next(h for h in self.opener.handlers if isinstance(h, urllib.request.HTTPCookieProcessor)).cookiejar
        return '; '.join(c.name + '=' + c.value for c in jar)


class Load:
    def __init__(self, v):
        self.v = v
        self.root = v.output / 'c'
        self.root.mkdir(parents=True, exist_ok=True)
        self.lock = threading.Lock()
        self.stop_observing = threading.Event()

    # ---------- persistence ----------
    def path(self, cell, name):
        return 'c/' + cell + '/' + name

    def case(self, cell):
        return self.v.read(self.path(cell, 'case.json'), {})

    def journal(self, cell, **fields):
        case = self.case(cell)
        case.update(fields, updatedAt=now())
        self.v.save(self.path(cell, 'case.json'), case)
        return case

    # ---------- accounts and sessions ----------
    def accounts(self):
        path = 'c/accounts.local.json'
        accounts = self.v.read(path, [])
        missing = [i for i in range(len(accounts), BUYERS + 1)]

        def prepare(i):
            login, password = 'c020_' + uuid.uuid4().hex[:20], uuid.uuid4().hex + 'aA7!'
            saga.member.prepare(login, password, roles='SELLER' if i == BUYERS else 'BUYER')
            return i, dict(login=login, password=password)
        started = time.monotonic()
        with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
            for i, account in pool.map(prepare, missing):
                with self.lock:
                    accounts.append(account)
                    self.v.save(path, accounts)  # Git-excluded local secrets; never printed or passed as args
        if missing:
            self.v.save('c/accounts-cost.json', dict(at=now(), created=len(missing), seconds=time.monotonic() - started))
        assert len(accounts) == BUYERS + 1
        return accounts

    def login_all(self, accounts):
        def login(account):
            for _ in range(3):
                try:
                    return LoadSession(20000).login(account['login'], account['password'])
                except (OSError, AssertionError):
                    time.sleep(2)
            raise AssertionError('Login failed for prepared account')
        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
            sessions = list(pool.map(login, accounts))
        return sessions[:BUYERS], sessions[BUYERS]

    # ---------- fixture ----------
    def call(self, session, path, method='POST', body=None, key=None):
        key = key or uuid.uuid4().hex
        for attempt in range(4):
            try:
                response = session.call(path, method, body, key)
                if response[0] not in (502, 503, 504):
                    return response
                # A gateway 5xx does not prove the write failed (020 C: 504 after a committed round opening).
                self.v.save('c/fixture-retries/' + uuid.uuid4().hex[:12] + '.json',
                            dict(at=now(), status=response[0], code=(response[2] or {}).get('code'), route=path.split('/')[-1], attempt=attempt))
            except (socket.timeout, TimeoutError, urllib.error.URLError, ConnectionError):
                pass
            # Same idempotency key: a lost response can only return the committed original.
            time.sleep(2 + attempt * 3)
        raise AssertionError('Fixture API kept failing: ' + path.split('/')[2])

    def prepare(self, cell):
        p = plan(cell)
        accounts = self.accounts()
        buyers, seller = self.login_all(accounts)
        started = time.monotonic()
        self.journal(cell, state='PREPARING', startedAt=now(), plan=p)
        purchases = []
        for j in range(p['purchases']):
            status, _, created = self.call(seller, '/api/group-purchases', body=dict(
                productName='020 C ' + cell + ' #' + str(j), productDescription='020 load fixture',
                unitPrice=UNIT_PRICE, baseQuantity=p['base'], finalDeadline='2090-01-01T00:00:00Z'))
            assert status == 201, ('create purchase', status)
            assert self.call(seller, '/api/group-purchases/' + created['id'] + '/publish', body={'draftVersion': 1})[0] == 200
            purchases.append(created['id'])
        self.journal(cell, purchases=purchases)
        self.v.fixture['purchases'].extend(purchases)
        self.v.save('fixture.json', self.v.fixture)
        per = p['participationsPerPurchase']
        jobs = [(j, k, (j * per + k) % BUYERS) for j in range(len(purchases)) for k in range(per)]
        results = {}

        def participate(job):
            j, k, b = job
            status, _, part = self.call(buyers[b], '/api/group-purchases/' + purchases[j] + '/participations', body={'quantity': 1})
            assert status == 201, ('participation', status, part and part.get('code'))
            return job, part['id']
        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
            for (j, k, b), ident in pool.map(participate, jobs):
                results[(j, k)] = dict(p=ident, b=b)
        slots = [[results[(j, k)] for k in range(per)] for j in range(len(purchases))]
        created_seconds = time.monotonic() - started
        self.journal(cell, slots=slots, participationSeconds=created_seconds)

        def opened():
            rows = self.v.rows('SELECT status FROM app.group_purchases WHERE id = ANY(ARRAY[' +
                               ','.join("'" + g + "'::uuid" for g in purchases) + '])')
            return all(r['status'] == 'PAYMENT_OPEN' for r in rows) and len(rows) == len(purchases)
        saga.wait(opened, seconds=600, label='cell purchases PAYMENT_OPEN')
        # Preparation notices must be fully delivered so the backlog never mixes into the measurement.
        drained = self.wait_quiet(2700, 'PAYMENT_OPENED notices delivered')
        self.journal(cell, state='PREPARED', preparedAt=now(), preparationSeconds=time.monotonic() - started,
                     noticeDrain=drained)
        return slots

    # ---------- quiet / drain ----------
    def counts(self):
        gp = self.v.rows("""SELECT (SELECT count(*) FROM app.outbox_messages WHERE status<>'PUBLISHED') outbox,
            (SELECT count(*) FROM app.saga_tasks WHERE state<>'FINISHED') tasks,
            (SELECT count(*) FROM app.saga_payment_attempts WHERE progress<>'APPLIED' OR reservation='HELD') attempts,
            (SELECT count(*) FROM app.saga_refunds WHERE progress<>'REFUNDED') refunds,
            (SELECT count(*) FROM app.saga_notifications) produced,
            (SELECT min(accepted_at) FROM app.saga_payment_attempts WHERE progress<>'APPLIED') oldest""")[0]
        pay = self.v.rows("""SELECT (SELECT count(*) FROM app.outbox_messages WHERE status<>'PUBLISHED') outbox,
            (SELECT count(*) FROM app.payment_operations WHERE state<>'FINISHED') operations""", 'payment')[0]
        nt = self.v.rows("""SELECT (SELECT count(*) FROM app.notification_deliveries WHERE state NOT IN ('ACCEPTED','EXPIRED')) pending,
            (SELECT count(*) FROM app.notification_deliveries) deliveries""", 'notification')[0]
        progress = {}
        for db in ('group_purchase', 'payment', 'notification'):
            progress[db] = self.v.rows('SELECT consumer_role,partition,state,next_offset FROM app.inbox_partition_states ORDER BY 1,2', db)
        return dict(at=now(), group_purchase=gp, payment=pay, notification=nt, inbox=progress)

    def quiet(self, c):
        return (c['group_purchase']['outbox'] == c['group_purchase']['tasks'] == c['group_purchase']['attempts'] ==
                c['group_purchase']['refunds'] == 0 and c['payment']['outbox'] == c['payment']['operations'] == 0 and
                c['notification']['pending'] == 0 and c['notification']['deliveries'] == c['group_purchase']['produced'])

    def offsets_drained(self):
        result = {}
        for topic, (_, target_db, group, role) in TOPICS.items():
            meta = self.v.kafka('metadata', topic, '--group', group)
            ends = {r['partition']: r['end'] for r in meta if 'end' in r}
            # The metadata tool reports committed offsets on rows separate from end offsets.
            committed = {r['partition']: r['committed'] for r in meta if 'committed' in r}
            assert set(committed) == set(ends), 'Missing committed offset for a partition'
            result[topic] = dict(ends=ends, committed=committed, drained=all(committed.get(p) == ends[p] for p in ends))
        return result

    def wait_quiet(self, seconds, label):
        started = time.monotonic()
        last = None
        while time.monotonic() - started < seconds:
            last = self.counts()
            if self.quiet(last):
                offsets = self.offsets_drained()
                if all(t['drained'] for t in offsets.values()):
                    return dict(seconds=time.monotonic() - started, counts=last, offsets=offsets)
            time.sleep(10)
        raise AssertionError('Timed out: ' + label + '; last counts ' + json.dumps(last, default=str))

    # ---------- observers ----------
    def observe_state(self, cell, out):
        due = time.monotonic()
        while True:
            due += 15  # fixed 15 s schedule; a slow sample shortens the next wait instead of drifting
            if self.stop_observing.wait(max(0, due - time.monotonic())):
                return
            try:
                row = dict(self.counts())
                stats = subprocess.run(['docker', 'stats', '--no-stream', '--format', '{{json .}}'], capture_output=True, timeout=30)
                row['docker'] = [json.loads(l) for l in stats.stdout.decode().splitlines()
                                 if self.v.args.project in l]
                row['prometheus'] = self.prometheus()
            except Exception as error:  # Observation gaps are recorded, never hidden.
                row = dict(at=now(), observationError=type(error).__name__)
            with out.open('a', encoding='utf-8') as stream:
                stream.write(json.dumps(row, default=str) + '\n')

    def prometheus(self):
        queries = {
            'hikariActive': 'max by (job) (hikaricp_connections_active)',
            'hikariPending': 'max by (job) (hikaricp_connections_pending)',
            'processCpu': 'max by (job) (process_cpu_usage)',
            'heapUsed': "sum by (job) (jvm_memory_used_bytes{area=\"heap\"})",
            'httpP95': 'histogram_quantile(0.95, sum by (job, le) (rate(http_server_requests_seconds_bucket[1m])))',
        }
        result = {}
        for name, query in queries.items():
            try:
                with urllib.request.urlopen('http://127.0.0.1:20990/api/v1/query?query=' + urllib.parse.quote(query), timeout=5) as r:
                    data = json.loads(r.read())['data']['result']
                result[name] = {s['metric'].get('job', ''): s['value'][1] for s in data}
            except Exception as error:
                result[name] = dict(error=type(error).__name__)
        return result

    def observe_results(self, cell, sessions, items, ledger, out, stats):
        """Round-robin result reads: >=2s per target, <=20 requests/s total, honours Retry-After."""
        known, last, done, offset = {}, {}, set(), 0
        window = []
        while not self.stop_observing.is_set():
            if ledger.exists():
                with ledger.open('r', encoding='utf-8') as stream:
                    stream.seek(offset)
                    chunk = stream.read()
                    complete = chunk[:chunk.rfind('\n') + 1] if '\n' in chunk else ''
                    offset += len(complete.encode('utf-8'))
                for line in complete.splitlines():
                    if line.startswith('{'):
                        r = json.loads(line)
                        if r.get('st') == 202 and r.get('a'):
                            known[r['s']] = r['a']
            pending = [s for s in known if s not in done]
            if not pending:
                time.sleep(0.5)
                continue
            # Least recently read target first: fair round-robin without per-skip sleeps.
            s = min(pending, key=lambda k: last.get(k, 0))
            wait_for = 2 - (time.monotonic() - last.get(s, 0))
            if wait_for > 0:
                time.sleep(min(wait_for, 0.2))
                continue
            current = time.monotonic()
            window = [t for t in window if current - t < 1]
            if len(window) >= 20:
                time.sleep(max(0.01, 1 - (current - window[0])))
                continue
            window.append(current)
            last[s] = current
            item = items[s]
            try:
                status, headers, body = sessions[item['b']].call('/api/payment-attempts/mine/' + known[s])
            except OSError:
                stats['errors'] += 1
                continue
            stats['requests'] += 1
            if status in (429, 503) and headers.get('Retry-After'):
                time.sleep(min(10, float(headers['Retry-After'])))
                continue
            if status == 200 and body and body.get('progress') == 'APPLIED':
                done.add(s)
                with out.open('a', encoding='utf-8') as stream:
                    stream.write(json.dumps(dict(s=s, observedAt=now(), result=body.get('result'), status=body.get('status'))) + '\n')
            elif status != 200:
                stats['non200'] += 1

    # ---------- k6 ----------
    def network(self):
        names = subprocess.run(['docker', 'network', 'ls', '--filter', 'label=com.docker.compose.project=' + self.v.args.project,
                                '--format', '{{.Name}}'], capture_output=True, check=True).stdout.decode().split()
        assert len(names) == 1, names
        return names[0]

    def k6(self, cell, p, fixture_path):
        directory = self.root / cell
        argv = ['docker', 'run', '--rm', '--name', 'k6-020-' + self.v.run + '-' + cell, '--network', self.network(),
                '--cpus', '2', '-v', str(directory) + ':/work', '-v', str(ROOT / 'scripts/k6') + ':/scripts:ro',
                '-e', 'RATE=' + str(p['rate']), '-e', 'WARMUP=' + str(p['warmup']) + 's', '-e', 'MEASURE=' + str(p['measure']) + 's',
                '-e', 'WARM_COUNT=' + str(p['warmCount']), '-e', 'VUS=100', '-e', 'BASE_URL=http://api-gateway:8000',
                K6_IMAGE, 'run', '--quiet', '--log-format', 'raw', '--console-output', '/work/k6-ledger.jsonl',
                '--out', 'json=/work/k6-raw.json.gz', '/scripts/payment-admission.js']
        with (self.v.output / 'commands.jsonl').open('a', encoding='utf-8') as stream:
            stream.write(json.dumps(dict(at=now(), argv=argv), ensure_ascii=False) + '\n')
        result = subprocess.run(argv, cwd=ROOT, capture_output=True, timeout=p['warmup'] + p['measure'] + 300,
                                env=dict(self.v.env, MSYS_NO_PATHCONV='1'))
        # Exit 99 = thresholds crossed; that is a measured outcome, not a tool failure.
        assert result.returncode in (0, 99), 'k6 failed with exit ' + str(result.returncode)
        return result.returncode

    # ---------- ingest ----------
    def ingest(self, cell, items, buyers_by_index):
        case = self.case(cell)
        rows = ledger_lines(self.root / cell / 'k6-ledger.jsonl')
        by_seq = {r['s']: r for r in rows if 'st' in r}
        purchases = case['purchases']
        db_attempts = {r['id']: r for r in self.v.rows(
            "SELECT id,participation_id,accepted_at FROM app.saga_payment_attempts WHERE group_purchase_id = ANY(ARRAY[" +
            ','.join("'" + g + "'::uuid" for g in purchases) + '])')}
        keys = {(r['buyer_id'], r['idempotency_key']): r for r in self.v.rows(
            "SELECT buyer_id::text,idempotency_key,participation_id::text,payment_attempt_id::text FROM app.saga_payment_idempotency "
            "WHERE idempotency_key LIKE 'c020-" + cell + "-%'")}
        admissions, attempts, resolved, rejected = [], [], 0, 0
        for s, item in enumerate(items):
            r = by_seq.get(s)
            buyer = buyers_by_index[item['b']]
            stored = keys.get((buyer, item['k']))
            if r is None and stored is None:
                continue
            if r is not None and r['st'] == 202 and r['a']:
                status, attempt = 202, r['a']
            elif stored and stored['payment_attempt_id']:
                # Response lost or not ledgered: the committed idempotency row proves admission.
                status, attempt = 'RESOLVED', stored['payment_attempt_id']
                resolved += 1
            else:
                status, attempt = (r['st'] if r else 'NOT_SENT'), None
                rejected += 1
            admissions.append(dict(at=now(), buyer=buyer, participation=item['p'], key=item['k'], attempt=attempt,
                                   status=status, cell=cell, sequence=s))
            if attempt:
                attempts.append(attempt)
        assert len(attempts) == len(set(attempts)), 'Duplicate attempt across sequences'
        assert set(attempts) == set(db_attempts), 'DB attempts and admission ledger differ for this cell'
        with (self.v.output / 'admissions.jsonl').open('a', encoding='utf-8') as stream:
            for a in admissions:
                stream.write(json.dumps(a) + '\n')
        existing = set(self.v.fixture['attempts'])
        self.v.fixture['attempts'].extend(a for a in attempts if a not in existing)
        self.v.save('fixture.json', self.v.fixture)
        self.journal(cell, state='INGESTED', admitted=len(attempts), resolvedByKey=resolved, rejected=rejected,
                     attemptSequences={a['attempt']: a['sequence'] for a in admissions if a['attempt']})
        return attempts

    # ---------- drain and metrics ----------
    def drain(self, cell, started_at):
        start = time.monotonic()
        cap_record = None
        while True:
            c = self.counts()
            if self.quiet(c):
                offsets = self.offsets_drained()
                if all(t['drained'] for t in offsets.values()):
                    seconds = time.monotonic() - start
                    self.v.save(self.path(cell, 'drained.json'), dict(at=now(), seconds=seconds, withinCap=cap_record is None,
                                                                   counts=c, offsets=offsets))
                    return dict(seconds=seconds, withinCap=cap_record is None)
            elapsed = time.monotonic() - start
            if elapsed > 900 and cap_record is None:
                cap_record = dict(at=now(), seconds=elapsed, counts=c)
                self.v.save(self.path(cell, 'drain-cap-residual.json'), cap_record)
                print('DRAIN cap 15 min exceeded; residual saved; waiting so the next cell is not contaminated', flush=True)
            if elapsed > 900 + 3600:
                raise AssertionError('Drain exceeded 75 minutes; residual evidence preserved')
            time.sleep(15)

    def cell_attempts(self, case):
        # Select by the cell's few purchase IDs: thousands of attempt IDs exceed one psql argument (128 KiB).
        return self.v.rows("SELECT id::text,result,progress,reservation,extract(epoch FROM accepted_at) accepted,"
                           "extract(epoch FROM result_applied_at) applied FROM app.saga_payment_attempts WHERE group_purchase_id = ANY(ARRAY[" +
                           ','.join("'" + g + "'::uuid" for g in case['purchases']) + '])')

    def completion(self, cell):
        case = self.case(cell)
        seq = case['attemptSequences']
        rows = [r for r in self.cell_attempts(case) if r['id'] in seq]
        warm = case['plan']['warmCount']
        measured = [r for r in rows if seq[r['id']] >= warm]
        done = [r for r in measured if r['progress'] == 'APPLIED' and r['applied'] is not None]
        approved = [r for r in done if r['result'] == 'APPROVED']
        result = distribution([float(r['applied']) - float(r['accepted']) for r in approved])
        result.update(measured=len(measured), unfinished=len(measured) - len(done),
                      results={k: sum(1 for r in measured if r['result'] == k) for k in {r['result'] for r in measured}},
                      missingTimes=sum(1 for r in measured if r['progress'] == 'APPLIED' and r['applied'] is None),
                      warmup=distribution([float(r['applied']) - float(r['accepted']) for r in rows
                                           if seq[r['id']] < warm and r['applied'] is not None and r['result'] == 'APPROVED']))
        return result

    # ---------- reconciliation ----------
    def reconcile(self, cell):
        activation = self.v.read('activation.json')
        previous = None
        deadline = time.monotonic() + 900
        while time.monotonic() < deadline:
            snapshot = self.v.snapshot()
            errors = validate(snapshot, self.v.fixture, activation)
            summary = dict(observedAt=snapshot['observedAt'], errors=errors[:50], errorCount=len(errors),
                           counts=dict(purchases=len(snapshot['group_purchase']['group_purchases']),
                                       attempts=len(snapshot['group_purchase']['saga_payment_attempts']),
                                       receipts=len(snapshot['receipts']), pg=len(snapshot['pg']['operations'])))
            self.v.save(self.path(cell, 'reconciliation-latest.json'), summary)
            assert not any(e['ledger'] in IMMUTABLE for e in errors), 'Immutable reconciliation violation; see reconciliation-latest.json'
            if not errors:
                signature = digest(json.dumps(dict(
                    purchases=[(g['id'], g['status'], g['paid_quantity'], g['reserved_quantity']) for g in snapshot['group_purchase']['group_purchases']],
                    attempts=[(a['id'], a['result'], a['reservation']) for a in snapshot['group_purchase']['saga_payment_attempts']],
                    pg=snapshot['pg'], receipts=snapshot['receipts'],
                    kafka={t: dict(ends=k['ends'], committed=k['committed'], records=len(k['records'])) for t, k in snapshot['kafka'].items()}),
                    sort_keys=True, default=str).encode())
                if signature == previous:
                    full = self.root / cell / 'reconciliation-final.snapshot.json.gz'
                    with gzip.open(full, 'wt', encoding='utf-8') as stream:
                        json.dump(snapshot, stream, default=str)
                    final = dict(summary, stableSeconds=30, signature=signature, snapshot=str(full.relative_to(self.v.output)),
                                 snapshotSha256=digest(full.read_bytes()))
                    self.v.save(self.path(cell, 'reconciliation-final.json'), final)
                    return final, snapshot
                previous = signature
            else:
                previous = None
            time.sleep(30)
        raise AssertionError('C reconciliation did not stabilise in 15 minutes; see reconciliation-latest.json')

    # ---------- cell ----------
    def cell(self, cell):
        p = plan(cell)
        case = self.case(cell)
        if case.get('state') == 'PASS':
            print('REUSE completed', cell, flush=True)
            return
        assert not case, 'Interrupted cell ' + cell + ' preserved; use --retry-failed to recover and archive it'
        self.v.require()
        before = self.wait_quiet(1800, 'quiet system before cell')
        slots = self.prepare(cell)
        accounts = self.v.read('c/accounts.local.json')
        buyers, _ = self.login_all(accounts)
        by_index = {i: s.id for i, s in enumerate(buyers)}
        owners = {r['id']: r['buyer_id'] for r in self.v.rows(
            "SELECT id::text,buyer_id::text FROM app.participations WHERE group_purchase_id = ANY(ARRAY[" +
            ','.join("'" + g + "'::uuid" for g in self.case(cell)['purchases']) + '])')}
        purchases = self.case(cell)['purchases']
        items = []
        for s, (j, slot) in enumerate(assign(cell, purchases)):
            entry = slots[j][slot]
            assert owners[entry['p']] == by_index[entry['b']], 'Participation owner and session differ'
            items.append(dict(p=entry['p'], b=entry['b'], k='c020-' + cell + '-' + str(s) + '-' + uuid.uuid4().hex[:12]))
        assert len({i['p'] for i in items}) == len(items) and len({i['k'] for i in items}) == len(items), 'Duplicate fixture'
        directory = self.root / cell
        fixture_path = directory / 'k6-fixture.local.json'
        fixture_path.write_text(json.dumps(dict(items=items, sessions=[dict(cookie=s.cookie_header(), csrf=s.token) for s in buyers])),
                                encoding='utf-8')
        self.v.save(self.path(cell, 'items.json'), dict(items=[dict(p=i['p'], b=i['b'], k=i['k']) for i in items],
                                                         buyers={str(k): v for k, v in by_index.items()}))
        stack = self.v.capture_stack('C-' + cell)
        self.journal(cell, state='LOADING', loadStartedAt=now(), quietBefore=before, host=host_resources(),
                     k6Image=K6_IMAGE, scriptSha256=digest((ROOT / 'scripts/k6/payment-admission.js').read_bytes()),
                     stack=[dict(service=r['service'], image=r['image']) for r in stack],
                     settings=dict(outboxPollMs=10000, outboxMaximum=50, dbPoolMaximum=5, preAllocatedVUs=100, maxVUs=100,
                                   httpTimeout='5s', k6Cpus=2, target='http://api-gateway:8000 on the project network'))
        self.stop_observing.clear()
        stats = dict(requests=0, errors=0, non200=0)
        observers = [threading.Thread(target=self.observe_state, args=(cell, directory / 'observations.jsonl'), daemon=True),
                     threading.Thread(target=self.observe_results, args=(cell, buyers, items, directory / 'k6-ledger.jsonl',
                                                                        directory / 'result-observations.jsonl', stats), daemon=True)]
        observe_started = time.monotonic()
        for t in observers:
            t.start()
        try:
            code = self.k6(cell, p, fixture_path)
            self.journal(cell, state='LOADED', loadEndedAt=now(), k6Exit=code)
            self.ingest(cell, items, by_index)
            drain = self.drain(cell, now())
        finally:
            self.stop_observing.set()
            for t in observers:
                t.join(timeout=30)
        observe_seconds = time.monotonic() - observe_started
        self.journal(cell, state='DRAINED', drain=drain,
                     resultObserver=dict(stats, seconds=observe_seconds, rps=stats['requests'] / observe_seconds))
        self.finish(cell)

    def finish(self, cell):
        case = self.case(cell)
        p = case['plan']
        directory = self.root / cell
        rows = ledger_lines(directory / 'k6-ledger.jsonl')
        summary = json.loads((directory / 'k6-summary.json').read_text(encoding='utf-8')) if (directory / 'k6-summary.json').exists() else {}
        dropped = summary.get('metrics', {}).get('dropped_iterations', {}).get('values', {}).get('count', 0)
        generator = admission_verdict(rows, p['warmCount'], p['requests'])
        errors = error_summary(rows)
        completion = self.completion(cell)
        final, snapshot = self.reconcile(cell)
        observed = ledger_lines(directory / 'result-observations.jsonl')
        applied = {case['attemptSequences'][r['id']]: float(r['applied']) for r in self.cell_attempts(case)
                   if r['id'] in case['attemptSequences'] and r['applied'] is not None}
        lag = [datetime.fromisoformat(o['observedAt']).timestamp() - applied[o['s']] for o in observed if o['s'] in applied]
        verdict = evaluate(cell, generator, errors, completion, final['errorCount'], dropped)
        result = dict(at=now(), cell=cell, plan=p, generator=generator, droppedIterations=dropped, admission=errors,
                      k6Thresholds={k: v.get('thresholds') for k, v in summary.get('metrics', {}).items() if v.get('thresholds')},
                      completionSeconds=completion, resultObservationLagSeconds=distribution(lag),
                      drain=case.get('drain'), preparation=dict(seconds=case.get('preparationSeconds'),
                                                                 participationSeconds=case.get('participationSeconds'),
                                                                 noticeDrainSeconds=case.get('noticeDrain', {}).get('seconds')),
                      resultObserver=case.get('resultObserver'), reconciliation='c/' + cell + '/reconciliation-final.json',
                      evaluation=verdict)
        self.v.save(self.path(cell, 'result.json'), result)
        self.journal(cell, state='PASS', completedAt=now(), verdict=verdict['verdict'])
        state = self.v.read('c/state.json', dict(cells={}))
        state['cells'][cell] = dict(verdict=verdict['verdict'], result='c/' + cell + '/result.json')
        state.update(at=now(), lastReconciliation='c/' + cell + '/reconciliation-final.json', overall020='IN_PROGRESS',
                     nextSession='4/C-measurement' if not all(c in state['cells'] for c in ORDER) else
                     ('5/improve-and-final' if not all(c in state['cells'] for c in IMPROVED) else '5/final-review'))
        self.v.save('c/state.json', state)
        self.v.passed('C ' + cell + ' measured, drained and reconciled: ' + verdict['verdict'],
                      admissionP95=errors['latencyMs']['p95'], completionP95=completion['p95'], unexpected=errors['rate'])

    def recover(self, cell):
        """Interrupted cell: ingest whatever was admitted, drain, reconcile, archive; never mark PASS."""
        case = self.case(cell)
        if not case or case.get('state') == 'PASS':
            return
        items_doc = self.v.read(self.path(cell, 'items.json'))
        if items_doc and case.get('state') in ('LOADING', 'LOADED'):
            self.ingest(cell, items_doc['items'], {int(k): v for k, v in items_doc['buyers'].items()})
        self.wait_quiet(4500, 'interrupted cell drain')
        if case.get('purchases'):
            self.reconcile(cell)
        target_dir = self.root / 'failed' / (cell + '-' + uuid.uuid4().hex[:10])
        target_dir.parent.mkdir(parents=True, exist_ok=True)
        (self.root / cell).rename(target_dir)
        print('ARCHIVED interrupted', cell, '->', target_dir.relative_to(self.v.output), flush=True)

    def run(self, selected=None, retry_failed=False, improved=False):
        cells = [selected] if selected else list(IMPROVED if improved else ORDER)
        # Never prepare a fixture before the Gateway routes to the current product instance.
        saga.wait(lambda: saga.Session(20000).call('/api/group-purchases/ping')[0] == 200, seconds=100)
        for cell in cells:
            case = self.case(cell)
            if case.get('state') == 'DRAINED':
                # Measurement and drain are complete and saved; only analysis and reconciliation remain.
                self.journal(cell, finishResumedAt=now())
                self.finish(cell)
                continue
            if case and case.get('state') != 'PASS':
                assert retry_failed, 'Interrupted ' + cell + ' preserved; rerun with --retry-failed'
                self.recover(cell)
            self.cell(cell)
