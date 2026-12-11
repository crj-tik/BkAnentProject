"""回环测试中只记录目标请求头字节数，不记录头值或请求体。"""
import pathlib
import socket
import socketserver
import sys

auth_port = int(sys.argv[1])
ready = pathlib.Path(sys.argv[2])

class Meter(socketserver.StreamRequestHandler):
    def handle(self):
        self.connection.settimeout(8)
        first = self.rfile.readline(65537)
        if not first:
            return
        lines = []
        total = len(first)
        while total <= 65536:
            line = self.rfile.readline(65537)
            total += len(line)
            if not line:
                return
            if line == b"\r\n":
                break
            lines.append(line)
        if total > 65536:
            raise ValueError("隔离转发探针收到超预算请求")
        keep = []
        signed = 0
        length = 0
        for line in lines:
            name, _, value = line.partition(b":")
            key = name.lower()
            if key in (b"x-bkanent-authz-response", b"x-bkanent-authz-request-binding"):
                signed += len(line)
            if key == b"content-length":
                length = int(value.strip())
            if key == b"transfer-encoding":
                raise ValueError("此探针只用于固定长度的 Auth 测试请求")
            if key not in (b"connection", b"proxy-connection"):
                keep.append(line)
        if not 0 <= length <= 65536:
            raise ValueError("隔离 Auth 测试正文超预算")
        if first.startswith(b"PUT /auth/authorization/users/108/roles "):
            print(f"PACKAGED_AUTH_GATEWAY_HEADER_SIZE total={total} signed={signed}", flush=True)
        content = self.rfile.read(length)
        with socket.create_connection(("127.0.0.1", auth_port), timeout=8) as upstream:
            # 仅强制结束本轮 HTTP 连接；签名、令牌、路径及正文原样转发。
            upstream.sendall(first + b"".join(keep) + b"Connection: close\r\n\r\n" + content)
            while response := upstream.recv(32768):
                self.wfile.write(response)

with socketserver.ThreadingTCPServer(("127.0.0.1", 0), Meter) as server:
    ready.write_text(str(server.server_address[1]))
    server.serve_forever()
