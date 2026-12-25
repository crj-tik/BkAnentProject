"""只在回环检查合成业主登记；不得重试登记。"""
import json, pathlib, sys, time, urllib.error, urllib.request
REGISTRATION = {"ownerCustomerId": 70001, "requestId": "pilot-fresh-one-listing",
        "title": "隔离试验一号房", "address": "合成地址不对应门牌", "communityName": "合成小区",
        "districtCode": "440106", "layout": "4室2厅", "area": 200, "totalPrice": 950, 'projectName':'packaged_frontend_listing_registration合成项目','projectAddress':'packaged_frontend_listing_registration合成项目地址','buildingNo':'1栋','unitNo':'无单元','roomNo':str('pilot-fresh-one-listing')}

def main():
    assert [line.strip().split(":")[0] for line in pathlib.Path("/proc/net/dev").read_text().splitlines()[2:]] == ["lo"]
    assert len(sys.argv) == 5
    gw, listing = map(int, sys.argv[1:3])
    password = pathlib.Path(sys.argv[3]).read_text().strip()
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    def call(port, path, body=None, token=None, timeout=8):
        headers = {"Content-Type": "application/json"}
        if token:
            headers["Authorization"] = "Bearer " + token
        req = urllib.request.Request(f"http://127.0.0.1:{port}{path}",
                                    None if body is None else json.dumps(body).encode(), headers)
        try:
            with opener.open(req, timeout=timeout) as reply:
                return reply.status, json.load(reply)
        except urllib.error.HTTPError as exc:
            return exc.code, json.load(exc)

    deadline = time.monotonic() + 180
    for port, path in [(listing, "/listings/health"), (gw, "/auth/health")]:
        while True:
            try:
                status, _ = call(port, path, timeout=3)
                if status == 200:
                    break
            except OSError:
                pass
            assert time.monotonic() < deadline, f"健康探测失败 {path}"
            time.sleep(0.5)
    status, response = call(gw, "/auth/login", {"username": "pilot-agent", "password": password})
    assert status == 200 and response["success"] is True, (status, response.get("code"))
    token = response["data"]["accessToken"]
    deadline = time.monotonic() + 45
    while True:
        status, reply = call(gw, "/listings", token=token)
        if status == 200:
            assert reply["success"] is True and reply["data"] == []
            print("REGISTRATION_LOCAL_SIGNED_READ_READY", flush=True)
            break
        assert status == 503 and reply.get("code") == "AUTHORIZATION_UNAVAILABLE", (status, reply.get("code"))
        assert time.monotonic() < deadline, "签名只读未就绪"
        time.sleep(0.5)
    start = time.monotonic()
    try:
        status, reply = call(gw, "/listings", REGISTRATION, token)
    except TimeoutError:
        print(f"REGISTRATION_LOCAL_HTTP_TIMEOUT ms={(time.monotonic()-start)*1000:.0f}", flush=True)
        # 同一个连接链让服务端剩余工作结束，避免清理先于只读核对。
        time.sleep(8)
        raise
    print(f"REGISTRATION_LOCAL_HTTP ms={(time.monotonic()-start)*1000:.0f} status={status} code={reply.get('code')}", flush=True)
    assert status == 200 and reply["success"] is True, (status, reply.get("code"))
    created = reply["data"]
    assert str(created["version"]) == "0" and created["status"] == "PENDING_REVIEW"
    status, read = call(gw, f"/listings/{created['id']}", token=token)
    assert status == 200 and read["success"] is True and read["data"]["id"] == created["id"]
    print("REGISTRATION_LOCAL_ONE_WRITE_READBACK_OK", flush=True)

    # 后续服务使用已登记的原房源；不重放登记，不根据失败响应另起请求键。
    pathlib.Path(sys.argv[4]).write_text(json.dumps({"id": created["id"], "version": created["version"]}), encoding="utf-8")


if __name__ == "__main__":
    main()
