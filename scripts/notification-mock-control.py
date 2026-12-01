"""Mounted only by isolated verification override; never copied into product image."""
import sys
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'infrastructure' / 'notification-mock'))
sys.path.insert(0, '/app')
from receiver import *
import socket
import threading
import time

rules, guard = {}, threading.Lock()


class Controlled(Handler):
    def do_POST(self):
        if self.path != '/__control':
            return super().do_POST()
        secret = Path(os.environ['CONTROL_CREDENTIAL_FILE']).read_text().strip()
        if not hmac.compare_digest(self.headers.get('Authorization', ''), 'Bearer ' + secret):
            return self.reply(403, b'{}')
        try:
            body = decode(self.rfile.read(min(65537, int(self.headers['Content-Length']))))
            with guard:
                rules[body['id']] = body
            self.reply(200, b'{}')
        except Exception:
            self.reply(400, b'{}')

    def before_decision(self, raw):
        self.ident = decode(raw)['notificationId']
        with guard:
            self.rule = rules.get(self.ident, {}).copy()
        time.sleep(self.rule.get('beforeMs', 0) / 1000)

    def after_decision(self):
        time.sleep(getattr(self, 'rule', {}).get('commitMs', 0) / 1000)

    def after_commit(self, raw):
        rule = getattr(self, 'rule', {})
        with guard:
            if rule.get('dropOnce'):
                rules.get(self.ident, {})['dropOnce'] = False
        time.sleep(rule.get('afterMs', 0) / 1000)
        if rule.get('dropOnce'):
            self.connection.shutdown(socket.SHUT_RDWR)
            self.connection.close()
            self.close_connection = True
            return False
        return True

    def after_lookup(self, status):
        ident = urlsplit(self.path).path.rsplit('/', 1)[-1]
        with guard:
            delay = rules.get(ident, {}).get('lookupMs', 0)
        time.sleep(delay / 1000)


serve(Controlled)
