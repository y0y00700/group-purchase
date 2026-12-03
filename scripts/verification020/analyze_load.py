"""020 C read-only bottleneck/comparison summary from saved cell evidence.

Reads only c/<cell>/{result,case}.json and observations.jsonl; it never touches the stack or ledgers.
Usage: python scripts/verification020/analyze_load.py .tmp/020/<run> [--save]
"""
import json
import statistics
import sys
from datetime import datetime
from pathlib import Path

CELLS = ('dist-2', 'conc-2', 'dist-5', 'conc-5', 'dist-10', 'conc-10')
CONTAINERS = ('postgres', 'group-purchase-service', 'payment-service', 'api-gateway', 'kafka', 'notification-service', 'member-service')


def when(text):
    return datetime.fromisoformat(text).timestamp()


def cpu(row, name):
    for item in row.get('docker', []):
        if item['Name'].endswith('-' + name + '-1'):
            return float(item['CPUPerc'].rstrip('%'))
    return None


def pending_rate(points):
    """Least-squares slope of (seconds, pending) points, in messages per second."""
    if len(points) < 2:
        return None
    mx = statistics.fmean(p[0] for p in points)
    my = statistics.fmean(p[1] for p in points)
    den = sum((x - mx) ** 2 for x, _ in points)
    return round(sum((x - mx) * (y - my) for x, y in points) / den, 3) if den else None


def cell_summary(root, cell):
    base = root / 'c' / cell
    result = json.loads((base / 'result.json').read_text(encoding='utf-8'))
    case = json.loads((base / 'case.json').read_text(encoding='utf-8'))
    rows = [json.loads(line) for line in (base / 'observations.jsonl').read_text(encoding='utf-8').splitlines() if line.strip()]
    start, end = when(case['loadStartedAt']), when(case['loadEndedAt'])
    load = [r for r in rows if start <= when(r['at']) <= end]
    after = [r for r in rows if when(r['at']) > end]
    gp = [(when(r['at']) - start, r['group_purchase']['outbox']) for r in rows]
    peak = max(gp, key=lambda p: p[1]) if gp else (None, None)
    drain_points = [p for p in gp if p[0] >= peak[0]] if gp else []
    resources = {}
    for name in CONTAINERS:
        values = [v for v in (cpu(r, name) for r in load) if v is not None]
        if values:
            resources[name] = {'cpuMedian': round(statistics.median(values), 1), 'cpuMax': round(max(values), 1)}
    hikari = [int(v) for r in load for v in r.get('prometheus', {}).get('hikariPending', {}).values() if str(v).isdigit()]
    completion = result['completionSeconds']
    return {
        'cell': cell, 'verdict': result['evaluation']['verdict'],
        'admissionMs': {k: round(result['admission']['latencyMs'][k], 1) for k in ('p50', 'p95', 'p99', 'max')},
        'completionSeconds': {k: round(completion[k], 1) for k in ('p50', 'p95', 'p99', 'max')},
        'drainSeconds': round(result['drain']['seconds'], 1),
        'preparationSeconds': round(result['preparation']['seconds'], 1),
        'noticeDrainSeconds': round(result['preparation'].get('noticeDrainSeconds') or 0, 1),
        'gpOutboxPeak': peak[1], 'gpOutboxPeakAtSeconds': round(peak[0], 1) if peak[0] is not None else None,
        'gpOutboxGrowthPerSecond': pending_rate([p for p in gp if p[0] <= end - start]),
        'gpOutboxDrainPerSecond': pending_rate(drain_points),
        'paymentOutboxMax': max((r['payment']['outbox'] for r in rows), default=None),
        'hikariPendingMax': max(hikari, default=None),
        'cpuDuringLoad': resources,
        'observations': {'load': len(load), 'after': len(after)},
    }


def main(argv):
    root = Path(argv[1])
    out = {'source': 'saved c/<cell> evidence (read-only)', 'cells': {}}
    for cell in CELLS + tuple('i-' + c for c in CELLS):
        if (root / 'c' / cell / 'result.json').exists():
            out['cells'][cell] = cell_summary(root, cell)
    text = json.dumps(out, indent=2, ensure_ascii=False)
    if '--save' in argv:
        (root / 'c' / 'bottleneck-analysis.json').write_text(text + '\n', encoding='utf-8')
    print(text)


if __name__ == '__main__':
    main(sys.argv)
