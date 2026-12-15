"""隔离验证在售手工草稿的退回和明确重提。"""
import hashlib
import json
import os
import subprocess
from pathlib import Path
import urllib.request


def verify(request, owner, foreign, sale, image_context=None):
    route = "/agent/supervisor/marketing-draft-runs/" + sale["runId"]
    commands = route + "/commands"
    approvals = "/agent/studio/v1/marketing-draft-approvals"
    session = {"sessionId": sale["sessionId"]}
    first = {key: sale[key] for key in ("contentId", "revision", "contentHash")}

    def send(command, token=owner, expected=200):
        return request("POST", commands, {**session, **command}, token, expected)

    def pending():
        return request("GET", approvals, token=owner)["items"]

    def read_approval(key, token=owner, expected=200):
        return request("GET", approvals + "/" + key, token=token, expected=expected)

    def choose(asset, draft):
        request("POST", "/marketing/draft-images/selections", {"draft": draft, "image": {
            "imageUuid": asset["assetId"], "version": asset["version"], "contentHash": asset["contentHash"]}}, owner)
        assert pending() == []

    def preview(draft, asset):
        path = (f"/marketing/draft-images/drafts/{draft['contentId']}/reviews/"
                f"{draft['revision']}/{draft['contentHash']}/images/{asset['assetId']}")
        req = urllib.request.Request(f"http://127.0.0.1:{gateway}{path}",
                                     headers={"Authorization": "Bearer " + owner})
        with opener.open(req, timeout=20) as response:
            png = response.read()
            assert response.headers.get_content_type() == "image/png" and png.startswith(b"\x89PNG\r\n\x1a\n")
        digest = hashlib.sha256(png).hexdigest()
        assert digest != asset["contentHash"]
        return digest

    if image_context:
        opener, gateway, files = image_context
        assets = []
        for name in ("image-ref", "second-image-ref"):
            image_id, image_hash = (files / name).read_text().split()
            assets.append({"assetId": image_id, "version": 1, "contentHash": image_hash})
        assert assets[0]["assetId"] != assets[1]["assetId"] and assets[0]["contentHash"] != assets[1]["contentHash"]

    current = request("GET", route, token=owner)
    assert current["status"] == "SAVED" and current["draft"]["ref"] == first and pending() == []
    first_submit = {"type": "SUBMIT", "requestId": "resubmit-first-review", "draft": first, "selectedAssets": []}
    if image_context:
        choose(assets[0], first)
        first_submit.update(type="SUBMIT_WITH_IMAGES", selectedAssets=[assets[0]])
    waiting = send(first_submit)
    assert waiting["status"] == "WAITING_HUMAN"
    old_id = waiting["approvalId"]
    assert send(first_submit) == waiting and [item["approvalId"] for item in pending()] == [old_id]
    old_detail = read_approval(old_id)
    first_review = old_detail["view"]["draft"]["ref"]
    assert first_review["contentId"] == first["contentId"]
    if image_context:
        assert first_review["revision"] == first["revision"] + 1
        assert old_detail["view"]["draft"]["assetRefs"] == [assets[0]]
        old_preview = preview(first_review, assets[0])
    else:
        assert first_review == first
    read_approval(old_id, foreign, (403, 404))

    reason = "补充合成房源的房型说明"
    original_return = {"type": "DECIDE", "requestId": "resubmit-original-return", "approvalId": old_id,
                       "subject": old_detail["subject"], "decision": "RETURN_FOR_CHANGES", "answers": {"reason": reason}}
    # 真实浏览器从已建待审开始；其请求号与之后冷读的两次决定逐笔对应。
    if image_context and os.getenv("BK_IMAGE_DRAFT_FRONTEND_DIST"):
        state = files / "browser-draft-actions.json"
        state.write_text(json.dumps({"oldRef": first_review, "assets": assets, "oldId": old_id, "reason": reason}))
        hook = Path(__file__).resolve().with_name("marketing-draft-return-browser.mjs")
        subprocess.run(["node", str(hook), str(gateway), str(files / "pass"),
                        str(files / "save-result.json"), str(state)], check=True, timeout=120)
        browser = json.loads(state.read_text())
        browser_commands = browser["commands"]
        assert [c["type"] for c in browser_commands] == ["DECIDE", "SAVE", "SUBMIT_WITH_IMAGES", "DECIDE"]
        returned = send(browser_commands[0])
        assert returned == browser["returned"]
        assert returned["failure"] == {"code": "DRAFT_RETURNED", "returnReason": reason}
        assert returned["draft"]["ref"] == first_review
        next_id = browser["pending"]["approvalId"]
        assert old_id != next_id
        approved = send(browser_commands[3])
        assert approved == browser["approved"]
        second_review = approved["draft"]["ref"]
        assert second_review["revision"] == first_review["revision"] + 2
        assert approved["draft"]["assetRefs"] == [assets[1]]
        assert browser["saved"]["draft"]["assetRefs"] == [] and "approvalId" not in browser["saved"]
        assert send(original_return, expected=409) == "DRAFT_APPROVAL_NOT_CURRENT"
        read_approval(old_id, expected=404)
        assert pending() == [] and request("GET", route, token=owner) == approved
        new_preview = browser["previewHash"]
        assert len(new_preview) == 64 and new_preview != assets[1]["contentHash"]
        assert old_preview != new_preview
        (files / "image-resubmit-proof.json").write_text(json.dumps(
            {"reviewOne": first_review, "reviewTwo": second_review, "assets": assets, "oldPreview": old_preview,
             "newPreview": new_preview, "reason": reason, "listing": sale["operation"]["listingRef"],
             "returnRequest": browser_commands[0]["requestId"], "approveRequest": browser_commands[3]["requestId"]}))
        print("PACKAGED_MANUAL_IMAGE_DRAFT_RETURN_AND_REPLACE_API_OK", flush=True)
        print("PACKAGED_MANUAL_DRAFT_RETURN_RESUBMIT_CURRENT_ONLY_OK", flush=True)
        return
    send({**original_return, "answers": {"reason": " "}}, expected=400)
    returned = send(original_return)
    assert returned["status"] == "FAILED" and returned["draft"]["ref"] == first_review
    assert returned["failure"] == {"code": "DRAFT_RETURNED", "returnReason": reason}
    assert pending() == []
    read_approval(old_id, expected=404)

    base = sale["operation"]
    edit = {"type": "SAVE", "requestId": "resubmit-edited-copy", "listingRef": base["listingRef"],
            "title": base["title"], "body": "补充合成四室户型的在售说明。", "expectedDraft": first_review}
    if image_context:
        # 明确清除已退回稿的旧选择；新选择和下一次送审是两个独立动作。
        edit["clearImages"] = True
    updated = send(edit)
    second = updated["draft"]["ref"]
    assert updated["status"] == "SAVED" and "failure" not in updated and "approvalId" not in updated
    assert second["contentId"] == first["contentId"] and second["revision"] == first_review["revision"] + 1
    assert second["contentHash"] != first["contentHash"]
    assert send(edit) == updated and pending() == []
    send({**first_submit, "requestId": "resubmit-stale-version"}, expected=409)

    next_submit = {**first_submit, "requestId": "resubmit-current-version", "draft": second}
    if image_context:
        assert updated["draft"]["assetRefs"] == []
        choose(assets[1], second)
        next_submit["selectedAssets"] = [assets[1]]
    new_wait = send(next_submit)
    next_id = new_wait["approvalId"]
    assert new_wait["status"] == "WAITING_HUMAN" and next_id != old_id
    assert send(next_submit) == new_wait
    assert [item["approvalId"] for item in pending()] == [next_id]
    next_detail = read_approval(next_id)
    second_review = next_detail["view"]["draft"]["ref"]
    if image_context:
        assert second_review["contentId"] == first["contentId"] and second_review["revision"] == second["revision"] + 1
        assert next_detail["view"]["draft"]["assetRefs"] == [assets[1]]
        new_preview = preview(second_review, assets[1])
        assert old_preview != new_preview
    else:
        assert second_review == second
    assert next_detail["subject"] != old_detail["subject"]

    # 旧号仅能回读原退回；用新请求号点击旧审核也不能改变新待办。
    old_submit = send(first_submit)
    assert old_submit["status"] == "FAILED" and old_submit["failure"]["code"] == "DRAFT_APPROVAL_NOT_CURRENT"
    assert "approvalId" not in old_submit and old_submit["draft"]["ref"] == first_review
    assert send(original_return) == returned
    send({**original_return, "requestId": "resubmit-late-old-button"}, expected=409)
    read_approval(old_id, expected=404)
    assert read_approval(next_id) == next_detail
    approve = {"type": "DECIDE", "requestId": "resubmit-current-approve", "approvalId": next_id,
               "subject": next_detail["subject"], "decision": "APPROVE", "answers": {}}
    approved = send(approve)
    assert approved["status"] == "APPROVED" and approved["draft"]["ref"] == second_review
    assert send(approve) == approved and pending() == []
    assert request("GET", route, token=owner) == approved
    assert send(original_return) == returned
    if image_context:
        (files / "image-resubmit-proof.json").write_text(json.dumps(
            {"reviewOne": first_review, "reviewTwo": second_review, "assets": assets,
             "oldPreview": old_preview, "newPreview": new_preview, "reason": reason, "listing": base["listingRef"]}))
        print("PACKAGED_MANUAL_IMAGE_DRAFT_RETURN_AND_REPLACE_API_OK", flush=True)
    print("PACKAGED_MANUAL_DRAFT_RETURN_RESUBMIT_CURRENT_ONLY_OK", flush=True)
