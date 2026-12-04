"""021 manual system suite: the same entry point for GitHub Actions and local runs.

functional: prepare --build -> activate -> functional (A, which ends with two stable
            reconciliations and eight corrupt-copy rejections)
recovery:   functional phases -> faults B1 -> faults B5 -> faults B9 -> reconcile

Every phase is a separate scripts/check-system.py process on a NEW dedicated run.
The first failing phase stops the suite with its own exit status: no automatic
retry and no --retry-failed. Phase timings go to .tmp/020/<run>/ci-suite.json and
the verdict to ci-verdict.json. Stopping the stack is left to the caller
(python scripts/check-system.py stop --run <run>) so it also runs after failures.
"""
import argparse
from datetime import datetime, timezone
import importlib.util
import json
from pathlib import Path
import re
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
FUNCTIONAL = [['prepare', '--build'], ['activate'], ['functional']]
RECOVERY = FUNCTIONAL + [['faults', '--scenario', 'B1'], ['faults', '--scenario', 'B5'], ['faults', '--scenario', 'B9'], ['reconcile']]


def evidence_module():
    spec = importlib.util.spec_from_file_location('ci_evidence', ROOT / 'scripts' / 'ci-evidence.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def now():
    return datetime.now(timezone.utc).isoformat()


def main(argv=None):
    parser = argparse.ArgumentParser(description='Run the manual 020 functional or recovery suite on a new dedicated run')
    parser.add_argument('--suite', required=True, choices=('functional', 'recovery'))
    parser.add_argument('--run', required=True, help='new lowercase slug, e.g. ci-<run_id>-<attempt>')
    args = parser.parse_args(argv)
    if not re.fullmatch(r'[a-z0-9][a-z0-9-]{0,39}', args.run):
        parser.error('Run must be a lowercase slug (1..40 characters)')  # before any directory is created
    run_dir = ROOT / '.tmp' / '020' / args.run
    if (run_dir / 'manifest.json').exists():
        parser.error('Run already exists; the manual suite always starts a new dedicated run')
    phases = FUNCTIONAL if args.suite == 'functional' else RECOVERY
    record = dict(schema=1, suite=args.suite, run=args.run, startedAt=now(), phases=[], verdict=None)

    def save():
        run_dir.mkdir(parents=True, exist_ok=True)
        (run_dir / 'ci-suite.json').write_text(json.dumps(record, ensure_ascii=False, indent=2), encoding='utf-8')

    for phase in phases:
        argv_phase = [sys.executable, 'scripts/check-system.py', phase[0], '--run', args.run, *phase[1:]]
        print('PHASE', ' '.join(phase), flush=True)
        started = time.monotonic()
        row = dict(phase=' '.join(phase), startedAt=now())
        record['phases'].append(row)
        save()
        status = subprocess.run(argv_phase, cwd=ROOT).returncode
        row.update(seconds=round(time.monotonic() - started, 1), exitCode=status)
        if status:
            record.update(finishedAt=now(), verdict=dict(ok=False, reason='phase failed: ' + row['phase']))
            save()
            print('FAIL phase', row['phase'], 'exit', status, '- verdict not evaluated; evidence preserved', flush=True)
            return status
        save()
    result = evidence_module().verdict(run_dir, args.suite)
    (run_dir / 'ci-verdict.json').write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    record.update(finishedAt=now(), verdict=dict(ok=result['ok'], file='ci-verdict.json', scope=result['scope']))
    save()
    for row in result['failures']:
        print('FAIL', row['check'], row.get('detail') or '', flush=True)
    print(('PASS' if result['ok'] else 'FAIL') + f" {args.suite}: A + faults {result['scope']['faults'] or 'none'}; "
          f"not run {result['scope']['notRun']}", flush=True)
    return 0 if result['ok'] else 1


if __name__ == '__main__':
    sys.exit(main())
