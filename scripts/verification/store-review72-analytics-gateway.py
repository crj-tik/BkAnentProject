#!/usr/bin/env python3
"""7.2：回环真实 Gateway/Auth/Platform、经营合成 SQL、真实 Redis 与受控回调结果对照。"""
import argparse
import datetime as dt
import hashlib
import json
import os
import pathlib
import re
import stat
import socket
import urllib.error
import urllib.parse
import urllib.request
import uuid

parser = argparse.ArgumentParser()
parser.add_argument("--gateway-port", type=int, required=True)
parser.add_argument("--redis-port", type=int, required=True)
parser.add_argument("--auth-secret-file", type=pathlib.Path, required=True)
parser.add_argument("--ranking-secret-file", type=pathlib.Path, required=True)
parser.add_argument("--callback-result", type=pathlib.Path, required=True)
args = parser.parse_args()
assert os.environ.get("BK_REVIEW73_ISOLATED_NATIVE") == "1"
assert all(1024 <= port <= 65535 for port in (args.gateway_port, args.redis_port))

def secret(file):
    info = file.lstat()
    assert stat.S_ISREG(info.st_mode) and not (info.st_mode & 0o077)
    value = file.read_text().strip()
    assert re.fullmatch(r"[a-f0-9]{40,100}", value)
    return value

password = secret(args.auth_secret_file)
redis_password = secret(args.ranking_secret_file)
fixture = pathlib.Path(__file__).with_name("store-review72-analytics-fixture.sql")
callbacks = json.loads(args.callback_result.read_bytes())
assert callbacks["fixtureSha256"] == hashlib.sha256(fixture.read_bytes()).hexdigest()
tools = callbacks["callbacks"]
assert set(tools) == {"kpi", "daily", "assessments", "personal", "turnover", "store", "mcpKpi"}

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, fp, code, msg, headers, newurl):
        raise RuntimeError("隔离验收不允许跳转")

http = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())
origin = f"http://127.0.0.1:{args.gateway_port}"
analytics = "/platform-operations/analytics"
reviews = "/platform-operations/reviews"
month = "2031-07"
date = month + "-06"

def call(method, path, token=None, body=None, status=200):
    assert path.startswith("/") and not path.startswith("//")
    headers = {"Content-Type": "application/json", "Cache-Control": "no-store"}
    if token:
        headers["Authorization"] = "Bearer " + token
    raw = None if body is None else json.dumps(body, ensure_ascii=False).encode()
    request = urllib.request.Request(origin + path, headers=headers, data=raw, method=method)
    try:
        with http.open(request, timeout=20) as response:
            actual, result = response.status, json.load(response)
    except urllib.error.HTTPError as e:
        actual, result = e.code, json.load(e)
    assert actual in ((status,) if isinstance(status, int) else status), (method, path, actual, result.get("code"))
    if actual == 200:
        assert result.get("success") is True, (method, path, result.get("code"))
    else:
        assert result.get("success") is not True and result.get("data") is None, (method, path, actual, result.get("code"))
    return result.get("data")

def login(name, actor):
    issued = call("POST", "/auth/login", body={"username": name, "password": password})
    token = issued["accessToken"]
    current = call("GET", "/auth/me", token)
    assert issued["userId"] == actor and current["userId"] == actor and current["username"] == name
    return token

def url(segment, **params):
    return analytics + "/" + segment + "?" + urllib.parse.urlencode(params)

def redis(*command):
    # 使用本轮 Redis 已有认证，仅检查独立命名空间；不在进程参数或日志中打印口令。
    def frame(parts):
        raw = [p.encode() for p in parts]
        return f"*{len(raw)}\r\n".encode() + b"".join(f"${len(v)}\r\n".encode() + v + b"\r\n" for v in raw)

    def read(stream):
        line = stream.readline(4096)
        assert line.endswith(b"\r\n")
        tag, value = line[:1], line[1:-2]
        if tag == b"+":
            return value.decode()
        if tag == b":":
            return int(value)
        if tag == b"$":
            size = int(value)
            assert 0 <= size <= 1024
            payload = stream.read(size + 2)
            assert len(payload) == size + 2 and payload[-2:] == b"\r\n"
            return payload[:-2].decode()
        if tag == b"*":
            size = int(value)
            assert 0 <= size <= 32
            return [read(stream) for _ in range(size)]
        raise AssertionError("隔离 Redis 未返回可核验的读取结果")

    with socket.create_connection(("127.0.0.1", args.redis_port), timeout=5) as connection:
        with connection.makefile("rb") as stream:
            connection.sendall(frame(("AUTH", "review72-ranking", redis_password)))
            assert read(stream) == "OK"
            connection.sendall(frame(command))
            return read(stream)

def redis_key(scope):
    return f"platform-operations:review72:{month}:{scope}"

paths = {
    "kpi": url("kpis/monthly", month=month),
    "daily": url("workloads/daily", statDate=date),
    "assessments": url("kpis/assessments", month=month),
    "personal": url("rankings", month=month, scope="PERSONAL", topN=2),
    "storeRanking": url("rankings", month=month, scope="STORE", topN=2),
    "regionRanking": url("rankings", month=month, scope="REGION", topN=2),
    "turnover": url("listing-turnover-report", month=month),
    "store": url("store-dashboard", storeName="REVIEW72-A"),
    "dashboard": url("big-dashboard", month=month, startDate=month + "-05", endDate=date, topN=5),
    "regional": url("big-dashboard", month=month, startDate=month + "-05", endDate=date, regionName="REVIEW72-R1", topN=5),
}
rebuild = url("rankings/rebuild", month=month)
analyst = login("review72-analyst", 87007201)
reader = login("review72-read", 87007202)
partial = login("review72-partial", 87007203)
store_only = login("review73-manager", 87007301)

# 真实 Gateway 必须拒绝匿名与只有门店复盘权限的账号，不可回空成功；缺看板子权限也须拒绝。
for path in paths.values():
    call("GET", path, status=(401, 403))
    call("GET", path, store_only, status=403)
call("POST", rebuild, status=(401, 403))
call("POST", rebuild, store_only, status=403)
call("POST", rebuild, reader, status=403)
call("GET", paths["kpi"], partial)
call("GET", paths["dashboard"], partial, status=403)
call("GET", paths["turnover"], partial, status=403)
for scope in ("PERSONAL", "STORE", "REGION"):
    assert redis("EXISTS", redis_key(scope)) == 0

def collect(token):
    return {label: call("GET", path, token) for label, path in paths.items()}

# 无重建权限的分析读者读取冷 MySQL；不得暗中写 Redis。
cold = collect(reader)
for scope in ("PERSONAL", "STORE", "REGION"):
    assert redis("EXISTS", redis_key(scope)) == 0
for label in ("kpi", "daily", "assessments", "personal", "turnover", "store"):
    assert cold[label] == tools[label], label
assert cold["kpi"] == tools["mcpKpi"]
assert [v["employeeId"] for v in cold["kpi"]] == [87007211, 87007212]
assert [v["closedDeals"] for v in cold["kpi"]] == [3, 1]
assert [v["followUpCount"] for v in cold["daily"]] == [9, 6]
assert [v["conversionRate"] for v in cold["assessments"]] == [0.25, 0.125]
assert [v["totalTurnoverDays"] for v in cold["turnover"]] == [6, 12]
assert cold["store"]["statDate"] == date and cold["store"]["activeListingCount"] == 10
assert cold["dashboard"]["totalStoreCount"] == 2 and cold["dashboard"]["totalActiveListingCount"] == 17
assert cold["dashboard"]["totalViewingCount"] == 20 and cold["dashboard"]["totalNewCustomerCount"] == 12
assert cold["dashboard"]["totalDealCount"] == 4 and cold["dashboard"]["totalPerformanceAmount"] == 1500
assert cold["dashboard"]["averageSatisfactionScore"] == 86.67 and cold["dashboard"]["averageTurnoverDays"] == 9
assert cold["regional"]["totalStoreCount"] == 1 and cold["regional"]["totalActiveListingCount"] == 10
assert [v["listingId"] for v in cold["regional"]["turnoverHighlights"]] == [87007231]
assert call("GET", url("kpis/monthly", month="2031-08"), reader) == []
assert call("GET", url("workloads/daily", statDate=month + "-05"), reader)[0]["followUpCount"] == 3
assert call("GET", url("rankings", month=month, scope="PERSONAL", topN=1), reader) == cold["personal"][:1]

# 显式重建方可填充本轮 Redis，三种排名精确分数和 TTL 均可核对。
call("POST", rebuild, analyst)
for scope, label in (("PERSONAL", "personal"), ("STORE", "storeRanking"), ("REGION", "regionRanking")):
    key = redis_key(scope)
    assert redis("ZCARD", key) == 2
    assert 0 < redis("TTL", key) <= 86400
    exact = redis("ZREVRANGE", key, "0", "-1", "WITHSCORES")
    actual = [(exact[i], float(exact[i + 1])) for i in range(0, len(exact), 2)]
    assert actual == [(v["subjectName"], v["scoreValue"]) for v in cold[label]]
assert collect(reader) == cold
call("POST", rebuild, reader, status=403)

# 同一有权用户走既有复盘流程；仍明确 SIMULATED，分析指标不可被复盘写入改变。
matter = call("POST", reviews, analyst, {"storeId": 87007301, "datasetId": "store-review-demo-v1"})
assert matter["actorId"] == 87007201 and matter["dataMode"] == "SIMULATED"
review_id = matter["reviewId"]
assert re.fullmatch(r"[a-zA-Z0-9_-]{1,64}", review_id)
rp = reviews + "/" + review_id
diagnosis = call("GET", rp + "/diagnosis-version", analyst)
assert diagnosis["reviewId"] == review_id
action = "验收复盘不会重写原统计"
due = (dt.datetime.now(dt.timezone.utc) + dt.timedelta(days=2)).isoformat(timespec="seconds")
plan = call("POST", rp + "/plans", analyst, {"expectedMatterVersion": diagnosis["matterVersion"],
            "expectedDiagnosisRevision": diagnosis["diagnosisRevision"], "dueAt": due, "actions": [action]})
assert plan["reviewId"] == review_id and plan["status"] == "PENDING"
assert call("GET", rp + "/actions", analyst) == []
request_id = str(uuid.uuid4())
receipt = call("POST", rp + "/plans/confirm", analyst, {"expectedPlanVersion": plan["version"],
               "parameterHash": plan["parameterHash"], "requestId": request_id})
assert receipt["requestId"] == request_id and len(receipt["actions"]) == 1
assert collect(reader) == cold
print("STORE_REVIEW72_REAL_RETAINED_EIGHT_HTTP_CALLBACK_MCP_PARITY_SCOPE_REDIS_AND_REVIEW_ISOLATION_OK")
