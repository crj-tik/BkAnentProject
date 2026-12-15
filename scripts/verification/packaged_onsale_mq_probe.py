"""经真实网关验一套合成在售房的图文终审与首版 MQ；不操作外部平台。"""
import hashlib
import json
import os
import subprocess
import pathlib
import urllib.request


def prepare(request, opener, gateway, owner, foreign, rights, sale, files):
    session = sale["sessionId"]
    draft_run = "/agent/supervisor/marketing-draft-runs/" + sale["runId"] + "/commands"
    ref = {k: sale[k] for k in ("contentId", "revision", "contentHash")}
    image_id, image_hash = (files / "image-ref").read_text().split()
    asset = {"assetId": image_id, "version": 1, "contentHash": image_hash}
    selection = {"draft": ref, "image": {"imageUuid": image_id, "version": 1, "contentHash": image_hash}}
    request("POST", "/marketing/draft-images/selections", selection, owner)
    wait = request("POST", draft_run, {"sessionId": session, "requestId": "onsale-submit-one-image",
                   "type": "SUBMIT_WITH_IMAGES", "draft": ref, "selectedAssets": [asset]}, owner)
    assert wait["status"] == "WAITING_HUMAN", (wait["status"], wait.get("failure"))
    approvals = "/agent/studio/v1/marketing-draft-approvals"
    shown = request("GET", approvals + "/" + wait["approvalId"], token=owner)
    # 列表与详情确指原待办；批准后可读的历史来自决定台账，不应继续显示为待办。
    assert shown["runId"] == sale["runId"] and shown["sessionId"] == session
    assert any(item["approvalId"] == wait["approvalId"] for item in request("GET", approvals, token=owner)["items"])
    assert shown["view"]["draft"] == wait["draft"] and wait["draft"]["assetRefs"] == [asset]
    revision = wait["draft"]["ref"]
    assert revision["contentId"] == ref["contentId"] and revision["revision"] == ref["revision"] + 1
    image_route = (f"/marketing/draft-images/drafts/{revision['contentId']}/reviews/"
                   f"{revision['revision']}/{revision['contentHash']}/images/{image_id}")
    with opener.open(urllib.request.Request(f"http://127.0.0.1:{gateway}{image_route}",
                     headers={"Authorization": "Bearer " + owner}), timeout=8) as image:
        png = image.read()
        assert image.headers.get_content_type() == "image/png" and png.startswith(b"\x89PNG\r\n\x1a\n")
    preview = hashlib.sha256(png).hexdigest()
    assert preview != image_hash, "必须从实际已标示的审核预览取摘要，不能复用未经审核的原图"
    approved = request("POST", draft_run, {"sessionId": session, "requestId": "onsale-review-approve",
                       "type": "DECIDE", "approvalId": shown["approvalId"], "subject": shown["subject"],
                       "decision": "APPROVE", "answers": {}}, owner)
    assert approved["status"] == "APPROVED", (approved["status"], approved.get("failure"))
    assert approved["draft"] == wait["draft"]
    request("GET", approvals + "/" + wait["approvalId"], token=owner, expected=404)
    assert all(item["approvalId"] != wait["approvalId"] for item in request("GET", approvals, token=owner)["items"])
    print("PACKAGED_ONSALE_APPROVED_LABELED_DRAFT_OK", flush=True)

    # 由隔离专项审核员登记已审批确切稿和图，不从图发布记录推定营销用权。
    right_path = "/marketing/publication/channels/7/rights"
    right = {"expectedBindingVersion": 1, "evidenceRef": "isolated-onsale-image-right", "use": {
        "contentId": revision["contentId"], "contentRevision": revision["revision"], "contentHash": revision["contentHash"],
        "imageUuid": image_id, "imageVersion": 1, "imageHash": image_hash, "purpose": "SALES_PROMOTION"}}
    request("POST", right_path, right, owner, 403)
    right_id = request("POST", right_path, right, rights)["rightId"]
    assert right_id
    route = "/agent/supervisor/marketing-publication-runs/packaged-direct-onsale"
    command = {"type": "PREPARE", "sessionId": session, "requestId": "onsale-prepare-exact",
               "platform": "XIAOHONGSHU", "approvedDraft": revision}
    request("POST", route + "/commands", command, foreign, 403)
    wrong = {"contentId": revision["contentId"], "revision": revision["revision"],
             "contentHash": "f" * 64 if revision["contentHash"] != "f" * 64 else "a" * 64}
    rejected = request("POST", route + "-wrong/commands", {**command, "approvedDraft": wrong}, owner)
    assert rejected["status"] == "FAILED" and rejected["failureCode"] == "CONTENT_NOT_APPROVED", rejected.get("failureCode")
    plan = request("POST", route + "/commands", command, owner)
    assert plan["status"] == "WAITING_CONFIRMATION", (plan["status"], plan.get("failureCode"))
    assert plan["plan"]["approvedDraft"]["draft"]["ref"] == revision
    assert plan["plan"]["approvedDraft"]["draft"]["assetRefs"] == [asset]
    print("PACKAGED_ONSALE_PREPARED_WAITING_CONFIRMATION", flush=True)
    (files / "onsale-prepared.json").write_text(json.dumps({
        "route": route, "session": session, "plan": plan["plan"], "approval": plan["approval"], "preview": preview, "rightId": right_id,
        "draftTask": {"waiting": wait, "decided": approved, "subject": shown["subject"]}
    }), encoding="utf-8")


def confirm(request, owner, foreign, files, revoker=None, gateway=None):
    frozen = json.loads((files / "onsale-prepared.json").read_text())
    route, plan, approval = (frozen[k] for k in ("route", "plan", "approval"))
    command = {"type": "PUBLISH", "sessionId": frozen["session"], "requestId": "onsale-explicit-publish",
               "approvalId": approval["approvalId"], "subject": approval["subject"]}
    request("POST", route + "/commands", command, foreign, 403)
    if revoker is not None:
        # 单独权利人撤销当前计划所用的许可；原经办没有撤销权，也不能用旧计划继续投递。
        revoke = f"/marketing/publication/channels/7/rights/{frozen['rightId']}/revoke"
        request("POST", revoke, token=owner, expected=403)
        request("POST", revoke, token=revoker)
        denied = request("POST", route + "/commands", command, owner)
        assert (denied["status"], denied.get("failureCode")) == ("FAILED", "PERMISSION_DENIED"), (
            denied["status"], denied.get("failureCode"))
        assert "receipt" not in denied and "queueMessageKey" not in denied and denied["plan"] == plan
        assert request("POST", route + "/commands", command, owner) == denied
        request("POST", route + "/commands", {**command, "requestId": "onsale-revoked-do-not-send"}, owner, 409)
        assert request("GET", route, token=owner) == denied
        original = request("GET", "/agent/supervisor/marketing-draft-runs/packaged-original-sale", token=owner)
        assert original["status"] == "APPROVED" and original["draft"] == plan["approvedDraft"]["draft"]
        print("PACKAGED_ONSALE_REVOKED_PLAN_DURABLE_DENIAL_OK", flush=True)
        return
    frontend = os.getenv("BK_ONSALE_FRONTEND_DIR")
    if frontend:
        # 前端首版路径只确认一次；未知结果不使用后端探针替它重发。
        assert gateway is not None and os.getenv("BK_ONSALE_MQ_PROBE") == "1"
        probe = pathlib.Path(__file__).with_name("frontend-onsale-mq-probe.mjs").resolve()
        client = subprocess.run([os.getenv("NODE_BIN", "node"), str(probe), str(gateway), frontend],
            input=json.dumps({"token": owner, "plan": plan, "route": route, "command": command}), text=True,
            check=True, stdout=subprocess.PIPE, timeout=100)
        result = json.loads(client.stdout)
    else:
        result = request("POST", route + "/commands", command, owner)
    assert result["status"] == "ENQUEUED", (result["status"], result.get("failureCode"))
    receipt = result["receipt"]
    assert receipt["queueMessageKey"] == receipt["attemptId"] and receipt["receiptId"]
    assert not receipt.get("externalPublishId") and not receipt.get("externalId")
    if not frontend:
        assert request("POST", route + "/commands", command, owner)["receipt"] == receipt
        request("POST", route + "/commands", {**command, "requestId": "onsale-do-not-send-again"}, owner, 409)
    assert request("GET", route, token=owner)["receipt"] == receipt
    (files / "onsale-receipt.json").write_text(json.dumps({
        "receipt": receipt, "plan": plan, "preview": frozen["preview"],
        "taskEvidence": {"draft": frozen["draftTask"], "planApproval": approval}
    }), encoding="utf-8")
    print("FRONTEND_ONSALE_EXPLICIT_QUEUE_CONFIRM_OK" if frontend else "PACKAGED_ONSALE_ACK_AND_REPLAY_OK", flush=True)
