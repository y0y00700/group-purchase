"""Isolated B11 observer; the actual receiver validates and commits every webhook.

At persist return, independently read the committed row before the handler can ACK.
No request, response, retry, interval or ledger data is changed.
"""
import importlib.util
import json
import os
from pathlib import Path
import sqlite3
import time

spec = importlib.util.spec_from_file_location('product_receiver', '/app/receiver.py')
product = importlib.util.module_from_spec(spec)
spec.loader.exec_module(product)
original = product.Ledger.persist


def observed(self, payload):
    receipt = original(self, payload)
    with sqlite3.connect(self.path) as independent:
        row = independent.execute('SELECT id,status,payload FROM receipts WHERE id=?', (receipt,)).fetchone()
    assert row and row[0] == receipt and json.loads(row[2]) == payload
    with open('/verification020/receiver-commits.jsonl', 'a', encoding='utf-8') as output:
        output.write(json.dumps(dict(at=time.time(), receiptId=receipt, status=row[1], independentCommittedRead=True, beforeAck=True)) + '\n')
        output.flush()
        os.fsync(output.fileno())
    return receipt


product.Ledger.persist = observed
secrets = Path('/run/secrets')
product.server(product.Ledger('/data/operations-alerts.sqlite'),
    (secrets / 'operations_alert_write_credential').read_text().strip(),
    (secrets / 'operations_alert_read_credential').read_text().strip()).serve_forever()
