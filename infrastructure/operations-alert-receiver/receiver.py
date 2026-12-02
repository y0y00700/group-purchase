"""Independent operations evidence. Never invokes supplied URLs or business recovery APIs."""
from datetime import datetime, timezone
from contextlib import closing
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import hmac
import json
import os
import re
import sqlite3
import time
from urllib.parse import urlsplit, parse_qs

MAX_BODY = 1024 * 1024
LABELS = {"alertname", "environment", "service", "cause", "dependency", "severity", "source", "kind", "state", "job", "instance", "group", "topic"}
ANNOTATIONS = {"summary", "description", "dashboard", "runbook"}


def timestamp(value):
    if not isinstance(value, str) or len(value) > 64:
        raise ValueError("Invalid timestamp")
    parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if parsed.tzinfo is None:
        raise ValueError("Timestamp requires timezone")
    return parsed.astimezone(timezone.utc).isoformat()


def fields(value, allowed, max_length):
    if not isinstance(value, dict) or len(value) > 32:
        raise ValueError("Invalid fields")
    result = {}
    for key, text in value.items():
        if not isinstance(key, str) or not isinstance(text, str) or len(text) > max_length:
            raise ValueError("Invalid field")
        if key in allowed:
            result[key] = text
    return result


def validate(payload):
    if not isinstance(payload, dict) or payload.get("version") != "4" or payload.get("status") not in ("firing", "resolved"):
        raise ValueError("Invalid webhook")
    alerts = payload.get("alerts")
    if not isinstance(alerts, list) or not 1 <= len(alerts) <= 64 or payload.get("truncatedAlerts", 0) != 0:
        raise ValueError("Invalid or truncated alerts")
    result = []
    for a in alerts:
        if not isinstance(a, dict) or a.get("status") not in ("firing", "resolved") or not re.fullmatch("[0-9a-f]{16}", a.get("fingerprint", "")):
            raise ValueError("Invalid alert")
        labels = fields(a.get("labels"), LABELS, 256)
        if not all(labels.get(k) for k in ("alertname", "environment", "service", "cause")):
            raise ValueError("Missing identity labels")
        start, end = timestamp(a.get("startsAt")), timestamp(a.get("endsAt"))
        if a["status"] == "resolved" and end < start:
            raise ValueError("Invalid resolution time")
        result.append(dict(fingerprint=a["fingerprint"], startsAt=start, endsAt=end, status=a["status"],
                           labels=labels, annotations=fields(a.get("annotations", {}), ANNOTATIONS, 4096)))
    return {"status": payload["status"], "alerts": result}


class Ledger:
    def __init__(self, path):
        self.path = str(path)
        with closing(self.connect()) as db:
            db.executescript("""
                PRAGMA journal_mode=WAL;
                CREATE TABLE IF NOT EXISTS receipts(
                    id INTEGER PRIMARY KEY AUTOINCREMENT, received_at REAL NOT NULL, status TEXT NOT NULL, payload TEXT NOT NULL);
                CREATE TABLE IF NOT EXISTS receipt_alerts(
                    receipt_id INTEGER NOT NULL REFERENCES receipts(id), fingerprint TEXT NOT NULL,
                    starts_at TEXT NOT NULL, status TEXT NOT NULL, ends_at TEXT NOT NULL, labels TEXT NOT NULL, annotations TEXT NOT NULL);
                CREATE TABLE IF NOT EXISTS alerts(
                    fingerprint TEXT NOT NULL, starts_at TEXT NOT NULL, status TEXT NOT NULL, ends_at TEXT NOT NULL,
                    labels TEXT NOT NULL, annotations TEXT NOT NULL, first_received_at REAL NOT NULL, last_received_at REAL NOT NULL,
                    receipt_count INTEGER NOT NULL, PRIMARY KEY(fingerprint,starts_at));
            """)

    def connect(self):
        db = sqlite3.connect(self.path, timeout=0.2)
        db.execute("PRAGMA foreign_keys=ON")
        db.execute("PRAGMA synchronous=FULL")
        return db

    def persist(self, payload):
        now = time.time()
        db = self.connect()
        try:
            db.execute("BEGIN IMMEDIATE")
            receipt = db.execute("INSERT INTO receipts(received_at,status,payload) VALUES(?,?,?)",
                                 (now, payload["status"], json.dumps(payload, separators=(",", ":")))).lastrowid
            for alert in payload["alerts"]:
                values = (alert["fingerprint"], alert["startsAt"], alert["status"], alert["endsAt"],
                          json.dumps(alert["labels"], sort_keys=True), json.dumps(alert["annotations"], sort_keys=True))
                db.execute("INSERT INTO receipt_alerts VALUES(?,?,?,?,?,?,?)", (receipt, *values))
                db.execute("""INSERT INTO alerts VALUES(?,?,?,?,?,?,?,?,1)
                    ON CONFLICT(fingerprint,starts_at) DO UPDATE SET
                        status=CASE WHEN alerts.status='resolved' THEN alerts.status ELSE excluded.status END,
                        ends_at=CASE WHEN alerts.status='resolved' THEN alerts.ends_at ELSE excluded.ends_at END,
                        annotations=CASE WHEN alerts.status='resolved' THEN alerts.annotations ELSE excluded.annotations END,
                        last_received_at=excluded.last_received_at, receipt_count=alerts.receipt_count+1""", (*values, now, now))
            db.commit()
            return receipt
        except BaseException:
            db.rollback()
            raise
        finally:
            db.close()

    def read(self, resource, after, limit):
        with closing(self.connect()) as db:
            db.row_factory = sqlite3.Row
            if resource == "/receipts":
                return [dict(r) for r in db.execute("SELECT * FROM receipts WHERE id>? ORDER BY id LIMIT ?", (after, limit))]
            return [dict(r) for r in db.execute("SELECT rowid AS cursor,* FROM alerts WHERE rowid>? ORDER BY rowid LIMIT ?", (after, limit))]

    def metrics(self):
        with closing(self.connect()) as db:
            count, last = db.execute("SELECT count(*),coalesce(max(received_at),0) FROM receipts").fetchone()
            states = dict(db.execute("SELECT status,count(*) FROM alerts GROUP BY status"))
        return (f"# TYPE operations_alert_receipts_total counter\noperations_alert_receipts_total {count}\n"
                f"# TYPE operations_alert_last_received_timestamp gauge\noperations_alert_last_received_timestamp {last}\n"
                + "".join(f'operations_alert_logical{{state="{state}"}} {states.get(state,0)}\n' for state in ("firing", "resolved")))


def server(ledger, write_secret, read_secret, address=("0.0.0.0", 8090)):
    if write_secret == read_secret or any(not re.fullmatch(r"[A-Za-z0-9_-]{32,128}", s) for s in (write_secret, read_secret)):
        raise ValueError("Dedicated distinct read/write credentials required")

    class Handler(BaseHTTPRequestHandler):
        def setup(self):
            super().setup()
            self.connection.settimeout(4)

        def log_message(self, *_):
            pass

        def reply(self, code, body=b"", content_type="application/json"):
            self.send_response(code)
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def authenticated(self, secret):
            values = self.headers.get_all("Authorization", [])
            return len(values) == 1 and hmac.compare_digest(values[0].encode(), ("Bearer " + secret).encode())

        def do_POST(self):
            if self.path != "/alerts":
                return self.reply(404)
            if not self.authenticated(write_secret):
                return self.reply(401)
            if self.headers.get_content_type() != "application/json":
                return self.reply(415)
            lengths = self.headers.get_all("Content-Length", [])
            if self.headers.get("Transfer-Encoding") or len(lengths) != 1 or not lengths[0].isdigit():
                return self.reply(400)
            size = int(lengths[0])
            if size > MAX_BODY:
                return self.reply(413)
            try:
                raw = self.rfile.read(size)
                if len(raw) != size:
                    return self.reply(400)
                payload = validate(json.loads(raw))
            except (ValueError, TypeError, KeyError, RecursionError, TimeoutError):
                return self.reply(400)
            try:
                receipt = ledger.persist(payload)
            except sqlite3.Error:
                return self.reply(503)
            self.reply(200, json.dumps({"receiptId": receipt}).encode())

        def do_GET(self):
            parsed = urlsplit(self.path)
            if self.path == "/health":
                return self.reply(200, b'{"status":"UP"}')
            if parsed.path not in ("/metrics", "/receipts", "/alerts"):
                return self.reply(404)
            if not self.authenticated(read_secret):
                return self.reply(401)
            try:
                if self.path == "/metrics":
                    return self.reply(200, ledger.metrics().encode(), "text/plain; version=0.0.4")
                query = parse_qs(parsed.query, strict_parsing=True)
                if set(query) - {"after", "limit"} or any(len(v) != 1 for v in query.values()):
                    raise ValueError()
                after, limit = int(query.get("after", [0])[0]), int(query.get("limit", [50])[0])
                if after < 0 or not 1 <= limit <= 100:
                    raise ValueError()
                self.reply(200, json.dumps(ledger.read(parsed.path, after, limit)).encode())
            except (ValueError, TypeError):
                self.reply(400)
            except sqlite3.Error:
                self.reply(503)

    return ThreadingHTTPServer(address, Handler)


if __name__ == "__main__":
    data = Path(os.environ.get("ALERT_LEDGER", "/data/operations-alerts.sqlite"))
    data.parent.mkdir(parents=True, exist_ok=True)
    secret_dir = Path(os.environ.get("SECRET_DIR", "/run/secrets"))
    server(Ledger(data), (secret_dir / "operations_alert_write_credential").read_text().strip(),
           (secret_dir / "operations_alert_read_credential").read_text().strip()).serve_forever()
