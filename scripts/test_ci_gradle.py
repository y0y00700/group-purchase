import importlib.util
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('ci_gradle', Path(__file__).with_name('ci-gradle.py'))
ci = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ci)

RATE_LIMIT = ("A problem occurred configuring root project 'group-purchase'.\n"
              "Could not resolve all artifacts for configuration 'classpath'.\n"
              'Received status code 429 from server: Too Many Requests\n')


class GradleRetryTests(unittest.TestCase):
    def test_only_plugin_configuration_rate_limit_is_retryable(self):
        self.assertTrue(ci.retryable(RATE_LIMIT))
        self.assertFalse(ci.retryable('Received status code 429 from server'))
        self.assertFalse(ci.retryable(RATE_LIMIT.replace('429', '404')))

    def test_tasks_started_never_retry_even_with_rate_limit_text(self):
        self.assertFalse(ci.retryable('> Task :member-service:test FAILED\n' + RATE_LIMIT))
        self.assertFalse(ci.retryable('> Task :member-service:compileJava\n' + RATE_LIMIT))

    def test_rate_limit_then_success_preserves_arguments(self):
        with patch.object(ci, 'run_attempt', side_effect=[(1, RATE_LIMIT), (0, 'BUILD SUCCESSFUL')]) as run, \
                patch.object(ci.time, 'sleep') as sleep:
            self.assertEqual(0, ci.main([':member-service:bootJar', '--no-daemon']))
            self.assertEqual(2, run.call_count)
            self.assertEqual([':member-service:bootJar', '--no-daemon'], run.call_args.args[0])
            sleep.assert_called_once_with(30)

    def test_exhausted_rate_limit_fails_after_three_attempts(self):
        with patch.object(ci, 'run_attempt', return_value=(7, RATE_LIMIT)) as run, \
                patch.object(ci.time, 'sleep') as sleep:
            self.assertEqual(7, ci.main(['help']))
            self.assertEqual(3, run.call_count)
            self.assertEqual([30, 60], [c.args[0] for c in sleep.call_args_list])

    def test_product_or_test_failure_is_not_retried(self):
        with patch.object(ci, 'run_attempt', return_value=(9, '> Task :test FAILED')) as run, \
                patch.object(ci.time, 'sleep') as sleep:
            self.assertEqual(9, ci.main(['build']))
            run.assert_called_once()
            sleep.assert_not_called()

    def test_success_runs_once(self):
        with patch.object(ci, 'run_attempt', return_value=(0, 'BUILD SUCCESSFUL')) as run, \
                patch.object(ci.time, 'sleep') as sleep:
            self.assertEqual(0, ci.main(['build']))
            run.assert_called_once()
            sleep.assert_not_called()

    @unittest.skipUnless(os.name == 'posix', 'Runs with the actual bash subprocess in Linux CI')
    def test_actual_subprocess_retry_before_tasks(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'gradlew').write_text('''if [ ! -e first-attempt ]; then
  touch first-attempt
  echo "Could not resolve all artifacts for configuration 'classpath'."
  echo 'Received status code 429 from server: Too Many Requests'
  exit 13
fi
echo '> Task :help'
echo 'BUILD SUCCESSFUL'
''', encoding='utf-8')
            with patch.object(ci, 'ROOT', root), patch.object(ci.time, 'sleep') as sleep:
                self.assertEqual(0, ci.main(['help', '--no-daemon']))
                sleep.assert_called_once_with(30)


if __name__ == '__main__':
    unittest.main()
