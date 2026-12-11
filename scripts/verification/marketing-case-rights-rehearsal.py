"""仅对本次新启动的回环服务运行合成用权验收。"""
import json
import pathlib
import sys
import time
import urllib.error
import urllib.request

gateway, marketing = (int(p) for p in sys.argv[1:3])
password = pathlib.Path(sys.argv[3]).read_text().strip()
target = json.loads(pathlib.Path(sys.argv[4]).read_text())
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def call(method, path, body=None, token=None, port=gateway):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    data = None if body is None else json.dumps(body).encode()
    request = urllib.request.Request(f"http://127.0.0.1:{port}{path}", data=data, headers=headers, method=method)
    try:
        with opener.open(request, timeout=8) as response:
            return response.status, json.load(response)
    except urllib.error.HTTPError as error:
        return error.code, json.load(error)


def login(username):
    http, result = call("POST", "/auth/login", {"username": username, "password": password})
    assert http == 200 and result.get("success") is True, (http, result.get("code"))
    return result["data"]["accessToken"]


def path(action, account=7):
    return f"/marketing/publication/channels/{account}/rights/trade-case-{action}"


def reject(label, wanted, args, **kwargs):
    http, result = call(*args, **kwargs)
    assert http == wanted and result.get("success") in (None, False), (label, http, result.get("code"))
    print(label, http, result.get("code"), flush=True)


def approve(label, action, command, token, expected):
    http, result = call("POST", path(action), command, token)
    assert http == 200 and result.get("success") is True, (label, http, result.get("code"))
    data = result["data"]
    assert data["status"] == expected, (label, data.get("status"))
    print(label, data["status"], flush=True)
    return data


reviewer, agent, other, admin = (login(name) for name in ["pilot-review", "pilot-agent", "pilot-other", "pilot-admin"])
command = {"expectedBindingVersion": 1, "target": target, "requestId": "case-body-real-auth",
           "evidenceRef": "isolated-synthetic-evidence", "expiresAtEpochSecond": int(time.time()) + 900}
reject("直接调用缺网关签名", 401, ("POST", path("body"), command, reviewer), port=marketing)
reject("有 Auth 审核权但无账号分派", 403, ("POST", path("body", 8), command, reviewer))
reject("有账号分派但无 Auth 审核权", 403, ("POST", path("body"), command, agent))
reject("有角色与分派但部门不符", 403, ("POST", path("body"), command, other))
wrong = {**command, "target": {**target, "previewSha256": "f" * 64}}
reject("有角色与分派但非确切冻结包", 403, ("POST", path("body"), wrong, reviewer))
body = approve("正文许可", "body", command, reviewer, "RIGHT_RECORDED")
assert body["publishable"] is False
assert approve("原请求重放", "body", command, reviewer, "RIGHT_RECORDED") == body
image = approve("图片许可", "image", {**command, "requestId": "case-image-real-auth"}, reviewer, "RIGHT_RECORDED")
assert image["publishable"] is False
final_command = {k: command[k] for k in ["expectedBindingVersion", "target"]}
final_command.update(requestId="case-final-real-auth", bodyRightId=body["rightId"], imageRightId=image["rightId"],
                     confirmDeidentifiedCombination=True)
final = approve("独立终审", "final", final_command, reviewer, "APPROVED_INTERNAL")
receipt = None
if sys.argv[6] == "--case-mq":
    enqueue = "/marketing/publication/channels/7/trade-cases/enqueue"
    confirmation = {k: command[k] for k in ["expectedBindingVersion", "target"]}
    confirmation.update(decisionId=final["decisionId"], requestId="real-auth-confirm-original")
    reject("未明确确认不可入队", 400, ("POST", enqueue, confirmation, agent))
    confirmation["confirmFirstSend"] = True
    reject("审核员不得以本人运营权限入队", 403, ("POST", enqueue, confirmation, reviewer))
    http, ack = call("POST", enqueue, confirmation, agent)
    assert http == 200 and ack.get("success") is True, (http, ack.get("code"), ack.get("data", {}).get("status"))
    receipt = ack["data"]
    assert receipt["status"] == "ENQUEUED" and receipt["externalPublished"] is False
    assert receipt["queueMessageKey"] and receipt["receiptId"]
    assert call("POST", enqueue, confirmation, agent) == (200, ack)
    reject("换请求号不得重新入队", 409,
           ("POST", enqueue, {**confirmation, "requestId": "real-auth-confirm-new"}, agent))
    print("原经办人确认", receipt["status"], flush=True)
http, status = call("PUT", "/auth/authorization/users/102/roles", {"grants": []}, admin)
assert http == 200, (http, status.get("code"))
reject("撤掉专项后原会话不能新登记", 403,
       ("POST", path("body"), {**command, "requestId": "case-body-after-revoke"}, reviewer))
pathlib.Path(sys.argv[5]).write_text(json.dumps({
    "draftId": target["draftId"], "packetId": target["packetId"], "previewSha256": target["previewSha256"],
    "revision": target["revision"], "body": body["rightId"], "image": image["rightId"], "decision": final["decisionId"],
    "queueReceipt": receipt,
}))
