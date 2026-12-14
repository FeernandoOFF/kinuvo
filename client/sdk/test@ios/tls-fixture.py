#!/usr/bin/env python3
"""TLS fixture for TlsLiveTest. Supply a certificate trusted by the simulator."""
import argparse
import base64
import hashlib
import json
import ssl
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


class Handler(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    released = threading.Event()

    def log_message(self, *_):
        pass

    def reply(self, body=b'{}', status=200):
        self.send_response(status)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)
        self.wfile.flush()

    def do_GET(self):
        if self.path == '/ws':
            key = self.headers['Sec-WebSocket-Key']
            digest = hashlib.sha1((key + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').encode()).digest()
            self.send_response(101)
            self.send_header('Upgrade', 'websocket')
            self.send_header('Connection', 'Upgrade')
            self.send_header('Sec-WebSocket-Accept', base64.b64encode(digest).decode())
            self.end_headers()
            self.wfile.flush()
            self.rfile.read(2)
            self.wfile.write(b'\x88\x00')
            self.wfile.flush()
            self.close_connection = True
            return
        if not self.path.startswith('/events?'):
            self.reply()
            return
        self.released.clear()
        self.send_response(200)
        self.send_header('Content-Type', 'text/event-stream')
        self.send_header('Cache-Control', 'no-store')
        self.end_headers()
        self.close_connection = True

        def event(name, payload, sequence=None):
            prefix = f'id: tls-stream:{sequence}\n' if sequence else ''
            self.wfile.write(f'{prefix}event: {name}\ndata: {json.dumps(payload)}\n\n'.encode())
            self.wfile.flush()

        try:
            event('kinuvo:stream', {'stream': 'tls-stream', 'epoch': 'fixture', 'resumed': False})
            event('kinuvo:event', {'name': 'fixture.headers', 'payload': {
                'authorization': self.headers.get('Authorization'), 'accept': self.headers.get('Accept')}}, 1)
            if not self.released.wait(15):
                return
            event('kinuvo:event', {'name': 'fixture.released', 'payload': {}}, 2)
            while True:
                self.wfile.write(b': heartbeat\n\n')
                self.wfile.flush()
                threading.Event().wait(0.1)
        except (BrokenPipeError, ConnectionResetError, ssl.SSLError):
            pass

    def do_POST(self):
        self.rfile.read(int(self.headers.get('Content-Length', 0)))
        valid = (self.path == '/operations/client.presence'
                 and self.headers.get('Kinuvo-Stream') == 'tls-stream'
                 and self.headers.get('Kinuvo-Request') == 'tls-request'
                 and self.headers.get('Authorization') == 'Bearer sdk-tls-fixture'
                 and self.headers.get('Idempotency-Key') is None)
        self.reply(status=200 if valid else 400)
        if valid:
            self.released.set()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--cert', required=True)
    parser.add_argument('--key', required=True)
    parser.add_argument('--port', type=int, default=9443)
    args = parser.parse_args()
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(args.cert, args.key)
    server = ThreadingHTTPServer(('127.0.0.1', args.port), Handler)
    server.socket = context.wrap_socket(server.socket, server_side=True)
    print(f'TLS fixture listening on 127.0.0.1:{args.port}', flush=True)
    server.serve_forever()
