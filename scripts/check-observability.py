"""019 isolated product evidence. Preserves every source, row and named volume.

Default: real scrape/auth, provisioned dashboards, normal product and DB/committed comparisons.
--lifecycle: real Kafka/DB/receiver faults, default 10m repeat, recovery, JAR and full restart.
Only the explicit group-purchase-019 project and full host-port override are accepted.
"""
import argparse
import base64
import hashlib
from datetime import datetime, timezone
import importlib.util
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

ROOT = Path(__file__).resolve().parents[1]


def load(name, file):
    spec = importlib.util.spec_from_file_location(name, ROOT / "scripts" / file)
    result = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(result)
    return result


saga = load("observation_saga", "check-saga.py")


def http(port, path, token=None, method="GET", body=None, headers=None):
    fields = dict(headers or {})
    if token:
        fields["Authorization"] = "Bearer " + token
    request = urllib.request.Request(f"http://127.0.0.1:{port}{path}", method=method, headers=fields, data=body)
    started = time.monotonic()
    try:
        response = urllib.request.urlopen(request, timeout=6)
    except urllib.error.HTTPError as error:
        response = error
    with response:
        return response.status, response.read(), dict(response.headers), time.monotonic() - started


def secret(name):
    return (ROOT / "secrets" / name).read_text().strip()


class Verification(saga.Verification):
    def __init__(self, args):
        super().__init__(args)
        self.prefix += ["-f", "infrastructure/notification-mock/compose-verification.yml", "-f", "infrastructure/observability/compose-verification.yml"]
        self.env.update(POSTGRES_PORT="19432", PG_MOCK_POSTGRES_PORT="19433", KAFKA_PORT="19092")
        # The local member tool uses the same isolated DB and Config endpoint as these products.
        original_environment = saga.member.environment

        def member_environment():
            result = original_environment()
            result.update(CONFIG_SERVER_URL="http://127.0.0.1:19888", POSTGRES_PORT="19432")
            result.update(SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:19432/member?currentSchema=app&connectTimeout=3&socketTimeout=5",
                          SPRING_DATASOURCE_USERNAME="member_app")
            return result

        saga.member.environment = member_environment
        self.activation = self.output / "activation.json"
        if self.activation.exists():
            self.env.update(json.loads(self.activation.read_text()))

    def close(self):
        for process in self.processes:
            self.kill(process)
        for stream in self.streams:
            stream.close()

    def query(self, expr, at=None):
        params = {"query": expr}
        if at is not None:
            params["time"] = at
        status, raw, _, _ = http(19990, "/api/v1/query?" + urllib.parse.urlencode(params))
        assert status == 200, (expr, status)
        result = json.loads(raw)
        assert result["status"] == "success", result
        return result["data"]["result"]

    def scalar(self, expr):
        result = self.query(expr)
        return float(result[0]["value"][1]) if len(result) == 1 else None

    def wait(self, check, seconds=150, label="condition"):
        end = time.monotonic() + seconds
        while time.monotonic() < end:
            try:
                result = check()
                if result:
                    return result
            except (OSError, subprocess.CalledProcessError, KeyError, ValueError):
                pass
            time.sleep(1)
        raise AssertionError("Timed out: " + label)

    def activate(self):
        super().activate()
        topic = "gp.notification.requests.v1"
        self.env.update(NOTIFICATION_INBOX_ENABLED="true", NOTIFICATION_INBOX_BOOTSTRAP_MODE="from-origin",
                        NOTIFICATION_REQUEST_TOPIC_ID=self.tool("topic-id", "--topic", topic)[0]["topicId"])
        self.compose("up", "-d", "--no-deps", "--wait", "--wait-timeout", "180", "notification-service")
        names = ("PAYMENT_COMMAND_TOPIC_ID", "PURCHASE_RESULT_TOPIC_ID", "PAYMENT_INBOX_ENABLED", "PAYMENT_INBOX_BOOTSTRAP_MODE",
                 "PURCHASE_INBOX_ENABLED", "PURCHASE_INBOX_BOOTSTRAP_MODE", "PURCHASE_RESULT_PARTITIONS", "PAYMENT_COMMAND_PARTITIONS",
                 "PURCHASE_OUTBOX_POLL_MS", "PAYMENT_OUTBOX_POLL_MS", "NOTIFICATION_INBOX_ENABLED", "NOTIFICATION_INBOX_BOOTSTRAP_MODE", "NOTIFICATION_REQUEST_TOPIC_ID")
        self.activation.write_text(json.dumps({k: self.env[k] for k in names}, indent=2), encoding="utf-8")

    def scrape(self):
        endpoints = {"config-server": 19888, "eureka-server": 19761, "api-gateway": 19900, "member": 19081,
                     "group-purchase": 19080, "payment": 19083, "notification": 19084, "pg-mock": 19082}
        observed = {}
        for name, port in endpoints.items():
            token = secret("scrape_" + name.replace("-", "_"))
            status, raw, headers, elapsed = http(port, "/actuator/prometheus", token, headers={"Cookie": "GP_SESSION=invalid-session"})
            assert status == 200 and "Set-Cookie" not in headers and elapsed < 5, (name, status, elapsed)
            text = raw.decode()
            assert "jvm_memory_used_bytes" in text and f'service="{name}"' in text, name
            (self.output / (name + ".prom")).write_text(text, encoding="utf-8")
            observed[name] = {"seconds": elapsed, "series": sum(bool(line) and not line.startswith("#") for line in text.splitlines())}
            for method, path, credential in [("GET", "/actuator/prometheus", None), ("GET", "/actuator/prometheus", secret("pg_mock_api_credential")),
                                             ("POST", "/actuator/prometheus", token), ("HEAD", "/actuator/prometheus", token),
                                             ("GET", "/actuator/%70rometheus", token), ("GET", "/actuator/prometheus/", token), ("GET", "/actuator/prometheus;x=1", token)]:
                assert http(port, path, credential, method)[0] in (400, 401, 403, 404, 405), (name, method, path)
            forbidden = re.findall(r'(?:member_id|request_id|message_id|payment_attempt_id|error_code|idempotency_key|session_id|url)="', text)
            assert not forbidden, (name, forbidden)
        assert http(19000, "/actuator/prometheus", secret("scrape_api_gateway"))[0] == 404
        self.wait(lambda: self.scalar('sum(up{target_type="app"})') == 8, label="all eight Prometheus app targets UP")
        self.wait(lambda: self.scalar('sum(observation_snapshot_success{source="db"})') == 4, label="all owner DB snapshots")
        self.passed("eight actual scrapes auth aliases method no-session labels target UP", targets=observed)

    def dashboards(self):
        import base64
        auth = base64.b64encode(("admin:" + secret("grafana_admin_password")).encode()).decode()
        headers = {"Authorization": "Basic " + auth}
        for uid in ("019-service", "019-work", "019-alerts"):
            def provisioned():
                status, raw, _, _ = http(19300, "/api/dashboards/uid/" + uid, headers=headers)
                if status != 200 or not json.loads(raw).get("meta", {}).get("provisioned"):
                    return None
                return raw
            raw = self.wait(provisioned, 120, "Grafana ready and provisioned " + uid)
            (self.output / (uid + ".json")).write_bytes(raw)
        self.passed("three dashboards provisioned without manual setup")

    def database(self, query, db="notification"):
        user, file = {"notification": ("notification_app", "notification_password")}[db]
        script = f'export PGPASSWORD="$(cat /run/secrets/{file})"\npsql -X -w -h 127.0.0.1 -U {user} -d {db} -v ON_ERROR_STOP=1 -At -c ' + shlex.quote(query) + "\n"
        return self.compose("exec", "-T", "postgres", "sh", "-s", input=script.encode()).stdout.decode().strip()

    def comparisons(self):
        self.wait(lambda: self.scalar('sum(messaging_consumer_valid)') == 3, label="three committed observation groups valid")
        snapshots = self.query('work_items{service="group-purchase"}')
        for state in ("READY", "IN_FLIGHT", "RETRY_WAIT", "SUSPENDED", "PUBLISHED"):
            actual = int(self.sql(f"SELECT count(*) FROM app.outbox_messages WHERE status='{state}'"))
            self.wait(lambda: self.scalar(f'work_items{{service="group-purchase",kind="OUTBOX",state="{state}"}}') == actual, label="Outbox DB comparison " + state)
        sample = self.query('work_latency_samples{service="group-purchase",state="APPROVED"}')
        assert sample and float(sample[0]["value"][1]) > 0
        sql = self.sql("SELECT percentile_cont(0.95) WITHIN GROUP(ORDER BY extract(epoch FROM result_applied_at-accepted_at)) FROM app.saga_payment_attempts WHERE result='APPROVED' AND progress='APPLIED' AND result_applied_at>=clock_timestamp()-interval '15 minutes'")
        self.wait(lambda: abs(self.scalar('work_latency_p95_seconds{service="group-purchase",state="APPROVED"}') - float(sql)) < .000001,
                  label="completed window p95 matches latest owner DB")
        offsets = {}
        for service, group, topic in [("group-purchase", "group-purchase-service.payment-results.v1", "gp.payment.results.v1"),
                                       ("payment", "payment-commands-v1", "gp.payment.commands.v1"), ("notification", "notification-service.requests.v1", "gp.notification.requests.v1")]:
            command = self.compose("exec", "-T", "kafka", "/opt/kafka/bin/kafka-consumer-groups.sh", "--bootstrap-server", "kafka:19092", "--describe", "--group", group).stdout.decode()
            (self.output / (service + "-offsets.txt")).write_text(command, encoding="utf-8")
            rows = [line.split() for line in command.splitlines() if topic in line]
            assert len(rows) == 3, command
            # CLI columns GROUP TOPIC PARTITION CURRENT-OFFSET LOG-END-OFFSET LAG ...
            distance = sum(int(row[4]) - int(row[3]) for row in rows)
            self.wait(lambda: self.scalar(f'messaging_consumer_lag{{service="{service}"}}') == distance, label="Kafka committed/end comparison")
            offsets[service] = distance
        plans = self.sql("EXPLAIN (ANALYZE, BUFFERS) SELECT percentile_cont(0.95) WITHIN GROUP(ORDER BY extract(epoch FROM result_applied_at-accepted_at)) FROM app.saga_payment_attempts WHERE result_applied_at>=clock_timestamp()-interval '15 minutes'")
        (self.output / "query-plan.txt").write_text(plans, encoding="utf-8")
        self.passed("owner SQL state window p95 and actual committed/end offsets match", lag=offsets, windowP95=float(sql))

    def receipts(self, name=None, status=None, after=0):
        code, raw, _, _ = http(19090, f"/receipts?after={after}&limit=100", secret("operations_alert_read_credential"))
        assert code == 200
        result = []
        for row in json.loads(raw):
            payload = json.loads(row["payload"])
            if any((name is None or a["labels"]["alertname"] == name) and (status is None or a["status"] == status) for a in payload["alerts"]):
                result.append(dict(row, decoded=payload))
        return result

    def save_receipts(self):
        rows, after = [], 0
        while True:
            batch = self.receipts(after=after)
            if not batch:
                break
            rows += batch
            after = batch[-1]["id"]
        (self.output / "operations-receipts.json").write_text(json.dumps(rows, indent=2), encoding="utf-8")
        return rows

    def faults(self):
        before = self.save_receipts()
        cursor = before[-1]["id"] if before else 0
        self.compose("stop", "kafka")
        outage = time.time()
        g, parts = self.seed()
        attempt = self.request(parts, 0)["paymentAttemptId"]
        self.wait(lambda: self.scalar('sum(messaging_kafka_connected)') == 0, 90, "Kafka Admin failure")
        first = self.wait(lambda: self.receipts("KafkaUnavailable", "firing", cursor), 180, "independent firing during Kafka outage")[0]
        services = {a["labels"]["service"] for a in first["decoded"]["alerts"] if a["labels"]["alertname"] == "KafkaUnavailable"}
        assert services == {"payment", "notification", "group-purchase"}, services
        self.passed("real Kafka outage three services grouped into independent durable notification", purchase=g, attempt=attempt, outageAt=outage, firstReceivedAt=first["received_at"])
        self.compose("stop", "postgres")
        self.wait(lambda: self.scalar('observation_snapshot_success{service="group-purchase",source="db"}') == 0, 90, "DB failure observation")
        code, raw, _, elapsed = http(19080, "/actuator/prometheus", secret("scrape_group_purchase"))
        assert code == 200 and elapsed < 3
        assert 'observation_snapshot_success{environment="docker",service="group-purchase",source="db"} 0.0' in raw.decode()
        frozen_at = self.scalar('observation_snapshot_last_success_timestamp{service="group-purchase",source="db"}')
        frozen = {json.dumps(r["metric"], sort_keys=True): r["value"][1] for r in self.query('work_items{service="group-purchase"}')}
        assert frozen and any(float(value) > 0 for value in frozen.values())
        until = time.monotonic() + 22
        while time.monotonic() < until:
            assert http(19080, "/actuator/prometheus", secret("scrape_group_purchase"))[0] == 200
            time.sleep(1)
        assert self.scalar('sum(up{target_type="app"})') == 8
        assert self.scalar('observation_snapshot_last_success_timestamp{service="group-purchase",source="db"}') == frozen_at
        assert {json.dumps(r["metric"], sort_keys=True): r["value"][1] for r in self.query('work_items{service="group-purchase"}')} == frozen
        self.wait(lambda: self.receipts("ObservationUnavailable", "firing", cursor), 180, "DB collection alert")
        self.passed("DB stopped while Kafka stopped scrape remains bounded previous snapshot retained and collection failure received", scrapeSeconds=elapsed, retainedLastSuccess=frozen_at)
        self.compose("start", "postgres")
        self.wait(lambda: self.scalar('sum(observation_snapshot_success{source="db"})') == 4, 180, "same apps recover DB collection")
        # Keep Kafka down for the real 5m retry alert and default 10m repeat. Product thresholds are unchanged.
        self.wait(lambda: self.query('ALERTS{alertname="OutboxRetryProlonged",alertstate="firing"}'), 450, "persisted first failure exceeds five minutes")
        status, raw, _, _ = http(19993, "/api/v2/alerts")
        am = json.loads(raw)
        retries = [a for a in am if a["labels"].get("alertname") == "OutboxRetryProlonged"]
        assert retries and all(a["status"]["inhibitedBy"] for a in retries), retries
        self.passed("five minute Outbox retries remain active and are inhibited by shared Kafka dependency")
        repeat = self.wait(lambda: next((r for r in self.receipts("KafkaUnavailable", "firing", cursor)
                                         if r["received_at"] - first["received_at"] >= 590), None), 850, "default ten minute repeat")
        self.passed("actual default ten minute repeat without changing configuration", firstAt=first["received_at"], repeatAt=repeat["received_at"], seconds=repeat["received_at"] - first["received_at"])
        self.receiver_failure()
        self.compose("start", "kafka")
        self.wait(lambda: self.scalar('sum(messaging_kafka_connected)') == 3, 180, "Kafka observation recovers")
        self.paid(parts, 0)
        self.wait(lambda: self.sql(f"SELECT result_applied_at IS NOT NULL FROM app.saga_payment_attempts WHERE id='{attempt}'") == "t", 180, "same accepted attempt reaches applied")
        self.wait(lambda: self.receipts("KafkaUnavailable", "resolved", cursor), 180, "Kafka resolved receipts")
        self.wait(lambda: self.scalar('sum(messaging_consumer_lag)') == 0, 180, "committed lag converges after recovery")
        self.passed("same preserved payment ID recovers and committed lag converges with resolved receipt", attempt=attempt, purchase=g)
        self.save_receipts()

    def receiver_failure(self):
        before = self.save_receipts()
        cursor = before[-1]["id"] if before else 0
        failed_before = self.scalar('sum(alertmanager_notification_requests_failed_total{integration="webhook"})') or 0
        self.compose("stop", "operations-alert-receiver")
        try:
            self.wait(lambda: self.scalar('up{service="operations-alert-receiver"}') == 0, 60, "receiver target down")
            self.wait(lambda: (self.scalar('sum(alertmanager_notification_requests_failed_total{integration="webhook"})') or 0) > failed_before,
                      180, "actual webhook request delivery failure")
        finally:
            self.compose("start", "operations-alert-receiver")
        self.wait(lambda: self.receipts("AlertDeliveryFailed", "firing", cursor), 180, "receiver recovers and retries still firing alert")
        self.passed("actual receiver outage increments request failure counter and recovers still firing notification", failuresBefore=failed_before,
                    failuresAfter=self.scalar('sum(alertmanager_notification_requests_failed_total{integration="webhook"})'))

    def resume_after_repeat(self):
        # This resumes only local verification after a diagnosed check failure; no evidence is skipped.
        if not any(r["check"].startswith("actual default ten minute repeat") and r["seconds"] >= 590 for r in self.evidence):
            raise RuntimeError("No completed default repeat evidence; run --lifecycle")
        case = next(r for r in reversed(self.evidence) if r["check"].startswith("real Kafka outage"))
        attempt, purchase = str(uuid.UUID(case["attempt"])), str(uuid.UUID(case["purchase"]))
        cursor = self.save_receipts()[-1]["id"]
        self.receiver_failure()
        self.compose("start", "kafka")
        self.wait(lambda: self.scalar('sum(messaging_kafka_connected)') == 3, 180, "Kafka observation recovers")
        self.wait(lambda: self.sql(f"SELECT progress||':'||result||':'||(result_applied_at IS NOT NULL)::text FROM app.saga_payment_attempts WHERE id='{attempt}'") == "APPLIED:APPROVED:true",
                  180, "same accepted payment completes after preserved outage")
        pg = self.pg.reconcile(attempt)
        assert len(pg["ledger"]) == 1 and pg["ledger"][0]["kind"] == "APPROVAL", pg
        (self.output / "same-id-pg-recovery.json").write_text(json.dumps(pg, indent=2), encoding="utf-8")
        self.wait(lambda: self.receipts("KafkaUnavailable", "resolved", cursor), 180, "Kafka resolved receipts")
        self.wait(lambda: self.scalar('sum(messaging_consumer_lag)') == 0 and self.scalar('sum(messaging_consumer_valid)') == 3, 180, "valid committed lag converges")
        self.passed("same preserved payment ID recovers with one PG approval and resolved; valid lag converges", attempt=attempt, purchase=purchase)

    def held_source(self, pending=False):
        """Actual invalid Kafka source, retained DLT and evidence-based 018 termination."""
        login, password = "obs019_operator_" + uuid.uuid4().hex[:10], uuid.uuid4().hex + "Ab7!"
        saga.member.prepare(login, password, roles="OPERATOR")
        operator = saga.Session(self.args.gateway).login(login, password)

        def operation(path, method="GET", body=None):
            key = uuid.uuid4().hex if method == "POST" else None
            def send():
                response = operator.call("/api/operations/notification" + path, method, body, key)
                if response[0] in (502, 503, 504):
                    return None  # bound Eureka/Gateway convergence; preserve the same idempotency key
                assert response[0] in (200, 202), response
                return response[2]
            return self.wait(send, 120, "operator route convergence " + path)

        operation("/partitions")

        probe = ROOT / "services/notification-service/build/libs/notification-service-0.0.1-SNAPSHOT-notification-probe.jar"

        def kafka(mode, topic, *extra):
            raw = self.command([self.java, "-jar", str(probe), "kafka-" + mode, "--bootstrap", self.args.bootstrap, "--topic", topic, *extra]).stdout.decode()
            return [json.loads(line) for line in raw.splitlines() if line.startswith("{")]

        manifest = self.output / "held-verification.json"
        if pending:
            previous = json.loads(manifest.read_text())
            path = (self.output / previous["file"]).resolve()
            if not path.is_relative_to(self.output) or path.read_bytes() != b'{"broken":true}':
                raise RuntimeError("Controlled source proof mismatch; preserve and investigate")
            ack = previous["ack"]
        else:
            path = self.output / ("controlled-invalid-" + uuid.uuid4().hex + ".json")
            path.write_bytes(b'{"broken":true}')
            ack = kafka("send", "gp.notification.requests.v1", "--file", str(path), "--key", str(uuid.uuid4()), "--partition", "2")[0]
            manifest.write_text(json.dumps({"file": path.name, "ack": ack}, indent=2), encoding="utf-8")
        before = self.save_receipts()
        cursor = before[-1]["id"] if before else 0
        held = self.wait(lambda: next((p for p in operation("/partitions")["items"] if p["partition"] == 2 and p["state"] == "HALTED" and p["failure_offset"] == ack["offset"]), None), 120, "actual invalid source HALTED")
        failure = operation("/failures/" + held["failure_id"])
        source = operation("/failures/" + held["failure_id"] + "/source")
        (self.output / "held-source.json").write_text(json.dumps(source, indent=2), encoding="utf-8")
        self.wait(lambda: self.database(f"SELECT dlt_state FROM app.inbox_failures WHERE failure_id='{held['failure_id']}'") == "DLT_STORED", 120, "retained actual DLT")
        dlt = kafka("read", "gp.notification.requests.dlt.v1")
        envelopes = [json.loads(base64.b64decode(r["value"])) for r in dlt]
        assert any(r["failureId"] == held["failure_id"] and base64.b64decode(r["valueBase64"]) == path.read_bytes() for r in envelopes)
        self.wait(lambda: self.receipts("PartitionHeld", "firing", 0 if pending else cursor), 150, "persistent HALTED intervention alert")
        reconciliation = {"failure": failure, "offset": ack["offset"], "invalidBytesSha256": hashlib.sha256(path.read_bytes()).hexdigest(),
                          "processedAtSource": self.database(f"SELECT count(*) FROM app.inbox_processed_messages WHERE topic_id='{held['topic_id']}' AND partition=2 AND offset_value={ack['offset']}")}
        assert reconciliation["processedAtSource"] == "0"
        proof = self.output / "held-reconciliation.json"
        proof.write_text(json.dumps(reconciliation, indent=2), encoding="utf-8")
        target = dict(kind="SOURCE", id=held["failure_id"], consumerGroup=failure["consumer_group"], consumerRole=failure["consumer_role"],
                      topic=failure["topic"], topicId=failure["topic_id"], partition=2, offset=ack["offset"], holdVersion=held["hold_version"])
        evidence = dict(kind="CONTROLLED_TEST_RECORD", sourceSha256=failure["sourceSha256"], producerReference=str(path.relative_to(ROOT)),
                        producerSha256=hashlib.sha256(path.read_bytes()).hexdigest(), reconciliationReference=str(proof.relative_to(ROOT)),
                        reconciliationSha256=hashlib.sha256(proof.read_bytes()).hexdigest(), invalidConfirmed=True, noOmittedEffects=True,
                        checkedAt=datetime.now(timezone.utc).isoformat())
        command = dict(action="TERMINATE_SOURCE", target=target, expectedVersion=held["hold_version"], reasonCode="CONTROLLED_VERIFICATION",
                       reason="019 controlled invalid envelope rejected before business handler; raw source and DLT retained", evidence=evidence)
        request = operation("/requests", "POST", command)
        finished = self.wait(lambda: (r if (r := operation("/requests/" + request["requestId"]))["status"] == "COMPLETED" else None), 150, "018 evidence-based termination")
        self.wait(lambda: self.receipts("PartitionHeld", "resolved", cursor), 150, "held intervention resolved")
        assert self.database(f"SELECT count(*) FROM app.inbox_failures WHERE failure_id='{held['failure_id']}' AND dlt_state='DLT_STORED'") == "1"
        self.passed("actual invalid source HALTED and DLT retained; 018 evidence termination and resolved", failure=held["failure_id"], offset=ack["offset"], request=finished["id"])
        self.save_receipts()

    def lag_growth(self):
        """Keep the observation app running while its business consumer is disabled."""
        self.env["NOTIFICATION_INBOX_ENABLED"] = "false"
        self.compose("up", "-d", "--no-deps", "--wait", "--wait-timeout", "180", "notification-service")
        self.wait(lambda: self.scalar('messaging_consumer_valid{service="notification"}') == 1, 90, "disabled consumer keeps valid observer")
        g, _ = self.seed()
        self.wait(lambda: (self.scalar('messaging_consumer_lag{service="notification"}') or 0) > 0, 120, "known committed lag grows with consumer disabled")
        command = ["exec", "-T", "kafka", "/opt/kafka/bin/kafka-consumer-groups.sh", "--bootstrap-server", "kafka:19092", "--describe", "--group", "notification-service.requests.v1"]

        def offsets():
            output = self.compose(*command).stdout.decode()
            return [line.split() for line in output.splitlines() if "gp.notification.requests.v1" in line]

        before = offsets()
        expected = sum(int(r[4]) - int(r[3]) for r in before)
        self.wait(lambda: self.scalar('messaging_consumer_lag{service="notification"}') == expected, 90, "nonzero lag matches real end minus committed")
        # Two complete collection intervals must not move commits or apply business rows.
        end = time.monotonic() + 32
        while time.monotonic() < end:
            assert self.database(f"SELECT count(*) FROM app.notifications WHERE group_purchase_id='{g}'") == "0"
            time.sleep(1)
        after = offsets()
        assert {int(r[2]): int(r[3]) for r in before} == {int(r[2]): int(r[3]) for r in after}
        self.env["NOTIFICATION_INBOX_ENABLED"] = "true"
        self.compose("up", "-d", "--no-deps", "--wait", "--wait-timeout", "180", "notification-service")
        self.wait(lambda: self.database(f"SELECT count(*) FROM app.notifications WHERE group_purchase_id='{g}'") == "12", 150, "same committed group applies all retained messages")
        self.wait(lambda: self.scalar('messaging_consumer_lag{service="notification"}') == 0, 150, "lag converges after resuming business consumer")
        self.passed("valid committed lag grows while observer never advances commits or business state; same group recovers", purchase=g, lag=expected, committedBefore={r[2]: r[3] for r in before})

    def pg_failure(self):
        before = self.save_receipts()
        cursor = before[-1]["id"] if before else 0
        self.compose("stop", "pg-mock-postgres")
        try:
            self.wait(lambda: self.scalar('observation_snapshot_success{service="pg-mock",source="db"}') == 0, 90, "PG owner DB observation fails")
            code, _, _, elapsed = http(19082, "/actuator/prometheus", secret("scrape_pg_mock"))
            assert code == 200 and elapsed < 3
            self.wait(lambda: any(a["labels"].get("service") == "pg-mock" for row in self.receipts("ObservationUnavailable", "firing", cursor)
                                  for a in row["decoded"]["alerts"]), 180, "PG DB failure receipt")
        finally:
            self.compose("start", "pg-mock-postgres")
        self.wait(lambda: self.scalar('observation_snapshot_success{service="pg-mock",source="db"}') == 1, 150, "same PG app recovers observation")
        self.passed("PG owner DB outage preserves bounded legacy and new scrape gauges and independently alerts", scrapeSeconds=elapsed)
        self.save_receipts()

    def restart(self):
        physical_before = self.save_receipts()
        count = self.scalar("operations_alert_receipts_total")
        series = self.scalar("prometheus_tsdb_head_series")
        historical_at = time.time() - 30
        historical = self.query('up{service="prometheus"}', at=historical_at)
        assert historical
        self.compose("restart", "operations-alert-receiver", "alertmanager", "prometheus", "grafana")
        self.wait(lambda: self.scalar("operations_alert_receipts_total") >= count, 150, "receiver ledger survives restart")
        assert self.query('up{service="prometheus"}', at=historical_at) == historical
        self.dashboards()
        self.compose("down")
        self.compose("up", "-d", "--wait", "--wait-timeout", "150", "prometheus", "alertmanager", "grafana", "operations-alert-receiver")
        self.wait(lambda: self.scalar("operations_alert_receipts_total") >= count, 90, "observation-only cold startup without Kafka DB Config or Eureka")
        self.passed("observation-only cold startup independent of all business infrastructure")
        self.compose("up", "-d", "--wait", "--wait-timeout", "300")
        self.wait(lambda: self.scalar('sum(up{target_type="app"})') == 8, 150, "full down/up target recovery")
        self.wait(lambda: self.scalar("operations_alert_receipts_total") >= count, 150, "full down/up ledger retained")
        physical_after = {r["id"]: r for r in self.save_receipts()}
        assert all(physical_after.get(r["id"]) == r for r in physical_before)
        assert self.query('up{service="prometheus"}', at=historical_at) == historical
        self.dashboards()
        self.passed("four observation services and full Compose down/up retain historical Prometheus sample ledger dashboard", receiptsBefore=count, headSeriesBefore=series, historicalAt=historical_at)

    def windows_jar(self):
        # Genuine product JAR on the host; uses same isolated DB and read-only observation identity.
        file = ROOT / "services/group-purchase-service/build/libs/group-purchase-service-0.0.1-SNAPSHOT.jar"
        env = dict(self.env, CONFIG_SERVER_URL="http://127.0.0.1:19888", SPRING_PROFILES_ACTIVE="local",
                   SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:19432/group_purchase?currentSchema=app&connectTimeout=3&socketTimeout=5",
                   SPRING_DATASOURCE_USERNAME="group_purchase_app", APP_MESSAGING_KAFKA_BOOTSTRAP_SERVERS=self.args.bootstrap,
                   SPRING_DATASOURCE_PASSWORD=secret("group_purchase_password"), APP_AUTH_INTERNAL_CREDENTIAL=secret("group_purchase_internal_credential"),
                   APP_OBSERVATION_SCRAPE_CREDENTIAL=secret("scrape_group_purchase"))
        log = (self.output / "host-product.log").open("wb")
        process = subprocess.Popen([self.java, "-jar", str(file), "--server.port=19180", "--eureka.client.enabled=false", "--app.inbox.enabled=false", "--app.outbox.enabled=false", "--app.saga.recovery-enabled=false", "--app.operations.worker-enabled=false"], cwd=ROOT, env=env, stdout=log, stderr=subprocess.STDOUT)
        prometheus_container = None
        try:
            self.wait(lambda: http(19180, "/actuator/prometheus", secret("scrape_group_purchase"))[0] == 200, 120, "host product scrape")
            self.wait(lambda: 'source="db"} 1.0' in http(19180, "/actuator/prometheus", secret("scrape_group_purchase"))[1].decode(), 60, "host DB snapshot")
            config = self.output / "host-product-prometheus.yml"
            config.write_text('''global:
  scrape_interval: 2s
  scrape_timeout: 1s
scrape_configs:
  - job_name: host-product
    metrics_path: /actuator/prometheus
    authorization:
      credentials_file: /run/secrets/scrape_group_purchase
    static_configs:
      - targets: ["host.docker.internal:19180"]
''', encoding="utf-8")
            name = "group-purchase-019-host-metrics-" + uuid.uuid4().hex[:8]
            image = re.search(r"image:\s+(prom/prometheus:\S+)", (ROOT / "compose.yml").read_text()).group(1)
            command = ["docker", "run", "-d", "--rm", "--name", name, "--label", "com.docker.compose.project=group-purchase-019",
                       "--network", "group-purchase-019_default", "-p", "127.0.0.1:19991:9090",
                       "--mount", f"type=bind,source={config.resolve()},target=/etc/prometheus/prometheus.yml,readonly",
                       "--mount", f"type=bind,source={(ROOT / 'secrets/scrape_group_purchase').resolve()},target=/run/secrets/scrape_group_purchase,readonly"]
            if os.name != "nt":
                command += ["--add-host", "host.docker.internal:host-gateway"]
            prometheus_container = self.command(command + [image]).stdout.decode().strip()

            def observed(expr):
                status, raw, _, _ = http(19991, "/api/v1/query?" + urllib.parse.urlencode({"query": expr}))
                if status != 200:
                    return False
                data = json.loads(raw).get("data", {}).get("result", [])
                return len(data) == 1 and float(data[0]["value"][1]) == 1

            self.wait(lambda: observed('up{job="host-product"}'), 90, "real Prometheus scrapes host product JAR")
            self.wait(lambda: observed('observation_snapshot_success{source="db"}'), 60, "real Prometheus sees host DB snapshot")
            self.passed("host product JAR and actual independent Prometheus scrape same isolated DB observation", platform=os.name)
        finally:
            if prometheus_container:
                self.command(["docker", "stop", prometheus_container])
            process.terminate()
            try:
                process.wait(timeout=30)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=10)
            log.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project", default="group-purchase-019", choices=["group-purchase-019"])
    parser.add_argument("--gateway", type=int, default=19000)
    parser.add_argument("--pg", default="http://127.0.0.1:19082")
    parser.add_argument("--bootstrap", default="localhost:19092")
    parser.add_argument("--output", type=Path, default=ROOT / ".tmp/019-baseline/product")
    parser.add_argument("--lifecycle", action="store_true")
    parser.add_argument("--current", action="store_true", help="Inspect current scrape/dashboards without creating more product data")
    parser.add_argument("--lag-only", action="store_true", help="Supplement an existing activated 019 stack with actual lag growth/recovery")
    parser.add_argument("--resume", action="store_true", help="Resume after saved successful default repeat and a diagnosed later verification failure")
    parser.add_argument("--finish", action="store_true", help="Resume the saved controlled held source then verify host JAR and storage")
    parser.add_argument("--storage-only", action="store_true", help="Verify observation-only cold start and complete down/up persistence")
    args = parser.parse_args()
    verification = Verification(args)
    try:
        verification.scrape()
        verification.dashboards()
        if args.storage_only:
            verification.evidence = json.loads((verification.output / "storage-stage-evidence.json").read_text())
            verification.restart()
        elif args.finish:
            verification.evidence = json.loads((verification.output / "final-stage-evidence.json").read_text())
            verification.held_source(pending=True)
            verification.windows_jar()
            verification.restart()
        elif args.resume:
            verification.evidence = json.loads((verification.output / "resume-evidence.json").read_text())
            verification.resume_after_repeat()
            verification.accounts()
            verification.lag_growth()
            verification.held_source()
            verification.windows_jar()
            verification.restart()
        elif args.lag_only:
            verification.accounts()
            verification.lag_growth()
            verification.pg_failure()
        elif not args.current:
            verification.activate()
            verification.accounts()
            verification.normal()
            verification.comparisons()
            if args.lifecycle:
                verification.faults()
                verification.lag_growth()
                verification.pg_failure()
                verification.held_source()
                verification.windows_jar()
                verification.restart()
        verification.save_receipts()
    finally:
        if args.lifecycle or args.lag_only or args.resume or args.finish:
            # Restore fault dependencies without resetting any row, offset or volume.
            verification.compose("start", "postgres", "pg-mock-postgres", "kafka", "operations-alert-receiver")
        verification.close()


if __name__ == "__main__":
    main()
