"""Independent HTTP receipt ledger. Python 3.12+, standard library only.

Database, WAL and SHM share one persistent directory. No retention/deletion job.
Test faults are injected by an external verification launcher, absent from image.
"""
from datetime import datetime, timezone
from contextlib import closing
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit, parse_qs
import hashlib
import hmac
import json
import os
import sqlite3
import time
import uuid

MAX_BYTES = 65536
LINKS = ('notificationId', 'groupPurchaseId', 'roundId', 'participationId', 'buyerId', 'notificationType', 'channel')


def instant(value):
    t = datetime.strptime(value, '%Y-%m-%dT%H:%M:%S.%fZ').replace(tzinfo=timezone.utc)
    if stamp(t) != value:
        raise ValueError('time')
    return t


def stamp(t):
    return t.astimezone(timezone.utc).strftime('%Y-%m-%dT%H:%M:%S.%fZ')


def unique(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError('duplicate key')
        result[key] = value
    return result


def decode(raw):
    if len(raw) > MAX_BYTES:
        raise ValueError('size')
    return json.loads(raw.decode('utf-8', errors='strict'), object_pairs_hook=unique,
                      parse_constant=lambda _: (_ for _ in ()).throw(ValueError('constant')))


def validate(n):
    if not isinstance(n, dict):
        raise ValueError('object')
    for key in LINKS[:5]:
        if str(uuid.UUID(n[key])) != n[key]:
            raise ValueError('uuid')
    if n['channel'] != 'TEST_HTTP' or n['notificationType'] not in (
            'PAYMENT_OPENED', 'BUYER_CANCELLED', 'PURCHASE_CONFIRMED', 'PURCHASE_EXPIRED'):
        raise ValueError('kind')
    if type(n['amount']) is not int or not 0 < n['amount'] <= 2**63-1 or n['currency'] != 'KRW':
        raise ValueError('amount')
    if n['detailPath'] != '/api/participations/mine/' + n['participationId']:
        raise ValueError('path')
    opened, deadline = n['openedAt'], n['approvalDeadline']
    if (opened is None) != (deadline is None):
        raise ValueError('pair')
    if opened is not None and instant(opened) >= instant(deadline):
        raise ValueError('order')
    if n['notificationType'] == 'PAYMENT_OPENED':
        if deadline is None or n['notAfter'] != deadline:
            raise ValueError('deadline')
    elif n['notAfter'] is not None:
        raise ValueError('deadline')
    if type(n['templateVersion']) is not int or n['templateVersion'] < 1 or n['locale'] != 'ko-KR' or not isinstance(n['text'], str) or not n['text']:
        raise ValueError('template')


class Conflict(Exception):
    pass


class Ledger:
    def __init__(self, path, clock=lambda: datetime.now(timezone.utc)):
        self.path, self.clock = str(path), clock
        Path(path).parent.mkdir(parents=True, exist_ok=True)
        with closing(self.connect()) as db:
            assert db.execute('PRAGMA journal_mode=WAL').fetchone()[0] == 'wal'
            db.execute('''CREATE TABLE IF NOT EXISTS deliveries (
                notification_id TEXT NOT NULL, channel TEXT NOT NULL, business TEXT NOT NULL UNIQUE,
                request BLOB NOT NULL, fingerprint TEXT NOT NULL, receipt TEXT NOT NULL,
                state TEXT NOT NULL CHECK(state IN ('ACCEPTED','EXPIRED')), decided_at TEXT NOT NULL,
                PRIMARY KEY(notification_id,channel))''')

    def connect(self):
        db = sqlite3.connect(self.path, autocommit=True, timeout=1)
        db.execute('PRAGMA synchronous=FULL')
        db.execute('PRAGMA foreign_keys=ON')
        db.execute('PRAGMA busy_timeout=1000')
        assert db.execute('PRAGMA synchronous').fetchone()[0] == 2
        assert db.execute('PRAGMA foreign_keys').fetchone()[0] == 1
        assert db.execute('PRAGMA busy_timeout').fetchone()[0] == 1000
        return db

    def post(self, raw, after_decision=lambda: None):
        n = decode(raw)
        validate(n)
        digest = hashlib.sha256(raw).hexdigest()
        business = json.dumps([n[k] for k in ('groupPurchaseId', 'roundId', 'participationId', 'notificationType', 'channel')])
        db = self.connect()
        try:
            db.execute('BEGIN IMMEDIATE')
            rows = db.execute('SELECT notification_id,request,receipt FROM deliveries WHERE (notification_id=? AND channel=?) OR business=?',
                              (n['notificationId'], n['channel'], business)).fetchall()
            if rows:
                if len(rows) != 1 or rows[0][0] != n['notificationId'] or rows[0][1] != raw:
                    raise Conflict()
                db.execute('COMMIT')
                return 200, rows[0][2].encode()
            decided = self.clock()  # After acquiring writer lock; never use request start time.
            state = 'EXPIRED' if n['notAfter'] is not None and decided >= instant(n['notAfter']) else 'ACCEPTED'
            receipt = {key: n[key] for key in LINKS}
            receipt.update(receiptId=str(uuid.uuid4()), state=state, decidedAt=stamp(decided), requestSha256=digest)
            body = json.dumps(receipt, separators=(',', ':')).encode()
            db.execute('INSERT INTO deliveries VALUES (?,?,?,?,?,?,?,?)',
                       (n['notificationId'], n['channel'], business, raw, digest, body.decode(), state, stamp(decided)))
            after_decision()  # Verification-only callback may hold commit boundary; product is a no-op.
            db.execute('COMMIT')
            return 201, body
        except BaseException:
            if db.in_transaction:
                db.execute('ROLLBACK')
            raise
        finally:
            db.close()

    def get(self, notification_id, channel):
        db = self.connect()
        try:
            row = db.execute('SELECT receipt FROM deliveries WHERE notification_id=? AND channel=?', (notification_id, channel)).fetchone()
            return (200, row[0].encode()) if row else (404, b'{}')
        finally:
            db.close()


class Server(ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 64


class Handler(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    def setup(self):
        super().setup()
        self.connection.settimeout(3)

    def log_message(self, *_):
        pass  # No credentials or bodies in request logs.

    def reply(self, status, body):
        self.send_response(status)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(body)))
        self.send_header('Connection', 'close')
        self.end_headers()
        self.wfile.write(body)
        self.close_connection = True

    def authorized(self):
        return hmac.compare_digest(self.headers.get('Authorization', ''), 'Bearer ' + self.server.credential)

    def do_GET(self):
        if self.path == '/health':
            self.reply(200, b'{"status":"UP"}')
            return
        if not self.authorized():
            self.reply(401, b'{}')
            return
        uri = urlsplit(self.path)
        try:
            ident = uri.path.removeprefix('/deliveries/')
            if not uri.path.startswith('/deliveries/') or str(uuid.UUID(ident)) != ident or parse_qs(uri.query) != {'channel': ['TEST_HTTP']}:
                raise ValueError()
            status, body = self.server.ledger.get(ident, 'TEST_HTTP')
            self.after_lookup(status)
            self.reply(status, body)
        except (ValueError, KeyError):
            self.reply(400, b'{}')
        except sqlite3.Error:
            self.reply(503, b'{}')

    def do_POST(self):
        if not self.authorized():
            self.reply(401, b'{}')
            return
        if self.path != '/deliveries':
            self.reply(404, b'{}')
            return
        try:
            sizes = self.headers.get_all('Content-Length', [])
            if len(sizes) != 1 or self.headers.get('Transfer-Encoding') or self.headers.get('Content-Type') != 'application/json':
                raise ValueError()
            size = int(sizes[0])
            if not 0 < size <= MAX_BYTES:
                self.reply(413, b'{}')
                return
            end = time.monotonic() + 3
            chunks, left = [], size
            while left:
                remaining = end - time.monotonic()
                if remaining <= 0:
                    raise TimeoutError()
                self.connection.settimeout(remaining)
                chunk = self.rfile.read1(left)
                if not chunk:
                    break
                chunks.append(chunk)
                left -= len(chunk)
            raw = b''.join(chunks)
            if len(raw) != size:
                raise ValueError()
            self.before_decision(raw)
            status, body = self.server.ledger.post(raw, self.after_decision)
            if self.after_commit(raw):
                self.reply(status, body)
        except Conflict:
            self.reply(409, b'{}')
        except (ValueError, KeyError, TypeError, UnicodeError):
            self.reply(400, b'{}')
        except sqlite3.Error:
            self.reply(503, b'{}')
        except (TimeoutError, OSError):
            self.close_connection = True

    def before_decision(self, raw): pass
    def after_decision(self): pass
    def after_commit(self, raw): return True
    def after_lookup(self, status): pass


def serve(handler=Handler):
    path = os.environ.get('LEDGER_PATH', '/data/receipts.sqlite')
    credential = Path(os.environ.get('API_CREDENTIAL_FILE', '/run/secrets/notification_mock_api_credential')).read_text().strip()
    if not 32 <= len(credential) <= 128 or not all(c.isascii() and (c.isalnum() or c in '_-') for c in credential):
        raise ValueError('credential')
    server = Server((os.environ.get('BIND_ADDRESS', '0.0.0.0'), int(os.environ.get('PORT', '8085'))), handler)
    server.ledger, server.credential = Ledger(path), credential
    server.serve_forever(poll_interval=.2)


if __name__ == '__main__':
    serve()
