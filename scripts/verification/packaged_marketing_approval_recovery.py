"""仅用隔离合成经纪人验证本人待办、丢响应和实际 Auth 权限更新。"""
import json
import urllib.request


def verify(request, opener, gateway, owner, foreign, login, run, sale, folder):
    approvals = "/agent/studio/v1/marketing-draft-approvals"
    runs = "/agent/supervisor/marketing-draft-runs/"
    route = runs + run
    session = sale["sessionId"]
    ref = {key: sale[key] for key in ("contentId", "revision", "contentHash")}

    def post(path, session_id, request_id, kind, token=owner, expected=200, **payload):
        return request("POST", path + "/commands", {"sessionId": session_id, "requestId": request_id,
                       "type": kind, **payload}, token, expected)

    wait = post(route, session, "pilot-approval-submit", "SUBMIT", draft=ref, selectedAssets=[])
    assert wait["status"] == "WAITING_HUMAN" and "receipt" not in wait
    approval = wait["approvalId"]
    detail_path = approvals + "/" + approval
    detail = request("GET", detail_path, token=owner)
    assert detail["view"]["draft"] == wait["draft"]
    pending, = request("GET", approvals, token=owner)["items"]
    assert pending["approvalId"] == approval
    request("GET", detail_path, token=foreign, expected=(403, 404))

    decide = {"sessionId": session, "requestId": "pilot-approval-decision", "type": "DECIDE",
              "approvalId": approval, "subject": detail["subject"], "decision": "APPROVE", "answers": {}}
    wire = json.dumps(decide).encode()
    command_path = route + "/commands"
    # 请求真正到达 Gateway；客户端在收到响应头后断开，不读取决定回包。
    first = urllib.request.Request(f"http://127.0.0.1:{gateway}{command_path}", data=wire, method="POST",
            headers={"Authorization": "Bearer " + owner, "Content-Type": "application/json"})
    with opener.open(first, timeout=15) as dropped:
        assert dropped.status == 200
    recovered = post(route, session, decide["requestId"], "RECOVER")
    assert recovered["status"] == "APPROVED" and recovered["draft"] == wait["draft"]
    assert request("POST", command_path, decide, owner) == recovered
    assert request("GET", approvals, token=owner)["items"] == []

    # 第二份本人真待办用于区分已办结历史和仍待决定的私有稿。
    second_run, second_session = "packaged-approval-revoke-control", "isolated-approval-control"
    second_route = runs + second_run
    second = post(second_route, second_session, "approval-control-save", "SAVE", listingRef=sale["operation"]["listingRef"],
                  title="隔离审批对照稿", body="仅用于待办访问联验，不含客户资料。")
    assert second["status"] == "SAVED"
    second_wait = post(second_route, second_session, "approval-control-submit", "SUBMIT", draft=second["draft"]["ref"], selectedAssets=[])
    assert second_wait["status"] == "WAITING_HUMAN"
    second_detail_path = approvals + "/" + second_wait["approvalId"]
    second_detail = request("GET", second_detail_path, token=owner)
    assert second_detail["view"]["draft"] == second_wait["draft"]

    admin = login("pilot-admin")
    management = "/auth/authorization"
    # 只撤合成经纪角色的审核权限，保留本人草稿与房源读取权限以验证拒绝不是账号失效。
    role, = [role for role in request("GET", management + "/roles", token=admin, raw=True) if role["id"] == 13]
    fields = ("code", "name", "description", "active", "assignable", "permissionCodes", "roleType")
    baseline = {key: role[key] for key in fields}
    dropped_permission = "marketing.draft.review.own"
    assert {dropped_permission, "marketing.draft.write.own"} <= set(baseline["permissionCodes"])
    before = request("GET", "/auth/me", token=owner)
    change = request("PUT", management + "/roles/13", {**baseline, "permissionCodes": [
        item for item in baseline["permissionCodes"] if item != dropped_permission]}, admin, raw=True)
    assert change["eventId"]
    after = request("GET", "/auth/me", token=owner)
    assert after["permissionRevision"] > before["permissionRevision"] and after["credentialEpoch"] == before["credentialEpoch"]

    def blocked(method, path, payload, token):
        assert request(method, path, payload, token, (403,), status_code=True)[0] == 403

    for actor in (owner, login("pilot-agent")):
        # 现权可读本人草稿，但不得读取审核详情或按旧决定号恢复审核。
        assert request("GET", second_route, token=actor)["status"] == "WAITING_HUMAN"
        blocked("GET", approvals, None, actor)
        blocked("GET", second_detail_path, None, actor)
        blocked("POST", command_path, {"sessionId": session, "requestId": decide["requestId"], "type": "RECOVER"}, actor)
        blocked("POST", command_path, decide, actor)
        blocked("POST", second_route + "/commands", {**decide, "sessionId": second_session,
            "requestId": "approval-control-denied", "approvalId": second_wait["approvalId"],
            "subject": second_detail["subject"]}, actor)
    (folder / "approval-recovery.json").write_text(json.dumps({"approvedRun": run,
            "approvedContent": ref["contentId"], "waitingRun": second_run,
            "waitingContent": second["draft"]["ref"]["contentId"]}), encoding="utf-8")
    print("PACKAGED_DRAFT_APPROVAL_RECOVERED_AND_REVOKED_AT_GATEWAY_OK", flush=True)
