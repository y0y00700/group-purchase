"""021 evidence staging, exclusions, missing-evidence status and suite verdict contracts."""
import hashlib
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parent


def load(name, filename):
    spec = importlib.util.spec_from_file_location(name, ROOT / filename)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


evidence = load('ci_evidence_under_test', 'ci-evidence.py')
suite = load('ci_suite_under_test', 'ci-system-suite.py')
ENV = dict(GITHUB_EVENT_NAME='pull_request', GITHUB_SHA='merge-sha', PR_HEAD_SHA='head-sha', GITHUB_RUN_ID='42',
           GITHUB_RUN_ATTEMPT='2', GITHUB_SERVER_URL='https://github.com', GITHUB_REPOSITORY='owner/repo', RUNNER_OS='Linux')


def write(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(value if isinstance(value, str) else json.dumps(value), encoding='utf-8')


class CollectTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name) / 'repo'
        self.out = Path(self.tmp.name) / 'stage'
        src = self.root / '.tmp' / 'run'
        write(src / 'results.json', [{'check': 'ok'}])
        write(src / 'lease.json', {'owner_token': 'lease-uuid', 'nextSession': '3/B8', 'setCookie': False, 'password': None})
        write(src / 'b' / 'accounts.local.json', [{'login': 'x', 'note': 'path denied before content'}])
        write(src / 'evidence-history' / 'b' / 'accounts.local.json' / '1.json', [{'login': 'x'}])
        write(src / 'members.json', [{'login': 'x', 'password': 'p'}])
        write(src / 'headers.json', {'sent': 'Authorization: Bearer abcdefghijklmnop'})
        write(src / 'app.log', 'line one\nCookie JSESSIONID=abc123 seen\nline three\n')
        write(src / 'probe.jar', 'binary')
        write(self.root / 'secrets' / 'db_password.txt', 'p')

    def tearDown(self):
        self.tmp.cleanup()

    def run_collect(self, includes, required=(), status=None):
        return evidence.collect('job', self.out, includes, set(required), status, root=self.root, env=ENV)

    def test_stages_only_allowed_content_and_hashes_staged_bytes(self):
        original = (self.root / '.tmp/run/app.log').read_bytes()
        index, status = self.run_collect([('run', '.tmp/run/**/*'), ('secrets', 'secrets/*')])
        self.assertEqual(status, 0)
        staged = {f['path'] for f in index['files']}
        self.assertEqual(staged, {'run/dot-tmp/run/results.json', 'run/dot-tmp/run/lease.json', 'run/dot-tmp/run/app.log'})
        self.assertEqual({f['source'] for f in index['files']}, {'.tmp/run/results.json', '.tmp/run/lease.json', '.tmp/run/app.log'})
        reasons = {e['path'].rsplit('/', 1)[-1]: e['reason'] for e in index['excluded']}
        self.assertEqual(reasons['accounts.local.json'], 'denied-path')
        self.assertEqual(reasons['1.json'], 'denied-path')  # archived copy under a .local. directory
        self.assertEqual(reasons['members.json'], 'sensitive-key:password')
        self.assertEqual(reasons['headers.json'], 'sensitive-value')
        self.assertEqual(reasons['probe.jar'], 'extension')
        self.assertEqual(reasons['db_password.txt'], 'denied-path')
        log = (self.out / 'run/dot-tmp/run/app.log').read_text(encoding='utf-8')
        self.assertNotIn('JSESSIONID', log)
        self.assertEqual(index['redactions'], [{'path': 'run/dot-tmp/run/app.log', 'lines': 1}])
        self.assertEqual((self.root / '.tmp/run/app.log').read_bytes(), original)  # originals untouched
        for row in index['files']:
            self.assertEqual(hashlib.sha256((self.out / row['path']).read_bytes()).hexdigest(), row['sha256'])
        self.assertEqual(index['missing'][0]['label'], 'secrets')
        self.assertEqual((index['source']['checkoutSha'], index['source']['prHeadSha']), ('merge-sha', 'head-sha'))
        self.assertEqual(index['source']['runUrl'], 'https://github.com/owner/repo/actions/runs/42')
        # upload-artifact drops hidden paths at any depth: no staged segment may start with '.'.
        hidden = [p for p in self.out.rglob('*') if p.name.startswith('.')]
        self.assertEqual(hidden, [])

    def test_required_empty_fails_unless_job_already_failed(self):
        index, status = self.run_collect([('tests', 'build/**/*.xml')], ['tests'], 'success')
        self.assertEqual((status, index['result'], index['missing'][0]['reason']), (2, 'incomplete', 'required-empty'))
        written = json.loads((self.out / 'evidence-index.json').read_text(encoding='utf-8'))
        self.assertEqual(written['result'], 'incomplete')  # index is still produced for upload
        self.out = Path(self.tmp.name) / 'stage-2'
        index, status = self.run_collect([('tests', 'build/**/*.xml')], ['tests'], 'failure')
        self.assertEqual((status, index['result'], index['missing'][0]['reason']), (0, 'incomplete', 'not-generated-after-failure'))

    def test_only_excluded_candidates_still_count_as_empty(self):
        index, status = self.run_collect([('accounts', '.tmp/run/b/*')], ['accounts'], 'success')
        self.assertEqual((status, index['missing'][0]['excludedCandidates']), (2, 1))

    def test_rejects_widened_or_escaping_patterns(self):
        for bad in ('run=.tmp/020//**/*', 'run=/etc/*', 'run=../x/*', 'Run=a/*', 'run='):
            with self.assertRaises(Exception, msg=bad):
                evidence.parse_include(bad)
        self.assertEqual(evidence.parse_include('run=.tmp/020/ci-1/**/*'), ('run', '.tmp/020/ci-1/**/*'))

    def test_refuses_to_mix_with_existing_staging(self):
        write(self.out / 'old.json', {})
        with self.assertRaises(SystemExit):
            self.run_collect([('run', '.tmp/run/*')])


def stable(path, errors=()):
    write(path, {'errors': list(errors), 'stableSeconds': 30})


def a_run(root, name='ci-1'):
    run = root / name
    write(run / 'manifest.json', {'project': 'group-purchase-020-' + name})
    write(run / 'activation.json', {'state': 'active'})
    write(run / 'results.json', [{'check': s} for s in evidence.FUNCTIONAL_STAGES])
    write(run / 'fixture.json', {'complete': True})
    stable(run / 'reconciliation-final.json')
    write(run / 'negative-contracts.json', {'checks': [{}] * 8})
    return run


def add_case(run, name, completed='2026-12-04T01:00:00+00:00', state='PASS'):
    write(run / 'b' / name / 'case.json', {'state': state, 'completedAt': completed})
    stable(run / 'b' / name / 'reconciliation-final.json')


class VerdictTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def recovery(self):
        run = a_run(self.root)
        for name in evidence.RECOVERY_CASES:
            add_case(run, name)
        stable(run / 'b' / 'manual-20261204T010500' / 'reconciliation-final.json')
        return run

    def failed(self, run, suite):
        result = evidence.verdict(run, suite)
        return result['ok'], [f['check'] for f in result['failures']]

    def test_functional_is_a_only(self):
        run = a_run(self.root)
        self.assertEqual(self.failed(run, 'functional'), (True, []))
        self.assertIn('B1', evidence.verdict(run, 'functional')['scope']['notRun'])
        self.assertEqual(self.failed(run, 'recovery')[0], False)  # A alone is never a recovery success
        add_case(run, 'B1')
        self.assertEqual(self.failed(run, 'functional'), (False, ['functional suite injected no fault']))

    def test_recovery_requires_exactly_selected_cases_and_final_reconciliation(self):
        run = self.recovery()
        ok, failures = self.failed(run, 'recovery')
        self.assertTrue(ok, failures)
        self.assertEqual(evidence.verdict(run, 'recovery')['scope']['faults'], ['B1', 'B5', 'B9'])
        add_case(run, 'B9', completed='2026-12-04T01:05:00.233000+00:00')  # same second as the final directory
        self.assertTrue(self.failed(run, 'recovery')[0])
        add_case(run, 'B9', completed='2026-12-04T01:05:01+00:00')
        self.assertIn('final stable reconciliation after B1/B5/B9', self.failed(run, 'recovery')[1])
        add_case(run, 'B9')
        add_case(run, 'B2')
        self.assertIn('recovery suite ran exactly B1/B5/B9', self.failed(run, 'recovery')[1])

    def test_recovery_rejects_failed_case_unstable_or_early_final(self):
        run = self.recovery()
        add_case(run, 'B5', state='FAILED')
        self.assertIn('B5 case PASS', self.failed(run, 'recovery')[1])
        run = a_run(self.root, 'ci-2')
        for name in evidence.RECOVERY_CASES:
            add_case(run, name, completed='2026-12-04T02:00:00+00:00')
        stable(run / 'b' / 'manual-20261204T010500' / 'reconciliation-final.json')
        self.assertIn('final stable reconciliation after B1/B5/B9', self.failed(run, 'recovery')[1])
        run = a_run(self.root, 'ci-3')
        stable(run / 'reconciliation-final.json', errors=[{'ledger': 'PG'}])
        self.assertIn('A stable reconciliation: no differences, >=30s stable', self.failed(run, 'functional')[1])


class SuiteTests(unittest.TestCase):
    def test_first_failing_phase_stops_without_retry_or_verdict(self):
        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(suite, 'ROOT', Path(tmp)), \
                mock.patch.object(suite.subprocess, 'run', side_effect=[mock.Mock(returncode=0), mock.Mock(returncode=0),
                                                                         mock.Mock(returncode=3)]) as run:
            self.assertEqual(suite.main(['--suite', 'recovery', '--run', 'ci-9']), 3)
            self.assertEqual(run.call_count, 3)
            record = json.loads((Path(tmp) / '.tmp/020/ci-9/ci-suite.json').read_text(encoding='utf-8'))
            self.assertEqual([p['phase'] for p in record['phases']], ['prepare --build', 'activate', 'functional'])
            self.assertEqual(record['verdict'], {'ok': False, 'reason': 'phase failed: functional'})
            self.assertFalse(any('--retry-failed' in c.args[0] for c in run.call_args_list))

    def test_recovery_phase_order_and_existing_run_refused(self):
        self.assertEqual([' '.join(p) for p in suite.RECOVERY[3:]], ['faults --scenario B1', 'faults --scenario B5', 'faults --scenario B9', 'reconcile'])
        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(suite, 'ROOT', Path(tmp)):
            write(Path(tmp) / '.tmp/020/old/manifest.json', {})
            with self.assertRaises(SystemExit):
                suite.main(['--suite', 'functional', '--run', 'old'])
            with self.assertRaises(SystemExit):
                suite.main(['--suite', 'functional', '--run', 'Bad_Slug'])
            self.assertFalse((Path(tmp) / '.tmp/020/Bad_Slug').exists())


if __name__ == '__main__':
    unittest.main()
