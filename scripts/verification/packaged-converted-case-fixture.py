"""只提供本轮合成图的 HTTPS 回读，不接收写入。"""
import hashlib
from http.server import BaseHTTPRequestHandler, HTTPServer
import pathlib
import ssl
import struct
import sys
from urllib.parse import urlsplit
import zlib

root = pathlib.Path(sys.argv[2])
bucket = "case-fixtures"
batch = "01000000-0000-4000-a000-000000000008"
uuid = "01000000-0000-4000-a000-000000000009"
item = "01000000-0000-4000-a000-000000000011"
object_path = f"/{bucket}/1/{batch}/{uuid}/v1.png"

def chunk(kind, contents):
    return struct.pack(">I", len(contents)) + kind + contents + struct.pack(">I", zlib.crc32(kind + contents))

def png():
    rgb_scanline = b"\0" + bytes((67, 112, 174)) * 640
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">2I5B", 640, 400, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(rgb_scanline * 400)) + chunk(b"IEND", b""))

if sys.argv[1] == "seed":
    data = png()
    digest = hashlib.sha256(data).hexdigest()
    (root / "source.png").write_bytes(data)
    (root / "image-ref").write_text(f"{uuid} {digest}\n")
    print(f"""
INSERT INTO marketing_draft_image_batch(batch_id,owner_user_id,listing_id) VALUES ('{batch}',103,1);
INSERT INTO marketing_draft_image_success(batch_id,item_id,image_uuid,image_revision,image_hash) VALUES ('{batch}','{item}','{uuid}',1,'{digest}');
INSERT INTO marketing_draft_image_publication(image_uuid,image_revision,image_hash,owner_user_id) VALUES ('{uuid}',1,'{digest}',103);
INSERT INTO marketing_campaign_account(id,platform,external_account_ref,permission_code,data_mode,active)
VALUES (7,'XIAOHONGSHU','isolated-rights-7','test-case-channel','REAL',1);
INSERT INTO marketing_department_channel(account_id,department_id,external_user_id,endpoint_key,bound_by)
VALUES (7,81,'isolated-rights-7','isolated-rights-endpoint-7',101);
INSERT INTO marketing_department_channel_grant(account_id,actor_user_id,operation,binding_version,active,assigned_by)
VALUES(7,108,'RIGHTS_REVIEW',1,1,101),(7,103,'PUBLISH',1,1,101);
""")
    sys.exit()

class Fixture(BaseHTTPRequestHandler):
    def do_GET(self):
        route = urlsplit(self.path)
        if route.path.rstrip("/") == f"/{bucket}" and route.query.rstrip("=") == "location":
            self.reply("application/xml", b'<LocationConstraint xmlns="http://s3.amazonaws.com/doc/2006-03-01/">us-east-1</LocationConstraint>')
        elif route.path == object_path and not route.query:
            self.reply("image/png", (root / "source.png").read_bytes())
        else:
            self.send_error(404)

    def reply(self, mime, body):
        self.send_response(200)
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

with HTTPServer(("127.0.0.1", 0), Fixture) as server:
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(root / "image.pem", root / "image.key")
    server.socket = ctx.wrap_socket(server.socket, server_side=True)
    (root / "image-port").write_text(str(server.server_port))
    server.serve_forever()
