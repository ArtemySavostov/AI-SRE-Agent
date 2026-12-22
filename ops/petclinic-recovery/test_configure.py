import json
from pathlib import Path
import tempfile
import unittest
from configure import generate


class ConfigTests(unittest.TestCase):
    def test_configuration_links_probe_alert_and_authenticated_webhook(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            generate(folder, '00000000-0000-0000-0000-000000000001',
                     'http://10.0.2.2:8080/api/webhooks/alertmanager', 'x' * 40)
            prometheus = json.loads((folder / 'prometheus.yml').read_text())
            self.assertEqual(prometheus['alerting']['alertmanagers'][0]['static_configs'][0]['targets'], ['alertmanager:9093'])
            rule = json.loads((folder / 'rules.yml').read_text())['groups'][0]['rules'][0]
            self.assertEqual(rule['for'], '30s')
            self.assertEqual(rule['labels']['service_id'], '00000000-0000-0000-0000-000000000001')
            webhook = json.loads((folder / 'alertmanager.yml').read_text())['receivers'][0]['webhook_configs'][0]
            self.assertEqual(webhook['http_config']['authorization']['credentials_file'], '/etc/alertmanager/webhook-token')
            self.assertTrue(webhook['send_resolved'])
            for path in folder.glob('*.yml'):
                self.assertNotIn('x' * 40, path.read_text())

    def test_rejects_invalid_target_and_short_token(self):
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(ValueError):
                generate(Path(tmp), 'invalid', 'http://host/api/webhooks/alertmanager', 'x' * 40)
            with self.assertRaises(ValueError):
                generate(Path(tmp), '00000000-0000-0000-0000-000000000001', 'http://host/api/webhooks/alertmanager', 'short')


if __name__ == '__main__':
    unittest.main()
