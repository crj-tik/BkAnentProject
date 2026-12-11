"""隔离 TLS 终止，仅向指定的两条本机 A2A 端点转发。"""
import http.client
import pathlib
import ssl
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

root = pathlib.Path(sys.argv[1])
ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
ctx.load_cert_chain(root / "proxy.pem", root / "proxy.key")

def handler(port):
    class Proxy(BaseHTTPRequestHandler):
        def do_POST(self):
            self.forward()
        def do_GET(self):
            self.forward()
        def forward(self):
            if self.path not in ("/a2a", "/.well-known/agent.json"):
                self.send_error(404)
                return
            conn = http.client.HTTPConnection("127.0.0.1", port, timeout=25)
            try:
                length = int(self.headers.get("Content-Length", "0"))
                if not 0 <= length <= 8388608:
                    self.send_error(413)
                    return
                headers = {k: v for k, v in self.headers.items()
                           if k.lower() not in ("host", "connection", "transfer-encoding")}
                conn.request(self.command, self.path, self.rfile.read(length) if length else None, headers)
                response = conn.getresponse()
                body = response.read(8388609)
                self.send_response(response.status)
                for k, v in response.getheaders():
                    if k.lower() not in ("connection", "transfer-encoding", "content-length", "date", "server"):
                        self.send_header(k, v)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
            finally:
                conn.close()
    return Proxy

for name, upstream in zip(("listing", "marketing"), map(int, sys.argv[2:]), strict=True):
    server = ThreadingHTTPServer(("127.0.0.1", 0), handler(upstream))
    server.socket = ctx.wrap_socket(server.socket, server_side=True)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    (root / (name + "-tls-port")).write_text(str(server.server_port))
threading.Event().wait()
