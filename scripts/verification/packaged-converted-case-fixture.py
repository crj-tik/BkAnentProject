"""只提供本轮合成图的 HTTPS 回读，不接收写入。"""
import hashlib
from http.server import BaseHTTPRequestHandler, HTTPServer
import os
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
second_uuid = "01000000-0000-4000-a000-000000000031"
second_item = "01000000-0000-4000-b000-000000000031"
second_path = f"/{bucket}/1/{batch}/{second_uuid}/v1.png"
replacement_uuid = "01000000-0000-4000-a000-000000000032"
replacement_item = "01000000-0000-4000-b000-000000000032"
replacement_path = f"/{bucket}/1/{batch}/{replacement_uuid}/v1.png"
# 仅是区分冻结素材的彩色合成标记；退回原因由测试审核人显式提交。
finding_fixtures = (
    ("ADDRESS_OR_LOCATION", (163, 65, 63)),
    ("DOCUMENT_OR_TRANSACTION_DETAIL", (72, 137, 67)),
    ("SALE_OR_APPOINTMENT_CLAIM", (130, 76, 163)),
)
finding_images = {
    reason: (f"01000000-0000-4000-a000-{i:012d}", f"01000000-0000-4000-b000-{i:012d}", rgb)
    for i, (reason, rgb) in enumerate(finding_fixtures, 21)
}
finding_paths = {f"/{bucket}/1/{batch}/{image}/v1.png": root / f"{reason}.png"
                 for reason, (image, _, _) in finding_images.items()}

def chunk(kind, contents):
    return struct.pack(">I", len(contents)) + kind + contents + struct.pack(">I", zlib.crc32(kind + contents))

def png(rgb=(67, 112, 174)):
    rgb_scanline = b"\0" + bytes(rgb) * 640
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
    if os.getenv("BK_CASE_DOUBLE_IMAGE_PROBE") == "1" or os.getenv("BK_DRAFT_IMAGE_RESUBMIT_PROBE") == "1":
        data = png((186, 127, 39))
        second_digest = hashlib.sha256(data).hexdigest()
        (root / "second-synthetic.png").write_bytes(data)
        (root / "second-image-ref").write_text(f"{second_uuid} {second_digest}\n")
        print(f"""
INSERT INTO marketing_draft_image_success(batch_id,item_id,image_uuid,image_revision,image_hash) VALUES ('{batch}','{second_item}','{second_uuid}',1,'{second_digest}');
INSERT INTO marketing_draft_image_publication(image_uuid,image_revision,image_hash,owner_user_id) VALUES ('{second_uuid}',1,'{second_digest}',103);
""")
    replacement_mode = os.getenv("BK_CASE_GROUP_REPLACEMENT_PROBE", "0")
    if replacement_mode in ("1", "2"):
        data = png((41, 149, 108))
        digest = hashlib.sha256(data).hexdigest()
        (root / "replacement-synthetic.png").write_bytes(data)
        (root / "replacement-image-ref").write_text(f"{replacement_mode} {replacement_uuid} {digest}\n")
        print(f"""
INSERT INTO marketing_draft_image_success(batch_id,item_id,image_uuid,image_revision,image_hash) VALUES ('{batch}','{replacement_item}','{replacement_uuid}',1,'{digest}');
INSERT INTO marketing_draft_image_publication(image_uuid,image_revision,image_hash,owner_user_id) VALUES ('{replacement_uuid}',1,'{digest}',103);
""")
    if os.getenv("BK_CASE_FINDINGS_PROBE") == "1":
        refs = []
        for reason, (image, key, rgb) in finding_images.items():
            data = png(rgb)
            digest = hashlib.sha256(data).hexdigest()
            (root / f"{reason}.png").write_bytes(data)
            refs.append(f"{reason} {image} {digest}")
            print(f"""
INSERT INTO marketing_draft_image_success(batch_id,item_id,image_uuid,image_revision,image_hash) VALUES ('{batch}','{key}','{image}',1,'{digest}');
INSERT INTO marketing_draft_image_publication(image_uuid,image_revision,image_hash,owner_user_id) VALUES ('{image}',1,'{digest}',103);
""")
        (root / "finding-image-refs").write_text("\n".join(refs) + "\n")
    sys.exit()

class Fixture(BaseHTTPRequestHandler):
    def do_GET(self):
        route = urlsplit(self.path)
        if route.path.rstrip("/") == f"/{bucket}" and route.query.rstrip("=") == "location":
            self.reply("application/xml", b'<LocationConstraint xmlns="http://s3.amazonaws.com/doc/2006-03-01/">us-east-1</LocationConstraint>')
        elif route.path == object_path and not route.query:
            self.reply("image/png", (root / "source.png").read_bytes())
        elif route.path == second_path and not route.query and (root / "second-synthetic.png").is_file():
            self.reply("image/png", (root / "second-synthetic.png").read_bytes())
        elif route.path == replacement_path and not route.query and (root / "replacement-synthetic.png").is_file():
            self.reply("image/png", (root / "replacement-synthetic.png").read_bytes())
        elif route.path in finding_paths and not route.query and finding_paths[route.path].is_file():
            self.reply("image/png", finding_paths[route.path].read_bytes())
        elif sys.argv[1] == "serve-hr-case-mq" and not route.query:
            import re
            uuid = r"[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"
            match = re.fullmatch(r"/case-fixtures/([1-9][0-9]{0,17}/"+uuid+"/"+uuid+r"/v1[.]png)", route.path)
            if match and (root/"hr-case-mq-objects"/match[1]).is_file():
                # 本轮图的确切对象键，只回读当前回环系统写过签名证明的合成图，禁止目录枚举或上传。
                self.reply("image/png", (root/"hr-case-mq-objects"/match[1]).read_bytes())
            else:
                self.send_error(404)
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
