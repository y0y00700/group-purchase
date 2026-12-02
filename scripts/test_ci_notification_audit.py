import base64
import hashlib
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch

spec = importlib.util.spec_from_file_location('notification_audit', Path(__file__).with_name('check-notification.py'))
notification = importlib.util.module_from_spec(spec)
spec.loader.exec_module(notification)


def row(ident, state='ACCEPTED'):
    return dict(id=ident, state=state, request=base64.b64encode(ident.encode()).decode(),
                receipt=json.dumps(dict(id=ident)) if state == 'ACCEPTED' else None)


def receipt(ident):
    return dict(notification_id=ident, state='ACCEPTED',
                fingerprint=hashlib.sha256(ident.encode()).hexdigest(), receipt=json.dumps(dict(id=ident)))


def bounded_wait(check, **_):
    for _ in range(4):
        result = check()
        if result:
            return result
    raise AssertionError('Timed out: audit has not reconciled')


class NotificationAuditTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.verification = object.__new__(notification.Verification)
        self.verification.output = Path(self.directory.name)
        self.verification.passed = Mock()
        self.verification.rows = Mock(return_value=[dict(id='a'), dict(id='b')])

    def test_new_inbox_row_between_settled_checks_waits_for_its_receipt(self):
        v = self.verification
        v.notification_rows = Mock(side_effect=[[row('a')], [row('a'), row('b', 'READY')], [row('a'), row('b')]])
        v.ledger = Mock(side_effect=[[receipt('a')], [receipt('a')], [receipt('a'), receipt('b')]])
        with patch.object(notification, 'wait', bounded_wait):
            v.audit('concurrent Inbox insertion')
        self.assertEqual(3, v.notification_rows.call_count)
        stored = json.loads((v.output / 'notification-rows.json').read_text())
        self.assertEqual({'a', 'b'}, {r['id'] for r in stored})
        v.passed.assert_called_once_with('concurrent Inbox insertion', notifications=2, receipts=2)

    def test_delivery_not_yet_consumed_from_producer_cannot_pass(self):
        v = self.verification
        v.notification_rows = Mock(return_value=[row('a')])
        v.ledger = Mock(return_value=[receipt('a')])
        with patch.object(notification, 'wait', bounded_wait), self.assertRaises(AssertionError):
            v.audit('missing producer notification')
        v.passed.assert_not_called()
        pending = json.loads((v.output / 'notification-audit-pending.json').read_text())
        self.assertEqual(['a', 'b'], pending['produced'])

    def test_permanent_extra_receiver_receipt_cannot_pass(self):
        v = self.verification
        v.notification_rows = Mock(return_value=[row('a'), row('b')])
        v.ledger = Mock(return_value=[receipt('a'), receipt('b'), receipt('orphan')])
        with patch.object(notification, 'wait', bounded_wait), self.assertRaises(AssertionError):
            v.audit('orphan receipt')
        v.passed.assert_not_called()

    def test_terminal_fingerprint_mismatch_fails_without_ignoring_assertion(self):
        v = self.verification
        v.notification_rows = Mock(return_value=[row('a'), row('b')])
        v.ledger = Mock(return_value=[receipt('a'), dict(receipt('b'), fingerprint='wrong')])
        with patch.object(notification, 'wait', bounded_wait), self.assertRaises(AssertionError):
            v.audit('fingerprint mismatch')
        self.assertEqual(1, v.notification_rows.call_count)
        v.passed.assert_not_called()

    def test_duplicate_receipts_fail(self):
        v = self.verification
        v.notification_rows = Mock(return_value=[row('a'), row('b')])
        v.ledger = Mock(return_value=[receipt('a'), receipt('b'), receipt('b')])
        with patch.object(notification, 'wait', bounded_wait), self.assertRaisesRegex(AssertionError, 'Duplicate receiver'):
            v.audit('duplicate receipt')
        v.passed.assert_not_called()


if __name__ == '__main__':
    unittest.main()
