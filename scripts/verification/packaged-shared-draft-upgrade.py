"""实际入口：未送审草稿共享图升版。只连接验收脚本创建的回环网关。"""
import hashlib
import json
from pathlib import Path
import struct
import sys
from threading import Barrier
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
import zlib

port, password_file, result = sys.argv[1:]
password = Path(password_file).read_text().strip()
asset = "17111111-0000-4000-a000-000000000013"
base = "/marketing/draft-images"
library = f"{base}/library/{asset}"

def call(method, path, token=None, data=None, expect=200):
    media = "image/png" if isinstance(data, bytes) else "application/json"
    payload = data if isinstance(data, bytes) else None if data is None else json.dumps(data).encode()
    headers = {"Content-Type": media}
    if token:
        headers["Authorization"] = "Bearer " + token
    request = urllib.request.Request(f"http://127.0.0.1:{int(port)}{path}", payload, headers, method=method)
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        with opener.open(request, timeout=12) as response:
            assert response.status == expect, (method, path, response.status, expect)
            if "selection-update" in path:
                assert "no-store" in response.headers.get("Cache-Control", "")
            body = json.load(response)
            assert body["success"] is True, (path, body.get("code"))
            return body["data"]
    except urllib.error.HTTPError as error:
        assert error.code == expect, (method, path, error.code, expect)

def login(user):
    return call("POST", "/auth/login", data={"username": user, "password": password})["accessToken"]

def draft(n):
    return {"contentId": f"mwd-17111111-0000-4000-a000-{n:012d}", "revision": 1, "contentHash": "b" * 64}

def state(ref, token, expect=200):
    return call("GET", f"{base}/drafts/{ref['contentId']}/selection-update?revision={ref['revision']}"
                f"&contentHash={ref['contentHash']}", token, expect=expect)

def refresh(ref, token, expect=200):
    return call("POST", base + "/selections/refresh", token, {"draft": ref}, expect)

def png(rgb):
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 2, 2, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress((b"\x00" + bytes(rgb) * 2) * 2)) + chunk(b"IEND", b""))

owner, member, foreign, reviewer = map(login, ("pilot-agent", "pilot-buyer", "pilot-other", "pilot-review"))
own, shared, unrelated = draft(1), draft(2), draft(3)
pairs = [(own, owner), (shared, member)]
assert state(own, owner) == {"state": "NO_SELECTION", "currentAssets": []}
state(shared, owner, 403)
state(own, reviewer, 403)
state(own, foreign, 403)
v1 = {"imageUuid": asset, "version": 1, "contentHash": "c" * 64}
assert call("POST", library + "/publish", owner, v1) == v1
assert call("PUT", library + "/scope", owner, {"scope": "COMPANY"}) == "COMPANY"
for ref, token in pairs:
    assert call("POST", base + "/selections", token, {"draft": ref, "image": v1}) == v1

# 保存不等于发布；只有明确切换图库指针之后才提示两份独立私稿。
pixels = png((24, 81, 108))
v2 = {"imageUuid": asset, "version": 2, "contentHash": hashlib.sha256(pixels).hexdigest()}
assert call("PUT", library + "/draft?expectedVersion=1&expectedHash=" + v1["contentHash"], owner, pixels) == v2
for ref, token in pairs:
    assert state(ref, token) == {"state": "CURRENT", "currentAssets": []}
assert state(unrelated, foreign) == {"state": "NO_SELECTION", "currentAssets": []}
for _ in range(2):
    assert call("POST", library + "/publish", owner, v2) == v2

with ThreadPoolExecutor(max_workers=4) as pool:
    reads = [pool.submit(state, ref, token) for ref, token in pairs * 2]
    for read in reads:
        assert read.result() == {"state": "UPDATE_AVAILABLE", "currentAssets": [v2]}

# 两人的写请求同时到达，每个原稿的两次独立请求必须收敛到同一新稿版。
start = Barrier(4, timeout=8)

def racing_refresh(ref, token):
    start.wait()
    return refresh(ref, token)

with ThreadPoolExecutor(max_workers=4) as pool:
    pending = [pool.submit(racing_refresh, ref, token) for ref, token in pairs * 2]
    upgraded = [request.result() for request in pending]
for index, (ref, token) in enumerate(pairs):
    first = upgraded[index]
    assert first == upgraded[index + 2]
    assert first["draft"]["contentId"] == ref["contentId"]
    assert first["draft"]["revision"] == 2 and first["selectedAssets"] == [v2]
    assert refresh(ref, token) == first
    state(ref, token, 409)
    assert state(first["draft"], token) == {"state": "CURRENT", "currentAssets": []}
assert upgraded[0]["draft"]["contentId"] != upgraded[1]["draft"]["contentId"]

# 跟版后的旧请求也不能越过撤共享继续返回新版引用；作者自己的回执仍可重取。
assert call("PUT", library + "/scope", owner, {"scope": "OWNER"}) == "OWNER"
assert state(upgraded[1]["draft"], member) == {"state": "UNAVAILABLE", "currentAssets": []}
refresh(shared, member, 403)
assert refresh(own, owner) == upgraded[0]
Path(result).write_text(json.dumps({"image": v2, "draft": upgraded[0]["draft"], "memberDraft": upgraded[1]["draft"]}))
print("PACKAGED_SHARED_DRAFT_UPGRADE_CONCURRENT_REFRESH_OK", flush=True)
print("PACKAGED_SHARED_DRAFT_UPGRADE_API_OK", flush=True)
