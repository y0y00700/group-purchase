"""Run the browser purchase flow with fresh local Compose volumes."""

import concurrent.futures
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
from uuid import uuid4


ROOT = Path(__file__).resolve().parents[1]
FRONTEND = ROOT / 'frontend'


def main():
    saga = runpy.run_path(str(ROOT / 'scripts/check-saga.py'))
    member = saga['member']
    if not member.JAR.is_file():
        raise SystemExit('Build :member-service:bootJar before running browser verification.')
    playwright = FRONTEND / 'node_modules/@playwright/test/cli.js'
    if not playwright.is_file():
        raise SystemExit('Run npm ci in frontend before running browser verification.')

    suffix = uuid4().hex[:10]
    project = f'group-purchase-022-e2e-{suffix}'
    env = dict(os.environ, WEB_PORT='8070')
    compose_command = ['docker', 'compose', '-p', project, '--profile', 'web']

    def compose(*args, capture=False, check=True, timeout=None):
        return subprocess.run(
            [*compose_command, *args], cwd=ROOT, env=env, check=check,
            capture_output=capture, text=True, encoding='utf-8', timeout=timeout,
        )

    print(f'Browser verification project: {project}', flush=True)
    try:
        compose('up', '-d', '--wait', '--wait-timeout', '150', 'kafka-init')
        compose('wait', 'kafka-init', timeout=150)
        for name, topic in (
            ('PAYMENT_COMMAND_TOPIC_ID', 'gp.payment.commands.v1'),
            ('PURCHASE_RESULT_TOPIC_ID', 'gp.payment.results.v1'),
        ):
            description = compose(
                'exec', '-T', 'kafka', '/opt/kafka/bin/kafka-topics.sh',
                '--bootstrap-server', 'kafka:19092', '--describe', '--topic', topic, capture=True,
            )
            match = re.search(r'TopicId:\s+(\S+)', description.stdout)
            if match is None:
                raise RuntimeError(f'No Kafka topic ID for {topic}')
            env[name] = match[1]
        env.update(
            PURCHASE_INBOX_ENABLED='true', PURCHASE_INBOX_BOOTSTRAP_MODE='from-origin',
            PAYMENT_INBOX_ENABLED='true', PAYMENT_INBOX_BOOTSTRAP_MODE='from-origin',
            PAYMENT_WORKER_ENABLED='true',
        )
        compose(
            'up', '--build', '-d', '--wait', '--wait-timeout', '240',
            'web', 'member-service', 'group-purchase-service', 'payment-service', 'pg-mock',
        )
        saga['gateway_routes_ready'](8000)

        def prepare(index):
            role = 'SELLER' if index == 12 else 'BUYER'
            credentials = {'loginId': f'fronte2e_{suffix}_{index}', 'password': uuid4().hex}
            member.prepare(credentials['loginId'], credentials['password'], role)
            return credentials

        with concurrent.futures.ThreadPoolExecutor(max_workers=3) as pool:
            accounts = list(pool.map(prepare, range(13)))

        subprocess.run(
            ['node', str(playwright), 'test'], cwd=FRONTEND, check=True,
            env=dict(env, FRONTEND_E2E_ACCOUNTS=json.dumps({'seller': accounts[-1], 'buyers': accounts[:-1]})),
        )
    finally:
        if compose('stop', check=False).returncode != 0:
            raise RuntimeError(f'Could not stop {project}')


if __name__ == '__main__':
    main()
