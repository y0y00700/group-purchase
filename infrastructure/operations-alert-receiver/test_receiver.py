from copy import deepcopy
from contextlib import closing
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import sqlite3
import tempfile
import threading
import unittest
from receiver import Ledger, server, validate


class ReceiverTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.path = Path(self.tmp.name) / "ledger.sqlite"
        self.ledger = Ledger(self.path)
        self.write, self.read = "a" * 32, "b" * 32
        self.http = server(self.ledger, self.write, self.read, ("127.0.0.1", 0))
        self.thread = threading.Thread(target=self.http.serve_forever, daemon=True)
        self.thread.start()
        self.payload = {"version": "4", "status": "firing", "alerts": [{"fingerprint": "0123456789abcdef",
            "status": "firing", "startsAt": "2026-12-02T00:00:00Z", "endsAt": "0001-01-01T00:00:00Z",
            "labels": {"alertname": "KafkaUnavailable", "environment": "docker", "service": "payment", "cause": "KAFKA"},
            "annotations": {"summary": "Kafka unavailable", "dashboard": "http://untrusted.invalid/not-fetched"}}]}

    def tearDown(self):
        self.http.shutdown()
        self.http.server_close()
        self.thread.join()
        self.tmp.cleanup()

    def call(self, path="/alerts", method="POST", token=None, payload=None, extra=None):
        headers = {"Authorization": "Bearer " + (self.write if token is None else token), "Content-Type": "application/json"}
        headers.update(extra or {})
        connection = http.client.HTTPConnection(*self.http.server_address, timeout=3)
        body = json.dumps(self.payload if payload is None else payload).encode() if method == "POST" else None
        connection.request(method, path, body, headers)
        response = connection.getresponse()
        result = response.status, response.read(), dict(response.getheaders())
        connection.close()
        return result

    def test_http_ack_only_after_commit_and_deduplicate_logical_restart(self):
        self.assertEqual(self.call()[0], 200)
        self.assertEqual(len(Ledger(self.path).read("/receipts", 0, 10)), 1)
        # Simulate ACK loss: the caller ignores it and resends the exact same request.
        self.assertEqual(self.call()[0], 200)
        self.assertEqual(len(self.ledger.read("/receipts", 0, 10)), 2)
        self.assertEqual(self.ledger.read("/alerts", 0, 10)[0]["receipt_count"], 2)
        self.assertEqual(len(Ledger(self.path).read("/alerts", 0, 10)), 1)

    def test_resolved_is_monotonic_and_new_start_is_new_occurrence(self):
        self.call()
        resolved = deepcopy(self.payload)
        resolved["status"] = resolved["alerts"][0]["status"] = "resolved"
        resolved["alerts"][0]["endsAt"] = "2026-12-02T00:01:00Z"
        self.assertEqual(self.call(payload=resolved)[0], 200)
        self.call()  # old delayed firing must not regress the logical status
        self.assertEqual(self.ledger.read("/alerts", 0, 10)[0]["status"], "resolved")
        self.payload["alerts"][0]["startsAt"] = "2026-12-02T00:02:00Z"
        self.call()
        self.assertEqual(len(self.ledger.read("/alerts", 0, 10)), 2)

    def test_lock_returns_503_and_recovers_without_success_receipt(self):
        db = self.ledger.connect()
        db.execute("BEGIN IMMEDIATE")
        try:
            self.assertEqual(self.call()[0], 503)
            self.assertEqual(self.ledger.read("/receipts", 0, 10), [])
        finally:
            db.rollback()
            db.close()
        self.assertEqual(self.call()[0], 200)

    def test_actual_commit_failure_rolls_back_physical_and_logical(self):
        with closing(self.ledger.connect()) as db:
            db.executescript("""CREATE TABLE parent(id INTEGER PRIMARY KEY);
                CREATE TABLE invalid(id INTEGER REFERENCES parent(id) DEFERRABLE INITIALLY DEFERRED);
                CREATE TRIGGER fail_commit AFTER INSERT ON receipts BEGIN INSERT INTO invalid VALUES(1); END;""")
        self.assertEqual(self.call()[0], 503)
        self.assertEqual(self.ledger.read("/receipts", 0, 10), [])
        self.assertEqual(self.ledger.read("/alerts", 0, 10), [])
        with closing(self.ledger.connect()) as db:
            db.execute("DROP TRIGGER fail_commit")
        self.assertEqual(self.call()[0], 200)

    def test_actual_read_only_sqlite_write_failure_returns_503_without_receipt(self):
        original = self.ledger.connect
        self.ledger.connect = lambda: sqlite3.connect(self.path.as_uri() + "?mode=ro", uri=True, timeout=.2)
        try:
            self.assertEqual(self.call()[0], 503)
            self.assertEqual(self.ledger.read("/receipts", 0, 10), [])
            self.assertEqual(self.ledger.read("/alerts", 0, 10), [])
        finally:
            self.ledger.connect = original
        self.assertEqual(self.call()[0], 200)

    def test_write_read_auth_routes_method_size_and_fields(self):
        self.assertEqual(self.call(token=self.read)[0], 401)
        self.assertEqual(self.call(path="/metrics", method="GET")[0], 401)
        self.assertEqual(self.call(path="/metrics", method="GET", token=self.read)[0], 200)
        self.assertEqual(self.call(path="/alerts/alias")[0], 404)
        self.assertEqual(self.call(extra={"Content-Type": "text/plain"})[0], 415)
        # Reject the declared size before reading/allocating a body. Do not send a body
        # after rejection: Windows may reset a connection with unread oversized bytes.
        oversized = http.client.HTTPConnection(*self.http.server_address, timeout=3)
        oversized.putrequest("POST", "/alerts")
        oversized.putheader("Authorization", "Bearer " + self.write)
        oversized.putheader("Content-Type", "application/json")
        oversized.putheader("Content-Length", str(1024 * 1024 + 1))
        oversized.endheaders()
        self.assertEqual(oversized.getresponse().status, 413)
        oversized.close()
        invalid = deepcopy(self.payload)
        invalid["alerts"][0]["labels"]["secret"] = "excluded"
        self.assertNotIn("secret", validate(invalid)["alerts"][0]["labels"])
        invalid["alerts"] *= 65
        self.assertEqual(self.call(payload=invalid)[0], 400)
        self.assertEqual(self.call(path="/receipts?limit=101", method="GET", token=self.read)[0], 400)
        self.assertEqual(self.call(path="/receipts", method="GET", token=self.read)[2]["Cache-Control"], "no-store")

    def test_multi_alert_transaction_and_metrics_durable(self):
        second = deepcopy(self.payload["alerts"][0])
        second["fingerprint"] = "1123456789abcdef"
        second["labels"]["service"] = "group-purchase"
        self.payload["alerts"].append(second)
        self.assertEqual(self.call()[0], 200)
        self.assertEqual(len(self.ledger.read("/alerts", 0, 10)), 2)
        self.assertIn("operations_alert_receipts_total 1", Ledger(self.path).metrics())
        self.assertEqual(self.ledger.read("/receipts", 1, 10), [])

    def test_real_http_proxy_drops_ack_after_backend_commit_then_retry_is_one_logical_alert(self):
        backend = self.http.server_address

        class DropAck(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                connection = http.client.HTTPConnection(*backend, timeout=3)
                connection.request("POST", "/alerts", self.rfile.read(int(self.headers["Content-Length"])),
                                   {"Content-Type": "application/json", "Authorization": "Bearer " + "a" * 32})
                response = connection.getresponse()
                assert response.status == 200
                response.read()  # backend has committed and returned an ACK
                connection.close()
                self.close_connection = True  # caller receives EOF without the ACK

        proxy = ThreadingHTTPServer(("127.0.0.1", 0), DropAck)
        thread = threading.Thread(target=proxy.serve_forever, daemon=True)
        thread.start()
        caller = http.client.HTTPConnection(*proxy.server_address, timeout=3)
        try:
            caller.request("POST", "/alerts", json.dumps(self.payload), {"Content-Type": "application/json"})
            with self.assertRaises(http.client.RemoteDisconnected):
                caller.getresponse()
            self.assertEqual(len(self.ledger.read("/receipts", 0, 10)), 1)
            self.assertEqual(self.call()[0], 200)
            self.assertEqual(len(self.ledger.read("/receipts", 0, 10)), 2)
            self.assertEqual(len(self.ledger.read("/alerts", 0, 10)), 1)
        finally:
            caller.close()
            proxy.shutdown()
            proxy.server_close()
            thread.join()


if __name__ == "__main__":
    unittest.main()
