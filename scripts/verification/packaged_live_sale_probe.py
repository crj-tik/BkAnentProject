"""验证真实 SAVE，从已获权威业务事实的同房源开始。"""
import json
import pathlib

def save(request, owner, foreign, listing_ref, result_file):
    route = "/agent/supervisor/marketing-draft-runs/packaged-original-sale"
    command = {"type":"SAVE", "sessionId":"sale-save-isolated-session", "requestId":"actual-first-save",
               "listingRef":listing_ref, "title":"测试在售稿", "body":"仅用于隔离测试的在售稿，不涉及客户资料。"}
    out = request("POST", route + "/commands", command, owner)
    print("AGENT_SAVE_STATUS", out.get("status"), out.get("errorCode"), out.get("failure"), flush=True)
    assert out["status"] == "SAVED"
    ref = out["draft"]["ref"]
    assert ref["contentId"].startswith("mwd-") and ref["revision"] == 1 and len(ref["contentHash"]) == 64
    assert request("POST", route + "/commands", command, owner)["draft"]["ref"] == ref
    assert request("GET", route, token=owner)["draft"]["ref"] == ref
    request("GET", route, token=foreign, expected=404)
    request("POST", route + "/commands", {**command, "body":"同号不得替换文案"}, owner, 409)
    pathlib.Path(result_file).write_text(json.dumps({**ref,"listingId":listing_ref["sourceId"],
        "runId":"packaged-original-sale","sessionId":command["sessionId"],"operation":command}))
    print("PACKAGED_REAL_AGENT_SAVE_OK", listing_ref["sourceId"], ref["contentId"], ref["revision"], ref["contentHash"], flush=True)
    return ref
