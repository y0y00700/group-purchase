"""Run Gradle in Linux CI; retry only HTTP 429 during plugin configuration.

No Gradle task may have started. Test, compilation and product failures keep their
original exit status and are never retried. Arguments are passed without a shell.
"""
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time

ROOT = Path(__file__).resolve().parents[1]


def retryable(log):
    return ("Could not resolve all artifacts for configuration 'classpath'" in log
            and 'Received status code 429 from server' in log
            and not re.search(r'^> Task\s', log, re.MULTILINE))


def run_attempt(arguments):
    with tempfile.TemporaryFile(mode='w+', encoding='utf-8') as log:
        with subprocess.Popen(['bash', str(ROOT / 'gradlew'), *arguments, '--console=plain'],
                              cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                              text=True, encoding='utf-8', errors='replace') as process:
            for line in process.stdout:
                sys.stdout.write(line)
                sys.stdout.flush()
                log.write(line)
            status = process.wait()
        log.seek(0)
        return status, log.read()


def main(arguments):
    if not arguments:
        print('Usage: python3 scripts/ci-gradle.py <Gradle tasks/options>', file=sys.stderr)
        return 2
    for attempt in range(3):
        status, log = run_attempt(arguments)
        if status == 0 or attempt == 2 or not retryable(log):
            return status
        delay = 30 * (attempt + 1)
        print(f'Plugin repository HTTP 429 before task execution; retry {attempt + 1}/2 in {delay}s.',
              flush=True)
        time.sleep(delay)


if __name__ == '__main__':
    raise SystemExit(main(sys.argv[1:]))
