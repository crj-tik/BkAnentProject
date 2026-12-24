"""真实签名与同库双进程回执。仅本地模型替身生成合成句。"""
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import datetime as dt
import json
import sys
import time
import urllib.error
import urllib.request

_, phase, directory, port, other = sys.argv
w = Path(directory)
assert w.is_dir() and all(x.isdecimal() and 1024 < int(x) < 65536 for x in (port, other))
state = w / "interview52-witness.json"
count = w / "interview52-model-count"
release = w / "interview52-release"


class Model(BaseHTTPRequestHandler):
    def log_message(self, *_): pass

    def do_GET(self):
        self.send_response(200 if self.path == "/fixture-ready" else 404)
        self.end_headers()

    def do_POST(self):
        assert self.path.endswith("/chat/completions")
        if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
            raw = bytearray()
            while True:
                n = int(self.rfile.readline(64).strip().split(b";",1)[0],16)
                if n == 0: break
                assert len(raw)+n <= 200000
                raw.extend(self.rfile.read(n))
                assert self.rfile.read(2) == b"\r\n"
        else:
            size = int(self.headers["Content-Length"])
            assert 0 < size <= 200000
            raw = self.rfile.read(size)
        assert json.loads(raw)["stream"] is True
        assert "Bearer " not in raw.decode() and "x-ticket" not in raw.decode().lower()
        with count.open("a") as f:
            f.write("authorized-synthetic-turn\n")
        end = time.monotonic() + 8
        while not release.exists():
            assert time.monotonic() < end
            time.sleep(.04)
        message = {"id":"interview52-local","object":"chat.completion.chunk","created":int(time.time()),
                   "model":"interview52-local","choices":[{"index":0,
                     "delta":{"role":"assistant","content":"你当时怎么核对这条具体记录？"},"finish_reason":None}]}
        stop = dict(message, choices=[{"index":0,"delta":{},"finish_reason":"stop"}])
        self.send_response(200)
        self.send_header("Content-Type","text/event-stream")
        self.end_headers()
        for item in (message, stop):
            self.wfile.write(("data: "+json.dumps(item,ensure_ascii=False)+"\n\n").encode())
        self.wfile.write(b"data: [DONE]\n\n")


if phase=="model":
    ThreadingHTTPServer(("127.0.0.1",int(port)),Model).serve_forever()
    sys.exit(0)


def http(path, token=None, body=None, ticket=None, *, use=port, method=None, status=200, failure=None, sse=False):
    assert path.startswith("/") and not path.startswith("//")
    headers={"Content-Type":"application/json"}
    if token: headers["Authorization"]="Bearer "+token
    if ticket: headers["x-ticket"]=ticket
    if sse: headers["Accept"]="text/event-stream"
    req=urllib.request.Request("http://127.0.0.1:"+use+path,
        None if body is None else json.dumps(body,ensure_ascii=False).encode(), headers=headers, method=method)
    try:
        with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req,timeout=22) as reply:
            code,raw,response_headers=reply.status,reply.read(),reply.headers
    except urllib.error.HTTPError as denied:
        code,raw,response_headers=denied.code,denied.read(),denied.headers
    assert code==status, (phase, code,status)
    if sse:
        assert response_headers.get_content_type()=="text/event-stream"
        return raw.decode()
    envelope=json.loads(raw)
    if failure:
        assert envelope["success"] is False and envelope["code"]==failure, (phase,envelope["code"],failure)
        return
    assert envelope["success"] is True, (phase,envelope["code"])
    return envelope["data"],response_headers


def login(role):
    data,_=http("/auth/login",body={"username":"review73-"+role,"password":(w/"review73-pass").read_text().strip()})
    return data["accessToken"],data["userId"]


owner,_=login("manager")
respondent,respondent_id=login("reader")
outsider,_=login("foreign")


def get(path,token,ticket=None,**kw):
    return http(path,token,ticket=ticket,**kw)[0]


def post(path,token,body,ticket=None):
    return http(path,token,body,ticket,method="POST")[0]


def claim(sid,token,purpose,use=port):
    credential,h=http(f"/interviews/{sid}/credentials",token,{"purpose":purpose},use=use)
    assert "no-store" in h["Cache-Control"] and credential["purpose"]==purpose and credential["headerName"]=="X-Ticket"
    assert len(credential["credential"])==43 and dt.datetime.fromisoformat(credential["expiresAt"])
    return credential


def session(*,start=True,activate=True):
    opened=post("/interviews",owner,{"scene":"SECOND_HAND_PARTY","respondentRole":"OWNER",
         "objective":"隔离验收合成访谈","caseStatus":"active","respondentUserId":respondent_id})
    sid=opened["sessionId"]
    assert "credential" not in opened and "ticket" not in opened
    http(f"/interviews/{sid}/credentials",respondent,{"purpose":"RESPOND"},status=403,failure="PERMISSION_DENIED")
    post(f"/interviews/{sid}/participants/respond/confirm",respondent,{})
    manage=claim(sid,owner,"MANAGE")["credential"]
    if start:
        questions=post(f"/interviews/{sid}/questions",owner,{"questions":[
             {"content":"上一次登记时你先做了什么？","core":True},
             {"content":"后来你怎样核实结果？","core":True}]},manage)
        assert len(questions["questionIds"])==2
        post(f"/interviews/{sid}/questions/confirm",owner,{"questionIds":questions["questionIds"]},manage)
        if activate:
            assert post(f"/interviews/{sid}/start",owner,{},manage)["status"]=="IN_PROGRESS"
    return sid,manage


def submit(sid,key,body,ticket,use=port):
    return http(f"/interviews/{sid}/turns",respondent,{"content":body,"idempotencyKey":key},ticket,
                use=use,method="POST",sse=True)


def receipt(sid,key,ticket,use=port):
    return get(f"/interviews/{sid}/replies/{key}",respondent,ticket,use=use)


if phase=="agent-privacy-seed":
    sid,_=session(activate=False)
    state.write_text(json.dumps({"agentSid":sid},ensure_ascii=False))
    print("UVPC84_NATIVE_REAL_CONFIRMED_OWN_INTERVIEW_BEFORE_AGENT_OK")
    sys.exit(0)

if phase=="browser-seed":
    # 复用真实开台、本人接受、按用途签发的既有合成流程，不写入凭据原文或直接插业务行。
    sid,_=session()
    assert sid in {x["sessionId"] for x in get("/interviews",respondent)}
    assert sid not in {x["sessionId"] for x in get("/interviews",outsider)}
    http(f"/interviews/{sid}/credentials",outsider,{"purpose":"READ"},status=403,failure="PERMISSION_DENIED")
    http(f"/interviews/{sid}/credentials",owner,{"purpose":"RESPOND"},status=403,failure="PERMISSION_DENIED")
    state.write_text(json.dumps({"browserSid":sid},ensure_ascii=False))
    print("UVPC83_NATIVE_AUTHORIZED_REAL_PARTICIPANT_AND_OUTSIDER_DENIAL_OK")
    sys.exit(0)

if phase=="old":
    sid,_=session()
    send=claim(sid,respondent,"RESPOND")["credential"]
    read=claim(sid,respondent,"READ")["credential"]
    submit(sid,"studio52-old-wait","我当时想说然后",send)
    assert "[CLOSED]" in submit(sid,"studio52-old-close","谢谢，再见",send)
    old=receipt(sid,"studio52-old-close",read)
    assert old["closed"] is True and old["reply"] and "status" not in old
    state.write_text(json.dumps({"oldSid":sid,"old":old},ensure_ascii=False))
    print("STUDIO52_NATIVE_GENUINE_LEGACY_BINARY_ORIGINAL_SIGNED_READ_OK")
    sys.exit(0)


witness=json.loads(state.read_text())
if phase=="warm":
    sid,manage=session()
    failed_sid,_=session(start=False)
    r1=claim(sid,respondent,"READ")
    r2=claim(sid,respondent,"READ",other)
    send_credential=claim(sid,respondent,"RESPOND")
    send=send_credential["credential"]
    assert r1["credential"]!=r2["credential"] and r1["credentialId"]!=r2["credentialId"]
    assert sid in {x["sessionId"] for x in get("/interviews",owner)}
    assert sid in {x["sessionId"] for x in get("/interviews",respondent)}
    assert sid not in {x["sessionId"] for x in get("/interviews",outsider)}
    http(f"/interviews/{sid}/credentials",outsider,{"purpose":"READ"},status=403,failure="PERMISSION_DENIED")
    http(f"/interviews/{sid}/credentials",owner,{"purpose":"RESPOND"},status=403,failure="PERMISSION_DENIED")
    http(f"/interviews/{sid}",respondent,ticket=send,failure="INTERVIEW_INVALID_CREDENTIAL")
    http(f"/interviews/{failed_sid}",respondent,ticket=r1["credential"],failure="INTERVIEW_INVALID_CREDENTIAL")
    assert get(f"/interviews/{sid}",respondent,r1["credential"],use=other)["sessionId"]==sid
    assert "INTERVIEW_INVALID_CREDENTIAL" in submit(sid,"not-authorized","不得保存",r1["credential"])
    assert get(f"/interviews/{sid}/credentials/{r1['credentialId']}",respondent,method="DELETE")["revoked"]
    http(f"/interviews/{sid}",respondent,ticket=r1["credential"],failure="INTERVIEW_INVALID_CREDENTIAL")
    read=r2["credential"]
    old_read=claim(witness["oldSid"],respondent,"READ")["credential"]
    upgraded_close={"reqId": "studio52-old-close", "reply": witness["old"]["reply"],
                    "closed": True, "status": "COMPLETED"}
    upgraded_wait={"reqId": "studio52-old-wait", "reply": "", "closed": None,
                   "status": "OUTCOME_UNKNOWN", "errorCode": "INTERVIEW_TURN_OUTCOME_UNKNOWN"}
    assert receipt(witness["oldSid"],"studio52-old-close",old_read)==upgraded_close
    assert receipt(witness["oldSid"],"studio52-old-wait",old_read,other)==upgraded_wait
    old_send=claim(witness["oldSid"],respondent,"RESPOND",other)["credential"]
    for key, body in (("studio52-old-close","谢谢，再见"),("studio52-old-wait","我当时想说然后")):
        denied=submit(witness["oldSid"],key,body,old_send,other)
        assert "INTERVIEW_TURN_LEGACY_READ_ONLY" in denied and "[CLOSED]" not in denied
        assert witness["old"]["reply"] not in denied
    assert not count.exists()
    http(f"/interviews/{witness['oldSid']}/replies/STUDIO52-old-close",respondent,ticket=old_read,
         failure="INTERVIEW_REPLY_NOT_FOUND")
    witness.update(upgradedClose=upgraded_close,upgradedWait=upgraded_wait)
    print("STUDIO52_NATIVE_MIGRATED_HISTORY_CANONICAL_GET_ONLY_EXACT_REPLY_UNKNOWN_AND_NO_EXECUTION_OK")
    assert "INTERVIEW_TURN_FAILED" in submit(failed_sid,"studio52-failed","未开台不得写入",
        claim(failed_sid,respondent,"RESPOND")["credential"])
    failed_read=claim(failed_sid,respondent,"READ")["credential"]
    failed=receipt(failed_sid,"studio52-failed",failed_read,other)
    assert failed["status"]=="FAILED" and failed["reply"]==""
    answer="我把实际记录分为两个批次并逐条核对。"
    with ThreadPoolExecutor(max_workers=1) as pool:
        fut=pool.submit(submit,sid,"studio52-model",answer,send)
        end=time.monotonic()+12
        try:
            while not count.exists():
                assert not fut.done() and time.monotonic()<end, "未见真实模型调用"
                time.sleep(.03)
            assert receipt(sid,"studio52-model",read,other)["status"]=="PROCESSING"
            assert "INTERVIEW_TURN_PROCESSING" in submit(sid,"studio52-model",answer,send,other)
            assert "INTERVIEW_TURN_REQUEST_CONFLICT" in submit(sid,"studio52-model","同键不同正文",send,other)
            # 在另一个真实节点撤销原执行票。不取消或重跑原事务，只禁止失效流再次暴露正文。
            assert get(f"/interviews/{sid}/credentials/{send_credential['credentialId']}",respondent,
                       method="DELETE", use=other)["revoked"]
        finally:
            release.touch()
        lost=fut.result(timeout=22)
        assert "INTERVIEW_INVALID_CREDENTIAL" in lost and "你当时怎么核对这条具体记录？" not in lost
    results={}
    results["studio52-model"]=receipt(sid,"studio52-model",read,other)
    assert results["studio52-model"]["status"]=="COMPLETED"
    assert results["studio52-model"]["reply"]=="你当时怎么核对这条具体记录？"
    send=claim(sid,respondent,"RESPOND",other)["credential"]
    print("STUDIO52_NATIVE_REVOKED_ACTIVE_STREAM_NO_PRIVATE_BODY_OR_RESEND_ORIGINAL_READ_OK")
    submit(sid,"studio52-wait","我当时想说然后",send,other)
    results["studio52-wait"]=receipt(sid,"studio52-wait",read)
    assert results["studio52-wait"]["status"]=="WAIT" and results["studio52-wait"]["reply"]==""
    post(f"/interviews/{sid}/director-commands",owner,{"command":"PINNED_QUESTION","pinnedQuestion":"你保留了哪些记录？"},manage)
    assert "你保留了哪些记录？" in submit(sid,"studio52-pinned","下面是第二段。",send)
    results["studio52-pinned"]=receipt(sid,"studio52-pinned",read,other)
    assert results["studio52-pinned"]["status"]=="COMPLETED" and results["studio52-pinned"]["reply"]=="你保留了哪些记录？"
    assert "[CLOSED]" in submit(sid,"studio52-close","谢谢，再见",send)
    results["studio52-close"]=receipt(sid,"studio52-close",read,other)
    assert results["studio52-close"]["status"]=="COMPLETED" and results["studio52-close"]["closed"] is True
    witness.update(sid=sid,failedSid=failed_sid,failed=failed,new=results)
    state.write_text(json.dumps(witness,ensure_ascii=False))
    print("STUDIO52_NATIVE_TWO_LIVE_INSTANCES_PROCESSING_EXACT_WAIT_PINNED_FAILED_AND_CLOSED_OK")
elif phase=="cold":
    sid=witness["sid"]
    read=claim(sid,respondent,"READ",other)["credential"]
    for key,original in witness["new"].items():
        assert receipt(sid,key,read)==receipt(sid,key,read,other)==original
    failed_read=claim(witness["failedSid"],respondent,"READ",other)["credential"]
    assert receipt(witness["failedSid"],"studio52-failed",failed_read)==witness["failed"]
    old_read=claim(witness["oldSid"],respondent,"READ",other)["credential"]
    assert receipt(witness["oldSid"],"studio52-old-close",old_read)==witness["upgradedClose"]
    assert receipt(witness["oldSid"],"studio52-old-wait",old_read,other)==witness["upgradedWait"]
    http(f"/interviews/{sid}/replies/studio52-unknown",respondent,ticket=read,use=other,failure="INTERVIEW_REPLY_NOT_FOUND")
    print("STUDIO52_NATIVE_COLD_FRESH_AUTH_TICKETS_AND_EXACT_NEW_OLD_READ_ONLY_OK")
else:
    raise SystemExit(64)
