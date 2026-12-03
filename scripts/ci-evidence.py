"""021 CI evidence staging and 020 suite verdicts.

collect: copy only allowlisted evidence files into a fresh non-hidden staging
directory, write evidence-index.json (source identity, size, SHA-256, exclusions,
missing items) and fail when a required evidence set is empty on a job that has
not already failed. Original .tmp files are never modified.

verdict: read a dedicated 020 run directory and decide whether exactly the
selected manual suite (functional = A + stable reconciliation, recovery = A +
B1/B5/B9 + final stable reconciliation) completed. It never turns a partial run
into a broader success and never mutates the run.
"""
import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
ALLOWED_SUFFIXES = {'.json', '.jsonl', '.txt', '.log', '.xml', '.html', '.css', '.js', '.prom', '.md', '.csv'}
TEXT_SUFFIXES = {'.txt', '.log'}
MAX_BYTES = 20 * 1024 * 1024
# Credential-bearing key names. Lease identifiers such as owner_token and plain
# words such as nextSession are not credentials and stay readable.
SENSITIVE_KEY = re.compile(r'(?i)password|passwd|secret|cookie|csrf|authorization|credential|jwt|bearer|api[_-]?key'
                           r'|^(session|session[_-]?id|token|access[_-]?token|refresh[_-]?token|id[_-]?token)$')
SENSITIVE_VALUE = re.compile(r'(?i)(authorization\s*[:=]\s*\S+|\bbearer\s+[a-z0-9._~+/-]{8,}=*'
                             r'|\b(jsessionid|session)=[^;\s"]+|x-csrf-token\s*["\']?\s*[:=]\s*["\']?[a-z0-9-]{8,})')
# Secret stores and ignored local account files (also their evidence-history copies).
# Test names such as ...CredentialsAreDenied().html are content-screened, not path-denied.
DENIED_PATH = re.compile(r'(?i)(^|/)(secrets?|\.env[^/]*|[^/]*\.local\.[^/]*|credentials?(\.[^/]*)?)(/|$)')

FUNCTIONAL_STAGES = (
    'A real Gateway Kafka PG confirmation replay ownership CSRF HEAD and method boundaries',
    'cancellation before payment and full real PG refund after payment',
    'deadline product transition shortfall recruitment final expiry and refund',
    'final expiry directly from recruitment',
    '98 paid plus two concurrent 2-unit requests: one accepted one rejected; confirmed cancellation denied',
)
RECOVERY_CASES = ('B1', 'B5', 'B9')
ALL_CASES = tuple('B' + str(i) for i in range(1, 13))


def now():
    return datetime.now(timezone.utc).isoformat()


def sha256(path):
    h = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1 << 20), b''):
            h.update(block)
    return h.hexdigest()


def sensitive_keys(value, found=None):
    found = set() if found is None else found
    if isinstance(value, dict):
        for key, item in value.items():
            # A boolean/number/null under such a key is a fact (e.g. setCookie: false), not a credential.
            if SENSITIVE_KEY.search(str(key)) and not (item is None or isinstance(item, (bool, int, float)) or item in ('', [], {})):
                found.add(str(key))
            sensitive_keys(item, found)
    elif isinstance(value, list):
        for item in value:
            sensitive_keys(item, found)
    return found


def screen(path, relative):
    """Return (bytes to stage or None, exclusion reason, redacted line count)."""
    if DENIED_PATH.search(relative):
        return None, 'denied-path', 0
    if path.suffix.lower() not in ALLOWED_SUFFIXES:
        return None, 'extension', 0
    if path.stat().st_size > MAX_BYTES:
        return None, 'too-large', 0
    raw = path.read_bytes()
    text = raw.decode('utf-8', errors='replace')
    suffix = path.suffix.lower()
    if suffix in ('.json', '.jsonl'):
        try:
            documents = [json.loads(line) for line in text.splitlines() if line.strip()] if suffix == '.jsonl' else [json.loads(text)]
        except ValueError:
            return None, 'invalid-json', 0
        keys = set()
        for document in documents:
            sensitive_keys(document, keys)
        if keys:
            return None, 'sensitive-key:' + ','.join(sorted(keys)), 0
        if SENSITIVE_VALUE.search(text):
            return None, 'sensitive-value', 0
        return raw, None, 0
    if suffix in TEXT_SUFFIXES:
        lines, redacted = [], 0
        for line in text.splitlines(keepends=True):
            if SENSITIVE_VALUE.search(line):
                redacted += 1
                lines.append('[REDACTED by ci-evidence: credential-like content]\n')
            else:
                lines.append(line)
        return ''.join(lines).encode('utf-8'), None, redacted
    if SENSITIVE_VALUE.search(text):
        return None, 'sensitive-value', 0
    return raw, None, 0


def staged_name(relative):
    # upload-artifact skips hidden paths at ANY depth, so '.tmp/020/...' must not be
    # recreated inside the staging directory (PR #22 CI run 47216776734 uploaded only
    # evidence-index.json). Each leading dot becomes 'dot-'; the index keeps the source.
    return '/'.join(('dot-' + part[1:]) if part.startswith('.') else part for part in relative.split('/'))


def git_sha():
    try:
        return subprocess.run(['git', 'rev-parse', 'HEAD'], cwd=ROOT, check=True, capture_output=True, text=True).stdout.strip()
    except (OSError, subprocess.CalledProcessError):
        return None


def source_identity(env):
    server, repository, run_id = env.get('GITHUB_SERVER_URL'), env.get('GITHUB_REPOSITORY'), env.get('GITHUB_RUN_ID')
    return dict(
        event=env.get('GITHUB_EVENT_NAME', 'local'),
        ref=env.get('GITHUB_REF'),
        checkoutSha=env.get('GITHUB_SHA') or git_sha(),
        # On pull_request the checkout SHA is GitHub's merge commit, not the PR head.
        prHeadSha=env.get('PR_HEAD_SHA') or None,
        runId=run_id,
        runAttempt=env.get('GITHUB_RUN_ATTEMPT'),
        runUrl=f'{server}/{repository}/actions/runs/{run_id}' if server and repository and run_id else None,
        runner=env.get('RUNNER_OS') or sys.platform,
    )


def collect(job, output, includes, required, job_status=None, suite=None, root=ROOT, env=None):
    env = dict(os.environ) if env is None else env
    output = Path(output)
    if output.exists() and any(output.iterdir()):
        raise SystemExit('Staging directory is not empty; refusing to mix evidence: ' + str(output))
    output.mkdir(parents=True, exist_ok=True)
    root = Path(root).resolve()
    index = dict(schema=1, job=job, suite=suite, jobStatus=job_status or 'unknown', generatedAt=now(),
                 source=source_identity(env), files=[], excluded=[], redactions=[], missing=[])
    for label, pattern in includes:
        matched = sorted(p for p in root.glob(pattern) if p.is_file())
        count = 0
        for path in matched:
            relative = path.resolve().relative_to(root).as_posix()
            data, reason, redacted = screen(path, relative)
            if data is None:
                index['excluded'].append(dict(label=label, path=relative, reason=reason))
                continue
            staged = label + '/' + staged_name(relative)
            target = output / staged
            try:
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(data)
            except OSError as error:  # e.g. Windows MAX_PATH; the index must still be written
                index['excluded'].append(dict(label=label, path=relative, reason='write-failed:' + type(error).__name__))
                continue
            entry = dict(label=label, path=staged, source=relative, bytes=len(data), sha256=hashlib.sha256(data).hexdigest())
            index['files'].append(entry)
            if redacted:
                index['redactions'].append(dict(path=entry['path'], lines=redacted))
            count += 1
        if not count:
            failed = job_status in ('failure', 'cancelled')
            index['missing'].append(dict(label=label, pattern=pattern, required=label in required,
                reason=('not-generated-after-' + job_status) if failed else ('required-empty' if label in required else 'optional-empty'),
                excludedCandidates=len(matched)))
    blocking = [m for m in index['missing'] if m['reason'] == 'required-empty']
    # Required evidence absent after a failed job is still incomplete; only the exit status differs.
    index['result'] = 'incomplete' if any(m['required'] for m in index['missing']) else 'complete'
    (output / 'evidence-index.json').write_text(json.dumps(index, ensure_ascii=False, indent=2), encoding='utf-8')
    return index, (2 if blocking else 0)


def read_json(path):
    return json.loads(path.read_text(encoding='utf-8')) if path.exists() else None


def stable(path):
    data = read_json(path)
    return bool(data) and data.get('errors') == [] and data.get('stableSeconds', 0) >= 30


def verdict(run_dir, suite):
    run_dir = Path(run_dir)
    run = run_dir.name
    checks, failures = [], []

    def check(name, ok, detail=None):
        (checks if ok else failures).append(dict(check=name, detail=detail) if detail else dict(check=name))

    manifest = read_json(run_dir / 'manifest.json')
    check('dedicated run manifest', bool(manifest) and manifest.get('project') == 'group-purchase-020-' + run,
          None if manifest else 'manifest.json missing')
    results = {r.get('check') for r in (read_json(run_dir / 'results.json') or [])}
    activation = read_json(run_dir / 'activation.json') or {}
    check('explicit consumer activation active', activation.get('state') == 'active')
    for stage in FUNCTIONAL_STAGES:
        check('A stage: ' + stage, stage in results)
    fixture = read_json(run_dir / 'fixture.json') or {}
    check('A fixture complete', fixture.get('complete') is True)
    # Once B starts, faults.py snapshots A's files into session-a-preserved; prefer them.
    a_dir = run_dir / 'session-a-preserved' if (run_dir / 'session-a-preserved' / 'reconciliation-final.json').exists() else run_dir
    check('A stable reconciliation: no differences, >=30s stable', stable(a_dir / 'reconciliation-final.json'))
    negative = read_json(a_dir / 'negative-contracts.json') or {}
    check('A eight corrupt copies rejected', len(negative.get('checks', [])) == 8)

    b_dir = run_dir / 'b'
    present = sorted(n for n in ALL_CASES if (b_dir / n / 'case.json').exists())
    if suite == 'functional':
        check('functional suite injected no fault', not present, 'unexpected fault cases: ' + ','.join(present) if present else None)
    else:
        check('recovery suite ran exactly B1/B5/B9', present == list(RECOVERY_CASES), 'present: ' + (','.join(present) or 'none'))
        completed = []
        for name in RECOVERY_CASES:
            case = read_json(b_dir / name / 'case.json') or {}
            check(name + ' case PASS', case.get('state') == 'PASS', 'state: ' + str(case.get('state')))
            check(name + ' stable reconciliation', stable(b_dir / name / 'reconciliation-final.json'))
            completed.append(case.get('completedAt') or '')
        finals = sorted(b_dir.glob('manual-*/reconciliation-final.json'))
        latest = finals[-1] if finals else None
        after = False
        if latest:
            stamp = datetime.strptime(latest.parent.name[len('manual-'):], '%Y%m%dT%H%M%S').replace(tzinfo=timezone.utc)
            # The manual directory name has whole-second resolution and the next phase can start
            # within the same second as the last case completion (local run ci-local-r-20261204).
            after = all(c and datetime.fromisoformat(c).replace(microsecond=0) <= stamp for c in completed)
        check('final stable reconciliation after B1/B5/B9', bool(latest) and stable(latest) and after,
              None if latest else 'no b/manual-*/reconciliation-final.json')
    scope = dict(A=True, faults=list(RECOVERY_CASES) if suite == 'recovery' else [],
                 notRun=[n for n in ALL_CASES if suite == 'functional' or n not in RECOVERY_CASES] + ['C load'])
    return dict(schema=1, suite=suite, run=run, decidedAt=now(), ok=not failures, scope=scope,
                checks=checks, failures=failures)


def parse_include(text):
    label, sep, pattern = text.partition('=')
    # '//' means an unset shell variable (e.g. ".tmp/020/$RUN/**/*"), which would widen collection.
    if (not sep or not re.fullmatch(r'[a-z0-9][a-z0-9-]*', label) or not pattern or '//' in pattern
            or pattern.startswith('/') or Path(pattern).is_absolute() or '..' in Path(pattern).parts):
        raise argparse.ArgumentTypeError('Use LABEL=relative/glob (lowercase label, no absolute path, empty segment or ..)')
    return label, pattern


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest='command', required=True)
    c = sub.add_parser('collect')
    c.add_argument('--job', required=True)
    c.add_argument('--output', required=True)
    c.add_argument('--include', action='append', type=parse_include, default=[], help='LABEL=glob relative to the repository')
    c.add_argument('--require', action='append', default=[], help='LABEL that must stage at least one file')
    c.add_argument('--job-status', choices=('success', 'failure', 'cancelled'))
    c.add_argument('--suite')
    v = sub.add_parser('verdict')
    v.add_argument('--run-dir', required=True)
    v.add_argument('--suite', required=True, choices=('functional', 'recovery'))
    v.add_argument('--output', required=True)
    args = parser.parse_args(argv)
    if args.command == 'collect':
        unknown = set(args.require) - {label for label, _ in args.include}
        if unknown:
            parser.error('Required label without --include: ' + ','.join(sorted(unknown)))
        index, status = collect(args.job, args.output, args.include, set(args.require), args.job_status, args.suite)
        print(f"EVIDENCE {index['result']}: {len(index['files'])} files, {len(index['excluded'])} excluded, "
              f"{len(index['redactions'])} redacted, missing={[m['label'] + ':' + m['reason'] for m in index['missing']]}", flush=True)
        return status
    result = verdict(args.run_dir, args.suite)
    out = Path(args.output)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    for row in result['failures']:
        print('FAIL', row['check'], row.get('detail') or '', flush=True)
    print(('PASS' if result['ok'] else 'FAIL') + f" {args.suite} suite: A + faults {result['scope']['faults'] or 'none'}; not run {result['scope']['notRun']}", flush=True)
    return 0 if result['ok'] else 1


if __name__ == '__main__':
    sys.exit(main())
