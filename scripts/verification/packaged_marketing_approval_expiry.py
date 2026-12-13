"""在隔离 Agent 的已有业务时钟上验证真网关的原待办过期边界。"""
from datetime import datetime, timedelta


def verify(request, owner, foreign, login, sale, folder):
    approvals = "/agent/studio/v1/marketing-draft-approvals"
    runs = "/agent/supervisor/marketing-draft-runs/"
    route = runs + sale["runId"]
    session = {"sessionId": sale["sessionId"]}
    first = {key: sale[key] for key in ("contentId", "revision", "contentHash")}

    def send(path, command, token=owner, expected=200):
        return request("POST", path + "/commands", command, token=token, expected=expected)

    submit = {**session, "type": "SUBMIT", "requestId": "expiring-original-submit", "draft": first, "selectedAssets": []}
    waiting = send(route, submit)
    assert waiting["status"] == "WAITING_HUMAN"
    approval = waiting["approvalId"]
    detail_path = approvals + "/" + approval
    detail = request("GET", detail_path, token=owner)
    assert detail["view"]["draft"] == waiting["draft"]
    request("GET", detail_path, token=foreign, expected=(403, 404))

    other = runs + "packaged-approval-expiry-control"
    other_session = {"sessionId": "isolated-expiry-control"}
    saved = send(other, {**other_session, "type": "SAVE", "requestId": "expiry-control-save",
                        "listingRef": sale["operation"]["listingRef"], "title": "独立有效待办",
                        "body": "仅用于隔离审批验收。"})
    assert saved["status"] == "SAVED"
    control = send(other, {**other_session, "type": "SUBMIT", "requestId": "expiry-control-submit",
                           "draft": saved["draft"]["ref"], "selectedAssets": []})
    assert control["status"] == "WAITING_HUMAN" and control["approvalId"] != approval
    control_path = approvals + "/" + control["approvalId"]
    control_detail = request("GET", control_path, token=owner)
    assert datetime.fromisoformat(detail["expiresAt"]) < datetime.fromisoformat(control_detail["expiresAt"])
    assert {item["approvalId"] for item in request("GET", approvals, token=owner)["items"]} == {approval, control["approvalId"]}
    assert send(route, submit) == waiting

    choose_old = {**session, "type": "DECIDE", "requestId": "expired-decision",
                  "approvalId": approval, "subject": detail["subject"], "decision": "APPROVE", "answers": {}}
    # 只在隔离进程的业务时钟跨到原截止时间；不改截止字段、授权或签名墙钟。
    clock_file = folder / "draft-approval-clock"
    def set_clock(value):
        temporary = clock_file.with_suffix(".next")
        temporary.write_text(value, encoding="ascii")
        temporary.replace(clock_file)

    deadline = datetime.fromisoformat(detail["expiresAt"])
    set_clock((deadline - timedelta(milliseconds=1)).isoformat())
    assert request("GET", detail_path, token=owner) == detail
    set_clock(detail["expiresAt"])
    for token in (owner, login("pilot-agent")):
        expired = request("GET", route, token=token)
        assert expired["status"] == "APPROVAL_EXPIRED" and expired["draft"] == waiting["draft"]
        assert "approvalId" not in expired
        request("GET", detail_path, token=token, expected=404)
        assert [item["approvalId"] for item in request("GET", approvals, token=token)["items"]] == [control["approvalId"]]
        assert request("GET", control_path, token=token) == control_detail
        assert send(route, choose_old, token, 409) == "DRAFT_APPROVAL_NOT_CURRENT"
        expired_replay = send(route, submit, token)
        assert expired_replay["status"] == "APPROVAL_EXPIRED" and expired_replay["draft"] == waiting["draft"]
        assert "approvalId" not in expired_replay
        assert send(route, {**session, "type": "RECOVER", "requestId": submit["requestId"]}, token) == expired_replay
        assert send(route, {**session, "type": "RECOVER", "requestId": choose_old["requestId"]}, token, 409) == "DRAFT_NOT_IN_FLIGHT"
    print("PACKAGED_DRAFT_EXACT_EXPIRY_GATEWAY_CONTROL_UNCHANGED_OK", flush=True)
