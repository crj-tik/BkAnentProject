"""仅向本轮本地 Gateway 发送合成登记；不重试未知写入。"""
import json
import pathlib
import sys
import time
import urllib.error
import urllib.request

port, stage, secret = int(sys.argv[1]), sys.argv[2], pathlib.Path(sys.argv[3])
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def call(path, body=None, token=None, method=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(f"http://127.0.0.1:{port}{path}",
                                 None if body is None else json.dumps(body, ensure_ascii=False).encode(),
                                 headers, method=method)
    try:
        with opener.open(req, timeout=18) as reply:
            return reply.status, json.load(reply)
    except urllib.error.HTTPError as failure:
        try:
            return failure.code, json.load(failure)
        except (ValueError, UnicodeError):
            return failure.code, {}


def login(user):
    status, reply = call("/auth/login", {"username": user, "password": secret.read_text().strip()})
    assert status == 200 and reply.get("success"), ("login", status, reply.get("code"))
    return reply["data"]["accessToken"]


def main():
    deadline = time.monotonic() + 100
    while True:
        try:
            if call("/auth/health")[0] == 200:
                break
        except OSError:
            pass
        assert time.monotonic() < deadline, "隔离 Auth 健康探测超时"
        time.sleep(.5)
    if stage in ("open", "move", "overlap"):
        token = login("pilot-admin")
        origin = "/auth/authorization/organizations"
        if stage == "open":
            status, reply = call(origin + "/881/members", {"userId": 103}, token)
        elif stage == "move":
            status, reply = call(origin + "/881/members/103/organization", {"targetOrgId": 882}, token, "PUT")
        else:
            status, reply = call(origin + "/883/members", {"userId": 103, "primary": False}, token)
        assert status == 200, (stage, status, reply.get("code"))
        print(f"LISTING_DAY_STORE_GATEWAY_{stage.upper()}_OK", flush=True)
        return

    token = login("pilot-buyer" if stage == "next" else "pilot-agent")
    while True:
        status, response = call("/listings", token=token)
        if status == 200 and response.get("success"):
            break
        assert status == 503 and time.monotonic() < deadline, ("readiness", status, response.get("code"))
        time.sleep(.3)
    key = {"after": "new", "next": "next", "replay": "first", "cold": "first",
           "wrong-body": "first", "closed-replay": "first"}.get(stage, stage)
    materials = {"ownerCustomerId": 70005 if stage == "next" else 70001, "requestId": f"fixture-day-store-{key}",
                 "title": "可信日归属合成房源", "address": "隔离交易地址", "layout": "2室", "area": 70, "totalPrice": 100,
                 "districtCode":"440106","projectName":"日归属合成项目","projectAddress":"日归属合成项目地址","buildingNo":"1栋","unitNo":"无单元","roomNo":str(key)}
    if stage == "wrong-body":
        materials["address"] = "不同的合成地址"
    status, reply = call("/listings", materials, token)
    expected = {"wrong-body": 400, "expired": 401, "fail-write": 500, "ambiguous": 503,
                "closed": 503, "no-trust": 403}.get(stage, 200)
    assert status == expected, (stage, status, reply.get("code"))
    error_codes = {"wrong-body": "INVALID_ARGUMENT", "expired": "EXPIRED", "no-trust": "PERMISSION_DENIED",
                   "ambiguous": "AUTHORIZATION_UNAVAILABLE", "closed": "AUTHORIZATION_UNAVAILABLE"}
    if stage in error_codes:
        assert reply.get("code") == error_codes[stage], (stage, reply.get("code"))
    if expected == 200:
        assert reply.get("success") is True
        saved = reply["data"]
        assert str(saved["version"]) == "0" and "businessDate" not in saved
        recorded = secret.parent / "day-store-first-listing"
        if stage == "first":
            recorded.write_text(str(saved["id"]), encoding="ascii")
        if stage in ("replay", "cold", "closed-replay"):
            assert str(saved["id"]) == recorded.read_text(encoding="ascii")
        if stage in ("after", "next"):
            assert str(saved["id"]) != recorded.read_text(encoding="ascii")
    print(f"LISTING_DAY_STORE_GATEWAY_{stage.upper().replace('-', '_')}_OK", flush=True)


if __name__ == "__main__":
    main()
