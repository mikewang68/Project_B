"""Isolated receiver. Simulate a missing ACK after committing receipt #1."""
from http.server import BaseHTTPRequestHandler, HTTPServer
from contextlib import closing
import hmac, json, sqlite3, threading

def start(work,task):
    path=work/'private-receiver.sqlite'
    with closing(sqlite3.connect(path)) as db, db:
        db.execute('CREATE TABLE inbox(seq INTEGER PRIMARY KEY,event TEXT UNIQUE,body TEXT,attempts INTEGER)')
    class Receiver(BaseHTTPRequestHandler):
        def log_message(self,*_): pass
        def do_POST(self):
            keys=dict(row.split('=',1) for row in (work/'private/connect.env').read_text().splitlines())
            if self.path!='/api/integrations/wms/inbound-events' or not hmac.compare_digest(
                self.headers.get('Authorization',''),'Bearer '+keys['WMS_PSMS_OUTBOUND_TOKEN']):
                self.send_error(401)
                return
            body=self.rfile.read(int(self.headers['Content-Length'])).decode()
            event=json.loads(body)
            n=event['sequence']
            if event['taskId']!=task or n not in [1,2,3]:
                self.send_error(409)
                return
            with closing(sqlite3.connect(path)) as db, db:
                prior=db.execute('SELECT body FROM inbox WHERE seq=?',(n,)).fetchone()
                if prior:
                    if prior[0]!=body:
                        self.send_error(409)
                        return
                    db.execute('UPDATE inbox SET attempts=attempts+1 WHERE seq=?',(n,))
                elif db.execute('SELECT count(*) FROM inbox').fetchone()[0]!=n-1:
                    self.send_error(409)
                    return
                else:
                    db.execute('INSERT INTO inbox VALUES(?,?,?,1)',(n,event['eventId'],body))
            if n==2 and not prior:
                self.send_error(503)
                return
            self.send_response(200)
            self.send_header('Content-Type','application/json')
            self.end_headers()
            self.wfile.write(json.dumps(dict(eventId=event['eventId'],taskId=task)).encode())
    server=HTTPServer(('127.0.0.1',0),Receiver)
    threading.Thread(target=server.serve_forever,daemon=True).start()
    return server
