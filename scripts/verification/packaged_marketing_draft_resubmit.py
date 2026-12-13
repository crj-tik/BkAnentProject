"""隔离验证在售纯文案的手工保存、退回、修订和明确重提。"""
def verify(request, owner, foreign, sale):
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

    current = request("GET", route, token=owner)
    assert current["status"] == "SAVED" and current["draft"]["ref"] == first and pending() == []
    first_submit = {"type": "SUBMIT", "requestId": "resubmit-first-review", "draft": first, "selectedAssets": []}
    waiting = send(first_submit)
    assert waiting["status"] == "WAITING_HUMAN"
    old_id = waiting["approvalId"]
    assert send(first_submit) == waiting and [item["approvalId"] for item in pending()] == [old_id]
    old_detail = read_approval(old_id)
    assert old_detail["view"]["draft"]["ref"] == first
    read_approval(old_id, foreign, (403, 404))

    reason = "补充合成房源的房型说明"
    original_return = {"type": "DECIDE", "requestId": "resubmit-original-return", "approvalId": old_id,
                       "subject": old_detail["subject"], "decision": "RETURN_FOR_CHANGES", "answers": {"reason": reason}}
    send({**original_return, "answers": {"reason": " "}}, expected=400)
    returned = send(original_return)
    assert returned["status"] == "FAILED" and returned["draft"]["ref"] == first
    assert returned["failure"] == {"code": "DRAFT_RETURNED", "returnReason": reason}
    assert pending() == []
    read_approval(old_id, expected=404)

    base = sale["operation"]
    edit = {"type": "SAVE", "requestId": "resubmit-edited-copy", "listingRef": base["listingRef"],
            "title": base["title"], "body": "补充合成四室户型的在售说明。", "expectedDraft": first}
    updated = send(edit)
    second = updated["draft"]["ref"]
    assert updated["status"] == "SAVED" and "failure" not in updated and "approvalId" not in updated
    assert second["contentId"] == first["contentId"] and second["revision"] == first["revision"] + 1
    assert second["contentHash"] != first["contentHash"]
    assert send(edit) == updated and pending() == []
    send({**first_submit, "requestId": "resubmit-stale-version"}, expected=409)

    next_submit = {**first_submit, "requestId": "resubmit-current-version", "draft": second}
    new_wait = send(next_submit)
    next_id = new_wait["approvalId"]
    assert new_wait["status"] == "WAITING_HUMAN" and next_id != old_id
    assert send(next_submit) == new_wait
    assert [item["approvalId"] for item in pending()] == [next_id]
    next_detail = read_approval(next_id)
    assert next_detail["view"]["draft"]["ref"] == second
    assert next_detail["subject"] != old_detail["subject"]

    # 旧号仅能回读原退回；用新请求号点击旧审核也不能改变新待办。
    old_submit = send(first_submit)
    assert old_submit["status"] == "FAILED" and old_submit["failure"]["code"] == "DRAFT_APPROVAL_NOT_CURRENT"
    assert "approvalId" not in old_submit and old_submit["draft"]["ref"] == first
    assert send(original_return) == returned
    send({**original_return, "requestId": "resubmit-late-old-button"}, expected=409)
    read_approval(old_id, expected=404)
    assert read_approval(next_id) == next_detail
    approve = {"type": "DECIDE", "requestId": "resubmit-current-approve", "approvalId": next_id,
               "subject": next_detail["subject"], "decision": "APPROVE", "answers": {}}
    approved = send(approve)
    assert approved["status"] == "APPROVED" and approved["draft"]["ref"] == second
    assert send(approve) == approved and pending() == []
    assert request("GET", route, token=owner) == approved
    assert send(original_return) == returned
    print("PACKAGED_MANUAL_DRAFT_RETURN_RESUBMIT_CURRENT_ONLY_OK", flush=True)
