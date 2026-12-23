"""本轮合成资料全部经实际 Gateway；旧 Campaign 回执明确 SIMULATED、从不派发。"""
from pathlib import Path
import json
import runpy
import sys
import uuid
from urllib import request, error

script_dir = Path(__file__).parent
_, port, work, mode, marketing_port = sys.argv
w = Path(work)
assert (w / "promotion76-isolated").is_file() and all(
    x.isdecimal() and 1024 < int(x) < 65536 for x in (port, marketing_port))
argv = sys.argv[:]
try:
    sys.argv = [argv[0], port, "promotion76-" + mode, str(w / "pass")]
    fixture = runpy.run_path(str(script_dir / "packaged-signing-draft-day-store-probe.py"))
finally:
    sys.argv = argv
call, login = fixture["call"], fixture["login"]
owner, peer = login("pilot-promotion76-owner"), login("pilot-promotion76-peer")
state = w / "promotion76-state.json"
workflows = "/agent/supervisor/workflows"

def run(key, tool, arguments, actor, claimed=None, status=200):
    data = {"sessionId": key + "-session", "requestId": key, "traceId": key,
            "allowMcp": True, "userMessage": "PROMOTION76 " + json.dumps([tool, arguments], ensure_ascii=False)}
    if claimed is not None:
        data["userId"] = claimed
    return call(workflows, data, actor, expected=status)

def completed(key, tool, arguments, actor=owner, answer="promotion76-observed"):
    checked = run(key, tool, arguments, actor)
    assert checked["status"] == "COMPLETED" and checked["taskId"] == key, (key, checked["status"])
    assert checked["finalAnswer"] == answer, key
    return checked

def legacy_mcp_without_delegation():
    opener = request.build_opener(request.ProxyHandler({}))
    open_json = request.Request("http://127.0.0.1:" + marketing_port + "/mcp",
        json.dumps({"jsonrpc": "2.0", "id": "promotion76-no-lease", "method": "tools/call",
                    "params": {"name": "getMarketingCampaignReceipt", "arguments": {"receiptId": "none"}}}).encode(),
        {"Content-Type": "application/json", "Accept": "application/json, text/event-stream"}, method="POST")
    try:
        with opener.open(open_json, timeout=8):
            raise AssertionError("service without a user delegation must not invoke a private MCP tool")
    except error.HTTPError as denial:
        assert denial.code == 401, denial.code

if mode == "cold":
    warm = json.loads(state.read_text())
    receipt = warm["receipt"]
    route = "/promotions/receipts/" + receipt["receiptId"]
    assert call(route, token=owner) == receipt
    call(route, token=peer, expected=403)
    if warm["textOnly"]:
        rows = call("/marketing/contents?listingId=" + str(warm["listingId"]), token=owner)
        assert sum(row["copywriting"] == "PROMOTION_76_TEXT_ONLY" and row["status"] == "DRAFT"
                   and row["auditStatus"] == "DRAFT" and row["assetUrls"] == [] and row["title"] == "PROMOTION_76_TEXT_ONLY"
                   for row in rows) == 1
    # 重启后也只用原回执；不重复草稿创建，不触碰投递状态。
    completed("promotion76-mcp-receipt-cold", "getMarketingCampaignReceipt", {"receiptId": receipt["receiptId"]})
    print("PROMOTION76_NATIVE_COLD_ORIGINAL_RECEIPT_AND_ROLE_REVOKED_STILL_EFFECTIVE_OK", flush=True)
    sys.exit(0)

assert mode == "warm"
assert not state.exists()
legacy_mcp_without_delegation()
admin, reviewer = login("pilot-admin"), login("pilot-review")
verified_admin = call("/auth/me", token=admin)
assert verified_admin["businessAdmin"] is True and "PLATFORM_ADMIN" in verified_admin["roles"]
assert call("/auth/me", token=owner)["businessAdmin"] is False
call("/auth/authorization/roles", token=owner, expected=403)
profile = call("/customers", {"profileType": "OWNER", "name": "推广隔离合成房主",
                              "mobile": "00000000763"}, owner)
listing = call("/listings", {"ownerCustomerId": profile["id"], "requestId": "promotion76-listing",
     "title": "推广隔离房源", "address": "合成地址", "communityName": "合成小区",
     "districtCode": "440106", "layout": "2室", "area": 80, "totalPrice": 100}, owner)
lid = int(listing["id"])
path = f"/listings/{lid}/listing-applications"
opened = call(path, {"requestId": "promotion76-submit", "expectedVersion": int(listing["version"])}, owner)
approved = call(path + "/" + opened["applicationId"] + "/review", {
    "requestId": "promotion76-listing-approve", "expectedSubmittedVersion": int(listing["version"]),
    "decision": "APPROVE"}, reviewer)
assert approved["listingStatus"] == "ON_SALE"
draft = call("/marketing/contents", {"listingId": lid, "platform": "DOUYIN", "title": "推广历史隔离",
    "contentType": "TEXT", "copywriting": "隔离合成历史文案"}, owner)
content = int(draft["id"])
prepare = "/promotions/publish"
body = {"contentId": content, "brandAssetIds": [],
        "targets": [{"platform": "DOUYIN", "accountId": 9876, "arguments": {}}]}
assert call(prepare, body, expected=401)["code"] == "AUTHENTICATION_REQUIRED"
assert call(prepare, {"listingId": lid, "platforms": ["DOUYIN"]}, owner,
            expected=410)["code"] == "LEGACY_CONTRACT_UNSUPPORTED"
assert call(prepare, body, owner, expected=409)["code"] == "CONTENT_NOT_APPROVED"
assert call(prepare, body, peer, expected=403)["code"] == "PERMISSION_DENIED"
call(f"/marketing/campaigns/contents/{content}/review", {"auditStatus": "APPROVED"}, owner)
prepared = call(prepare, body, owner)
assert prepared["dataMode"] == "SIMULATED" and prepared["status"] == "PREPARED"
confirm = "/promotions/" + prepared["planId"] + "/confirm"
command = {"requestId": "promotion76-simulated-original", "expectedPlanVersion": prepared["planVersion"],
           "expectedSnapshotHash": prepared["snapshotHash"]}
call(confirm, command, peer, expected=403)
receipt = call(confirm, command, owner)
assert receipt["planId"] == prepared["planId"] and receipt["status"] == "ACCEPTED"
assert receipt["dataMode"] == "SIMULATED" and len(receipt["attempts"]) == 1
assert call(confirm, command, owner) == receipt
receipt_uri = "/promotions/receipts/" + receipt["receiptId"]
assert call(receipt_uri, token=owner) == receipt
call(receipt_uri, token=peer, expected=403)
print("PROMOTION76_NATIVE_SIGNED_ALIAS_OWNER_APPROVAL_EXACT_REPLAY_AND_RETIRED_DTO_OK", flush=True)

legacy = {"listingId": lid, "platforms": ["DOUYIN"], "prompt": "不应进入模型的旧请求"}
assert call("/agent/marketing/drafts", legacy, owner, expected=401)["code"] == "AUTHENTICATION_REQUIRED"
assert call("/agent/publish-preview", legacy, owner, expected=409)["code"] == "PUBLICATION_COMMAND_REQUIRED"
receipt_args = {"receiptId": receipt["receiptId"]}
run("promotion76-forged", "getMarketingCampaignReceipt", receipt_args, owner, claimed="231", status=403)
completed("promotion76-mcp-receipt-warm", "getMarketingCampaignReceipt", receipt_args)
text_only = (w / "promotion76-text-only").is_file()
draft_args = {"listingId": lid, "platforms": "douyin", "copywriting": "PROMOTION_76_TEXT_ONLY"}
if text_only:
    completed("promotion76-mcp-draft", "createMarketingContentDraft", draft_args)
    rows = call("/marketing/contents?listingId=" + str(lid), token=owner)
    assert sum(row["copywriting"] == draft_args["copywriting"] and row["status"] == "DRAFT"
               and row["auditStatus"] == "DRAFT" and row["assetUrls"] == [] and row["title"] == "PROMOTION_76_TEXT_ONLY"
               for row in rows) == 1
    assert all(row["copywriting"] != draft_args["copywriting"]
               for row in call("/marketing/contents?listingId=" + str(lid), token=peer))
    print("PROMOTION76_NATIVE_SUPERVISOR_MCP_TEXT_DRAFT_ORIGINAL_OWNER_ONLY_OK", flush=True)

definition = {"code": "PROMO76_OWNER", "name": "推广隔离经办员", "active": True, "assignable": True,
              "permissionCodes": ["marketing.content.read.own", "marketing.campaign.read"]}
role = "/auth/authorization/roles/230"
call(role, {**definition, "permissionCodes": ["marketing.campaign.promotion76-not-registered"]},
     admin, method="PUT", expected=400)
changed = call(role, definition, admin, method="PUT")
assert changed["targetId"] == 230 and changed["eventId"]
assert call(receipt_uri, token=owner) == receipt
call(confirm, command, owner, expected=403)
completed("promotion76-mcp-after-revoke", "createMarketingContentDraft", draft_args,
          answer="promotion76-capability-unavailable")
state.write_text(json.dumps({"receipt": receipt, "listingId": lid, "textOnly": text_only}, ensure_ascii=False))
print("PROMOTION76_NATIVE_REAL_SUPERVISOR_MCP_RECEIPT_NO_USER_DELEGATION_DENIED_AND_LIVE_ROLE_REVOCATION_OK",
      flush=True)
