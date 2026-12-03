import importlib.util
import io
import json
from pathlib import Path
from types import SimpleNamespace
import tempfile
import unittest
from unittest.mock import Mock, patch

spec = importlib.util.spec_from_file_location('saga_recovery', Path(__file__).with_name('check-saga.py'))
saga = importlib.util.module_from_spec(spec)
spec.loader.exec_module(saga)


class SagaRecoveryTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.v = object.__new__(saga.Verification)
        self.v.output = Path(directory.name)
        self.v.compose = Mock(side_effect=[SimpleNamespace(stdout=b'127.0.0.1:8080\n'),
                                          SimpleNamespace(stdout=b'127.0.0.1:8761\n'),
                                          SimpleNamespace(stdout=b'current-host\n')])
        self.session = Mock()
        self.session.call.return_value = (200, {}, dict(status='REFUNDED'))
        self.now = 0
        self.addCleanup(patch.stopall)
        patch.object(saga.time, 'monotonic', lambda: self.now).start()
        patch.object(saga.time, 'sleep', self.advance).start()
        self.ready = patch.object(saga.urllib.request, 'urlopen', side_effect=lambda *a, **k: self.health('UP')).start()
        self.registry = patch.object(saga.discovery, 'registration', return_value=self.registered()).start()

    def advance(self, seconds):
        self.now += seconds

    def health(self, state):
        return io.BytesIO(json.dumps(dict(status=state)).encode())

    def registered(self, hostname='current-host'):
        return [dict(instanceId=f'group-purchase:docker:{hostname}:8080', status='UP')]

    def observations(self):
        return json.loads((self.v.output / 'restart-route-recovery.json').read_text())

    def test_docker_start_does_not_replace_application_readiness(self):
        self.ready.side_effect = [self.health('DOWN'), self.health('UP')]
        self.v.wait_for_purchase_restart(self.session, '/detail')
        self.assertEqual(['DOWN', 'UP'], [o['readiness'] for o in self.observations()])
        self.session.call.assert_called_once_with('/detail')

    def test_old_registered_instance_cannot_satisfy_restarted_instance(self):
        self.registry.side_effect = [self.registered('old-host'), self.registered()]
        self.v.wait_for_purchase_restart(self.session, '/detail')
        self.assertNotIn('gateway', self.observations()[0])
        self.session.call.assert_called_once_with('/detail')

    def test_gateway_failures_wait_for_real_protected_success_without_gateway_restart(self):
        self.session.call.side_effect = [(status, {}, {}) for status in (503, 502, 504)] + [(200, {}, dict(status='REFUNDED'))]
        self.v.wait_for_purchase_restart(self.session, '/detail')
        self.assertEqual([503, 502, 504, 200], [o['gateway'] for o in self.observations()])
        self.assertEqual([('port', 'group-purchase-service', '8080'), ('port', 'eureka-server', '8761'),
                          ('exec', '-T', 'group-purchase-service', 'hostname')],
                         [call.args for call in self.v.compose.call_args_list])

    def test_independent_cache_convergence_can_exceed_old_100_second_limit(self):
        self.session.call.side_effect = lambda *_: (503, {}, {}) if self.now < 120 else (200, {}, dict(status='REFUNDED'))
        result = self.v.wait_for_purchase_restart(self.session, '/detail')
        self.assertEqual(120, result['elapsedSeconds'])

    def test_route_that_never_recovers_fails_with_diagnostic_evidence(self):
        self.session.call.return_value = (504, {}, {})
        with self.assertRaisesRegex(AssertionError, 'Timed out: restarted purchase'):
            self.v.wait_for_purchase_restart(self.session, '/detail', seconds=3)
        self.assertEqual([504, 504, 504], [o['gateway'] for o in self.observations()])

    def test_authorization_regression_is_not_treated_as_discovery_delay(self):
        self.session.call.return_value = (403, {}, {})
        with self.assertRaisesRegex(AssertionError, 'Unexpected protected recovery response: 403'):
            self.v.wait_for_purchase_restart(self.session, '/detail')
        self.assertEqual(1, self.session.call.call_count)

    def test_successful_http_with_changed_business_state_still_fails(self):
        self.session.call.return_value = (200, {}, dict(status='PAID'))
        with self.assertRaisesRegex(AssertionError, 'Restart changed the refunded participation'):
            self.v.wait_for_purchase_restart(self.session, '/detail')


if __name__ == '__main__':
    unittest.main()
