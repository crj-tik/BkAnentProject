"""实际 Gateway/Listing 联验成交营销；选定模式只发隔离 Broker，不外发。"""
import decimal
import hashlib
from datetime import datetime, timezone
import json
import os
import pathlib
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.request

from packaged_live_sale_probe import save

gateway, listing, customer_rpc = map(int, sys.argv[1:4])
marketing = int(sys.argv[5])
live_sale = len(sys.argv) > 9
cold_api = sys.argv[-1] == "--replay-cold"
rollback_phase = sys.argv[-1] if sys.argv[-1] in ("--read-current", "--read-baseline", "--read-candidate-readonly", "--read-restored", "--write-restored", "--enqueue-restored", "--read-compatible") else None
same_house_broker = pathlib.Path(sys.argv[4]).parent / "same-house-broker-check"
image_resubmit = os.getenv("BK_DRAFT_IMAGE_RESUBMIT_PROBE") == "1"
approval_expiry = os.getenv("BK_DRAFT_APPROVAL_EXPIRY_PROBE") == "1"
approval_recovery = os.getenv("BK_DRAFT_APPROVAL_RECOVERY_PROBE") == "1"
frontend_onsale = bool(os.getenv("BK_ONSALE_FRONTEND_DIR"))
password = pathlib.Path(sys.argv[4]).read_text().strip()
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

def request(method, path, data=None, token=None, expected=200, port=gateway, raw=False, extra_headers=None, timeout=None, status_code=False):
    # 本地七制品演习的慢启动不应由测试 HTTP 客户端先切断；服务端业务/RPC 超时仍不变。
    if timeout is None:
        timeout = 20 if same_house_broker.is_file() or image_resubmit or approval_expiry else 8
    headers = {"Content-Type": "application/json"}
    if extra_headers:
        headers.update(extra_headers)
    if token:
        headers["Authorization"] = "Bearer " + token
    wire = data if isinstance(data, bytes) else None if data is None else json.dumps(data, ensure_ascii=False).encode()
    req = urllib.request.Request(f"http://127.0.0.1:{port}{path}", data=wire, headers=headers, method=method)
    try:
        with opener.open(req, timeout=timeout) as response:
            status, reply = response.status, json.load(response)
    except urllib.error.HTTPError as error:
        status = error.code
        try:
            reply = json.load(error)
        except (json.JSONDecodeError, UnicodeError):
            reply = {"code": "NON_JSON_HTTP_ERROR"}
    assert status in (expected if isinstance(expected, tuple) else (expected,)), (
        path, method, status, reply.get("code"), reply.get("message"))
    if status_code:
        return status, reply if raw else reply.get("code")
    if expected != 200:
        return reply.get("code")
    if raw:
        return reply
    assert reply.get("success") is True, (path, method, reply.get("code"), reply.get("message"))
    return reply.get("data")

# 七个本地制品冷启动可能竞争资源；仅允许延长隔离探活，不改变签名或业务判定。
health_budget = int(os.getenv("BK_REHEARSAL_HEALTH_SECONDS", "70"))
if not 70 <= health_budget <= 180:
    raise ValueError("隔离探活时限必须在 70 到 180 秒之间")
health_deadline = time.monotonic() + health_budget
while True:
    try:
        health_stage = "Customer RPC"
        with socket.create_connection(("::1", customer_rpc), 1):
            pass
        health_stage = "Listing HTTP"
        request("GET", "/listings/health", port=listing)
        health_stage = "Gateway/Auth HTTP"
        request("GET", "/auth/health")
        health_stage = "Marketing HTTP"
        request("GET", "/marketing/health", port=marketing)
        if live_sale and rollback_phase != "--read-baseline":
            health_stage = "Agent HTTP"
            request("GET", "/agent/health", port=int(sys.argv[9]))
        if cold_api:
            health_stage = "Redis TCP"
            with socket.create_connection(("127.0.0.1", int(sys.argv[-2])), 1):
                pass
        break
    except (OSError, AssertionError) as exc:
        remaining = health_deadline - time.monotonic()
        if remaining <= 0:
            raise AssertionError(f"实际制品未全部就绪：{health_stage}") from exc
        time.sleep(min(1, remaining))

def login(name):
    return request("POST", "/auth/login", {"username": name, "password": password})["accessToken"]

if sys.argv[-1] == "--confirm-onsale":
    from packaged_onsale_mq_probe import confirm
    assert os.getenv("BK_ONSALE_MQ_PROBE") == "1"
    confirm(request, login("pilot-agent"), login("pilot-other"), pathlib.Path(sys.argv[7]).parent,
            revoker=login("pilot-case-rights") if os.getenv("BK_ONSALE_REVOKE_BEFORE_CONFIRM") == "1" else None,
            gateway=gateway)
    raise SystemExit(0)

def wait_signed_agent_reads(owner, foreign):
    # HTTP 健康不代表鉴权 RPC 已就绪。只探不存在的合成运行，不读原稿也不重试业务断言。
    probe = "/agent/supervisor/marketing-draft-runs/cold-readiness-probe-no-such-run"
    until = time.monotonic() + (45 if approval_recovery or approval_expiry or frontend_onsale or same_house_broker.is_file() else 20)
    unavailable = 0
    while time.monotonic() < until:
        for token in (owner, foreign):
            remaining = until - time.monotonic()
            assert remaining > 0, "冷重启后签名只读未在预算内就绪"
            status, code = request("GET", probe, token=token, expected=(404, 503),
                                   timeout=min(8, remaining), status_code=True)
            if (status, code) == (503, "AUTHORIZATION_UNAVAILABLE"):
                unavailable += 1
                break
            assert (status, code) == (404, "DRAFT_WORKFLOW_NOT_FOUND"), ("签名只读探测返回非预期结果", status, code)
        else:
            print("PACKAGED_COLD_SIGNED_AGENT_READS_READY", f"startup503={unavailable}", flush=True)
            return
        time.sleep(max(0, min(0.5, until - time.monotonic())))
    raise AssertionError(("冷重启后签名只读未在预算内就绪", unavailable))

def seed_compat_pending(owner, original, pending_file):
    pending_run = "/agent/supervisor/marketing-draft-runs/compat-rollback-pending"
    approvals = "/agent/studio/v1/marketing-draft-approvals"
    saved = request("POST", pending_run + "/commands", {
        "type": "SAVE", "sessionId": original["sessionId"], "requestId": "compat-pending-save",
        "listingRef": original["operation"]["listingRef"], "title": "兼容回退独立待办", "body": "仅用于隔离验收。"
    }, owner)
    assert saved["status"] == "SAVED"
    waiting = request("POST", pending_run + "/commands", {
        "type": "SUBMIT", "sessionId": original["sessionId"], "requestId": "compat-pending-submit",
        "draft": saved["draft"]["ref"], "selectedAssets": []
    }, owner)
    assert waiting["status"] == "WAITING_HUMAN"
    detail = request("GET", approvals + "/" + waiting["approvalId"], token=owner)
    assert detail["view"]["draft"]["ref"] == saved["draft"]["ref"]
    pending_file.write_text(json.dumps({"id":waiting["approvalId"],"draft":saved["draft"]["ref"],
                                       "subject":detail["subject"],"expiresAt":detail["expiresAt"]}),encoding="utf-8")
    print("PACKAGED_ROLLBACK_COMPAT_PENDING_BEFORE_OK",flush=True)

if rollback_phase:
    original = json.loads(pathlib.Path(sys.argv[10]).read_text())
    publication = json.loads(pathlib.Path(sys.argv[7]).read_text())
    owner, foreign = map(login, ("pilot-agent", "pilot-other"))
    pending_file = pathlib.Path(sys.argv[4]).parent / "compat-pending-original.json"
    pending_run = "/agent/supervisor/marketing-draft-runs/compat-rollback-pending"
    approvals = "/agent/studio/v1/marketing-draft-approvals"
    if rollback_phase in ("--read-compatible", "--read-restored") and pending_file.is_file():
        wait_signed_agent_reads(owner,foreign)
        pending = json.loads(pending_file.read_text(encoding="utf-8"))
        route = approvals + "/" + pending["id"]
        detail = request("GET",route, token=owner)
        assert detail["view"]["draft"]["ref"] == pending["draft"]
        assert detail["subject"] == pending["subject"] and detail["expiresAt"] == pending["expiresAt"]
        assert [item["approvalId"] for item in request("GET",approvals,token=owner)["items"]].count(pending["id"]) == 1
        foreign_status, foreign_rows = request("GET", approvals, token=foreign, expected=(200,403), status_code=True,raw=True)
        if foreign_status == 200:
            assert foreign_rows["success"] and all(item["approvalId"] != pending["id"] for item in foreign_rows["data"]["items"])
        request("GET",route,token=foreign, expected=(403,404))
        request("GET",pending_run,token=foreign,expected=404)
        print("PACKAGED_ROLLBACK_COMPAT_PENDING_ORIGINAL_READ_OK",flush=True)
    if rollback_phase != "--read-baseline":
        run_path = "/agent/supervisor/marketing-draft-runs/" + original["runId"]
        reference = {field: original[field] for field in ("contentId", "revision", "contentHash")}
        assert request("GET", run_path, token=owner)["draft"]["ref"] == reference
        request("GET", run_path, token=foreign, expected=404)
    # 回退不重放发布命令：历史 Marketing 用实际 GET 查稿，原入队凭据靠原键和只读台账核验。
    draft_path = "/marketing/drafts/v2/trade/" + publication["draftId"]
    trade = request("GET", draft_path + "/revisions/" + str(publication["revision"]), token=owner)
    assert trade["draftId"] == publication["draftId"] and trade["revision"] == publication["revision"]
    assert trade["contentDigest"] == publication["tradeDigest"] and trade["saleOrigin"]["contentId"] == original["contentId"]
    request("GET", draft_path, token=foreign, expected=403)
    loss_page = publication.get("groupQueueLossPage")
    if loss_page is not None:
        assert len(loss_page) == 2
        old_marketing = rollback_phase in ("--read-baseline", "--read-candidate-readonly", "--read-compatible")
        for receipt in loss_page:
            route = f"/marketing/drafts/v2/trade/{receipt['draftId']}/revisions/{receipt['revision']}"
            old_draft = request("GET", route, token=owner)
            assert (old_draft["draftId"], old_draft["revision"]) == (receipt["draftId"], receipt["revision"])
            request("GET", route, token=foreign, expected=403)
            detail = (f"/marketing/publication/channels/7/trade-cases/group-queue/"
                      f"{receipt['queueMessageKey']}/image-right-losses")
            if not old_marketing:
                assert request("GET", detail, token=owner) == receipt
                request("GET", detail, token=foreign, expected=403)
        assert request("GET", "/marketing/publication/unverified-attempts?accountId=7", token=owner)["items"] == []
        page = "/marketing/publication/group-queue-image-right-losses?accountId=7&limit=1"
        if old_marketing:
            # 旧包没有双图查询，不把未识别的入队记录伪装成渠道成功或待人工重发。
            request("GET", page, token=owner, expected=404)
            print("PACKAGED_ROLLBACK_OLD_MARKETING_NO_GROUP_PROJECTION", flush=True)
        else:
            first = request("GET", page, token=owner)
            assert first == {"items": loss_page[:1], "nextAfter": loss_page[0]["queueMessageKey"]}
            assert request("GET", page + "&after=" + first["nextAfter"], token=owner) == {
                "items": loss_page[1:], "nextAfter": None}
            request("GET", page, token=foreign, expected=403)
            request("GET", page, token=login("pilot-case-rights"), expected=403)
            print("PACKAGED_ROLLBACK_GROUP_LOSS_CURRENT_API_OK" if rollback_phase == "--read-current"
                  else "PACKAGED_ROLLBACK_GROUP_LOSS_RESTORED_API_OK", flush=True)

    if rollback_phase == "--enqueue-restored":
        assert os.getenv("BK_SALE_ROLLBACK_RESTORE_MQ_PROBE") == "1"
        enqueue = "/marketing/publication/channels/7/trade-cases/enqueue"
        old = publication["queueCommand"]
        request("POST", enqueue, old, foreign, 403)
        assert request("POST", enqueue, old, owner) == publication["queueReceipt"]
        request("POST", enqueue, {**old, "requestId": "rollback-mq-old-duplicate"}, owner, 409)
        pending = publication["restorePending"]
        assert pending["draftId"] != publication["draftId"]
        command = {"expectedBindingVersion": 1, "target": {k: pending[k] for k in
                   ("draftId", "packetId", "revision", "previewSha256")}, "requestId": "rollback-mq-fresh-confirm",
                   "decisionId": pending["decision"]}
        request("POST", enqueue, command, owner, 400)
        command["confirmFirstSend"] = True
        request("POST", enqueue, command, foreign, 403)
        ack = request("POST", enqueue, command, owner)
        assert ack["status"] == "ENQUEUED" and ack["externalPublished"] is False
        assert ack["queueMessageKey"] != publication["queueReceipt"]["queueMessageKey"]
        assert ack["receiptId"] != publication["queueReceipt"]["receiptId"]
        assert request("POST", enqueue, command, owner) == ack
        request("POST", enqueue, {**command, "requestId": "rollback-mq-fresh-duplicate"}, owner, 409)
        assert request("GET", draft_path, token=owner) == trade
        assert request("POST", enqueue, old, owner) == publication["queueReceipt"]
        pending["queueReceipt"] = ack
        pathlib.Path(sys.argv[-2]).write_text(json.dumps(publication), encoding="utf-8")
        print("PACKAGED_ROLLBACK_MQ_OLD_REPLAY_AND_NEW_CONFIRM_OK", flush=True)
        raise SystemExit(0)

    if rollback_phase == "--write-restored":
        original_head = request("GET", draft_path, token=owner)
        assert original_head == trade, "原已入队稿不能在恢复写入前漂移"
        path = "/marketing/drafts/v2/trade"
        write = {"requestId": "isolated-first-draft-after-restore", "expectedRevision": 0, "candidate": {
            "listingRef": trade["listingRef"], "marketingUse": "COMPLETED_CASE",
            "expectedListingVersion": trade["listingVersion"], "expectedBasisRef": trade["basisRef"]}}
        # 从原稿取同一套房的确切事实，但不指向原稿 ID；第一笔写只创建私稿，不写审核或发布。
        request("POST", path, write, foreign, 403)
        saved = request("POST", path, write, owner)
        assert saved["draftId"] != trade["draftId"] and saved["revision"] == 1 and saved["publishable"] is False
        assert "saleOrigin" not in saved
        assert all(saved[field] == trade[field] for field in ("listingRef", "listingVersion", "basisRef", "marketingUse"))
        new_path = path + "/" + saved["draftId"]
        assert request("POST", path, write, owner) == saved and request("GET", new_path, token=owner) == saved
        request("POST", path, write, foreign, 403)
        request("GET", new_path, token=foreign, expected=403)
        assert request("GET", draft_path, token=owner) == original_head
        pathlib.Path(sys.argv[-2]).write_text(json.dumps({
            "requestId": write["requestId"], "draftId": saved["draftId"],
            "contentDigest": saved["contentDigest"]}), encoding="utf-8")
        print("PACKAGED_ROLLBACK_FIRST_PRIVATE_DRAFT_API_OK", flush=True)
        raise SystemExit(0)

    markers = {
        "--read-current": "PACKAGED_ROLLBACK_BEFORE_API_OK",
        "--read-baseline": "PACKAGED_ROLLBACK_BASELINE_MARKETING_API_OK",
        "--read-candidate-readonly": "PACKAGED_ROLLBACK_CANDIDATE_AGENT_READONLY_API_OK",
        "--read-compatible": "PACKAGED_ROLLBACK_HISTORICAL_COMPAT_AGENT_READONLY_API_OK",
        "--read-restored": "PACKAGED_ROLLBACK_RESTORED_API_OK",
    }
    print(markers[rollback_phase], flush=True)
    raise SystemExit(0)

if cold_api:
    original = json.loads(pathlib.Path(sys.argv[10]).read_text())
    publication = json.loads(pathlib.Path(sys.argv[7]).read_text())
    saved_auth = json.loads(pathlib.Path(sys.argv[12]).read_text())
    owner, foreign, revoked = map(login, ("pilot-agent", "pilot-other", "pilot-case-rights"))
    wait_signed_agent_reads(owner, foreign)
    route = "/agent/supervisor/marketing-draft-runs/" + original["runId"]
    reference = {field: original[field] for field in ("contentId", "revision", "contentHash")}
    files = pathlib.Path(sys.argv[4]).parent
    onsale = json.loads((files / "onsale-receipt.json").read_text()) if same_house_broker.is_file() else None
    current_reference = reference
    if onsale is not None:
        # 送审后的当前头与最初保存的原回执不是一个版本，冷启两种结果都不能串读。
        current_reference = onsale["plan"]["approvedDraft"]["draft"]["ref"]
        assert current_reference["contentId"] == reference["contentId"]
        assert current_reference["revision"] == reference["revision"] + 1
        assert current_reference["contentHash"] != reference["contentHash"]
    # 新进程重登不换业务会话、run 或请求号；先读当前，再精确重放原命令。
    read = request("GET", route, token=owner)
    assert read["draft"]["ref"] == current_reference
    request("GET", route, token=foreign, expected=404)
    original_command = original["operation"]
    assert original_command["sessionId"] == original["sessionId"]
    assert request("POST", route + "/commands", original_command, owner)["draft"]["ref"] == reference
    request("POST", route + "/commands", {**original_command, "body": "重启后同号仍不得替换内容"}, owner, 409)
    print("PACKAGED_COLD_AGENT_ORIGINAL_API_OK", flush=True)

    receipt_command = publication["queueCommand"]
    endpoint = "/marketing/publication/channels/7/trade-cases/enqueue"
    request("POST", endpoint, receipt_command, foreign, 403)
    assert request("POST", endpoint, receipt_command, owner) == publication["queueReceipt"]
    assert request("GET", "/auth/me", token=revoked)["permissionRevision"] == saved_auth["permissionRevision"]
    request("POST", "/marketing/publication/channels/7/rights/trade-case-final", publication["finalCommand"], revoked, 403)
    print("PACKAGED_COLD_PUBLICATION_ORIGINAL_API_OK", flush=True)
    if onsale is not None:
        assert publication["sameHouseOnSale"] is True
        frozen = json.loads((files / "onsale-prepared.json").read_text())
        route = frozen["route"]
        original_queue = request("GET", route, token=owner)
        assert original_queue["status"] == "ENQUEUED"
        assert original_queue["plan"] == onsale["plan"] and original_queue["receipt"] == onsale["receipt"]
        # 本轮外部门身份在发布读取的独立权限边界被拒，不得读取冻结计划。
        assert request("GET", route, token=foreign, expected=403) == "PERMISSION_DENIED"
        # 同一个原确认号只能读回原入队凭据，不允许发第二条在售消息。
        approval = frozen["approval"]
        command = {"type": "PUBLISH", "sessionId": frozen["session"], "requestId": "onsale-explicit-publish",
                   "approvalId": approval["approvalId"], "subject": approval["subject"]}
        assert request("POST", route + "/commands", command, owner)["receipt"] == onsale["receipt"]
        print("PACKAGED_SAME_HOUSE_COLD_ONSALE_ORIGINAL_API_OK", flush=True)
        approvals = "/agent/studio/v1/marketing-draft-approvals"
        old_approval = onsale["taskEvidence"]["draft"]["waiting"]["approvalId"]
        request("GET", approvals + "/" + old_approval, token=owner, expected=404)
        assert all(row["approvalId"] != old_approval for row in request("GET", approvals, token=owner)["items"])
        assert read["status"] == "APPROVED" and "approvalId" not in read
        print("PACKAGED_SAME_HOUSE_COLD_ORIGINAL_DRAFT_TODO_CLOSED_OK", flush=True)
        case_ref = f"/marketing/publication/trade-cases/{publication['draftId']}/revisions/{publication['revision']}/queue-receipt"
        # 真实成交稿的确切历史版能找回原台账；前端不应猜账号、绑定版本或终审号。
        assert request("GET", case_ref, token=owner) == publication["queueReceipt"]
        request("GET", case_ref, token=foreign, expected=(403, 404))
        print("PACKAGED_SAME_HOUSE_COLD_CASE_ORIGINAL_RECEIPT_BY_REVISION_OK", flush=True)
    raise SystemExit(0)

owner, reviewer, foreign = map(login, ("pilot-agent", "pilot-review", "pilot-other"))
# 授权依赖要先通过真实签名读，不能用写请求试探它是否就绪。
if approval_recovery or approval_expiry or frontend_onsale or same_house_broker.is_file():
    wait_signed_agent_reads(owner, foreign)
base = "/listings/business/v1"
candidates = base + "/marketing-candidates"
from packaged_frontend_listing_registration import REGISTRATION as registration

if frontend_onsale:
    # 从网关读回阶段一的原房源；后续审批继续原房源，不再调用登记 POST。
    saved = json.loads((pathlib.Path(sys.argv[4]).parent / "frontend-registered.json").read_text())
    created = request("GET", "/listings/" + str(saved["id"]), token=owner)
    assert created["id"] == saved["id"] and created["version"] == saved["version"]
elif same_house_broker.is_file() or image_resubmit or approval_expiry or approval_recovery:
    status, first = request("POST", "/listings", registration, owner, expected=(200, 503), raw=True, status_code=True)
    if status == 503 and first.get("code") == "DEPENDENCY_UNAVAILABLE":
        # 隔离冷启的档案核验可能迟到；只沿原登记键重放一次，任何发布确认均不走此路径。
        time.sleep(1)
        created = request("POST", "/listings", registration, owner)
        print("PACKAGED_IMAGE_RESUBMIT_ORIGINAL_REGISTRATION_KEY_RECOVERED" if image_resubmit
              else "PACKAGED_EXPIRY_ORIGINAL_REGISTRATION_KEY_RECOVERED" if approval_expiry
              else "PACKAGED_RECOVERY_ORIGINAL_REGISTRATION_KEY_RECOVERED" if approval_recovery
              else "PACKAGED_SAME_HOUSE_ORIGINAL_REGISTRATION_KEY_RECOVERED", flush=True)
    else:
        assert status == 200 and first.get("success") is True, (status, first.get("code"))
        created = first["data"]
else:
    created = request("POST", "/listings", registration, owner)
ident = str(created["id"])
assert str(created["version"]) == "0" and created["status"] == "PENDING_REVIEW"
if not frontend_onsale:
    assert str(request("POST", "/listings", registration, owner)["id"]) == ident
assert not request("POST", candidates, {}, owner)["items"]
print("LISTING_CREATED", ident, "version=0", flush=True)
path = "/listings/" + ident
application = request("POST", path + "/listing-applications", {"requestId": "pilot-submit", "expectedVersion": 0}, owner)
review_path = path + "/listing-applications/" + application["applicationId"] + "/review"
decision = {"requestId": "pilot-approve", "expectedSubmittedVersion": 0, "decision": "APPROVE"}
for actor in (owner, foreign):
    request("POST", review_path, decision, actor, 403)
approved = request("POST", review_path, decision, reviewer)
assert approved["listingStatus"] == "ON_SALE" and str(approved["resultingVersion"]) == "1"
assert request("POST", review_path, decision, reviewer) == approved
print("LISTING_APPROVED", ident, "version=1", "review=" + approved["reviewId"], flush=True)

old, = request("POST", candidates, {}, owner)["items"]
assert old["listingRef"]["sourceId"] == ident and old["listingVersion"] == "listing-v1"
def candidate_check(item, token, expected=200):
    return request("POST", candidates + "/check", {"listingRef": item["listingRef"], "marketingUse": "FOR_SALE",
        "expectedListingVersion": item["listingVersion"], "expectedBasisRef": item["basisRef"]}, token, expected)
def evidence(item):
    return {key: value for key, value in item.items() if key != "observedAt"}
assert evidence(candidate_check(old, owner)) == evidence(old)
market_path = "/marketing/draft-listing-candidates"
def market_check(item, token, expected=200):
    return request("POST", market_path + "/check", {"listingRef": item["listingRef"], "marketingUse": "FOR_SALE",
        "expectedListingVersion": item["listingVersion"], "expectedBasisRef": item["basisRef"]}, token, expected)
assert [evidence(row) for row in request("POST", market_path, {}, owner)["items"]] == [evidence(old)]
assert evidence(market_check(old, owner)) == evidence(old)
assert not request("POST", market_path, {}, foreign)["items"]
request("POST", market_path, {}, reviewer, 403)
assert not request("POST", candidates, {}, foreign)["items"]
request("PUT", path, {"expectedVersion": 1, "askingPriceYuan": 9600000.01}, foreign, 403)
reprice = request("PUT", path, {"expectedVersion": 1, "askingPriceYuan": 9600000.01}, owner)
assert str(reprice["version"]) == "2"
assert candidate_check(old, owner, 409) == "SOURCE_VERSION_CONFLICT"
new, = request("POST", candidates, {}, owner)["items"]
assert new["listingRef"] == old["listingRef"] and new["listingVersion"] != old["listingVersion"]
assert new["basisRef"] != old["basisRef"] and evidence(candidate_check(new, owner)) == evidence(new)
# 旧候选经 Marketing 的原生 Dubbo 路径仍须拒绝，不能换新版假作原授权。
assert market_check(old, owner, 409) == "SOURCE_VERSION_CONFLICT"
assert [evidence(row) for row in request("POST", market_path, {}, owner)["items"]] == [evidence(new)]
assert evidence(market_check(new, owner)) == evidence(new)
def snapshot_item(token, item):
    body = {"contractVersion": "domain-parallel-v1", "refs": [
        {"listingRef": item["listingRef"]}]}
    returned, = request("POST", base + "/snapshots/batch-read", body, token)["items"]
    return returned
snapshot = snapshot_item(owner, new)["snapshot"]
assert snapshot["listingRef"] == new["listingRef"]
assert decimal.Decimal(snapshot["facts"]["totalPrice"]["amount"]) == decimal.Decimal("9600000.01")
assert snapshot["facts"]["totalPrice"]["unit"] == "YUAN"
assert snapshot_item(foreign, new)["status"] == "NOT_ACCESSIBLE"
assert new["listingVersion"] == "listing-v2"
assert not request("POST", candidates, {"marketingUse": "COMPLETED_CASE"}, owner)["items"]
print("REAL_LISTING_FOR_SALE_SOURCE_OK", ident, "row_versions=0/1/2", "old=" + old["listingVersion"],
      "current=" + new["listingVersion"], "price=9600000.01", flush=True)

sale_origin = save(request, owner, foreign, new["listingRef"], sys.argv[10]) if live_sale else None
if live_sale and os.getenv("BK_SALE_COMPAT_AGENT_JAR"):
    # 独立待办在同房真正售前取源，回退阶段只读，不能等房源已售再造待办。
    sale_file = pathlib.Path(sys.argv[10])
    seed_compat_pending(owner,json.loads(sale_file.read_text()),sale_file.parent / "compat-pending-original.json")

if approval_expiry:
    from packaged_marketing_approval_expiry import verify
    assert sale_origin is not None
    sale_file = pathlib.Path(sys.argv[10])
    verify(request, owner, foreign, login, json.loads(sale_file.read_text()), sale_file.parent)
    raise SystemExit(0)
if os.getenv("BK_DRAFT_RETURN_RESUBMIT_PROBE") == "1":
    from packaged_marketing_draft_resubmit import verify
    assert sale_origin is not None
    sale_file = pathlib.Path(sys.argv[10])
    image_context = (opener, gateway, sale_file.parent) if image_resubmit else None
    verify(request, owner, foreign, json.loads(sale_file.read_text()), image_context)
    raise SystemExit(0)
if os.getenv("BK_DRAFT_APPROVAL_RECOVERY_PROBE") == "1":
    from packaged_marketing_approval_recovery import verify
    assert sale_origin is not None
    sale_file = pathlib.Path(sys.argv[10])
    sale = json.loads(sale_file.read_text())
    verify(request, opener, gateway, owner, foreign, login, sale["runId"], sale, sale_file.parent)
    raise SystemExit(0)
if os.getenv("BK_ONSALE_MQ_PROBE") == "1":
    from packaged_onsale_mq_probe import prepare
    assert sale_origin is not None
    sale_file = pathlib.Path(sys.argv[10])
    prepare(request, opener, gateway, owner, foreign, login("pilot-case-rights"),
            json.loads(sale_file.read_text()), sale_file.parent)
    raise SystemExit(0)
if same_house_broker.is_file():
    from packaged_onsale_mq_probe import confirm, prepare
    assert live_sale and sale_origin is not None
    sale_file = pathlib.Path(sys.argv[10])
    prepare(request, opener, gateway, owner, foreign, login("pilot-case-rights"),
            json.loads(sale_file.read_text()), sale_file.parent)
    subprocess.run(["bash", same_house_broker, "--empty"], check=True)
    confirm(request, owner, foreign, sale_file.parent)
    onsale_receipt = sale_file.parent / "onsale-receipt.json"
    onsale_proof = json.loads(onsale_receipt.read_text())
    approved_origin = onsale_proof["plan"]["approvedDraft"]["draft"]["ref"]
    assert approved_origin["contentId"] == sale_origin["contentId"]
    assert approved_origin["revision"] == sale_origin["revision"] + 1
    # 转换用实际已入队的确切稿版，不把旧初稿或拼接的来源当成同一链。
    sale_origin = approved_origin
group_submit_from_work = os.getenv("BK_CASE_SUPERVISOR_GROUP_SUBMIT_PROBE") == "1"
group_decide_from_work = os.getenv("BK_CASE_SUPERVISOR_GROUP_DECIDE_PROBE") == "1"
alternate_run = "packaged-other-work-same-house"
if group_submit_from_work:
    # 构造真实的同房、同经办人、不同工作，不能用它的签名借原稿送审。
    saved_path = pathlib.Path(sys.argv[10])
    saved_origin = json.loads(saved_path.read_text())
    same_house_command = {**saved_origin["operation"], "requestId": "alternate-save-same-house",
                          "title": "同房源的另一原工作"}
    alternate = request("POST", f"/agent/supervisor/marketing-draft-runs/{alternate_run}/commands", same_house_command, owner)
    assert alternate["status"] == "SAVED"
    alternate_ref = alternate["draft"]["ref"]
    assert alternate_ref["contentId"] != sale_origin["contentId"]
    saved_origin["alternate"] = {**alternate_ref, "runId": alternate_run, "requestId": same_house_command["requestId"]}
    saved_path.write_text(json.dumps(saved_origin))


fixture_dir = pathlib.Path(sys.argv[4]).parent
case_alternatives = (fixture_dir / "case-alternatives-enabled").is_file()
case_selection = (fixture_dir / "case-selection-enabled").is_file()
appointment_flag = fixture_dir / "appointment-enabled"
if appointment_flag.is_file():
    from packaged_case_appointment_probe import CaseAppointmentProbe
    appointment = CaseAppointmentProbe(request, owner, ident, new["listingVersion"],
                                       pathlib.Path(sys.argv[4]).with_name("appointment-result.json"))
    appointment.open_appointments()
else:
    appointment = None

# 只验证本人房源 v2 的协作邀请和当前参与人，不把邀请回执当成双方确认。
buyer = login("pilot-buyer")
invite_path = path + "/signing/collaborations"
def invitation(buyer_id, version, key):
    return {"buyerUserId": buyer_id, "expectedListingVersion": version, "requestId": key}
request("POST", invite_path, invitation(104, 2, "foreign-invite"), owner, 403)
request("POST", invite_path, invitation(105, 1, "stale-invite"), owner, 409)
war = invitation(105, 2, "current-invite")
inv = request("POST", invite_path, war, owner)
assert inv["status"] == "AWAITING_CONFIRMATIONS" and str(inv["listingVersion"]) == "2"
assert request("POST", invite_path, war, owner) == inv
inv_path = invite_path + "/" + inv["collaborationId"]
assert request("GET", inv_path, token=buyer) == inv
if appointment:
    appointment.reject_other_party(buyer)
assert request("GET", inv_path, token=owner) == inv
request("GET", inv_path, token=foreign, expected=403)
print("PACKAGED_REAL_SIGNING_INVITE_OK", inv["collaborationId"], "listing=" + ident, inv["status"], flush=True)

# 使用不存在的行政区划前缀生成仅用于本次测试的校验值，不落明文、不写日志。
def synthetic_document(seq):
    bare = "999999" + "19900101" + str(seq).zfill(3)
    weights = (7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2)
    return bare + "10X98765432"[sum(int(n)*w for n, w in zip(bare, weights)) % 11]
def verify_identity(profile, name, actor, seq):
    attestation = request("POST", f"/customers/{profile}/identity-attestation", {
        "documentName": name, "documentNumber": synthetic_document(seq), "originalChecked": True}, actor)
    assert attestation["status"] == "DOCUMENT_CHECK_RECORDED" and attestation["attestationId"]
    return attestation

seller_proof = verify_identity(70001, "隔离合成业主", owner, 1)
buyer_proof = verify_identity(70002, "隔离合成买方", buyer, 2)
buyer_path = inv_path + "/buyer-confirmation"
seller_path = inv_path + "/seller-confirmation"
buyer_cmd = {"buyerProfileId": 70002, "expectedCollaborationVersion": 1, "requestId": "broker-buyer-confirms"}
seller_cmd = {"expectedCollaborationVersion": 1, "requestId": "broker-seller-confirms"}
if len(sys.argv) > 11:
    buyer_identity = "/customers/70002/identity-attestation"
    request("GET", buyer_identity, token=owner, expected=403)
    request("GET", "/customers/70001/identity-attestation", token=buyer, expected=403)
    assert request("GET", buyer_identity, token=buyer) == buyer_proof
    edited = {"profileType": "CUSTOMER", "name": "隔离合成更名买方", "mobile": "00000000001"}
    request("PUT", "/customers/70002", edited, owner, 403)
    request("PUT", "/customers/70002", edited, buyer)
    changed = request("GET", buyer_identity, token=buyer)
    assert changed["status"] == "PROFILE_CHANGED" and not changed.get("attestationId")
    # 旧档案核验已经失效，不能凭它完成签约确认；重核后须使用新证明。
    request("POST", buyer_path, {**buyer_cmd, "requestId": "buyer-stale-identity"}, buyer, 403)
    new_proof = verify_identity(70002, edited["name"], buyer, 2)
    assert new_proof["attestationId"] != buyer_proof["attestationId"]
    assert verify_identity(70002, edited["name"], buyer, 2) == new_proof
    pathlib.Path(sys.argv[11]).write_text(json.dumps({
        "collaborationId": inv["collaborationId"], "seller": seller_proof["attestationId"],
        "expectedProfileCount": 4 if case_selection else 3 if appointment or case_alternatives else 2,
        "caseAlternativesProbe": case_alternatives,
        "caseSelectionProbe": case_selection,
        "buyerBefore": buyer_proof["attestationId"], "buyerAfter": new_proof["attestationId"]}))
    print("PACKAGED_NATIVE_CUSTOMER_IDENTITY_CHANGED_OK", flush=True)
request("POST", buyer_path, buyer_cmd, owner, 403)
request("POST", seller_path, seller_cmd, buyer, 403)
b = request("POST", buyer_path, buyer_cmd, buyer)
s = request("POST", seller_path, seller_cmd, owner)
assert b["confirmedAt"] and s["confirmedAt"]
assert request("POST", buyer_path, buyer_cmd, buyer) == b
assert request("POST", seller_path, seller_cmd, owner) == s
print("PACKAGED_REAL_DUAL_CONFIRMATIONS_OK", inv["collaborationId"], b["status"], s["status"], flush=True)
qualification = request("GET", inv_path + "/registration-qualification?expectedCollaborationVersion=1", token=owner)
assert qualification["status"] == "QUALIFICATIONS_RECHECKED"
declaration = {"expectedCollaborationVersion": 1, "requestId": "pilot-formal-signing", "signedConfirmed": True,
               "signedAt": datetime.now(timezone.utc).isoformat(timespec="milliseconds"),
               "declaredPriceYuan": 9500000.01, "evidenceNote": "隔离测试签约声明"}
confirmed = request("POST", inv_path + "/registration", declaration, owner)
assert confirmed["originalStatus"] == "PENDING_REVIEW"
assert request("POST", inv_path + "/registration", declaration, owner) == confirmed
print("PACKAGED_REAL_DUAL_REGISTRATION_OK", confirmed["signingId"], confirmed["holdId"], flush=True)
if appointment:
    appointment.pending()

sign_reviewer, transfer_reviewer = map(login, ("pilot-sign-review", "pilot-transfer-review"))
reg = path + "/signing/registrations/" + confirmed["signingId"]
sign_state = request("GET", reg, token=sign_reviewer)
approval_cmd = {"requestId": "approve-synthetic-signing", "holdId": confirmed["holdId"],
    "expectedRegistrationRevision": sign_state["registrationRevision"], "expectedFactsRevision": sign_state["factsRevision"],
    "versionDigest": sign_state["versionDigest"], "reason": "隔离签约证据已核对"}
request("POST", reg + "/approve", approval_cmd, transfer_reviewer, 403)
approval = request("POST", reg + "/approve", approval_cmd, sign_reviewer)
assert approval["approvalId"] and approval["holdId"] == confirmed["holdId"]
assert not request("POST", market_path, {}, owner)["items"]
show, = request("POST", market_path, {"marketingUse": "SHOWCASE"}, owner)["items"]
assert show["listingRef"] == new["listingRef"] and show["basisRef"].startswith("signing-approval:")
assert not request("POST", market_path, {"marketingUse": "COMPLETED_CASE"}, owner)["items"]
print("PACKAGED_REAL_SIGNING_APPROVAL_OK", approval["approvalId"], flush=True)
if appointment:
    appointment.blocked("approved")
def submit_evidence(rev, key, reason):
    return request("POST", reg + "/transfer-submissions", {"requestId": key, "approvalId": approval["approvalId"],
        "holdId": approval["holdId"], "expectedRegistrationRevision": approval["registrationRevision"],
        "expectedEvidenceRevision": rev, "reportedTransferredAt": datetime.now(timezone.utc).isoformat(timespec="milliseconds"),
        "evidenceNote": "隔离过户凭据原始说明，严禁外发", "revisionReason": reason}, owner)
first_evidence = submit_evidence(0, "transfer-initial", "")
def review_evidence():
    return request("GET", reg + "/transfer-review/current", token=transfer_reviewer)
def decision(evidence, key):
    fields = ("approvalId", "holdId", "registrationRevision", "submissionId", "evidenceRevision", "contentDigest")
    return {**{k: evidence[k] for k in fields}, "requestId": key, "reason": "隔离凭据核对"}
original_evidence = review_evidence()
assert original_evidence["submissionId"] == first_evidence["submissionId"]
request("POST", reg + "/transfer-review/return", decision(original_evidence, "return-old"), transfer_reviewer)
request("POST", reg + "/transfer-review/confirm", decision(original_evidence, "reject-old"), transfer_reviewer, 409)
assert not request("POST", market_path, {"marketingUse": "COMPLETED_CASE"}, owner)["items"]
new_evidence = submit_evidence(1, "transfer-supplement", "补充隔离凭据")
review = review_evidence()
assert review["submissionId"] == new_evidence["submissionId"] and review["evidenceRevision"] == 2
command = decision(review, "complete-transfer")
request("POST", reg + "/transfer-review/confirm", command, sign_reviewer, 403)
complete = request("POST", reg + "/transfer-review/confirm", command, transfer_reviewer)
assert complete["originalStatus"] == "TRANSFER_COMPLETED" and complete["evidenceRevision"] == 2
assert request("POST", reg + "/transfer-review/confirm", command, transfer_reviewer) == complete
assert request("GET", reg + "/transfer-review/completion", token=transfer_reviewer) == complete
case, = request("POST", market_path, {"marketingUse": "COMPLETED_CASE"}, owner)["items"]
assert case["listingRef"] == new["listingRef"] and case["basisRef"].startswith("transfer-completion:")
assert case["listingVersion"] == "listing-v2" and "隔离过户凭据" not in json.dumps(case, ensure_ascii=False)
assert not request("POST", market_path, {"marketingUse": "SHOWCASE"}, owner)["items"]
assert evidence(request("POST", market_path + "/check", {"listingRef": case["listingRef"],
    "marketingUse": case["marketingUse"], "expectedListingVersion": case["listingVersion"], "expectedBasisRef": case["basisRef"]},
    owner)) == evidence(case)
assert not request("POST", market_path, {"marketingUse": "COMPLETED_CASE"}, foreign)["items"]
print("PACKAGED_REAL_COMPLETED_CASE_OK", complete["completionId"], "listing=" + ident, case["listingVersion"], flush=True)
if appointment:
    appointment.blocked("completed")
    appointment.record()


# 成交草稿直接保存只用真实 Listing 从本案返回的确切依据，不伪造在售稿来路或终审。
draft_path = "/marketing/drafts/v2/trade"
draft_input = {"requestId": "write-real-listing-case", "expectedRevision": 0, "candidate": {
    "listingRef": case["listingRef"], "marketingUse": "COMPLETED_CASE",
    "expectedListingVersion": case["listingVersion"], "expectedBasisRef": case["basisRef"]}}
old_input = {"requestId": "stale-case-draft", "expectedRevision": 0,
    "candidate": {**draft_input["candidate"], "expectedListingVersion": "listing-v1"}}
assert request("POST", draft_path, old_input, owner, 409) == "SOURCE_VERSION_CONFLICT"
request("POST", draft_path, draft_input, foreign, 403)
group_pending = os.getenv("BK_CASE_SUPERVISOR_GROUP_PENDING_PROBE") == "1"
origin = sale_origin or {"contentId": "mwd-11111111-0000-4000-a000-000000000001", "revision": 1, "contentHash": "a" * 64}
group_save = {"requestId": "convert-original-sale-for-group-pending", "origin": origin, "candidate": draft_input["candidate"]}
if group_pending:
    # 同一个在售来源独立保存两份稿：双图待办不污染另一份单图转换。
    assert live_sale
    draft = request("POST", draft_path + "/from-sale", group_save, owner)
    assert draft["saleOrigin"] == origin
    assert request("POST", draft_path + "/from-sale", group_save, owner) == draft
    print("PACKAGED_CASE_GROUP_CONVERTED_FROM_REAL_SALE_OK", draft["draftId"], origin["contentId"], flush=True)
else:
    draft = request("POST", draft_path, draft_input, owner)
    assert "saleOrigin" not in draft
    assert request("POST", draft_path, draft_input, owner) == draft
assert draft["listingRef"] == case["listingRef"] and draft["listingVersion"] == "listing-v2"
assert draft["basisRef"] == case["basisRef"] and draft["marketingUse"] == "COMPLETED_CASE"
assert draft["revision"] == 1 and draft["publishable"] is False
assert request("GET", draft_path + "/" + draft["draftId"], token=owner) == draft
request("GET", draft_path + "/" + draft["draftId"], token=foreign, expected=403)
print("PACKAGED_REAL_COMPLETED_CASE_DRAFT_OK", draft["draftId"], draft["contentDigest"], case["basisRef"], flush=True)

conversion = {"requestId": "convert-original-sale-to-real-case", "origin": origin, "candidate": draft_input["candidate"]}
request("POST", draft_path + "/from-sale", conversion, foreign, 403)
request("POST", draft_path + "/from-sale", {**conversion, "origin": {**origin, "contentHash": "b" * 64}}, owner, 409)
converted = request("POST", draft_path + "/from-sale", conversion, owner)
assert converted["saleOrigin"] == origin and converted["draftId"] != draft["draftId"]
assert converted["basisRef"] == case["basisRef"] and converted["publishable"] is False
assert "合成旧在售私稿" not in converted["body"] and "仅用于隔离测试的在售稿" not in converted["body"]
assert request("POST", draft_path + "/from-sale", conversion, owner) == converted
assert request("GET", draft_path + "/" + converted["draftId"], token=owner) == converted
history = request("GET", f"{draft_path}/from-sale/{origin['contentId']}/revisions/{origin['revision']}"
                  f"/conversions?contentHash={origin['contentHash']}", token=owner)
assert {item["draftId"] for item in history["items"]} == (
    {draft["draftId"], converted["draftId"]} if group_pending else {converted["draftId"]})
origin_marker = "PACKAGED_CASE_CONVERTED_FROM_REAL_SALE_OK" if live_sale else "PACKAGED_REAL_CASE_CONVERTED_FROM_SEEDED_SALE_OK"
print(origin_marker, converted["draftId"], origin["contentId"], flush=True)
if same_house_broker.is_file():
    print("PACKAGED_SAME_HOUSE_APPROVED_ORIGIN", origin["contentId"], origin["revision"], origin["contentHash"], flush=True)

if case_alternatives:
    from packaged_case_alternatives_probe import verify
    verify(request, owner, reviewer, foreign, buyer, converted, registration,
           fixture_dir / "selection-result.json" if case_selection else None)



if len(sys.argv) > 6:
    # 图像是合成输入；冻结、用权、终审、确认完全走实际应用。
    rights = login("pilot-case-rights")
    image_id, image_hash = pathlib.Path(sys.argv[6]).read_text().split()
    draft_id = converted["draftId"]
    image_base = draft_path + "/" + draft_id
    rights_path = "/marketing/publication/channels/7/rights/trade-case-"
    enqueue = "/marketing/publication/channels/7/trade-cases/enqueue"
    imported_images = None

    if os.getenv("BK_PRIVATE_IMAGE_IMPORT_PROBE") == "1":
        import struct
        import zlib
        from concurrent.futures import ThreadPoolExecutor
        raw = pathlib.Path(sys.argv[6]).with_name("source.png").read_bytes()
        assert hashlib.sha256(raw).hexdigest() == image_hash
        metadata = b"Comment\x00isolated-marker-not-persisted"
        text_chunk = struct.pack(">I", len(metadata)) + b"tEXt" + metadata + struct.pack(">I", zlib.crc32(b"tEXt" + metadata))
        edited = raw[:33] + text_chunk + raw[33:]
        library = "/marketing/draft-images/library"
        original_image_path = library + "/" + image_id
        imports = library + "/imports"
        import_path = imports + "?requestId=private-offsite-reimport"
        member = login("pilot-buyer")
        content_type = {"Content-Type": "image/png"}
        original = request("POST", original_image_path + "/publish", {"version": 1, "contentHash": image_hash}, owner)
        assert original == {"imageUuid": image_id, "version": 1, "contentHash": image_hash}
        request("POST", import_path, edited, expected=401, extra_headers=content_type)
        request("POST", import_path, edited + bytes(1024 * 1024), owner, 413, extra_headers=content_type)
        request("POST", import_path + "&parentImageUuid=" + image_id, edited, owner, 400, extra_headers=content_type)
        request("POST", import_path + "&requestId=second", edited, owner, 400, extra_headers=content_type)
        request("POST", import_path, edited + b"x", owner, 400, extra_headers=content_type)
        with ThreadPoolExecutor(max_workers=2) as pool:
            calls = [pool.submit(request, "POST", import_path, edited, owner, extra_headers=content_type) for _ in range(2)]
            uploaded = calls[0].result()
            assert calls[1].result() == uploaded
        assert set(uploaded) == {"image", "sourceKind", "visibility", "publishable"}
        assert uploaded["sourceKind"] == "EXTERNAL_UPLOAD" and uploaded["visibility"] == "PRIVATE" and uploaded["publishable"] is False
        item = uploaded["image"]
        assert item["imageUuid"] != image_id and item["version"] == 1 and item["contentHash"] == image_hash
        request("POST", import_path, raw, owner, 409, extra_headers=content_type)
        second_upload = request("POST", import_path, edited, member, extra_headers=content_type)
        second_item = second_upload["image"]
        assert second_item["imageUuid"] not in {image_id, item["imageUuid"]}
        assert second_item["contentHash"] == image_hash
        for asset, token, other_token in ((item, owner, member), (second_item, member, owner)):
            image_path = imports + "/" + asset["imageUuid"]
            assert request("GET", image_path, token=token)["image"] == asset
            request("GET", image_path, token=other_token, expected=404)
            stored = image_path + "/versions/1/" + image_hash
            query = urllib.request.Request(f"http://127.0.0.1:{gateway}{stored}", headers={"Authorization": "Bearer " + token})
            with opener.open(query, timeout=8) as response:
                assert response.read() == raw and response.headers["Cache-Control"] == "no-store"
                assert response.headers["X-Content-Type-Options"] == "nosniff"
            request("GET", stored, token=other_token, expected=404)
            inventory = request("GET", library + "/handoff-inventory", token=token)["items"]
            matches = [row for row in inventory if row["kind"] == "EXTERNAL_UPLOAD"]
            assert len(matches) == 1 and matches[0]["imageUuid"] == asset["imageUuid"]
            assert not matches[0].get("published")
            request("GET", library + "/" + asset["imageUuid"], token=token, expected=404)
            request("POST", library + "/" + asset["imageUuid"] + "/publish",
                    {"version": 1, "contentHash": image_hash}, token, 403)
            request("PUT", "/marketing/draft-images/derivative-applications/requests/import-is-not-a-source",
                    {"sourceImageUuid": asset["imageUuid"], "requestedUse": "隔离测试"}, token, 403)
        request("POST", image_base + "/image-candidates",
                {"requestId": "import-not-trade-image", "revision": converted["revision"],
                 "contentDigest": converted["contentDigest"], "marketingUse": "COMPLETED_CASE",
                 "imageUuid": item["imageUuid"], "imageVersion": 1, "imageHash": image_hash}, owner, 403)
        imported_images = {"original": image_id, "contentHash": image_hash, "requestHash": hashlib.sha256(edited).hexdigest(),
                           "storedLength": len(raw), "images": [{"owner": 103, **item}, {"owner": 105, **second_item}]}
        print("PACKAGED_PRIVATE_IMAGE_IMPORT_AUTH_SCOPE_NO_PROVENANCE_OK", flush=True)


    def preview(path, source_hash, token=owner):
        q = urllib.request.Request(f"http://127.0.0.1:{gateway}{path}", headers={"Authorization": "Bearer " + token})
        with opener.open(q, timeout=8) as response:
            body, digest = response.read(), response.headers["X-Marketing-Preview-SHA256"]
        assert body.startswith(b"\x89PNG") and hashlib.sha256(body).hexdigest() == digest and digest != source_hash
        return body, digest

    def nominate_and_preview(image, source_hash, key, case_draft=None):
        view = converted if case_draft is None else case_draft
        base = draft_path + "/" + view["draftId"]
        nomination = request("POST", base + "/image-candidates",
                             {"requestId": "nominate-" + key, "revision": view["revision"],
                              "contentDigest": view["contentDigest"], "marketingUse": "COMPLETED_CASE",
                              "imageUuid": image, "imageVersion": 1, "imageHash": source_hash}, owner)
        shown, digest = preview(base + "/image-candidates/" + nomination["candidateId"] + "/preview", source_hash)
        return ({"requestId": "freeze-" + key, "candidateId": nomination["candidateId"],
                 "revision": view["revision"], "contentDigest": view["contentDigest"], "previewSha256": digest}, shown)

    packets = image_base + "/image-review-packets"

    def freeze_preview(command, shown, source_hash):
        packet = request("POST", packets, command, owner)
        path = packets + "/" + packet["packetId"]
        digest = command["previewSha256"]
        assert preview(path + "/preview", source_hash) == (shown, digest)
        return path, {k: packet[k] for k in ("draftId", "packetId", "revision", "previewSha256")}

    def freeze(image, source_hash, key):
        return freeze_preview(*nominate_and_preview(image, source_hash, key), source_hash)

    def internal_confirmation(key, target):
        return {"requestId": key, "previewSha256": target["previewSha256"], "humanReviewedDeidentification": True}

    expiry = int(time.time()) + 900
    rejected = []
    finding_refs = pathlib.Path(sys.argv[6]).with_name("finding-image-refs")
    if finding_refs.is_file():
        refs = [line.split() for line in finding_refs.read_text().splitlines()]
        assert [row[0] for row in refs] == ["ADDRESS_OR_LOCATION", "DOCUMENT_OR_TRANSACTION_DETAIL",
                                            "SALE_OR_APPOINTMENT_CLAIM"]
        assert len({row[2] for row in refs} | {image_hash}) == 4
        # 结构化接口也不能将凭证原件或预约文案附加到服务器生成的案例正文。
        request("POST", draft_path, {**draft_input, "requestId": "raw-case-body-denied",
                 "body": "合成错误示例：这套房仍在售，接受预约"}, owner, 400)
        for sequence, (reason, rejected_image, rejected_hash) in enumerate(refs, start=1):
            old_path, old = freeze(rejected_image, rejected_hash, f"finding-{sequence}")
            finding_request = {"requestId": f"review-finding-{sequence}",
                               "previewSha256": old["previewSha256"], "reason": reason}
            # 本人私稿复核者记具体退回原因；部门用权资格不能替代本人稿件权限。
            request("POST", old_path + "/findings", finding_request, foreign, 403)
            request("POST", old_path + "/findings", finding_request, rights, 403)
            finding = request("POST", old_path + "/findings", finding_request, owner)
            assert finding["reason"] == reason and finding["reviewStatus"] == "CHANGES_REQUESTED"
            assert finding["revision"] == sequence and finding["publishable"] is False and finding["remediation"]
            assert request("POST", old_path + "/findings", finding_request, owner) == finding
            request("POST", old_path + "/internal-confirmation", internal_confirmation(f"denied-{sequence}", old), owner, 409)
            for use in ("body", "image"):
                request("POST", rights_path + use, {"expectedBindingVersion": 1, "target": old,
                         "requestId": f"returned-right-{sequence}-{use}", "evidenceRef": "return-probe",
                         "expiresAtEpochSecond": expiry}, rights, 403)
            fix = {"requestId": f"revise-finding-{sequence}", "findingId": finding["findingId"]}
            request("POST", old_path + "/revisions", fix, foreign, 403)
            previous = converted
            converted = request("POST", old_path + "/revisions", fix, owner)
            assert converted["draftId"] == draft_id and converted["revision"] == sequence + 1
            assert converted["status"] == "DRAFT" and converted["publishable"] is False
            assert converted["correctionOrigin"] == {"packetId": old["packetId"], "findingId": finding["findingId"],
                                                     "revision": sequence}
            assert converted["saleOrigin"] == origin and converted["basisRef"] == previous["basisRef"]
            assert request("POST", old_path + "/revisions", fix, owner) == converted
            historical = request("GET", old_path + "/use-status", token=owner)
            assert historical["finding"] == finding and historical["publishable"] is False
            rejected.append({**old, "reason": reason, "findingId": finding["findingId"], "imageUuid": rejected_image})
        print("PACKAGED_CASE_MANUAL_FINDINGS_REVISIONS_OK", len(rejected), flush=True)

        # 同一已退回图文只换稿号，即使私有复核声称通过，也不能成为公开用权标的。
        same_path, unchanged = freeze(rejected_image, rejected_hash, "unchanged-returned-image")
        assert unchanged["previewSha256"] == old["previewSha256"]
        assert converted["body"] == previous["body"] and converted["title"] == previous["title"]
        request("POST", same_path + "/internal-confirmation", internal_confirmation("review-unchanged-version", unchanged), owner)
        for use in ("body", "image"):
            request("POST", rights_path + use, {"expectedBindingVersion": 1, "target": unchanged,
                     "requestId": f"unchanged-right-{use}", "evidenceRef": "isolated-attempt-no-material-change",
                     "expiresAtEpochSecond": expiry}, rights, 403)
        print("PACKAGED_CASE_UNCHANGED_RETURNED_COMBINATION_BLOCKED", flush=True)
        converted = request("POST", draft_path, {**draft_input, "draftId": draft_id, "expectedRevision": converted["revision"],
                                                 "requestId": "save-clean-replacement-version"}, owner)
        assert converted["revision"] == 5 and converted["publishable"] is False and converted["saleOrigin"] == origin
    else:
        unchanged = None

    second_file = pathlib.Path(sys.argv[6]).with_name("second-image-ref")
    second_image = None
    group_evidence = None
    group_submission = None
    group_confirmation = None
    group_source_proof = None
    group_preview_handoffs = None
    group_final_approval = None
    group_queue = None
    group_loss_probe = os.getenv("BK_CASE_GROUP_QUEUE_LOSS_PROBE") == "1"
    group_queue_loss = None
    group_loss_second = None
    group_queue_loss_page = None
    group_replacement = None
    replacement_file = second_file.with_name("replacement-image-ref")
    replacement = replacement_file.read_text().split() if replacement_file.is_file() else None
    group_rights = None
    group_finding = None
    if second_file.is_file():
        second_uuid, second_hash = second_file.read_text().split()
        chosen, first_bytes = nominate_and_preview(image_id, image_hash, "real-source-clean-case")
        other, second_bytes = nominate_and_preview(second_uuid, second_hash, "isolated-second-color")
        assert chosen["candidateId"] != other["candidateId"] and first_bytes != second_bytes
        assert chosen["previewSha256"] != other["previewSha256"] and image_hash != second_hash
        candidates = [chosen["candidateId"], other["candidateId"]]
        hashes = [chosen["previewSha256"], other["previewSha256"]]
        request("POST", packets, {**chosen, "candidateIds": candidates}, owner, 400)
        request("POST", packets, {**chosen, "candidateId": candidates, "previewSha256": hashes}, owner, 400)
        raw = json.dumps(chosen)
        repeated = raw.replace('"candidateId":', f'"candidateId":"{candidates[1]}","candidateId":', 1)
        assert repeated != raw
        request("POST", packets, repeated.encode(), owner, 400)
        run = json.loads(pathlib.Path(sys.argv[10]).read_text())["runId"]
        conversion_list = f"/agent/supervisor/marketing-draft-runs/{run}/trade-conversions"
        supervisor = conversion_list + "/submit-image-review"
        if group_pending:
            old_projection = {"requestId": "read-original-task-and-current-reviews", "page": 1,
                              "pageSize": 10, "includePendingReviews": True}
            group_projection = {**old_projection, "includeImageGroupPending": True}

            def supervisor_group_pending(expected, *, legacy=False):
                command = old_projection if legacy else group_projection
                page = request("POST", conversion_list, command, owner)
                assert page["originalRunId"] == run and page["originalRevision"] == origin["revision"]
                results = {row["draftId"]: row for row in page["items"]}
                assert len(page["items"]) == len(results) == 2
                assert set(results) == {draft["draftId"], converted["draftId"]}
                current = results[draft["draftId"]]
                assert current["pendingReviews"] == expected
                for pending in current["pendingReviews"]:
                    assert set(pending) == {"kind", "submissionId", "groupId", "groupHash"}
                return current
            assert supervisor_group_pending([])["revision"] == draft["revision"]
            request("POST", conversion_list, {**group_projection, "includePendingReviews": False}, owner, 400)
            request("POST", conversion_list, {**group_projection, "includeImageGroupPending": "true"}, owner, 400)
            request("POST", conversion_list, group_projection, foreign, (403, 404))
            request("POST", conversion_list, group_projection, rights, (403, 404))
            request("POST", conversion_list, group_projection, expected=401)
        ordered = [{**{k: ref[k] for k in ("candidateId", "previewSha256")}, "imageUuid": asset,
                    "imageVersion": 1, "imageHash": sha}
                   for ref, asset, sha in ((chosen, image_id, image_hash), (other, second_uuid, second_hash))]
        joint = {"requestId": "double-image-original-user-work", "draftId": draft_id, "revision": converted["revision"],
                 "contentDigest": converted["contentDigest"], "confirmSubmit": True}
        request("POST", supervisor, {**joint, "image": ordered}, owner, 400)
        request("POST", supervisor, {**joint, "image": ordered[0], "images": ordered}, owner, 400)
        # 独立的双图入口只收集审前证据；旧单图审核、用权和 MQ 不认组号。
        groups = image_base + "/image-group-evidence"
        command_group = {"requestId": "confirmed-case-image-group", "revision": converted["revision"],
                         "contentDigest": converted["contentDigest"], "images": ordered}
        request("POST", groups, command_group, expected=401)
        request("POST", groups, command_group, owner, 401, port=marketing)
        request("POST", groups, command_group, owner, 400, port=marketing, extra_headers={
            "X-Bkanent-Authz-Request-Binding": "invalid", "X-Bkanent-Authz-Response": "invalid"})
        request("POST", groups, command_group, foreign, 403)
        request("POST", groups, command_group, rights, 403)
        request("POST", draft_path + "/" + draft["draftId"] + "/image-group-evidence", command_group, owner, 403)
        malformed = (
            {**command_group, "publishable": True},
            {**command_group, "revision": str(converted["revision"])},
            {**command_group, "images": [ordered[0]]},
            {**command_group, "images": [ordered[0], ordered[0]]},
            {**command_group, "images": [{**ordered[0], "extra": 1}, ordered[1]]},
            {**command_group, "images": [{**ordered[0], "imageVersion": 1.0}, ordered[1]]},
            json.dumps(command_group).replace('"candidateId":', f'"candidateId":"{candidates[1]}","candidateId":', 1).encode(),
            (json.dumps(command_group) + " {}").encode(),
        )
        for invalid in malformed:
            request("POST", groups, invalid, owner, 400)
        request("POST", groups, {**command_group, "images": [
            {**ordered[0], "previewSha256": hashes[1]}, ordered[1]]}, owner, 409)

        group_evidence = request("POST", groups, command_group, owner)
        assert group_evidence["images"] == ordered and group_evidence["draftId"] == draft_id
        assert group_evidence["groupId"].startswith("mtg-") and group_evidence["status"] == "FROZEN_BEFORE_REVIEW"
        assert group_evidence["publishable"] is False and group_evidence["basisRef"] == case["basisRef"]
        assert request("POST", groups, command_group, owner) == group_evidence
        request("POST", groups, {**command_group, "images": list(reversed(ordered))}, owner, 409)
        group_path = groups + "/" + group_evidence["groupId"]
        assert request("GET", group_path, token=owner) == group_evidence
        request("GET", group_path, token=foreign, expected=403)
        request("GET", group_path + "/previews/1", token=foreign, expected=403)
        request("GET", group_path + "/previews/2", token=rights, expected=403)
        request("GET", group_path + "/previews/3", token=owner, expected=400)
        wrong_draft = draft_path + "/" + draft["draftId"] + "/image-group-evidence/" + group_evidence["groupId"]
        request("GET", wrong_draft, token=owner, expected=403)
        assert preview(group_path + "/previews/1", image_hash) == (first_bytes, hashes[0])
        assert preview(group_path + "/previews/2", second_hash) == (second_bytes, hashes[1])
        group_as_packet = {"draftId": draft_id, "packetId": group_evidence["groupId"],
                           "revision": converted["revision"], "previewSha256": group_evidence["groupHash"]}
        request("POST", rights_path + "body", {"expectedBindingVersion": 1, "target": group_as_packet,
                "requestId": "wrong-evidence-type", "evidenceRef": "isolated-no-group-right",
                "expiresAtEpochSecond": expiry}, rights, 400)
        print("PACKAGED_CASE_GROUP_OWNER_SIGNED_FREEZE_AND_READ_OK", flush=True)

        packet_path, target = freeze_preview(chosen, first_bytes, image_hash)
        # 双图证据不会替代单图审核；同一修订也不能用第二次单图提交拼成双图。
        request("POST", packets, other, owner, 409)
        assert preview(packet_path + "/preview", image_hash) == (first_bytes, hashes[0])
        second_image = {"assetId": second_uuid, "imageVersion": 1, "imageHash": second_hash,
                        "candidateId": other["candidateId"], "chosenCandidateId": chosen["candidateId"]}
        print("PACKAGED_CASE_DOUBLE_IMAGE_PACKET_BOUNDARY_OK", flush=True)

        # 单图已送审时，原稿上仅冻结的双图不能另开审核；另一个原生案例草稿独立联验双图送审。
        review_command = {"requestId": "blocked-by-existing-single", "revision": group_evidence["revision"],
                          "contentDigest": group_evidence["contentDigest"], "groupHash": group_evidence["groupHash"],
                          "confirmSubmit": True}
        request("POST", group_path + "/review-submission", review_command, owner, 409)
        review_base = draft_path + "/" + draft["draftId"]
        selected = [nominate_and_preview(asset, sha, key, draft)[0] for asset, sha, key in (
            (image_id, image_hash, "direct-case-group-a"), (second_uuid, second_hash, "direct-case-group-b"))]
        selected_images = [{**{k: ref[k] for k in ("candidateId", "previewSha256")}, "imageUuid": asset,
                            "imageVersion": 1, "imageHash": sha}
                           for ref, asset, sha in zip(selected, (image_id, second_uuid), (image_hash, second_hash))]
        submitted_group = request("POST", review_base + "/image-group-evidence", {
            "requestId": "direct-case-explicit-freeze-for-review", "revision": draft["revision"],
            "contentDigest": draft["contentDigest"], "images": selected_images}, owner)
        review_path = review_base + "/image-group-evidence/" + submitted_group["groupId"] + "/review-submission"
        assert request("GET", review_path, token=owner)["state"] == "NOT_SUBMITTED"
        if group_pending:
            # 保存、冻结后的再次读取仍是空，不写待办。
            assert request("POST", draft_path + "/from-sale", group_save, owner) == draft
            assert supervisor_group_pending([])["contentDigest"] == draft["contentDigest"]
        review_command = {"requestId": "owner-explicit-dual-review", "revision": draft["revision"],
                          "contentDigest": draft["contentDigest"], "groupHash": submitted_group["groupHash"],
                          "confirmSubmit": True}
        request("POST", review_path, {**review_command, "confirmSubmit": "true"}, owner, 400)
        request("POST", review_path, {**review_command, "groupHash": group_evidence["groupHash"]}, owner, 409)
        request("POST", review_path, review_command, foreign, 403)
        request("POST", review_path, review_command, rights, 403)
        request("GET", review_path, token=rights, expected=403)
        from concurrent.futures import ThreadPoolExecutor
        if group_submit_from_work:
            supervisor_submit_group = conversion_list + "/submit-image-group-review"
            signed_group_command = {**review_command, "draftId": draft["draftId"], "groupId": submitted_group["groupId"]}
            for invalid in (
                    {**signed_group_command, "confirmSubmit": False},
                    {**signed_group_command, "confirmSubmit": "true"},
                    {**signed_group_command, "origin": origin},
                    {**signed_group_command, "images": selected_images},
                    {**signed_group_command, "publishable": True}):
                request("POST", supervisor_submit_group, invalid, owner, 400)
            request("POST", supervisor_submit_group, {**signed_group_command, "groupHash": "0" * 64}, owner, 409)
            request("POST", supervisor_submit_group, {**signed_group_command, "groupId": group_evidence["groupId"]}, owner, 403)
            request("POST", supervisor_submit_group, {**signed_group_command, "revision": 2}, owner, 409)
            request("POST", supervisor_submit_group.replace(run, alternate_run), signed_group_command, owner, 403)
            request("POST", supervisor_submit_group, signed_group_command, foreign, (403, 404))
            request("POST", supervisor_submit_group, signed_group_command, rights, (403, 404))
            request("POST", supervisor_submit_group, signed_group_command, expected=401)
            private_key = "supervised-group-review|" + hashlib.sha256(
                ("trade-group-submit:v1\n" + run + "\n" + review_command["requestId"]).encode()).hexdigest()
            request("POST", review_path, {**review_command, "requestId": private_key}, owner, 400)
            supervisor_group_pending([])
            with ThreadPoolExecutor(max_workers=2) as pool:
                one = pool.submit(request, "POST", supervisor_submit_group, signed_group_command, owner)
                two = pool.submit(request, "POST", supervisor_submit_group, signed_group_command, owner)
                accepted = one.result()
                assert accepted == two.result()
            assert set(accepted) == {"originalRunId", "state", "submissionId", "publishable", "draft", "group"}
            assert accepted["originalRunId"] == run and accepted["publishable"] is False
            assert accepted["state"] == "SUBMITTED_AWAITING_REVIEW_ROUTING"
            assert accepted["draft"] == {key: signed_group_command[key] for key in ("draftId", "revision", "contentDigest")}
            assert accepted["group"] == {key: signed_group_command[key] for key in ("groupId", "groupHash")}
            group_submission = request("GET", review_path, token=owner)["receipt"]
            assert group_submission["submissionId"] == accepted["submissionId"]
            request("POST", review_path, {**review_command, "requestId": "direct-cannot-create-extra"}, owner, 409)
            print("PACKAGED_SUPERVISOR_EXPLICIT_GROUP_SUBMIT_SAME_LEDGER_OK", flush=True)
        else:
            with ThreadPoolExecutor(max_workers=2) as pool:
                one = pool.submit(request, "POST", review_path, review_command, owner)
                two = pool.submit(request, "POST", review_path, review_command, owner)
                group_submission = one.result()
                assert group_submission == two.result()
        assert group_submission["groupId"] == submitted_group["groupId"]
        assert group_submission["groupHash"] == submitted_group["groupHash"]
        assert group_submission["status"] == "SUBMITTED_AWAITING_REVIEW_ROUTING"
        assert group_submission["publishable"] is False
        if group_pending:
            expected_task = [{"kind": "IMAGE_GROUP_DEIDENTIFICATION_REVIEW",
                **{key: group_submission[key] for key in ("submissionId", "groupId", "groupHash")}}]
            assert supervisor_group_pending(expected_task)["revision"] == group_submission["revision"]
            assert supervisor_group_pending(expected_task)["contentDigest"] == group_submission["contentDigest"]
            supervisor_group_pending([], legacy=True)
        waiting = request("GET", review_path, token=owner)
        assert waiting["state"] == "AWAITING_REVIEW_ROUTING" and waiting["receipt"] == group_submission
        request("POST", review_path, {**review_command, "requestId": "new-key-already-submitted"}, owner, 409)
        request("POST", review_base + "/image-review-packets", selected[0], owner, 409)
        request("POST", review_base + "/reviews", {
            "requestId": "text-after-image-group", "revision": draft["revision"],
            "contentDigest": draft["contentDigest"]}, owner, 409)
        print("PACKAGED_CASE_GROUP_EXPLICIT_REVIEW_AUTHOR_RECEIPT_OK", flush=True)

        current_tasks = review_base + "/image-group-review-tasks/current"
        tasks = request("GET", current_tasks, token=owner)
        assert len(tasks) == 1 and tasks[0]["submissionId"] == group_submission["submissionId"]
        assert tasks[0]["groupHash"] == submitted_group["groupHash"] and tasks[0]["publishable"] is False
        assert "previewSha256" not in tasks[0] and "imageUuid" not in tasks[0]
        ready_path = review_base + "/image-group-evidence/" + submitted_group["groupId"] + "/review-readiness"
        expected_query = "?submissionId=" + group_submission["submissionId"] + "&groupHash=" + submitted_group["groupHash"]
        assert request("GET", ready_path + expected_query, token=owner)["task"] == tasks[0]
        ready = request("GET", ready_path + expected_query, token=owner)
        assert ready["state"] == "READY_FOR_OWNER_INTERNAL_REVIEW" and ready["publishable"] is False
        assert ready["previewSha256"] == [item["previewSha256"] for item in selected_images]
        for non_owner in (foreign, rights, login("pilot-admin")):
            assert request("GET", current_tasks, token=non_owner, expected=403) == "PERMISSION_DENIED"
            assert request("GET", ready_path + expected_query, token=non_owner, expected=403) == "PERMISSION_DENIED"
        request("GET", ready_path + expected_query + "&groupHash=" + group_evidence["groupHash"],
                token=owner, expected=400)
        request("GET", ready_path + expected_query.replace(submitted_group["groupHash"], group_evidence["groupHash"]),
                token=owner, expected=409)
        print("PACKAGED_CASE_GROUP_OWNER_SCOPED_REVIEW_READINESS_OK", flush=True)
        # 不传测试启动覆盖，确认应用自身能接收管理员签名，同时仍拒超出有界上限的请求。
        request("GET", "/marketing/health", port=marketing, expected=400, extra_headers={
            "X-Rehearsal-Header-Budget": "x" * (64 * 1024)})
        print("PACKAGED_MARKETING_DEFAULT_ADMIN_HEADER_BOUND_OK", flush=True)

        internal_path = review_base + "/image-group-evidence/" + submitted_group["groupId"] + "/internal-confirmation"
        assert request("GET", internal_path, token=owner)["state"] == "NO_INTERNAL_CONFIRMATION"
        internal_command = {"requestId": "human-confirm-full-case-image-group", "submissionId": group_submission["submissionId"],
                            "revision": group_submission["revision"], "contentDigest": group_submission["contentDigest"],
                            "groupHash": group_submission["groupHash"], "previewSha256": ready["previewSha256"],
                            "humanReviewedDeidentification": True}
        request("POST", internal_path, {**internal_command, "humanReviewedDeidentification": False}, owner, 400)
        request("POST", internal_path, {**internal_command, "previewSha256": list(reversed(ready["previewSha256"]))}, owner, 409)
        request("POST", internal_path, internal_command, rights, 403)
        request("POST", internal_path, internal_command, foreign, 403)
        if group_decide_from_work:
            decide_group = conversion_list + "/decide-image-group-review"
            confirmed_command = {**internal_command, "groupId": submitted_group["groupId"], "draftId": draft["draftId"],
                                 "decision": "CONFIRM_INTERNAL", "confirmDecision": True}
            opposite_confirmation = {**{k: v for k, v in confirmed_command.items() if k != "humanReviewedDeidentification"},
                                     "decision": "REQUEST_CHANGES", "reason": "FACE_OR_CONTACT"}
            for bad in ({**confirmed_command, "confirmDecision": "true"},
                        {**confirmed_command, "humanReviewedDeidentification": False},
                        {**confirmed_command, "reason": "FACE_OR_CONTACT"},
                        {**confirmed_command, "publishable": True},
                        {**opposite_confirmation, "reason": "其他未受支持的原因"}):
                request("POST", decide_group, bad, owner, 400)
            request("POST", decide_group, {**confirmed_command, "previewSha256": list(reversed(ready["previewSha256"]))},
                    owner, 409)
            request("POST", decide_group, {**confirmed_command, "submissionId": "mgs-00000000-0000-4000-a000-000000000001"},
                    owner, 409)
            request("POST", decide_group.replace(run, alternate_run), confirmed_command, owner, 403)
            request("POST", decide_group, confirmed_command, rights, (403, 404))
            request("POST", decide_group, confirmed_command, foreign, (403, 404))
            assert request("GET", internal_path, token=owner)["state"] == "NO_INTERNAL_CONFIRMATION"
            supervisor_group_pending(expected_task)
            with ThreadPoolExecutor(max_workers=2) as pool:
                one = pool.submit(request, "POST", decide_group, confirmed_command, owner)
                two = pool.submit(request, "POST", decide_group, confirmed_command, owner)
                confirmation_result = one.result()
                assert confirmation_result == two.result()
            assert set(confirmation_result) == {"originalRunId", "state", "decisionId", "publishable", "draft", "group"}
            assert confirmation_result["originalRunId"] == run and confirmation_result["publishable"] is False
            group_confirmation = request("GET", internal_path, token=owner)["receipt"]
            assert confirmation_result["decisionId"] == group_confirmation["confirmationId"]
            assert confirmation_result["state"] == group_confirmation["status"]
            request("POST", decide_group, opposite_confirmation, owner, 409)
            request("POST", decide_group, {**opposite_confirmation, "requestId": "cannot-return-after-work-confirm"}, owner, 409)
            print("PACKAGED_SUPERVISOR_GROUP_CONFIRMATION_SAME_LEDGER_OK", flush=True)
        else:
            with ThreadPoolExecutor(max_workers=2) as pool:
                one = pool.submit(request, "POST", internal_path, internal_command, owner)
                two = pool.submit(request, "POST", internal_path, internal_command, owner)
                group_confirmation = one.result()
                assert group_confirmation == two.result()
        assert group_confirmation["status"] == "INTERNAL_DEIDENTIFICATION_CONFIRMED"
        assert group_confirmation["previewSha256"] == ready["previewSha256"] and group_confirmation["publishable"] is False
        assert request("GET", internal_path, token=owner)["receipt"] == group_confirmation
        request("POST", internal_path, {**internal_command, "requestId": "duplicate-human-decision"}, owner, 409)
        assert not request("GET", current_tasks, token=owner)
        request("GET", ready_path + expected_query, token=owner, expected=409)
        assert request("GET", review_path, token=owner)["state"] == "INTERNAL_DEIDENTIFICATION_CONFIRMED"
        if group_pending:
            supervisor_group_pending([])
            print("PACKAGED_SUPERVISOR_GROUP_PENDING_EXPLICIT_SUBMIT_AND_CLOSE_OK", flush=True)
        print("PACKAGED_CASE_GROUP_MANUAL_INTERNAL_RECEIPT_OK", flush=True)

        # 真实 Listing 由原经办人权限当次重查；用权人不取得房源身份或原始办结材料。
        group_source_path = internal_path.replace("/internal-confirmation", "/source-proof")
        group_source_command = {"requestId": "packaged-confirmed-group-live-listing", "revision": group_confirmation["revision"],
                                "groupHash": group_confirmation["groupHash"], "submissionId": group_confirmation["submissionId"],
                                "confirmationId": group_confirmation["confirmationId"], "confirmRefresh": True}
        request("POST", group_source_path, group_source_command, rights, 403)
        request("POST", group_source_path, group_source_command, foreign, 403)
        request("POST", group_source_path, {**group_source_command, "sourceVerified": True}, owner, 400)
        request("POST", group_source_path, {**group_source_command, "groupHash": group_evidence["groupHash"]}, owner, 403)
        with ThreadPoolExecutor(max_workers=2) as pool:
            first_source_check = pool.submit(request, "POST", group_source_path, group_source_command, owner)
            second_source_check = pool.submit(request, "POST", group_source_path, group_source_command, owner)
            group_source_proof = first_source_check.result()
            assert second_source_check.result() == group_source_proof
        assert set(group_source_proof) == {"proofId", "groupId", "confirmationId", "checkedAt", "expiresAt", "status", "publishable"}
        assert group_source_proof["status"] == "LISTING_TRANSFER_VERIFIED" and group_source_proof["publishable"] is False
        assert group_source_proof["confirmationId"] == group_confirmation["confirmationId"]
        assert request("POST", group_source_path, group_source_command, owner) == group_source_proof
        print("PACKAGED_CASE_GROUP_LIVE_LISTING_SOURCE_PROOF_OK", flush=True)

        # 交接只传原确认引用；用权角色可核对三项摘要，仍不能读取作者的原稿或两张预览。
        group_routes = rights_path + "group"
        group_target = {key: group_confirmation[key] for key in (
            "draftId", "revision", "groupId", "groupHash", "submissionId", "confirmationId")}
        group_query = {"expectedBindingVersion": 1, "target": group_target}
        for unauthorized in (owner, reviewer, foreign, login("pilot-admin")):
            request("POST", group_routes + "/inspect", group_query, unauthorized, 403)
        request("GET", internal_path, token=rights, expected=403)
        request("GET", internal_path.replace("/internal-confirmation", "/previews/1"), token=rights, expected=403)
        request("POST", group_routes + "/inspect", {**group_query, "expectedBindingVersion": 2}, rights, 409)
        request("POST", group_routes + "/inspect", {**group_query, "target": {
            **group_target, "groupHash": group_evidence["groupHash"]}}, rights, 403)
        # 受托终审人逐次验签，只能看这一次冻结的脱敏组合；不能进入作者私稿或取原图。
        handoffs_path = group_routes + "/preview-handoffs"
        handoff_command = {**group_query, "requestId": "share-exact-reviewed-combination", "reviewerUserId": 108,
                           "confirmShareReviewedCombination": True}
        request("POST", handoffs_path, handoff_command, rights, 403)
        request("POST", handoffs_path, {**handoff_command, "reviewerUserId": 103}, owner, 403)
        request("POST", handoffs_path, {**handoff_command, "confirmShareReviewedCombination": "true"}, owner, 400)
        with ThreadPoolExecutor(max_workers=2) as pool:
            first_share = pool.submit(request, "POST", handoffs_path, handoff_command, owner)
            second_share = pool.submit(request, "POST", handoffs_path, handoff_command, owner)
            first_handoff = first_share.result()
            assert second_share.result() == first_handoff
        assert first_handoff["status"] == "REVIEW_PREVIEW_SHARED" and first_handoff["publishable"] is False
        shared_path = handoffs_path + "/" + first_handoff["handoffId"]
        for non_reviewer in (owner, foreign, reviewer, login("pilot-admin")):
            request("GET", shared_path, token=non_reviewer, expected=403)
            request("GET", shared_path + "/images/1", token=non_reviewer, expected=403)
        request("GET", review_base, token=rights, expected=403)
        request("GET", internal_path.replace("/internal-confirmation", "/previews/1"), token=rights, expected=403)
        shared = request("GET", shared_path, token=rights)
        assert set(shared) == {"handoffId", "groupHash", "title", "body", "contentDigest", "orderedPreviewSha256", "publishable"}
        assert shared["groupHash"] == group_confirmation["groupHash"] and shared["publishable"] is False
        assert shared["title"] == draft["title"] and shared["body"] == draft["body"]
        assert shared["orderedPreviewSha256"] == group_confirmation["previewSha256"]
        for i, source_sha in enumerate((image_hash, second_hash), start=1):
            reviewer_png = preview(shared_path + "/images/" + str(i), source_sha, token=rights)
            original_preview = internal_path.replace("/internal-confirmation", "/previews/" + str(i))
            assert reviewer_png == preview(original_preview, source_sha)
            assert reviewer_png[1] == shared["orderedPreviewSha256"][i - 1]
        share_revoke = {"expectedBindingVersion": 1, "confirmRevoke": True}
        request("POST", shared_path + "/revoke", share_revoke, rights, 403)
        request("POST", shared_path + "/revoke", share_revoke, owner)
        request("GET", shared_path + "/images/1", token=rights, expected=403)
        request("POST", handoffs_path, handoff_command, owner, 409)
        active_handoff = request("POST", handoffs_path, {**handoff_command, "requestId": "explicit-reshare"}, owner)
        active_preview_path = handoffs_path + "/" + active_handoff["handoffId"]
        assert request("GET", active_preview_path, token=rights)["body"] == draft["body"]
        group_preview_handoffs = {"revoked": first_handoff["handoffId"], "active": active_handoff["handoffId"]}
        print("PACKAGED_CASE_GROUP_DESIGNATED_REVIEW_COPY_AND_PNG_OK", flush=True)

        group_view = request("POST", group_routes + "/inspect", group_query, rights)
        assert set(group_view) == {"purpose", "partHashes", "coverage"}
        assert group_view["purpose"] == "TRADE_COMPLETED_CASE"
        assert group_view["partHashes"][0] == group_confirmation["contentDigest"]
        assert len(set(group_view["partHashes"])) == 3 and not any(group_view["coverage"].values())
        group_commands = [{**group_query, "requestId": f"register-case-group-part-{position}", "position": position,
                           "partHash": part_hash, "purpose": group_view["purpose"], "evidenceVerified": True,
                           "evidenceRef": f"isolated-verified-group-part-{position}", "expiresAtEpochSecond": expiry}
                          for position, part_hash in enumerate(group_view["partHashes"])]
        group_parts = group_routes + "/parts"
        request("POST", group_parts, {**group_commands[0], "evidenceVerified": "true"}, rights, 400)
        request("POST", group_parts, {**group_commands[0], "position": 2}, rights, 403)
        request("POST", group_parts, {**group_commands[0], "sourceDocument": "合成原件，接口不得接受"}, rights, 400)
        body_right = request("POST", group_parts, group_commands[0], rights)
        assert request("POST", group_parts, group_commands[0], rights) == body_right
        request("POST", group_parts, {**group_commands[0], "evidenceRef": "changed-reference"}, rights, 409)
        first_right = request("POST", group_parts, group_commands[1], rights)
        assert request("POST", group_routes + "/inspect", group_query, rights)["coverage"] == {
            "body": True, "firstImage": True, "secondImage": False, "allRecorded": False, "publishable": False}
        second_right = request("POST", group_parts, group_commands[2], rights)
        assert request("POST", group_routes + "/inspect", group_query, rights)["coverage"] == {
            "body": True, "firstImage": True, "secondImage": True, "allRecorded": True, "publishable": False}
        # 阅览与已登记的三项许可均不自动通过；受托人另按原图序和当前来源提交明确决定。
        final_source = request("POST", group_source_path, {**group_source_command,
            "requestId": "verify-current-transfer-for-independent-final"}, owner)
        terminal_path = active_preview_path + "/final-decision"
        terminal_command = {"expectedBindingVersion": 1, "requestId": "explicit-independent-group-final",
                            "groupHash": group_confirmation["groupHash"], "contentDigest": shared["contentDigest"],
                            "orderedPreviewSha256": shared["orderedPreviewSha256"], "sourceProofId": final_source["proofId"],
                            "bodyRightId": body_right["rightId"], "firstImageRightId": first_right["rightId"],
                            "secondImageRightId": second_right["rightId"], "confirmDeidentifiedCombination": True}
        request("POST", terminal_path, terminal_command, owner, 403)
        request("POST", terminal_path, terminal_command, foreign, 403)
        request("POST", shared_path + "/final-decision", terminal_command, rights, 403)
        request("POST", terminal_path, {**terminal_command, "confirmDeidentifiedCombination": "true"}, rights, 400)
        request("POST", terminal_path, {**terminal_command, "orderedPreviewSha256":
                list(reversed(shared["orderedPreviewSha256"]))}, rights, 409)
        request("POST", terminal_path, {**terminal_command, "firstImageRightId": second_right["rightId"],
                "secondImageRightId": first_right["rightId"]}, rights, 403)
        request("POST", terminal_path, {**terminal_command, "sourceProofId": "mgl-00000000-0000-4000-8000-000000000001"}, rights, 403)
        with ThreadPoolExecutor(max_workers=2) as pool:
            one_final = pool.submit(request, "POST", terminal_path, terminal_command, rights)
            two_final = pool.submit(request, "POST", terminal_path, terminal_command, rights)
            group_decision = one_final.result()
            assert two_final.result() == group_decision
        assert group_decision["status"] == "APPROVED_INTERNAL" and group_decision["publishable"] is False
        assert group_decision["decisionId"].startswith("mgd-")
        assert request("POST", terminal_path, terminal_command, rights) == group_decision
        request("POST", terminal_path, {**terminal_command, "requestId": "different-terminal-request"}, rights, 409)
        group_final_approval = {"decisionId": group_decision["decisionId"], "sourceProofId": final_source["proofId"],
                                "handoffId": active_handoff["handoffId"]}
        print("PACKAGED_CASE_GROUP_INDEPENDENT_FINAL_APPROVAL_OK", flush=True)

        # 只有原经办人能消费确切的双图终审做只读准备；审核员不能借回执准备、单图接口不能代用。
        group_prepare_path = "/marketing/publication/channels/7/trade-cases/group-preparation"
        group_prepare = {**group_query, "decisionId": group_decision["decisionId"]}
        request("POST", group_prepare_path, group_prepare, rights, 403)
        request("POST", group_prepare_path, group_prepare, foreign, 403)
        request("POST", group_prepare_path, {**group_prepare, "expectedBindingVersion": 2}, owner, 409)
        request("POST", group_prepare_path, {**group_prepare, "target": {
            **group_prepare["target"], "groupHash": group_evidence["groupHash"]}}, owner, 403)
        request("POST", group_prepare_path, {**group_prepare, "bodyRightId": body_right["rightId"]}, owner, 400)
        prepared_group = request("POST", group_prepare_path, group_prepare, owner)
        assert set(prepared_group) == {"decisionId", "groupHash", "contentDigest", "orderedPreviewSha256",
                                       "status", "publishable"}
        assert prepared_group == {"decisionId": group_decision["decisionId"], "groupHash": group_confirmation["groupHash"],
            "contentDigest": shared["contentDigest"], "orderedPreviewSha256": shared["orderedPreviewSha256"],
            "status": "PREPARATION_VERIFIED", "publishable": False}
        assert request("POST", group_prepare_path, group_prepare, owner) == prepared_group
        request("POST", "/marketing/publication/channels/7/trade-cases/preparation", group_prepare, owner, 400)
        print("PACKAGED_CASE_GROUP_OWNER_PREPARATION_NO_ENQUEUE_OK", flush=True)

        def group_queue_expected(ack, command, body_digest, images):
            assert set(ack) == {"receiptId", "queueMessageKey", "status", "externalPublished"}
            assert ack["status"] == "ENQUEUED" and ack["externalPublished"] is False
            return {"ack": ack, "approvalId": command["decisionId"],
                    "groupRef": {**{k: command["target"][k] for k in (
                        "draftId", "revision", "groupId", "groupHash", "confirmationId")},
                        "contentDigest": body_digest},
                    "images": [{"position": i + 1, "assetId": item["imageUuid"], "version": item["imageVersion"],
                                "contentHash": item["imageHash"], "previewSha256": item["previewSha256"]}
                               for i, item in enumerate(images)]}

        group_enqueue = "/marketing/publication/channels/7/trade-cases/group-enqueue"
        group_send = {**group_prepare, "requestId": "owner-confirm-exact-double-image", "confirmFirstSend": True}
        if sys.argv[8] in ("--case-mq", "--actual-sale-mq"):
            request("POST", group_enqueue, group_prepare, owner, 400)
            request("POST", group_enqueue, {**group_send, "confirmFirstSend": "true"}, owner, 400)
            request("POST", group_enqueue, {**group_send, "confirmFirstSend": False}, owner, 400)
            request("POST", group_enqueue, {**group_send, "imageIds": []}, owner, 400)
            request("POST", group_enqueue, group_send, rights, 403)
            request("POST", group_enqueue, group_send, foreign, 403)
            request("POST", enqueue, group_send, owner, 400)
            if not replacement or replacement[0] == "2":
                group_ack = request("POST", group_enqueue, group_send, owner)
                assert request("POST", group_enqueue, group_send, owner) == group_ack
                request("POST", group_enqueue, {**group_send, "requestId": "cannot-use-new-key"}, owner, 409)
                group_queue = group_queue_expected(group_ack, group_send, shared["contentDigest"], selected_images)
                print("PACKAGED_CASE_GROUP_ENQUEUE_ACK", group_ack["queueMessageKey"], group_ack["receiptId"], flush=True)

        def enqueue_independent_loss_group():
            # 同两张原图反序用于另一逻辑稿，一次真实入队，各自签发用权。
            independent = request("POST", draft_path, {**draft_input, "requestId": "case-loss-list-independent"}, owner)
            assert independent["draftId"] not in {draft["draftId"], draft_id}
            base = draft_path + "/" + independent["draftId"]
            images = []
            for i, (asset, sha) in enumerate(((second_uuid, second_hash), (image_id, image_hash)), 1):
                ref, _ = nominate_and_preview(asset, sha, f"loss-independent-{i}", independent)
                images.append({k: ref[k] for k in ("candidateId", "previewSha256")} |
                              {"imageUuid": asset, "imageVersion": 1, "imageHash": sha})
            common = {"revision": independent["revision"], "contentDigest": independent["contentDigest"]}
            group = request("POST", base + "/image-group-evidence",
                            {**common, "images": images, "requestId": "loss-independent-freeze"}, owner)
            path = base + "/image-group-evidence/" + group["groupId"]
            common["groupHash"] = group["groupHash"]
            submitted = request("POST", path + "/review-submission",
                                {**common, "confirmSubmit": True, "requestId": "loss-independent-review"}, owner)
            common["submissionId"] = submitted["submissionId"]
            shown = [part["previewSha256"] for part in images]
            confirmed = request("POST", path + "/internal-confirmation", {**common, "previewSha256": shown,
                "humanReviewedDeidentification": True, "requestId": "loss-independent-confirm"}, owner)
            independent_target = {k: confirmed[k] for k in group_target}
            query = {**group_query, "target": independent_target}
            shared_copy = request("POST", handoffs_path,
                                  {**handoff_command, **query, "requestId": "loss-independent-share"}, owner)
            proof = request("POST", path + "/source-proof", {**group_source_command, "revision": common["revision"], "groupHash": common["groupHash"],
                "submissionId": common["submissionId"], "confirmationId": confirmed["confirmationId"], "requestId": "loss-independent-source"}, owner)
            inspect = request("POST", group_routes + "/inspect", query, rights)
            independent_rights = []
            for position, part_hash in enumerate(inspect["partHashes"]):
                command_part = {**group_commands[position], **query, "partHash": part_hash,
                                "requestId": f"loss-independent-right-{position}"}
                independent_rights.append(request("POST", group_parts, command_part, rights)["rightId"])
            request("POST", group_parts, {**group_commands[1], **query, "position": 2,
                "requestId": "loss-cross-group-position-not-a-substitute"}, rights, 403)
            decision = request("POST", handoffs_path + "/" + shared_copy["handoffId"] + "/final-decision",
                {**terminal_command, "requestId": "loss-independent-final", "groupHash": group["groupHash"],
                 "contentDigest": independent["contentDigest"], "orderedPreviewSha256": shown,
                 "sourceProofId": proof["proofId"], "bodyRightId": independent_rights[0],
                 "firstImageRightId": independent_rights[1], "secondImageRightId": independent_rights[2]}, rights)
            command = {**query, "decisionId": decision["decisionId"], "requestId": "loss-independent-send",
                       "confirmFirstSend": True}
            ack = request("POST", group_enqueue, command, owner)
            assert request("POST", group_enqueue, command, owner) == ack
            print("PACKAGED_CASE_GROUP_LOSS_SECOND_DRAFT_ACK", independent["draftId"], flush=True)
            return {"queue": group_queue_expected(ack, command, independent["contentDigest"], images),
                    "rights": [{"rightId": ident} for ident in independent_rights]}

        if group_loss_probe:
            assert group_queue and not replacement
            loss_path = f"/marketing/publication/channels/7/trade-cases/group-queue/{group_ack['queueMessageKey']}/image-right-losses"
            group_loss_second = enqueue_independent_loss_group()
            page_path = "/marketing/publication/group-queue-image-right-losses?accountId=7&limit=1"
            assert request("GET", page_path, token=owner) == {"items": [], "nextAfter": None}
            request("GET", page_path, token=rights, expected=403)
            request("GET", page_path, token=foreign, expected=403)
            request("GET", page_path.replace("accountId=7", "accountId=8"), token=owner, expected=403)
            original_loss_anchor = {"queueMessageKey": group_ack["queueMessageKey"], "receiptId": group_ack["receiptId"],
                "requesterUserId": 103, "accountId": 7, "bindingVersion": 1, "draftId": draft["draftId"],
                "revision": draft["revision"], "groupId": group_target["groupId"], "decisionId": group_decision["decisionId"],
                "queueStatus": "ENQUEUED", "externalStatus": "NOT_VERIFIED"}
            assert request("GET", loss_path, token=owner) == {**original_loss_anchor, "affectedImages": []}
            request("GET", loss_path, token=foreign, expected=403)
            request("GET", loss_path, token=rights, expected=403)
            request("GET", loss_path.replace("/7/", "/8/"), token=owner, expected=403)
            request("GET", loss_path.replace(group_ack["queueMessageKey"], group_ack["receiptId"]), token=owner, expected=404)

        group_revoke = group_parts + "/" + first_right["rightId"] + "/revoke"
        request("POST", group_revoke, {"expectedBindingVersion": 1, "confirmRevoke": False}, rights, 400)
        request("POST", group_revoke, {"expectedBindingVersion": 1, "confirmRevoke": True}, owner, 403)
        request("POST", group_revoke, {"expectedBindingVersion": 1, "confirmRevoke": True}, rights)
        assert request("POST", group_parts, group_commands[1], rights)["status"] == "RIGHT_REVOKED"
        request("POST", terminal_path, terminal_command, rights, 403)
        request("POST", group_prepare_path, group_prepare, owner, 403)
        if group_queue or replacement:
            request("POST", group_enqueue, group_send, owner, 403)
        assert request("POST", group_routes + "/inspect", group_query, rights)["coverage"] == {
            "body": True, "firstImage": False, "secondImage": True, "allRecorded": False, "publishable": False}
        group_rights = [{"rightId": right["rightId"], "partHash": command["partHash"],
                         "evidenceRef": command["evidenceRef"], "expires": expiry}
                        for right, command in zip((body_right, first_right, second_right), group_commands)]
        print("PACKAGED_CASE_GROUP_RIGHTS_SIGNED_MANAGEMENT_OK", flush=True)

        if group_loss_probe:
            loss = request("GET", loss_path, token=owner)
            assert len(loss["affectedImages"]) == 1
            image_loss = loss["affectedImages"][0]
            assert set(image_loss) == {"position", "imageUuid", "imageVersion", "originalRightId",
                                       "originalRightExpiresAt", "originalRightEndedAt", "lossReason", "coverageStatus"}
            assert image_loss["position"] == 1 and image_loss["originalRightId"] == first_right["rightId"]
            assert image_loss["imageUuid"] == selected_images[0]["imageUuid"] and image_loss["imageVersion"] == 1
            assert image_loss["lossReason"] == "REVOKED" and image_loss["coverageStatus"] == "NO_CURRENT_EXACT_RIGHT"
            assert int(datetime.fromisoformat(image_loss["originalRightExpiresAt"].replace("Z", "+00:00")).timestamp()) == expiry
            assert loss == {**original_loss_anchor, "affectedImages": [image_loss]}
            assert request("GET", loss_path, token=owner) == loss
            assert request("GET", page_path, token=owner) == {"items": [loss], "nextAfter": None}
            second_key = group_loss_second["queue"]["ack"]["queueMessageKey"]
            second_path = loss_path.replace(group_ack["queueMessageKey"], second_key)
            assert request("GET", second_path, token=owner)["affectedImages"] == []
            updated_part = {**group_commands[1], "requestId": "replacement-right-for-exact-same-queue-image",
                            "evidenceRef": "isolated-same-image-same-purpose-current-right"}
            substitute = request("POST", group_parts, updated_part, rights)
            assert substitute["status"] == "RIGHT_RECORDED" and substitute["rightId"] != first_right["rightId"]
            with_substitute = {**original_loss_anchor, "affectedImages": [
                {**image_loss, "coverageStatus": "ALTERNATE_RIGHT_RECHECK_REQUIRED"}]}
            assert request("GET", loss_path, token=owner) == with_substitute
            request("POST", group_enqueue, group_send, owner, 403)
            group_queue_loss = {"image": image_loss, "alternativeId": substitute["rightId"]}
            # 同稿两张都失权仍只占一条；另一稿只有独立撤回后才进入清单。
            for revoked_id in (second_right["rightId"], group_loss_second["rights"][2]["rightId"]):
                request("POST", group_parts + "/" + revoked_id + "/revoke",
                        {"expectedBindingVersion": 1, "confirmRevoke": True}, rights)
            original_both = request("GET", loss_path, token=owner)
            assert [part["position"] for part in original_both["affectedImages"]] == [1, 2]
            assert original_both["affectedImages"][0] == with_substitute["affectedImages"][0]
            assert original_both["affectedImages"][1]["originalRightId"] == second_right["rightId"]
            second_loss = request("GET", second_path, token=owner)
            assert len(second_loss["affectedImages"]) == 1
            reused_loss = second_loss["affectedImages"][0]
            assert reused_loss["position"] == 2 and reused_loss["imageUuid"] == image_loss["imageUuid"]
            assert reused_loss["originalRightId"] == group_loss_second["rights"][2]["rightId"]
            assert reused_loss["coverageStatus"] == "NO_CURRENT_EXACT_RIGHT"
            ordered_lost = sorted((original_both, second_loss), key=lambda item: item["queueMessageKey"])
            group_queue_loss_page = ordered_lost
            first_key, last_key = (item["queueMessageKey"] for item in ordered_lost)
            assert request("GET", page_path, token=owner) == {"items": ordered_lost[:1], "nextAfter": first_key}
            assert request("GET", page_path + "&after=" + first_key, token=owner) == {"items": ordered_lost[1:], "nextAfter": None}
            assert request("GET", page_path + "&after=" + last_key, token=owner) == {"items": [], "nextAfter": None}
            assert request("GET", page_path.replace("limit=1", "limit=2"), token=owner) == {"items": ordered_lost, "nextAfter": None}
            group_queue_loss["secondOriginalImage"] = original_both["affectedImages"][1]
            with_substitute = original_both
            print("PACKAGED_CASE_GROUP_QUEUE_LOSS_TWO_DRAFTS_PAGED_OK", flush=True)
            print("PACKAGED_CASE_GROUP_QUEUE_EXACT_IMAGE_LOSS_ONLY_OK", flush=True)


        old_finding = {**{k: v for k, v in internal_command.items() if k != "humanReviewedDeidentification"},
                       "requestId": "cannot-return-confirmed-group", "confirmReturn": True, "reason": "FACE_OR_CONTACT"}
        request("POST", internal_path.replace("/internal-confirmation", "/findings"), old_finding, owner, 409)
        # 原确认保持历史；另存一个明确的新修订，用独立图组验退回。
        correction = request("POST", draft_path, {**draft_input, "draftId": draft["draftId"],
            "requestId": "case-return-new-review-revision", "expectedRevision": draft["revision"]}, owner)
        assert correction["revision"] == 2
        if group_loss_probe:
            assert request("GET", loss_path, token=owner) == with_substitute
            assert request("GET", page_path.replace("limit=1", "limit=2"), token=owner)["items"] == ordered_lost
            print("PACKAGED_CASE_GROUP_QUEUE_LOSS_PRESERVES_ORIGINAL_RECEIPT_OK", flush=True)
        if group_submit_from_work:
            # 精确重放只能取原历史回执；换号不得让旧稿重新进入待审。
            assert request("POST", supervisor_submit_group, signed_group_command, owner) == accepted
            request("POST", supervisor_submit_group, {**signed_group_command, "requestId": "old-draft-new-submit"}, owner, 409)
            supervisor_group_pending([])
            print("PACKAGED_SUPERVISOR_EXPLICIT_GROUP_SUBMIT_HISTORY_ONLY_OK", flush=True)
        request("POST", group_prepare_path, group_prepare, owner, 403)
        if group_queue or replacement:
            request("POST", group_enqueue, group_send, owner, 403)
        request("GET", active_preview_path, token=rights, expected=403)
        request("GET", active_preview_path + "/images/2", token=rights, expected=403)
        request("POST", group_source_path, group_source_command, owner, 403)
        request("POST", group_routes + "/inspect", group_query, rights, 403)
        request("POST", group_parts, group_commands[0], rights, 403)
        picked = [nominate_and_preview(asset, sha, key, correction)[0] for asset, sha, key in (
            (image_id, image_hash, "returned-case-a"), (second_uuid, second_hash, "returned-case-b"))]
        ordered_return = [{**{k: ref[k] for k in ("candidateId", "previewSha256")}, "imageUuid": asset,
                           "imageVersion": 1, "imageHash": sha}
                          for ref, asset, sha in zip(picked, (image_id, second_uuid), (image_hash, second_hash))]
        return_group = request("POST", review_base + "/image-group-evidence", {
            "requestId": "return-specific-case-group", "revision": correction["revision"],
            "contentDigest": correction["contentDigest"], "images": ordered_return}, owner)
        return_base = review_base + "/image-group-evidence/" + return_group["groupId"]
        return_submission = request("POST", return_base + "/review-submission", {
            "requestId": "return-specific-group-submission", "revision": correction["revision"],
            "contentDigest": correction["contentDigest"], "groupHash": return_group["groupHash"], "confirmSubmit": True}, owner)
        return_hashes = [item["previewSha256"] for item in ordered_return]
        finding = {"requestId": "human-return-whole-group", "submissionId": return_submission["submissionId"],
                   "revision": return_submission["revision"], "contentDigest": return_submission["contentDigest"],
                   "groupHash": return_submission["groupHash"], "previewSha256": return_hashes,
                   "confirmReturn": True, "reason": "COMBINED_IDENTIFICATION_RISK"}
        findings_path = return_base + "/findings"
        request("POST", findings_path, {**finding, "confirmReturn": "true"}, owner, 400)
        request("POST", findings_path, {**finding, "previewSha256": list(reversed(return_hashes))}, owner, 409)
        if not group_decide_from_work:
            request("POST", findings_path, {**finding, "requestId": internal_command["requestId"]}, owner, 409)
        request("POST", findings_path, finding, foreign, 403)
        request("POST", findings_path, finding, rights, 403)
        if group_decide_from_work:
            return_command = {**{k: v for k, v in finding.items() if k != "confirmReturn"},
                              "groupId": return_group["groupId"], "draftId": correction["draftId"],
                              "decision": "REQUEST_CHANGES", "confirmDecision": True}
            return_task = [{"kind": "IMAGE_GROUP_DEIDENTIFICATION_REVIEW",
                            **{key: return_submission[key] for key in ("submissionId", "groupId", "groupHash")}}]
            assert supervisor_group_pending(return_task)["revision"] == correction["revision"]
            # 同一个原任务决定键不得改组、改稿或改动作。
            request("POST", decide_group, {**return_command, "requestId": confirmed_command["requestId"]}, owner, 409)
            no_reason = {k: v for k, v in return_command.items() if k != "reason"}
            request("POST", decide_group, no_reason, owner, 400)
            request("POST", decide_group, {**return_command, "groupHash": "0" * 64}, owner, 409)
            with ThreadPoolExecutor(max_workers=2) as pool:
                one = pool.submit(request, "POST", decide_group, return_command, owner)
                two = pool.submit(request, "POST", decide_group, return_command, owner)
                returned_result = one.result()
                assert returned_result == two.result()
            group_finding = request("GET", findings_path, token=owner)["receipt"]
            assert set(returned_result) == {"originalRunId", "state", "decisionId", "publishable", "draft", "group", "reason"}
            assert returned_result["decisionId"] == group_finding["findingId"]
            assert returned_result["reason"] == finding["reason"] and returned_result["publishable"] is False
            assert returned_result["state"] == group_finding["status"]
            request("POST", decide_group, {**return_command, "reason": "FACE_OR_CONTACT"}, owner, 409)
            request("POST", decide_group, {**no_reason, "decision": "CONFIRM_INTERNAL",
                "humanReviewedDeidentification": True}, owner, 409)
            supervisor_group_pending([])
            print("PACKAGED_SUPERVISOR_GROUP_RETURN_SAME_LEDGER_OK", flush=True)
        else:
            with ThreadPoolExecutor(max_workers=2) as pool:
                one = pool.submit(request, "POST", findings_path, finding, owner)
                two = pool.submit(request, "POST", findings_path, finding, owner)
                group_finding = one.result()
                assert group_finding == two.result()
        assert group_finding["status"] == "INTERNAL_DEIDENTIFICATION_CHANGES_REQUESTED"
        assert group_finding["previewSha256"] == return_hashes and group_finding["publishable"] is False
        assert request("GET", findings_path, token=owner)["receipt"] == group_finding
        request("POST", findings_path, {**finding, "reason": "FACE_OR_CONTACT"}, owner, 409)
        confirm_after_return = {**{k: v for k, v in finding.items() if k not in ("confirmReturn", "reason")},
                                "requestId": "cannot-confirm-returned-group", "humanReviewedDeidentification": True}
        request("POST", return_base + "/internal-confirmation", confirm_after_return, owner, 409)
        assert not request("GET", current_tasks, token=owner)
        after_return = request("POST", draft_path, {**draft_input, "draftId": draft["draftId"],
            "requestId": "save-new-revision-after-return", "expectedRevision": correction["revision"]}, owner)
        assert after_return["revision"] == 3
        history = request("GET", findings_path, token=owner)
        assert history["state"] == "HISTORICAL_INTERNAL_FINDING" and history["receipt"] == group_finding
        if group_decide_from_work:
            assert request("POST", decide_group, confirmed_command, owner) == confirmation_result
            assert request("POST", decide_group, return_command, owner) == returned_result
            request("POST", decide_group, {**return_command, "requestId": "cannot-decide-old-draft"}, owner, 409)
            print("PACKAGED_SUPERVISOR_GROUP_DECISION_HISTORY_ONLY_OK", flush=True)
        else:
            assert request("POST", findings_path, finding, owner) == group_finding
        assert not request("GET", current_tasks, token=owner)
        if group_pending:
            assert supervisor_group_pending([])["revision"] == after_return["revision"]
            print("PACKAGED_SUPERVISOR_GROUP_PENDING_HISTORICAL_SUPPRESSED_OK", flush=True)
        print("PACKAGED_CASE_GROUP_MANUAL_RETURN_RECEIPT_OK", flush=True)
        if replacement:
            replacement_mode, replacement_id, replacement_sha = replacement
            assert after_return["draftId"] == draft["draftId"] and after_return["basisRef"] == draft["basisRef"]
            assert after_return["title"] == draft["title"] and after_return["body"] == draft["body"]
            assert replacement_id not in (image_id, second_uuid) and replacement_sha not in (image_hash, second_hash)
            replacement_previews = [nominate_and_preview(asset, sha, "replacement-first-send-" + str(pos), after_return)
                                    for pos, (asset, sha) in enumerate(((image_id, image_hash), (replacement_id, replacement_sha)))]
            replacement_images = [{**{k: ref[k] for k in ("candidateId", "previewSha256")}, "imageUuid": asset,
                                   "imageVersion": 1, "imageHash": digest}
                                  for (ref, _), (asset, digest) in zip(replacement_previews,
                                      ((image_id, image_hash), (replacement_id, replacement_sha)))]
            assert replacement_images[0]["imageHash"] == selected_images[0]["imageHash"]
            assert replacement_images[1]["previewSha256"] != selected_images[1]["previewSha256"]
            replacement_group = request("POST", review_base + "/image-group-evidence", {
                "requestId": "freeze-one-image-replaced", "revision": after_return["revision"],
                "contentDigest": after_return["contentDigest"], "images": replacement_images}, owner)
            assert replacement_group["groupId"] != submitted_group["groupId"]
            assert replacement_group["groupHash"] != submitted_group["groupHash"]
            new_path = review_base + "/image-group-evidence/" + replacement_group["groupId"]
            new_submission = request("POST", new_path + "/review-submission", {
                "requestId": "submit-one-image-replaced", "revision": after_return["revision"],
                "contentDigest": after_return["contentDigest"], "groupHash": replacement_group["groupHash"],
                "confirmSubmit": True}, owner)
            new_hashes = [item["previewSha256"] for item in replacement_images]
            new_confirmation = {**internal_command, "requestId": "explicit-deidentification-for-replaced-image",
                "submissionId": new_submission["submissionId"], "revision": after_return["revision"],
                "groupHash": replacement_group["groupHash"], "contentDigest": after_return["contentDigest"],
                "previewSha256": new_hashes}
            request("POST", new_path + "/internal-confirmation", {
                **new_confirmation, "previewSha256": list(reversed(new_hashes))}, owner, 409)
            replacement_confirmation = request("POST", new_path + "/internal-confirmation", new_confirmation, owner)
            assert replacement_confirmation["status"] == "INTERNAL_DEIDENTIFICATION_CONFIRMED"
            new_target = {k: replacement_confirmation[k] for k in group_target}
            new_query = {**group_query, "target": new_target}
            request("POST", group_enqueue, {**group_send, "target": new_target}, owner, 403)
            # 换一张图后仍必须逐项重核正文和两张图；旧确认号的三条许可均不继承。
            new_view = request("POST", group_routes + "/inspect", new_query, rights)
            assert not any(new_view["coverage"].values())
            new_commands = [{**old, **new_query, "requestId": f"replacement-right-{pos}",
                             "partHash": new_view["partHashes"][pos],
                             "evidenceRef": f"isolated-replacement-verified-{pos}"}
                            for pos, old in enumerate(group_commands)]
            request("POST", group_parts, {**new_commands[2], "partHash": group_commands[2]["partHash"]}, rights, 403)
            recorded_new_rights = [request("POST", group_parts, cmd, rights) for cmd in new_commands]
            assert all(r["status"] == "RIGHT_RECORDED" for r in recorded_new_rights)
            new_ids = [r["rightId"] for r in recorded_new_rights]
            assert not set(new_ids).intersection(r["rightId"] for r in group_rights)
            fresh_handoff = request("POST", handoffs_path, {**handoff_command, **new_query,
                "requestId": "share-new-two-image-combination"}, owner)
            new_review = handoffs_path + "/" + fresh_handoff["handoffId"]
            visible = request("GET", new_review, token=rights)
            assert visible["orderedPreviewSha256"] == new_hashes
            for pos, source_hash in enumerate((image_hash, replacement_sha), 1):
                assert preview(new_review + "/images/" + str(pos), source_hash, token=rights) == (
                    replacement_previews[pos - 1][1], new_hashes[pos - 1])
            fresh_proof = request("POST", new_path + "/source-proof", {
                **{k: new_target[k] for k in ("revision", "groupHash", "submissionId", "confirmationId")},
                "requestId": "verify-transfer-for-replaced-combination", "confirmRefresh": True}, owner)
            assert fresh_proof["status"] == "LISTING_TRANSFER_VERIFIED"
            new_final_path = new_review + "/final-decision"
            new_final = {**terminal_command, "requestId": "approve-exact-replaced-combination",
                         "groupHash": new_target["groupHash"], "contentDigest": visible["contentDigest"],
                         "orderedPreviewSha256": new_hashes, "sourceProofId": fresh_proof["proofId"]}
            right_fields = ("bodyRightId", "firstImageRightId", "secondImageRightId")
            new_final.update(zip(right_fields, new_ids))
            for field in right_fields:
                request("POST", new_final_path, {**new_final, field: terminal_command[field]}, rights, 403)
            request("POST", new_final_path, {**new_final, "sourceProofId": final_source["proofId"]}, rights, 403)
            request("POST", new_final_path, {**new_final, "orderedPreviewSha256": list(reversed(new_hashes))}, rights, 409)
            fresh_decision = request("POST", new_final_path, new_final, rights)
            assert fresh_decision["status"] == "APPROVED_INTERNAL" and fresh_decision["decisionId"] != group_decision["decisionId"]
            new_prepare = {**new_query, "decisionId": fresh_decision["decisionId"]}
            assert request("POST", group_prepare_path, new_prepare, owner)["orderedPreviewSha256"] == new_hashes
            request("POST", group_enqueue, new_prepare, owner, 400)
            request("POST", group_enqueue, group_send, owner, 403)
            fresh_command = {**new_prepare, "requestId": "explicit-confirm-replaced-images", "confirmFirstSend": True}
            if replacement_mode == "1":
                assert group_queue is None
                new_ack = request("POST", group_enqueue, fresh_command, owner)
                group_queue = group_queue_expected(new_ack, fresh_command, visible["contentDigest"], replacement_images)
                assert request("POST", group_enqueue, fresh_command, owner) == new_ack
                request("POST", group_enqueue, {**fresh_command, "requestId": "cannot-replay-replacement-new-key"}, owner, 409)
                print("PACKAGED_CASE_GROUP_REPLACED_BEFORE_FIRST_SEND_ACK", flush=True)
            else:
                assert group_queue["ack"] == group_ack
                # 首发已留下回执，合法的新稿终审也不能再抢同一个逻辑稿的首发占用。
                assert request("POST", group_enqueue, fresh_command, owner, 409) == "REQUEST_ID_CONFLICT"
                print("PACKAGED_CASE_GROUP_REPLACED_AFTER_FIRST_SEND_BLOCKED", flush=True)
            group_replacement = {"mode": replacement_mode, "target": new_target, "final": fresh_decision["decisionId"],
                "sourceProof": fresh_proof["proofId"], "handoff": fresh_handoff["handoffId"], "images": replacement_images,
                "rights": [{"rightId": right["rightId"], "partHash": cmd["partHash"],
                            "evidenceRef": cmd["evidenceRef"], "expires": expiry}
                           for cmd, right in zip(new_commands, recorded_new_rights)]}
    else:
        packet_path, target = freeze(image_id, image_hash, "real-source-clean-case")
    shown_hash = target["previewSha256"]
    body_command = {"expectedBindingVersion": 1, "target": target, "requestId": "body-converted-real-source",
                    "evidenceRef": "isolated-synthetic-authorization", "expiresAtEpochSecond": expiry}
    request("POST", rights_path + "body", body_command, rights, 403)
    request("POST", packet_path + "/internal-confirmation",
            internal_confirmation("real-converted-deidentify", target), owner)
    request("POST", rights_path + "body", body_command, owner, 403)
    request("POST", rights_path + "body", body_command, reviewer, 403)
    wrong = {**body_command, "target": {**target, "previewSha256": "f" * 64}}
    request("POST", rights_path + "body", wrong, rights, 403)
    body = request("POST", rights_path + "body", body_command, rights)
    assert body["status"] == "RIGHT_RECORDED" and body["publishable"] is False
    assert request("POST", rights_path + "body", body_command, rights) == body
    if second_image:
        request("POST", rights_path + "image", {**body_command, "requestId": "cannot-authorize-other-photo",
                "target": {**target, "previewSha256": hashes[1]}}, rights, 403)
    image = request("POST", rights_path + "image", {**body_command, "requestId": "image-converted-real-source"}, rights)
    assert image["status"] == "RIGHT_RECORDED" and image["publishable"] is False
    final_command = {"expectedBindingVersion": 1, "target": target, "requestId": "final-converted-real-source",
                     "bodyRightId": body["rightId"], "imageRightId": image["rightId"], "confirmDeidentifiedCombination": True}
    if group_confirmation:
        # 即使持有另一个真实单图的权利编号，双图内部确认号也不能作为发布终审包。
        request("POST", rights_path + "final", {**final_command,
            "target": {"draftId": draft["draftId"], "packetId": group_confirmation["confirmationId"],
                       "revision": draft["revision"], "previewSha256": group_confirmation["groupHash"]},
            "requestId": "not-a-publishable-group"}, rights, 400)
    request("POST", rights_path + "final", final_command, owner, 403)
    final = request("POST", rights_path + "final", final_command, rights)
    assert final["status"] == "APPROVED_INTERNAL"
    assert request("POST", rights_path + "final", final_command, rights) == final
    print("PACKAGED_CONVERTED_CASE_RIGHTS_FINAL_OK", draft_id, target["packetId"], shown_hash, body["rightId"],
          image["rightId"], final["decisionId"], flush=True)

    receipt = None
    if sys.argv[8] in ("--case-mq", "--actual-sale-mq"):
        for blocked in [*rejected, *([unchanged] if unchanged else [])]:
            old_target = {key: blocked[key] for key in target}
            # 即使用真实终审号，退回的历史包也不能冒充通过复审的新包。
            request("POST", enqueue, {"expectedBindingVersion": 1, "target": old_target,
                     "requestId": f"denied-old-packet-{blocked['revision']}", "decisionId": final["decisionId"],
                     "confirmFirstSend": True}, owner, 403)
        command = {"expectedBindingVersion": 1, "target": target, "requestId": "case-real-owner-explicit-confirm",
                   "decisionId": final["decisionId"]}
        request("POST", enqueue, command, owner, 400)
        command["confirmFirstSend"] = True
        if rejected:
            request("POST", enqueue, {**command, "transferDocument": "合成原件字段，不应被接收"}, owner, 400)
        if second_image:
            request("POST", enqueue, {**command, "target": {**target, "previewSha256": hashes[1]}}, owner, 403)
            request("POST", enqueue, {**command, "images": ordered}, owner, 400)
        request("POST", enqueue, command, rights, 403)
        if same_house_broker.is_file():
            # 成交终审、无确认和错身份都不能出第二条消息；读出原在售消息后才确认。
            broker_before_case = subprocess.check_output(
                ["bash", same_house_broker, "--onsale", onsale_receipt], text=True)
            snapshot_lines = [line for line in broker_before_case.splitlines() if line.startswith("MQ_COLD_SNAPSHOT ")]
            assert len(snapshot_lines) == 1
            (onsale_receipt.parent / "onsale-before-case.log").write_text(snapshot_lines[0] + "\n")
        receipt = request("POST", enqueue, command, owner)
        assert receipt["status"] == "ENQUEUED" and receipt["externalPublished"] is False
        assert request("POST", enqueue, command, owner) == receipt
        request("POST", enqueue, {**command, "requestId": "case-do-not-enqueue-again"}, owner, 409)
        print("PACKAGED_CONVERTED_CASE_ENQUEUE_ACK", receipt["queueMessageKey"], receipt["receiptId"], flush=True)
        if group_loss_probe:
            # 旧单图的真实 MQ 回执不具有双图记录；另一稿不应受撤权影响。
            request("GET", loss_path.replace(group_ack["queueMessageKey"], receipt["queueMessageKey"]),
                    token=owner, expected=404)
    restore_pending = None
    if os.getenv("BK_SALE_ROLLBACK_RESTORE_MQ_PROBE") == "1":
        assert live_sale and not group_pending and not second_image and receipt is not None
        # 另一份独立私稿需要自己的冻结包和两项授权；切换前只备齐，不确认、不投递。
        freeze_command, shown = nominate_and_preview(image_id, image_hash, "rollback-mq", case_draft=draft)
        packets_path = draft_path + "/" + draft["draftId"] + "/image-review-packets"
        frozen = request("POST", packets_path, freeze_command, owner)
        fresh_path = packets_path + "/" + frozen["packetId"]
        fresh = {k: frozen[k] for k in ("draftId", "packetId", "revision", "previewSha256")}
        assert preview(fresh_path + "/preview", image_hash) == (shown, fresh["previewSha256"])
        request("POST", fresh_path + "/internal-confirmation", internal_confirmation("rollback-mq-deidentify", fresh), owner)
        fresh_rights = {}
        for part in ("body", "image"):
            rights_command = {**body_command, "target": fresh, "requestId": "rollback-mq-right-" + part}
            request("POST", rights_path + part, rights_command, owner, 403)
            right = request("POST", rights_path + part, rights_command, rights)
            assert right["status"] == "RIGHT_RECORDED" and right["publishable"] is False
            fresh_rights[part] = right["rightId"]
        fresh_final = request("POST", rights_path + "final", {**final_command,
            "target": fresh, "requestId": "rollback-mq-final", "bodyRightId": fresh_rights["body"],
            "imageRightId": fresh_rights["image"]}, rights)
        assert fresh_final["status"] == "APPROVED_INTERNAL"
        restore_pending = {**fresh, **fresh_rights, "decision": fresh_final["decisionId"],
                           "cleanImage": {"assetId": image_id, "version": 1, "contentHash": image_hash}}
        print("PACKAGED_ROLLBACK_MQ_SECOND_CASE_APPROVED_NO_CONFIRM", flush=True)
    pathlib.Path(sys.argv[7]).write_text(json.dumps({**target, "body": body["rightId"], "image": image["rightId"],
        "decision": final["decisionId"], "origin": origin["contentId"], "sameHouseOnSale": same_house_broker.is_file(),
        "originRevision": origin["revision"], "listingId": ident, "caseBasis": case["basisRef"],
        "tradeDigest": converted["contentDigest"], "rejected": rejected, "unchanged": unchanged,
        "cleanImage": {"assetId": image_id, "version": 1, "contentHash": image_hash}, "secondImage": second_image,
        "groupEvidence": group_evidence, "groupSubmission": group_submission, "groupConfirmation": group_confirmation,
        "groupFinding": group_finding, "groupRights": group_rights, "groupSourceProof": group_source_proof,
        "groupPreviewHandoffs": group_preview_handoffs, "groupFinalApproval": group_final_approval,
        "groupQueue": group_queue, "groupReplacement": group_replacement, "groupQueueLoss": group_queue_loss, "groupLossSecond": group_loss_second,
        "groupQueueLossPage": group_queue_loss_page, "privateImports": imported_images, "queueReceipt": receipt,
        "queueCommand": command if receipt is not None else None, "finalCommand": final_command,
        "restorePending": restore_pending}))

    if len(sys.argv) > 12:
        # 管理员撤权、伪造头拒绝和旧审核会话重放全部经过同一个真实 Gateway。
        admin = login("pilot-admin")
        before = request("GET", "/auth/me", token=rights)
        grants = "/auth/authorization/users/108/roles"
        request("PUT", grants, {"grants": []}, owner, 403, raw=True)
        request("PUT", grants, {"grants": []}, owner, 403, raw=True, extra_headers={
            "X-Actor-Id": "101", "X-Bkanent-Authz-Response": "synthetic-invalid-envelope",
            "X-Bkanent-Authz-Request-Binding": "synthetic-invalid-binding"})
        mutation = request("PUT", grants, {"grants": []}, admin, raw=True)
        assert mutation["eventId"]
        after = request("GET", "/auth/me", token=rights)
        assert after["permissionRevision"] > before["permissionRevision"]
        assert after["credentialEpoch"] == before["credentialEpoch"]
        request("POST", rights_path + "final", final_command, rights, 403)
        if group_rights:
            # 撤回当前有效的正文许可本可成功，同一旧登录在 Auth 撤权后必须立即被拦。
            request("POST", group_parts + "/" + body_right["rightId"] + "/revoke",
                    {"expectedBindingVersion": 1, "confirmRevoke": True}, rights, 403)
            print("PACKAGED_CASE_GROUP_RIGHTS_OLD_SESSION_REVOKE_DENIED", flush=True)
        pathlib.Path(sys.argv[12]).write_text(json.dumps({
            "eventId": mutation["eventId"], "permissionRevision": after["permissionRevision"],
            "credentialEpoch": after["credentialEpoch"]}))
        print("PACKAGED_NATIVE_AUTH_GATEWAY_REVOKED_EXISTING_SESSION_OK", flush=True)
        # 直测 Auth 上限，避免只测到外层 Gateway 或代理的拒绝。
        request("GET", "/auth/health", port=int(sys.argv[13]), expected=400, extra_headers={
            "X-Rehearsal-Header-Budget": "x" * (64 * 1024)})
        print("PACKAGED_NATIVE_AUTH_HEADER_BOUND_OK", flush=True)
