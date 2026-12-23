#!/usr/bin/env python3
"""真实 Gateway/Auth/Agent/Platform 回环验收；fixture 只模拟复盘来源，不模拟任何认证或 HTTP。"""
import argparse
import datetime as dt
import json
import os
import pathlib
import re
import urllib.error
from urllib.parse import urlencode
import urllib.request
import uuid

parser = argparse.ArgumentParser()
parser.add_argument("owner_pass_file", type=pathlib.Path)
parser.add_argument("--gateway-port", type=int, required=True)
parser.add_argument("--mode", choices=("simulated", "http-source-denied", "studio-entry-identity", "studio54-review-pagination"), required=True)
args = parser.parse_args()
if os.environ.get("BK_REVIEW73_ISOLATED_NATIVE") != "1" or not 1024 <= args.gateway_port <= 65535:
    raise SystemExit("必须使用显式授权的本机隔离验收栈")
if args.owner_pass_file.is_symlink() or args.owner_pass_file.stat().st_mode & 0o077:
    raise SystemExit("合成测试口令文件必须为独立的 0600 普通文件")
password = args.owner_pass_file.read_text().strip()
if len(password) < 20:
    raise SystemExit("合成测试口令不合规")
origin = f"http://127.0.0.1:{args.gateway_port}"
root = "/platform-operations/reviews"
studio = "/agent/studio/v1"
store, other_store = 87007301, 87007302
write, confirm, read = "business.review.plan.write.store", "business.review.plan.confirm.store", "business.review.read.store"

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise urllib.error.HTTPError(req.full_url, code, "redirect refused", headers, fp)

http = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())

def call(method, path, token=None, body=None, status=200, code=None):
    assert path.startswith("/") and not path.startswith("//")
    headers = {"Content-Type": "application/json", "Cache-Control": "no-store"}
    if token:
        headers["Authorization"] = "Bearer " + token
    raw = None if body is None else json.dumps(body, ensure_ascii=False).encode()
    request = urllib.request.Request(origin + path, headers=headers, data=raw, method=method)
    try:
        with http.open(request, timeout=20) as response:
            result = json.load(response)
            observed = response.status
            response_headers = response.headers
    except urllib.error.HTTPError as error:
        observed = error.code
        response_headers = error.headers
        result = json.load(error)
    assert observed in ((status,) if isinstance(status, int) else status), (method, path, observed, result.get("code"))
    if code:
        assert result.get("code") == code, (path, observed, result.get("code"))
    if observed == 200:
        assert result.get("success") is True, (path, result.get("code"))
    else:
        assert not result.get("success"), (path, observed, result.get("code"))
    return result.get("data"), response_headers

def login(suffix, expected_actor):
    username = "review73-" + suffix
    data, _ = call("POST", "/auth/login", body={"username": username, "password": password})
    assert data["userId"] == expected_actor
    token = data["accessToken"]
    current, _ = call("GET", "/auth/me", token)
    assert current["userId"] == expected_actor and current["username"] == username
    assert current["businessAdmin"] is (suffix == "admin")
    assert ("PLATFORM_ADMIN" in current["roles"]) == (suffix == "admin")
    return token

def self_caps(token, expected):
    items, headers = call("GET", studio + "/capabilities", token)
    assert headers.get("Cache-Control") == "no-store"
    review = next(item for item in items if item["id"] == "reviews")
    assert set(review["directOperations"]) == set(expected), review
    if expected:
        assert review["availability"] == "AVAILABLE"


def studio_entry_probe():
    owner = login("manager", 87007301)
    reader = login("reader", 87007302)
    foreign = login("foreign", 87007303)
    admin = login("admin", 87007304)
    self_caps(owner, ("READ", write, confirm))
    self_caps(reader, ("READ",))
    self_caps(foreign, ("READ", write, confirm))
    self_caps(admin, ())
    public, _ = call("GET", studio + "/capabilities", owner)
    assert not {"contracts", "settlements"} & {entry["id"] for entry in public}
    call("GET", studio + "/capabilities", status=401)

    marker = "STUDIO13_PRIVATE_WORK"
    def refs(*ids):
        return [{"type": "listing", "sourceSystem": "legacy-local", "id": str(value)} for value in ids]

    def create(token, key, goal, *ids):
        payload = {"requestId": key, "goal": goal, "context": {"refs": refs(*ids), "criteria": {}}}
        work, _ = call("POST", studio + "/works", token, payload)
        same, _ = call("POST", studio + "/works", token, payload)
        assert same["workId"] == work["workId"] and same["sessionId"] == work["sessionId"]
        assert work["contextRevision"] == 1
        return work["workId"]

    wid = create(owner, "studio13-owner-work", marker, 87007311, 87007312)
    denied_id = create(reader, "studio13-denied-work", "STUDIO13_RESTRICTED_SOURCE", 87007311)
    path = studio + "/works/" + wid
    denied_path = studio + "/works/" + denied_id
    listing_args = {"requestId": "studio13-load", "actionId": "load-context-listings", "expectedContextRevision": 1}
    call("POST", denied_path + "/commands", reader, listing_args, status=403, code="SOURCE_NOT_ACCESSIBLE")
    for visitor in (reader, foreign, admin):
        items, _ = call("GET", studio + "/works?keyword=" + marker, visitor)
        assert items["items"] == []
        for suffix in ("", "/runs", "/messages", "/artifacts", "/commands/studio13-load"):
            call("GET", path + suffix, visitor, status=404, code="WORK_NOT_FOUND")
        for suffix, body in (
            ("/context", {"requestId": "studio13-context-denied", "expectedContextRevision": 1, "changes": {}}),
            ("/ui-state", {"requestId": "studio13-ui-denied", "expectedUiRevision": 1, "pinnedViews": ["one"]}),
            ("/runs", {"requestId": "studio13-run-denied", "expectedContextRevision": 1, "mode": "NEW", "message": marker}),
            ("/commands", listing_args),
        ):
            call("POST", path + suffix, visitor, body, status=404, code="WORK_NOT_FOUND")
    own, _ = call("GET", studio + "/works?keyword=" + marker, owner)
    assert [item["workId"] for item in own["items"]] == [wid]
    for suffix in ("/runs", "/messages", "/artifacts"):
        page, _ = call("GET", path + suffix, owner)
        assert page["items"] == []
    metadata, _ = call("GET", path, owner)
    assert metadata["contextRevision"] == metadata["uiState"]["uiRevision"] == 1

    candidate, _ = call("POST", path + "/commands", owner, listing_args)
    assert candidate["status"] == "COMPLETED" and len(candidate["artifactRefs"]) == 1
    ref = candidate["artifactRefs"][0]
    series = studio + "/artifact-series/" + ref["seriesId"]
    artifact, _ = call("GET", series, owner)
    items = artifact["content"]["items"]
    assert artifact["type"] == "listing.candidates" and artifact["workId"] == wid
    assert [item["id"] for item in items] == ["87007311", "87007312"]
    assert all(item["sourceRef"]["sourceSystem"] == "legacy-local" for item in items)
    assert all(re.fullmatch(r"[0-9a-f]{64}", item["contentHash"]) for item in items)
    selected = [item["sourceRef"] for item in items]
    compare = {"requestId": "studio13-compare", "actionId": "compare:" + ref["seriesId"],
               "expectedContextRevision": 1, "artifactRefs": [ref], "input": {"listingRefs": selected}}
    receipt, _ = call("POST", path + "/commands", owner, compare)
    assert receipt["workId"] == wid and receipt["status"] == "COMPLETED"
    comparison, _ = call("GET", studio + "/artifact-series/" + receipt["artifactRefs"][0]["seriesId"], owner)
    assert comparison["type"] == "listing.comparison"
    assert [item["sourceId"] for item in comparison["content"]["columns"]] == ["87007311", "87007312"]
    replay, _ = call("POST", path + "/commands", owner, compare)
    original, _ = call("GET", path + "/commands/studio13-compare", owner)
    assert replay == original == receipt
    bad = [dict(selected[0], contentHash="0" * 64), selected[1]]
    call("POST", path + "/commands", owner, dict(compare, requestId="studio13-wrong-source",
        input={"listingRefs": bad}), status=409, code="SOURCE_VERSION_CONFLICT")
    for visitor in (reader, foreign, admin):
        call("GET", series, visitor, status=404, code="WORK_NOT_FOUND")
        call("GET", series + "/revisions", visitor, status=404, code="WORK_NOT_FOUND")
        call("POST", series + "/revisions", visitor,
             {"requestId": "studio13-revision-denied", "expectedVersion": 1, "content": {"body": "拒绝"}},
             status=404, code="WORK_NOT_FOUND")
        call("GET", path + "/commands/studio13-compare", visitor, status=404, code="WORK_NOT_FOUND")
    history, _ = call("GET", series + "/revisions", owner)
    assert [version["version"] for version in history["items"]] == [1]
    call("POST", series + "/revisions", owner,
         {"requestId": "studio13-non-editable", "expectedVersion": 1, "content": {"body": "拒绝"}},
         status=400, code="INVALID_ARGUMENT")
    call("POST", path + "/commands", owner, {"requestId": "studio13-retired-plan",
        "actionId": "publish-plan:" + ref["seriesId"], "expectedContextRevision": 1},
        status=503, code="CAPABILITY_UNAVAILABLE")
    call("POST", "/auth/logout", owner)
    call("GET", path, owner, status=401)
    call("GET", series, owner, status=401)
    print("STUDIO13_NATIVE_OWNER_SCOPE_SOURCE_EXACTNESS_RETIRED_COMMAND_AND_LOGOUT_OK")


if args.mode == "studio-entry-identity":
    studio_entry_probe()
    raise SystemExit(0)

owner = login("manager", 87007301)
if args.mode == "studio54-review-pagination":
    assert os.environ.get("BK_STUDIO54_REVIEW_PAGINATION_NATIVE") == "1"
    reader = login("reader", 87007302)
    foreign = login("foreign", 87007303)
    admin = login("admin", 87007304)
    self_caps(owner, ("READ", write, confirm))
    self_caps(reader, ("READ",))
    self_caps(admin, ())
    # 只用真实入口登记明确标为 SIMULATED 的隔离复盘，不确认计划或冒造真经营事实。
    own_ids = set()
    for _ in range(2):
        created, _ = call("POST", root, owner, {"datasetId": "store-review-demo-v1", "storeId": store})
        assert created["dataMode"] == "SIMULATED" and created["storeId"] == store
        own_ids.add(created["reviewId"])
    assert len(own_ids) == 2
    route = root + "?" + urlencode({"storeId": store, "limit": 1})
    first, _ = call("GET", route, owner)
    assert len(first["items"]) == 1 and first["nextCursor"]
    next_route = route + "&" + urlencode({"cursor": first["nextCursor"]})
    last, _ = call("GET", next_route, owner)
    assert len(last["items"]) == 1 and last["nextCursor"] is None
    items = first["items"] + last["items"]
    assert {x["reviewId"] for x in items} == own_ids and all(x["dataMode"] == "SIMULATED" for x in items)
    call("GET", next_route, reader, status=400, code="INVALID_CURSOR")
    readable, _ = call("GET", route, reader)
    assert len(readable["items"]) == 1 and readable["nextCursor"]
    call("GET", route, foreign, status=403)
    call("GET", route, admin, status=403)
    print("STUDIO54_NATIVE_REAL_REVIEW_CURSOR_STORE_AUTH_AND_SIMULATED_PROVENANCE_OK")
    raise SystemExit(0)
if args.mode == "http-source-denied":
    # Platform 应已显式切到真实 Listing 回环 HTTP；只接受 typed 拒绝，不接受连接错、模拟回退或成功空集。
    call("POST", root, owner, {"datasetId": "domain-parallel-v1", "storeId": store}, status=403, code="SOURCE_ACCESS_DENIED")
    print("STORE_REVIEW73_REAL_LISTING_HTTP_SCOPE_FAILS_CLOSED")
    raise SystemExit(0)

reader, foreign, admin = login("reader", 87007302), login("foreign", 87007303), login("admin", 87007304)
self_caps(owner, ("READ", write, confirm))
self_caps(reader, ("READ",))
self_caps(foreign, ("READ", write, confirm))
self_caps(admin, ())
call("GET", root + "?storeId=" + str(store), status=(401, 403))
call("GET", root + "?storeId=" + str(store), foreign, status=403)
call("GET", root + "?storeId=" + str(store), admin, status=403)

matter, _ = call("POST", root, owner, {"datasetId": "store-review-demo-v1", "storeId": store})
assert matter["actorId"] == 87007301 and matter["storeId"] == store and matter["dataMode"] == "SIMULATED"
review_id = matter["reviewId"]
assert re.fullmatch(r"[a-zA-Z0-9_-]{1,64}", review_id)
endpoint = root + "/" + review_id
work, _ = call("POST", studio + "/works", owner, {"goal": "隔离复盘的本人确认", "requestId": str(uuid.uuid4()), "context": {"refs": [], "criteria": {}}})
work_path = studio + "/works/" + work["workId"]
same_work, _ = call("GET", work_path, owner)
assert same_work["workId"] == work["workId"] and same_work["sessionId"] == work["sessionId"]
call("GET", work_path, reader, status=(403, 404))
call("GET", endpoint, foreign, status=403)
readable, _ = call("GET", endpoint, reader)
assert readable["reviewId"] == review_id and readable["dataMode"] == "SIMULATED"

def save(action):
    context, _ = call("GET", endpoint + "/diagnosis-version", owner)
    assert context["reviewId"] == review_id
    due = (dt.datetime.now(dt.timezone.utc) + dt.timedelta(days=2)).isoformat(timespec="seconds").replace("+00:00", "Z")
    body = {"expectedMatterVersion": context["matterVersion"], "expectedDiagnosisRevision": context["diagnosisRevision"],
            "dueAt": due, "actions": [action]}
    call("POST", endpoint + "/plans", reader, body, status=403)
    plan, _ = call("POST", endpoint + "/plans", owner, body)
    assert plan["ownerActorId"] == 87007301 and plan["reviewId"] == review_id and plan["actions"] == [action]
    assert plan["status"] == "PENDING" and re.fullmatch(r"[0-9a-f]{64}", plan["parameterHash"])
    assert plan["sourceRevisions"] and all(":SIMULATED:" in revision for revision in plan["sourceRevisions"])
    return plan

def actions():
    data, _ = call("GET", endpoint + "/actions", owner)
    return data

a, b = save("原计划不批准"), save("新计划本人确认")
assert not actions()
stale = {"expectedPlanVersion": a["version"], "parameterHash": a["parameterHash"], "requestId": str(uuid.uuid4())}
call("POST", endpoint + "/plans/confirm", owner, stale, status=409, code="PLAN_VERSION_NOT_CURRENT")
command = {"expectedPlanVersion": b["version"], "parameterHash": b["parameterHash"], "requestId": str(uuid.uuid4())}
for viewer in (reader, foreign, admin):
    call("POST", endpoint + "/plans/confirm", viewer, command, status=403)
assert not actions()
# 第一次应答代表已提交数据库；刻意只保留请求标识模拟应用未收到，之后验证原回执。
first, _ = call("POST", endpoint + "/plans/confirm", owner, command)
replay, _ = call("POST", endpoint + "/plans/confirm", owner, command)
assert first == replay and replay["requestId"] == command["requestId"] and replay["parameterHash"] == b["parameterHash"]
assert replay["reviewId"] == review_id and replay["planVersion"] == b["version"]
assert len(actions()) == 1 and actions()[0]["actionId"] == replay["actions"][0]["actionId"]
call("POST", endpoint + "/plans/confirm", owner, dict(command, parameterHash="0"*64),
     status=409, code="PLAN_PARAMETER_HASH_MISMATCH")
assert len(actions()) == 1
print("STORE_REVIEW73_REAL_SIGNED_GATEWAY_AUTH_AGENT_PLATFORM_SIMULATED_SOURCE_AND_ONE_RECEIPT_OK")
