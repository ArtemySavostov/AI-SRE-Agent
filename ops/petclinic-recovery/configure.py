#!/usr/bin/env python3
"""Generate local demo monitoring configuration without printing or embedding the token in YAML."""
import argparse
import getpass
import json
import os
from pathlib import Path
import uuid
from urllib.parse import urlparse


def generate(directory, service_id, webhook_url, token):
    service_id = str(uuid.UUID(service_id))
    url = urlparse(webhook_url)
    if url.scheme not in ('http', 'https') or not url.hostname or url.username or url.password or url.query or url.fragment:
        raise ValueError('Webhook URL must be http(s), without credentials, query or fragment')
    if url.path != '/api/webhooks/alertmanager':
        raise ValueError('Webhook path must be /api/webhooks/alertmanager')
    if len(token) < 32 or any(c.isspace() for c in token):
        raise ValueError('Token must have at least 32 characters and no whitespace')
    directory.mkdir(parents=True, exist_ok=True)
    os.chmod(directory, 0o700)
    # Directory is private; file must be readable by the non-root Alertmanager container.
    token_file = directory / 'webhook-token'
    token_file.write_text(token)
    os.chmod(token_file, 0o644)
    def save(name, data):
        (directory / name).write_text(json.dumps(data, indent=2) + '\n')  # JSON is valid YAML.
    save('alertmanager.yml', {
        'route': {'receiver': 'sre-platform', 'group_by': ['alertname', 'service_id'],
                  'group_wait': '5s', 'group_interval': '15s', 'repeat_interval': '5m'},
        'receivers': [{'name': 'sre-platform', 'webhook_configs': [{
            'url': webhook_url, 'send_resolved': True, 'max_alerts': 1,
            'http_config': {'authorization': {'type': 'Bearer', 'credentials_file': '/etc/alertmanager/webhook-token'}}
        }]}]
    })
    save('blackbox.yml', {'modules': {'petclinic_health': {
        'prober': 'http', 'timeout': '5s', 'http': {
            'method': 'GET', 'valid_status_codes': [200], 'follow_redirects': False,
            'fail_if_body_not_matches_regexp': ['"status"\\s*:\\s*"UP"']
        }
    }}})
    save('rules.yml', {'groups': [{'name': 'petclinic-recovery', 'rules': [{
        'alert': 'PetclinicUnavailable',
        'expr': 'probe_success{job="petclinic-health"} == 0', 'for': '30s',
        'labels': {'severity': 'critical', 'service_id': service_id},
        'annotations': {'summary': 'Petclinic health endpoint is unavailable'}
    }]}]})
    save('prometheus.yml', {
        'global': {'scrape_interval': '15s', 'evaluation_interval': '15s'},
        'rule_files': ['/etc/prometheus/recovery-rules.yml'],
        'alerting': {'alertmanagers': [{'static_configs': [{'targets': ['alertmanager:9093']}]}]},
        'scrape_configs': [
            {'job_name': 'petclinic-health', 'metrics_path': '/probe',
             'params': {'module': ['petclinic_health']},
             'static_configs': [{'targets': ['http://app:8081/actuator/health']}],
             'relabel_configs': [
                 {'source_labels': ['__address__'], 'target_label': '__param_target'},
                 {'source_labels': ['__param_target'], 'target_label': 'instance'},
                 {'target_label': '__address__', 'replacement': 'blackbox:9115'}]},
            {'job_name': 'petclinic', 'metrics_path': '/actuator/prometheus', 'static_configs': [{'targets': ['app:8081']}]},
            *[{'job_name': name, 'static_configs': [{'targets': [target]}]} for name, target in
              [('prometheus', 'localhost:9090'), ('loki', 'loki:3100'), ('tempo', 'tempo:3200'),
               ('node-exporter', 'node-exporter:9100'), ('cadvisor', 'cadvisor:8080')]]
        ]
    })


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--service-id', required=True)
    parser.add_argument('--webhook-url', required=True, help='Address reachable FROM the demo VM')
    parser.add_argument('--output', type=Path, default=Path(__file__).parent / '.local')
    args = parser.parse_args()
    token = os.environ.get('SRE_ALERT_WEBHOOK_TOKEN') or getpass.getpass('SRE_ALERT_WEBHOOK_TOKEN (same as backend): ')
    generate(args.output, args.service_id, args.webhook_url, token)
    print('Configuration written to', args.output.resolve())
