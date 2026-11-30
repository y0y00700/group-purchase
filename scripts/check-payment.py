"""015 product Kafka -> payment DB -> PG HTTP -> Outbox -> Kafka verification.

Uses fresh UUIDs and preserves DBs/topics/volumes. --lifecycle also stops/restarts only
payment-service, kills dedicated host JVMs, and briefly stops dependencies separately.
Run in an explicitly dedicated Compose project with the 014 control override.
"""
import argparse
import concurrent.futures
import json
import os
from pathlib import Path
import shutil
import subprocess
import time
import uuid

import importlib.util

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("pg_check", ROOT / "scripts/check-pg-mock.py")
pg_module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(pg_module)


def wait(check, timeout=90, label="condition"):
    deadline = time.monotonic() + timeout
    last = None
    while time.monotonic() < deadline:
        try:
            value = check()
            if value:
                return value
        except (subprocess.CalledProcessError, OSError) as error:
            last = type(error).__name__
        time.sleep(0.25)
    raise AssertionError("Timed out: " + label + "; last=" + str(last))


class Verification:
    def __init__(self, args):
        self.args = args
        self.output = args.output.resolve()
        self.output.mkdir(parents=True, exist_ok=True)
        default_java = str(Path(os.environ["JAVA_HOME"]) / "bin" / ("java.exe" if os.name == "nt" else "java")) if os.environ.get("JAVA_HOME") else "java"
        self.java = args.java or default_java
        self.env = dict(os.environ)
        self.env.update(COMPOSE_PROJECT_NAME=args.project)
        self.compose_prefix = ["docker", "compose", "-p", args.project, "-f", "compose.yml", "-f", "infrastructure/pg-mock/compose-verification.yml"]
        self.probe = ROOT / "services/payment-service/build/libs/payment-service-0.0.1-SNAPSHOT-payment-probe.jar"
        self.product = ROOT / "services/payment-service/build/libs/payment-service-0.0.1-SNAPSHOT.jar"
        self.crash = ROOT / "services/payment-service/build/libs/payment-service-0.0.1-SNAPSHOT-crash-probe.jar"
        self.pg = pg_module.PgClient(args.pg)
        self.evidence = []
        self.processes = []
        self.handles = []

    def command(self, argv, **kwargs):
        return subprocess.run(argv, cwd=ROOT, env=self.env, check=True, capture_output=True, timeout=120, **kwargs)

    def compose(self, *argv, **kwargs):
        return self.command(self.compose_prefix + list(argv), **kwargs)

    def tool(self, mode, *args):
        result = self.command([self.java, "-jar", str(self.probe), mode, "--bootstrap", self.args.bootstrap, *args])
        return [json.loads(line) for line in result.stdout.decode("utf-8").splitlines() if line.startswith("{")]

    def sql(self, query, pg=False):
        service, db, user, secret = ("pg-mock-postgres", "pg_mock", "mock_pg_app", "pg_mock_password") if pg else ("postgres", "payment", "payment_app", "payment_password")
        # Credentials stay in the container; the query contains only generated IDs and static SQL.
        script = f'export PGPASSWORD="$(cat /run/secrets/{secret})"\npsql -X -w -h 127.0.0.1 -U {user} -d {db} -v ON_ERROR_STOP=1 -At <<\'PAYMENT_SQL\'\n{query}\nPAYMENT_SQL\n'
        return self.compose("exec", "-T", service, "sh", "-s", input=script.encode()).stdout.decode().strip()

    def rows(self, query):
        return json.loads(self.sql("SELECT coalesce(json_agg(row_to_json(q)),'[]'::json) FROM (" + query + ") q"))

    def state(self, payment):
        rows = self.rows(f"SELECT * FROM app.payment_attempts WHERE payment_attempt_id='{payment}'")
        return rows[0] if rows else None

    def result(self, payment, expected):
        return wait(lambda: (r if (r := self.state(payment)) and r["result"] == expected else None), label=expected)

    def send(self, payment, kind="PaymentApprovalRequested", refund=None, amount=100, reason="BUYER_CANCELLED", sequence=1, envelope=None):
        payload = {"reasonCode": reason} if kind.endswith("StopRequested") else {"amount": amount, "currency": "KRW"}
        if kind == "PaymentApprovalRequested":
            payload["approvalDeadline"] = "2026-01-01T00:00:00.000000Z"  # A recorded deadline; 015 does not evaluate it.
        if kind == "PaymentRefundRequested":
            payload["reasonCode"] = reason
        context = {"groupPurchaseId": payment, "participationId": payment, "paymentAttemptId": payment}
        if refund:
            context["refundId"] = refund
        envelope = envelope or {"schemaVersion": 1, "messageType": kind, "messageId": str(uuid.uuid4()), "correlationId": payment,
                                "occurredAt": "2026-01-01T00:00:00.000000Z", "sequence": sequence, "context": context, "payload": payload}
        path = self.output / (envelope["messageId"] + ".json")
        path.write_text(json.dumps(envelope), encoding="utf-8")
        self.tool("send", "--file", str(path))
        return envelope

    def ledger(self, payment, approvals=1, refunds=0):
        rows = self.pg.reconcile(payment)
        assert len(rows["operations"]) == approvals + refunds, rows
        assert len(rows["ledger"]) == approvals + refunds, rows
        return rows

    def passed(self, check, **evidence):
        self.evidence.append({"check": check, **evidence})
        (self.output / "results.json").write_text(json.dumps(self.evidence, indent=2), encoding="utf-8")
        print("PASS", check, flush=True)

    def activate(self):
        identity = self.tool("topic-id")[0]["topicId"]
        self.env.update(PAYMENT_COMMAND_TOPIC_ID=identity, PAYMENT_INBOX_ENABLED="true", PAYMENT_INBOX_BOOTSTRAP_MODE="from-origin")
        self.compose("up", "-d", "--no-deps", "--wait", "--wait-timeout", "120", "payment-service")
        self.passed("product command handlers enabled with pinned topic ID", topicId=identity)

    def smoke(self):
        self.activate()
        assert self.pg.request("GET", "/actuator/health/readiness", credential=False, base=self.args.payment)[0] == 200
        assert self.pg.request("GET", "/actuator/info", credential=False, base=self.args.payment)[0] == 403
        assert self.pg.request("POST", "/api/payments", {}, credential=False, base=self.args.payment)[0] == 403
        self.passed("health public and payment HTTP entry points denied")
        payment, refund = str(uuid.uuid4()), str(uuid.uuid4())
        envelope = self.send(payment)
        approved = self.result(payment, "APPROVED")
        self.send(payment, envelope=envelope)
        self.send(payment)  # Same business, a different message ID.
        self.send(payment, "PaymentRefundRequested", refund, sequence=2)
        wait(lambda: self.rows(f"SELECT * FROM app.payment_refunds WHERE refund_id='{refund}' AND result='REFUNDED'"))
        self.send(payment, "PaymentRefundRequested", refund, sequence=3, reason="ROUND_CLOSED")
        ledger = self.ledger(payment, refunds=1)
        assert ledger["operations"][0]["amount"] == 100
        self.passed("normal duplicate approval and full refund", payment=payment, refund=refund, approvedAt=approved["approved_at"])

        declined = str(uuid.uuid4())
        assert self.pg.scenario(declined, decision="DECLINE")[0] == 200
        self.send(declined)
        self.result(declined, "DECLINED")
        assert not self.pg.reconcile(declined)["ledger"]
        self.passed("definitive decline without ledger effect", payment=declined)

        stopped = str(uuid.uuid4())
        self.send(stopped, "PaymentApprovalStopRequested")
        self.send(stopped, sequence=2)
        self.result(stopped, "STOPPED_BEFORE_APPROVAL")
        assert not self.pg.reconcile(stopped)["operations"]
        self.passed("stop preceding approval never starts PG", payment=stopped)

        late = str(uuid.uuid4())
        assert self.pg.scenario(late, processing=2500)[0] == 200
        self.send(late)
        wait(lambda: self.rows(f"SELECT * FROM app.payment_operations WHERE business_id='{late}' AND external_started"))
        self.send(late, "PaymentApprovalStopRequested", sequence=2)
        self.result(late, "APPROVED")
        self.ledger(late)
        self.passed("stop after external start preserves late approval", payment=late)

        # Isolate the intentionally held partition until all successful scenarios have completed.
        self.send(payment, "PaymentRefundRequested", str(uuid.uuid4()), sequence=4)
        wait(lambda: self.rows("SELECT * FROM app.inbox_partition_states WHERE state='HALTED'"))
        assert len(self.rows(f"SELECT * FROM app.payment_refunds WHERE payment_attempt_id='{payment}'")) == 1
        self.passed("conflicting second full refund holds source without second effect", payment=payment)
        wait(lambda: not self.rows("SELECT * FROM app.outbox_messages WHERE status<>'PUBLISHED'"))
        received = self.tool("receive", "--seconds", "3")
        by_id = {r["messageId"]: r for r in received}
        for row in self.rows("SELECT message_id,convert_from(envelope,'UTF8') AS original FROM app.outbox_messages"):
            assert by_id[row["message_id"]] == json.loads(row["original"])
        self.passed("Kafka result IDs sequences payloads match committed Outbox", uniqueResults=len(by_id))

    def host(self, name, crash_point=None, payment=None, extra=()):
        secret_dir = self.output / "host-secrets"
        secret_dir.mkdir(exist_ok=True)
        for source, target in (("payment_password", "spring.datasource.password"), ("pg_mock_api_credential", "app.pg.api-credential")):
            shutil.copyfile(ROOT / "secrets" / source, secret_dir / target)
        argv = [self.java, "-jar", str(self.crash if crash_point else self.product),
                "--spring.profiles.active=local", "--spring.config.import=configserver:http://localhost:8888,configtree:" + secret_dir.as_posix() + "/",
                "--server.port=0", "--eureka.client.enabled=false", "--app.pg.base-url=" + self.args.pg,
                "--app.inbox.enabled=true", "--app.inbox.expected-topic-id=" + self.env["PAYMENT_COMMAND_TOPIC_ID"],
                "--app.inbox.bootstrap-mode=from-origin", "--app.messaging.kafka.bootstrap-servers=" + self.args.bootstrap]
        marker = self.output / (name + ".marker")
        marker.unlink(missing_ok=True)
        if crash_point:
            argv += ["--probe.payment-id=" + payment, "--probe.point=" + crash_point, "--probe.marker=" + str(marker), "--app.outbox.enabled=false"]
        argv += list(extra)
        stream = (self.output / (name + ".log")).open("wb")
        self.handles.append(stream)
        process = subprocess.Popen(argv, cwd=ROOT, env=self.env, stdout=stream, stderr=subprocess.STDOUT,
                                   creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0)
        self.processes.append(process)
        return process, marker

    def kill(self, process):
        if process.poll() is None:
            process.kill()
            process.wait(timeout=20)

    def lifecycle(self):
        # A partition intentionally held by smoke is preserved. Use keys on another active partition.
        held = {r["partition"] for r in self.rows("SELECT partition FROM app.inbox_partition_states WHERE state='HALTED'")}
        def usable():
            while True:
                payment = str(uuid.uuid4())
                # Kafka's default keyed partitioner uses murmur2. Choose by sending only after
                # the Java tool computes it; a verification-only known active key context is simpler:
                # lifecycle runs first, before smoke creates any hold.
                if not held:
                    return payment
                raise AssertionError("Run --lifecycle in a fresh dedicated project before smoke holds a partition")
        self.compose("stop", "payment-service")
        for index, point in enumerate(("ACCEPTED", "START_COMMITTED_BEFORE_HTTP", "PG_COMPLETED_BEFORE_SAVE", "RESULT_COMMITTED_BEFORE_PUBLISH")):
            payment = usable()
            process, marker = self.host("crash-" + str(index), point, payment)
            self.send(payment)
            wait(lambda: marker.exists() or (process.poll() is not None), label=point)
            assert marker.exists() and process.wait(timeout=15) == 86, point
            work = self.rows(f"SELECT * FROM app.payment_operations WHERE payment_attempt_id='{payment}'")[0]
            if point == "ACCEPTED":
                assert not work["external_started"]
            elif point == "START_COMMITTED_BEFORE_HTTP":
                assert work["external_started"] and not self.pg.reconcile(payment)["operations"]
            elif point == "PG_COMPLETED_BEFORE_SAVE":
                assert self.state(payment)["result"] is None and len(self.pg.reconcile(payment)["ledger"]) == 1
            else:
                assert self.state(payment)["result"] == "APPROVED"
                assert self.rows(f"SELECT * FROM app.outbox_messages WHERE payment_attempt_id='{payment}' AND status='READY'")
            recovered, _ = self.host("recovered-" + str(index))
            self.result(payment, "APPROVED")  # Real 60s lease expires naturally; no test changes product lease state.
            wait(lambda: not self.rows(f"SELECT * FROM app.outbox_messages WHERE payment_attempt_id='{payment}' AND status<>'PUBLISHED'"))
            self.ledger(payment)
            self.kill(recovered)
            self.passed("JVM crash and product restart: " + point, payment=payment)

        first, _ = self.host("multi-a")
        second, _ = self.host("multi-b")
        payment, refund = usable(), str(uuid.uuid4())
        self.send(payment)
        self.result(payment, "APPROVED")
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            list(pool.map(lambda _: self.send(payment, "PaymentRefundRequested", refund, sequence=2), range(2)))
        wait(lambda: self.rows(f"SELECT * FROM app.payment_refunds WHERE refund_id='{refund}' AND result='REFUNDED'"))
        self.ledger(payment, refunds=1)
        self.passed("two product JVMs share command ownership and external work", payment=payment, refund=refund)

        for service in ("pg-mock-postgres", "pg-mock", "kafka", "postgres"):
            if service == "kafka":
                # Accept first, then prevent Kafka from delivering results. Already accepted HTTP work must continue.
                payment = usable()
                self.pg.scenario(payment, processing=2000)
                self.send(payment)
                wait(lambda: self.state(payment))
                self.compose("stop", service)
                try:
                    self.result(payment, "APPROVED")
                    assert self.rows(f"SELECT * FROM app.outbox_messages WHERE payment_attempt_id='{payment}' AND status<>'PUBLISHED'")
                finally:
                    self.compose("start", service)
            else:
                self.compose("stop", service)
                payment = usable()
                try:
                    self.send(payment)
                    if service != "postgres":
                        self.result(payment, "UNKNOWN")
                        assert self.state(payment)["approved_at"] is None
                    else:
                        time.sleep(4)
                finally:
                    self.compose("start", service)
                self.result(payment, "APPROVED")
            self.ledger(payment)
            wait(lambda: not self.rows(f"SELECT * FROM app.outbox_messages WHERE payment_attempt_id='{payment}' AND status<>'PUBLISHED'"))
            self.passed("isolated dependency outage and recovery: " + service, payment=payment)
        self.kill(first)
        self.kill(second)
        self.compose("up", "-d", "--no-deps", "--wait", "payment-service")

    def close(self):
        for process in self.processes:
            self.kill(process)
        for handle in self.handles:
            handle.close()
        # Only task-local host credential copies are removed. Existing secrets and evidence stay intact.
        secret_dir = self.output / "host-secrets"
        if secret_dir.exists():
            for path in secret_dir.iterdir():
                path.unlink()
            secret_dir.rmdir()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project", default="group-purchase-015")
    parser.add_argument("--bootstrap", default="localhost:9092")
    parser.add_argument("--pg", default="http://127.0.0.1:8082")
    parser.add_argument("--payment", default="http://127.0.0.1:8083")
    parser.add_argument("--java")
    parser.add_argument("--output", type=Path, default=ROOT / ".tmp/015-baseline/runtime")
    parser.add_argument("--lifecycle", action="store_true")
    args = parser.parse_args()
    verification = Verification(args)
    try:
        if args.lifecycle:
            verification.activate()
            verification.lifecycle()
        verification.smoke()
    finally:
        verification.close()


if __name__ == "__main__":
    main()
