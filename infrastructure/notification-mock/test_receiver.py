import concurrent.futures
from datetime import datetime, timedelta, timezone
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest
import uuid
from receiver import Ledger, Conflict, decode, stamp


class ReceiverTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.now = datetime(2026, 12, 1, tzinfo=timezone.utc)
        self.ledger = Ledger(Path(self.tmp.name) / 'ledger.sqlite', lambda: self.now)
        self.n = {k: str(uuid.uuid4()) for k in ('notificationId', 'groupPurchaseId', 'roundId', 'participationId', 'buyerId')}
        self.n.update(notificationType='PAYMENT_OPENED', channel='TEST_HTTP', amount=100, currency='KRW',
                      openedAt=stamp(self.now-timedelta(days=7)), approvalDeadline=stamp(self.now+timedelta(seconds=1)),
                      notAfter=stamp(self.now+timedelta(seconds=1)), templateVersion=1, locale='ko-KR', text='과거 사실')
        self.n['detailPath'] = '/api/participations/mine/' + self.n['participationId']

    def tearDown(self): self.tmp.cleanup()
    def raw(self): return json.dumps(self.n, ensure_ascii=False).encode()

    def test_before_equal_after_and_replay(self):
        first = self.ledger.post(self.raw())
        self.assertEqual(decode(first[1])['state'], 'ACCEPTED')
        self.now += timedelta(seconds=1)
        self.assertEqual(self.ledger.post(self.raw())[1], first[1])
        self.n['notificationId'] = str(uuid.uuid4()); self.n['participationId'] = str(uuid.uuid4())
        self.n['detailPath'] = '/api/participations/mine/' + self.n['participationId']
        self.assertEqual(decode(self.ledger.post(self.raw())[1])['state'], 'EXPIRED')

    def test_concurrent_same_and_business_conflict(self):
        with concurrent.futures.ThreadPoolExecutor(8) as pool:
            replies = list(pool.map(lambda _: self.ledger.post(self.raw()), range(16)))
        self.assertEqual(sum(s == 201 for s, _ in replies), 1)
        self.assertEqual(len({body for _, body in replies}), 1)
        self.n['notificationId'] = str(uuid.uuid4())
        with self.assertRaises(Conflict): self.ledger.post(self.raw())

    def test_busy_is_transient_no_receipt(self):
        db = self.ledger.connect()
        db.execute('BEGIN IMMEDIATE')
        try:
            with self.assertRaises(sqlite3.OperationalError): self.ledger.post(self.raw())
            self.assertEqual(self.ledger.get(self.n['notificationId'], 'TEST_HTTP')[0], 404)
        finally: db.execute('ROLLBACK'); db.close()
        self.assertEqual(self.ledger.post(self.raw())[0], 201)

    def test_commit_failure_rolls_back(self):
        db = self.ledger.connect()
        try:
            db.execute('CREATE TABLE parent(id INTEGER PRIMARY KEY)')
            db.execute('CREATE TABLE child(id INTEGER REFERENCES parent(id) DEFERRABLE INITIALLY DEFERRED)')
            db.execute('CREATE TRIGGER fail_commit AFTER INSERT ON deliveries BEGIN INSERT INTO child VALUES(1); END')
        finally: db.close()
        with self.assertRaises(sqlite3.IntegrityError): self.ledger.post(self.raw())
        self.assertEqual(self.ledger.get(self.n['notificationId'], 'TEST_HTTP')[0], 404)
        db = self.ledger.connect()
        try: db.execute('DROP TRIGGER fail_commit')
        finally: db.close()
        self.assertEqual(self.ledger.post(self.raw())[0], 201)

    def test_commit_after_deadline_keeps_decision_and_wal_restart(self):
        def advance(): self.now += timedelta(seconds=2)
        receipt = self.ledger.post(self.raw(), advance)[1]
        self.assertEqual(decode(receipt)['state'], 'ACCEPTED')
        reopened = Ledger(self.ledger.path, lambda: self.now)
        self.assertEqual(reopened.post(self.raw())[1], receipt)
        db = reopened.connect()
        try:
            self.assertEqual(db.execute('PRAGMA journal_mode').fetchone()[0], 'wal')
            self.assertEqual(db.execute('PRAGMA synchronous').fetchone()[0], 2)
        finally: db.close()

    def test_strict_json_and_bytes_conflict(self):
        with self.assertRaises(ValueError): decode(b'{"a":1,"a":2}')
        with self.assertRaises(ValueError): decode(b'{} {}')
        with self.assertRaises(UnicodeError): decode(b'"\xff"')
        self.ledger.post(self.raw())
        with self.assertRaises(Conflict): self.ledger.post(self.raw()+b' ')


if __name__ == '__main__': unittest.main()
