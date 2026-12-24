"""真实签名与同库双进程回执。仅本地模型替身生成合成句。"""
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import datetime as dt
import json
import os
import sys
import time
import urllib.error
import urllib.request

_, phase, directory, port, other = sys.argv
current_projection = os.environ.get("BK_UVPC_TICKET_SCOPE_NATIVE")=="1" or os.environ.get("BK_UVPC116_NATIVE")=="1"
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


def http(path, token=None, body=None, ticket=None, *, use=port, method=None, status=200, failure=None, sse=False, request_timeout=22, classify_control=False):
    assert path.startswith("/") and not path.startswith("//")
    headers={"Content-Type":"application/json"}
    if token: headers["Authorization"]="Bearer "+token
    if ticket: headers["x-ticket"]=ticket
    if sse: headers["Accept"]="text/event-stream"
    req=urllib.request.Request("http://127.0.0.1:"+use+path,
        None if body is None else json.dumps(body,ensure_ascii=False).encode(), headers=headers, method=method)
    try:
        with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req,timeout=request_timeout) as reply:
            code,raw,response_headers=reply.status,reply.read(),reply.headers
    except urllib.error.HTTPError as denied:
        code,raw,response_headers=denied.code,denied.read(),denied.headers
    assert code==status, (phase, code,status)
    if sse:
        assert response_headers.get_content_type()=="text/event-stream"
        return raw.decode()
    envelope=json.loads(raw)
    # 仅本轮两条已存在的角色管理合同直接返回 Role[]/ManagementResult；
    # 不给其他接口放宽统一ApiResponse的成功、状态及错误校验。
    if phase=="uvpc114-controls" and token and status==200 and failure is None:
        if path=="/auth/authorization/roles" and method in (None,"GET") and body is None:
            assert isinstance(envelope,list) and all(isinstance(x,dict) for x in envelope),"角色列表合同不符"
            return envelope,response_headers
        if path=="/auth/authorization/roles/87007325" and method=="PUT" and isinstance(body,dict):
            assert isinstance(envelope,dict) and envelope.get("targetId")==87007325,"原角色变更回执合同不符"
            assert isinstance(envelope.get("versions"),list) and all(isinstance(x,dict) for x in envelope["versions"])
            import uuid
            assert isinstance(envelope.get("eventId"),str) and str(uuid.UUID(envelope["eventId"]))==envelope["eventId"],"原角色变更事件未确认"
            assert isinstance(envelope.get("publicationConfirmed"),bool),"原角色变更发布字段不符"
            return envelope,response_headers
    if failure:
        assert envelope["success"] is False and envelope["code"]==failure, (phase,envelope["code"],failure)
        return
    if classify_control and envelope.get("success") is not True:
        # 仅固定白名单分类，绝不回显服务器异常正文、任务编号或凭据。
        msg=envelope.get("message")
        if not isinstance(msg,str):msg=""
        patterns=(("WORKFLOW_OWNER_OR_READ","permission denied for workflow query"),
            ("CONTINUATION_OWNER_MISMATCH","CONTINUATION_OWNER_MISMATCH"),
            ("REMOTE_CALL_OWNER_MISMATCH","remote call owner mismatch"),
            ("REMOTE_TASK_BINDING_MISSING","remote task binding is missing"),
            ("REMOTE_OTHER_INVOCATION","remote task id is associated with another invocation"),
            ("REMOTE_ASSOCIATION_CONFLICT","REMOTE_TASK_ASSOCIATION_CONFLICT"),
            ("REMOTE_ASSOCIATION_UNREADABLE","REMOTE_TASK_ASSOCIATION_UNREADABLE"),
            ("REMOTE_GET_NOT_FOUND","official a2a task not found"),
            ("REMOTE_GET_SDK_FAILED","official a2a async status failed"),
            ("REMOTE_RESUBSCRIBE_REJECTED","original A2A resubscription rejected"),
            ("REMOTE_RESUBSCRIBE_DISCONNECTED","original A2A resubscription disconnected"),
            ("REMOTE_RESUBSCRIBE_INTERRUPTED","original A2A resubscription interrupted"),
            ("REMOTE_RESUBSCRIBE_FAILED","original A2A resubscription failed"),
            ("REMOTE_CANCEL_FAILED","official a2a async cancellation failed"),
            ("CHILD_PERMISSION_DENIED","permission denied for child agent"),
            ("MEMORY","MEMORY_"),("CONTEXT_CONFLICT","CONTEXT_CONFLICT"),
            ("AUTHORIZATION_UNAVAILABLE","AUTHORIZATION_UNAVAILABLE"),("AUTHENTICATION_EXPIRED","AUTHENTICATION_EXPIRED"),
            ("RUNTIME_LEASE_BUSY","run already being processed"),("CREDENTIAL_SCOPE","credential scope cleanup failed"),
            ("OTHER_PERMISSION_DENIED","PERMISSION_DENIED"),("OTHER_PERMISSION_DENIED","permission denied"))
        classified=next((label for label,prefix in patterns if msg.startswith(prefix)),"OTHER")
        safe_code=envelope.get("code")
        if safe_code not in {"PERMISSION_DENIED","CONTEXT_CONFLICT","AUTHORIZATION_UNAVAILABLE","AUTHENTICATION_EXPIRED","AUTHENTICATION_REQUIRED","AUTHENTICATION_FAILED","FORBIDDEN","INVALID_ARGUMENT","EXPIRED"}:safe_code="OTHER"
        print("UVPC114_SAFE_CURRENT_OWNER_CONTROL_FAILURE",safe_code,classified,flush=True)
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


def session(*,start=True,activate=True,creator=None):
    creator=owner if creator is None else creator
    opened=post("/interviews",creator,{"scene":"SECOND_HAND_PARTY","respondentRole":"OWNER",
         "objective":"隔离验收合成访谈","caseStatus":"active","respondentUserId":respondent_id})
    sid=opened["sessionId"]
    assert "credential" not in opened and "ticket" not in opened
    http(f"/interviews/{sid}/credentials",respondent,{"purpose":"RESPOND"},status=403,failure="PERMISSION_DENIED")
    post(f"/interviews/{sid}/participants/respond/confirm",respondent,{})
    manage=claim(sid,creator,"MANAGE")["credential"]
    if start:
        questions=post(f"/interviews/{sid}/questions",creator,{"questions":[
             {"content":"上一次登记时你先做了什么？","core":True},
             {"content":"后来你怎样核实结果？","core":True}]},manage)
        assert len(questions["questionIds"])==2
        post(f"/interviews/{sid}/questions/confirm",creator,{"questionIds":questions["questionIds"]},manage)
        if activate:
            assert post(f"/interviews/{sid}/start",creator,{},manage)["status"]=="IN_PROGRESS"
    return sid,manage


def submit(sid,key,body,ticket,use=port):
    return http(f"/interviews/{sid}/turns",respondent,{"content":body,"idempotencyKey":key},ticket,
                use=use,method="POST",sse=True)


def receipt(sid,key,ticket,use=port):
    return get(f"/interviews/{sid}/replies/{key}",respondent,ticket,use=use)


if phase=="uvpc114-report":
    # 原真认证入口；场次来自同一 runner 已真实创建和确认的本人场次。不另造资料行。
    sid=json.loads(state.read_text())["agentSid"]
    matches=[x for x in get("/interviews",owner) if x["sessionId"]==sid]
    assert len(matches)==1 and sid not in {x["sessionId"] for x in get("/interviews",outsider)}
    case_id=matches[0]["caseId"]; assert type(case_id) is int and case_id>0
    transcript="访谈员：怎样核实记录？\n受访者：先核实来源，再记录结果。\n访谈员：接下来呢？\n受访者：核对原记录，确认信息。\n感谢今天的分享。"
    asset=post("/interviews/assets",owner,{"caseId":case_id,"title":"隔离合成访谈报告来源","content":transcript})
    assert asset["caseId"]==case_id and asset["visibility"]=="PRIVATE"
    asset_id=asset["assetId"]; assert type(asset_id) is int and asset_id>0
    print("UVPC114_REAL_PRIVATE_SAME_CASE_SOURCE_CREATED_OK")
    source={"caseId":case_id,"assetId":asset_id,"transcript":transcript,"round":1}
    def observe_round(round_no):
        # 明确新请求（不是故障重试），第一次生成、第二次同源幂等业务回执。
        source["round"]=round_no
        target=w/"uvpc114-source.json"; temp=w/"uvpc114-source.tmp"
        temp.write_text(json.dumps(source,ensure_ascii=False));temp.replace(target)
        run="uvpc114-report-"+str(round_no); scene="uvpc114-scene-"+str(round_no)
        body={"requestId":run,"sessionId":scene,"traceId":run,"allowMcp":False,"stream":False,
              "context":{"requireApproval":True},"userMessage":"请生成本人本次隔离访谈报告并返回实际原任务。"}
        submitted=http("/agent/supervisor/workflows",owner,body=body,method="POST",request_timeout=90)[0]
        assert submitted["taskId"]==run and submitted["status"]=="WAITING_USER_APPROVAL"
        pending=get("/agent/supervisor/workflows/state?taskId="+run,owner)["pendingApproval"]
        assert pending["taskId"]==run and pending["sessionId"]==scene
        calls=pending["payload"]["calls"]
        assert len(calls)==1 and calls[0]["capabilityId"]=="a2a:interview-agent"
        expected={"instruction":f"请为本人已授权的访谈案例 {case_id} 的同案资料 {asset_id} 生成访谈报告，只返回原报告任务回执。","context":{"forceAsyncA2a":True}}
        assert calls[0]["arguments"]==expected
        decision={"approvalId":pending["approvalId"],"taskId":run,"sessionId":scene,
                  "approvalVersion":pending["subjectVersion"],"traceId":pending["traceId"],"status":"APPROVED",
                  "feedback":"隔离真实本人确认同案报告"}
        http("/agent/supervisor/approvals/callback",owner,body=decision,method="POST",request_timeout=90)
        deadline=time.monotonic()+85
        while True:
            result=get("/agent/supervisor/workflows/state?taskId="+run,owner)
            status=result["workflowStatus"]
            if status=="COMPLETED":break
            assert status not in {"FAILED","CANCELED","WAITING_USER_APPROVAL"} and time.monotonic()<deadline,("实际原工作状态",status)
            time.sleep(.4)
        assert "实际访谈报告原任务已受理" in (result.get("finalAnswer") or "")
        model_rows=[json.loads(l) for l in (w/"uvpc114-observed").read_text().splitlines()]
        same=[x for x in model_rows if x["round"]==round_no]
        child=[x for x in same if x["stage"]=="child_report_receipt"]
        parent=[x for x in same if x["stage"]=="parent_report_receipt"]
        assert len(child)==len(parent)==1 and child[0]["taskId"]==parent[0]["taskId"],"原报告回执关联不一致"
        assert child[0]["disposition"]==parent[0]["disposition"]
        return child[0]
    first=observe_round(1)
    report_task=first["taskId"];assert first["disposition"]=="created"
    deadline=time.monotonic()+85
    while True:
        detail=get(f"/interviews/reports/tasks/{report_task}",owner)
        assert detail["caseId"]==case_id and detail["assetId"]==asset_id and detail["taskId"]==report_task
        if detail["status"]=="SUCCEEDED":break
        assert detail["status"] in {"PENDING","RUNNING","RETRYABLE"} and time.monotonic()<deadline,("实际报告状态",detail["status"])
        time.sleep(.5)
    report_id=detail["reportId"];assert type(report_id) is int and report_id>0
    report=detail["report"];assert report["reportId"]==report_id and report["reportType"]=="CASE_CARD"
    generated=json.loads(report["reportJson"])
    assert generated["coreFinding"]["oneLiner"]=="先核实来源，再记录结果。"
    assert generated["quotes"]==["先核实来源，再记录结果。"]
    http(f"/interviews/reports/tasks/{report_task}",outsider,failure="INTERVIEW_TASK_NOT_FOUND")
    print("UVPC114_REAL_AUTHORIZED_REPORT_EXECUTED_OWNER_READ_AND_FOREIGN_DENIED_OK")
    second=observe_round(2)
    assert second["taskId"]==report_task and second["reportId"]==report_id and second["disposition"]=="idempotent-hit"
    exact=get(f"/interviews/reports/tasks/{report_task}",owner)
    assert exact==detail
    rows=[json.loads(l) for l in (w/"uvpc114-observed").read_text().splitlines()]
    assert sum(x["stage"]=="report_worker" for x in rows)==1
    for r in (1,2):
        for label in ("parent_report_tool","child_report_tool","child_report_receipt","parent_report_receipt"):
            assert sum(x["round"]==r and x["stage"]==label for x in rows)==1
    # 仅无身份凭据意义的本次合成业务编号，供真实持久对账。
    (w/"uvpc114-report-receipt.json").write_text(json.dumps({"caseId":case_id,"assetId":asset_id,"reportTaskId":report_task,"reportId":report_id}))
    print("UVPC114_REAL_SAME_SOURCE_EXPLICIT_REUSE_ONE_REPORT_MODEL_OK")
    sys.exit(0)

if phase=="uvpc114-controls":
    import hashlib, threading
    expected_report=json.loads((w/"uvpc114-report-receipt.json").read_text())
    original_report=get(f"/interviews/reports/tasks/{expected_report['reportTaskId']}",owner)
    assert original_report["status"]=="SUCCEEDED" and original_report["reportId"]==expected_report["reportId"]
    witness=[]
    def stage_wait(path,seconds):
        deadline=time.monotonic()+seconds
        while not path.is_file():
            assert time.monotonic()<deadline,"实际模型未到原阶段"
            time.sleep(.05)
    def run_control(scenario):
        sid,_=session(activate=False)
        mine=[x for x in get("/interviews",owner) if x["sessionId"]==sid]
        assert len(mine)==1 and mine[0]["status"]=="QUESTIONS_CONFIRMED"
        cid=mine[0]["caseId"]
        src={"scenario":scenario,"round":{"reconnect":3,"cancel":4,"revoke":5}[scenario],"sessionId":sid,"caseId":cid}
        if scenario=="revoke":
            asset=post("/interviews/assets",owner,{"caseId":cid,"title":"撤权在途合成来源",
                "content":"访谈员：如何记录？\n受访者：只按核实资料记录。\n感谢今天的分享。"})
            assert asset["caseId"]==cid and asset["visibility"]=="PRIVATE"
            src["assetId"]=asset["assetId"]
        target=w/"uvpc114-control-source.json";temp=w/"uvpc114-control-source.tmp"
        temp.write_text(json.dumps(src));temp.replace(target)
        run="uvpc114-"+scenario;scene="uvpc114-control-"+scenario
        body={"requestId":run,"sessionId":scene,"traceId":run,"allowMcp":False,"stream":True,
              "context":{"requireApproval":True},"userMessage":"请按本人本次隔离原访谈任务办理。"}
        initial=http("/agent/supervisor/workflows",owner,body=body,method="POST",request_timeout=90)[0]
        assert initial["taskId"]==run and initial["status"]=="WAITING_USER_APPROVAL"
        pending=get("/agent/supervisor/workflows/state?taskId="+run,owner)["pendingApproval"]
        assert pending["taskId"]==run and pending["sessionId"]==scene
        calls=pending["payload"]["calls"]
        assert len(calls)==1 and calls[0]["capabilityId"]=="a2a:interview-agent"
        instruction=(f"请为本人已授权的访谈案例 {cid} 的同案资料 {src['assetId']} 生成访谈报告，只返回原报告任务回执。"
                     if scenario=="revoke" else f"请打开已确认题单的本人访谈场次 {sid}，只返回实际入口与状态。")
        assert calls[0]["arguments"]=={"instruction":instruction}
        child="call-"+hashlib.sha256((run+"\0"+calls[0]["callId"]).encode()).hexdigest()
        decision={"approvalId":pending["approvalId"],"taskId":run,"sessionId":scene,
            "approvalVersion":pending["subjectVersion"],"traceId":pending["traceId"],"status":"APPROVED",
            "feedback":"隔离原工作真实本人确认"}
        connected=threading.Event();started=threading.Event();recovered=threading.Event();cancelled=threading.Event()
        observations=[];stream_errors=[]
        def watch():
            try:
                req=urllib.request.Request("http://127.0.0.1:"+port+"/agent/supervisor/stream?sessionId="+scene+"&taskId="+run,
                        headers={"Authorization":"Bearer "+owner,"Accept":"text/event-stream"})
                with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req,timeout=65) as res:
                    assert res.status==200 and "text/event-stream" in res.headers.get("Content-Type","")
                    connected.set(); data=[]
                    for line in res:
                        x=line.decode("utf-8").rstrip("\r\n")
                        if x.startswith("data:"):data.append(x[5:].lstrip(" "))
                        elif not x and data:
                            event=json.loads("\n".join(data));data=[]
                            if not isinstance(event,dict) or event.get("agentId")!="interview-agent":continue
                            assert event["sessionId"]==scene and event["taskId"]==child and event["parentTaskId"]==run
                            meta=event.get("metadata") or {};kind=event.get("eventType");text=event.get("content") or ""
                            if kind=="agent.progress" and text=="访谈处理中":
                                assert meta.get("childTaskId")==child and meta.get("status")=="RUNNING"
                                started.set()
                            if kind=="a2a.recovery.resubscribed":
                                assert meta.get("asyncTaskId")==child
                                recovered.set()
                            if kind=="a2a.recovery.cancelled":
                                assert meta.get("asyncTaskId")==child and meta.get("status") in {"CANCELLED","CANCELED"}
                                cancelled.set()
                            observations.append(kind)
                            if kind=="agent.completed" and scenario=="reconnect" and recovered.is_set():return
                            if cancelled.is_set() and scenario=="cancel":return
                            if kind=="agent.failed" and scenario=="revoke":return
            except (AssertionError,ValueError,KeyError,TypeError,TimeoutError,OSError) as exc:
                stream_errors.append(type(exc).__name__)
            finally:connected.set()
        stream=threading.Thread(target=watch,daemon=True);stream.start()
        assert connected.wait(30) and not stream_errors
        def approve():
            # 只保留原已验证结果状态或失败类别，不回显响应正文、凭据或内部异常。
            try:
                response=http("/agent/supervisor/approvals/callback",owner,body=decision,method="POST",request_timeout=90)[0]
                return {"success":True,"status":response["status"]}
            except AssertionError as exc:
                fact=exc.args[0] if exc.args else ()
                return {"success":False,"failure":str(fact[1]) if isinstance(fact,tuple) and len(fact)>1 else "ASSERTION"}
        with ThreadPoolExecutor(max_workers=2) as pool:
            original=pool.submit(approve)
            release=w/("uvpc114-release-"+scenario)
            try:
                assert started.wait(35) and not stream_errors,"实际原远端未开始"
                stage_wait(w/("uvpc114-held-"+scenario),20)
                print("UVPC114_NATIVE_REAL_ORIGINAL_ACTIVE_REMOTE_BEFORE_CONTROL_OK",scenario)
                op="reconcile" if scenario!="cancel" else "cancel"
                url="/agent/supervisor/runs/"+op+"?runId="+run
                http(url,outsider,method="POST",failure="PERMISSION_DENIED")
                if scenario=="reconnect":
                    # 官方订阅只消费 SDK 的真实原队列。不能让原模型等恢复HTTP返回才产生事件，
                    # 而应等待已签核的真实Flux订阅与数据库原调用EXECUTING的联合见证后释放。
                    control=pool.submit(http,url,owner,method="POST",request_timeout=25,classify_control=True)
                    deadline=time.monotonic()+12
                    ready=w/"uvpc114-reconnect-original-executing"
                    while not ready.is_file():
                        if control.done():
                            control.result()  # 真实拒绝仍失败并输出固定分类，绝不重试。
                            raise AssertionError("原控制返回但未收到真实订阅见证")
                        assert time.monotonic()<deadline,"实际SDK订阅/原执行联合见证未到"
                        time.sleep(.05)
                    assert ready.read_text().strip()=="1"
                    release.touch()
                    r=control.result(timeout=25)[0]
                    checkpoint_status=r.get("status")
                    same_run=r.get("taskId")==run and r.get("sessionId")==scene
                    facts=r.get("governanceMetadata",{}).get("calls",[])
                    matching=[x for x in facts if x.get("callId")==calls[0]["callId"] and x.get("capabilityId")=="a2a:interview-agent"]
                    valid_call=len(matching)==1 and matching[0].get("status") in {"EXECUTING","COMPLETED"}
                    print("UVPC114_SAFE_CONTROL_CHECKPOINT",checkpoint_status if checkpoint_status in {"RUNNING","WAITING_USER_APPROVAL","COMPLETED","FAILED","CANCELED","WAITING_USER_INPUT"} else "OTHER","same_original",same_run,"same_current_call",valid_call,flush=True)
                    # 释放前已有真实EXECUTING，真实恢复可与原子任务终态并发；父模型仍未释放。
                    assert same_run and valid_call and checkpoint_status in {"RUNNING","WAITING_USER_APPROVAL"}
                    assert recovered.wait(10) and not stream_errors,"原官方订阅未确认"
                    (w/"uvpc114-release-parent-reconnect").touch()
                    print("UVPC114_NATIVE_REAL_CURRENT_OWNER_REMOTE_RESUBSCRIBE_ORIGINAL_OK")
                elif scenario=="cancel":
                    r=http(url,owner,method="POST",request_timeout=25,classify_control=True)[0]
                    status=r.get("status")
                    code=r.get("governanceMetadata",{}).get("errorCode")
                    print("UVPC114_SAFE_CANCEL_RECEIPT",
                          status if status in {"CANCELED","CANCEL_REQUESTED","FAILED","COMPLETED","RUNNING","WAITING_USER_APPROVAL","WAITING_USER_INPUT"} else "OTHER",
                          code if code in {"RUN_CANCELLED","OUTCOME_UNKNOWN","RUN_LEASE_LOST"} else "OTHER",
                          "same_run",r.get("taskId")==run,"same_session",r.get("sessionId")==scene,flush=True)
                    assert r["taskId"]==run and r["sessionId"]==scene and r["status"] in {"CANCELED","CANCEL_REQUESTED"}
                    assert cancelled.wait(10) and not stream_errors,"真实原远端取消未确认"
                    print("UVPC114_NATIVE_REAL_CURRENT_OWNER_REMOTE_CANCEL_ORIGINAL_OK")
                else:
                    # 使用与既有11.1相同的正常角色维护入口，仅撤本轮合成报告角色的原权限。
                    admin,aid=login("admin");assert aid==87007304
                    admin_me=get("/auth/me",admin)
                    assert admin_me["userId"]==aid and admin_me["businessAdmin"] is True and "PLATFORM_ADMIN" in admin_me["roles"]
                    before=get("/auth/me",owner);assert before["userId"]==87007301
                    roles=[r for r in get("/auth/authorization/roles",admin) if r["id"]==87007325]
                    assert len(roles)==1 and roles[0]["code"]=="PILOT_UVPC114_REPORT"
                    role=roles[0];assert role["active"] is True and role["assignable"] is True
                    assert set(role["permissionCodes"])=={"interview.asset.submit","interview.report.generate"}
                    definition={k:role[k] for k in ("code","name","active","assignable","roleType")}
                    definition["description"]=role.get("description") # 当前正式合同允许原描述为null。
                    definition["permissionCodes"]=["interview.asset.submit"]
                    event=http("/auth/authorization/roles/87007325",admin,body=definition,method="PUT")[0]
                    assert len(event["versions"])==1
                    assert {int(x["userId"]):int(x["permissionRevision"]) for x in event["versions"]}=={87007301:before["permissionRevision"]+1}
                    current_owner=get("/auth/me",owner)
                    assert current_owner["userId"]==before["userId"] and current_owner["permissionRevision"]==before["permissionRevision"]+1
                    after=[r for r in get("/auth/authorization/roles",admin) if r["id"]==87007325]
                    assert len(after)==1 and after[0]["permissionCodes"]==["interview.asset.submit"]
                    assert all(after[0].get(k)==definition[k] for k in ("code","name","description","active","assignable","roleType"))
                    if current_projection:
                        (w/"uvpc116-event.json").write_text(json.dumps({"eventId":event["eventId"],"revision":current_owner["permissionRevision"]}))
                    print("UVPC114_NATIVE_REAL_EXACT_ROLE_MUTATION_AND_OWNER_REVISION_OK",flush=True)
                    # 使用原30秒真实签名新鲜度上限；等待期间不改钟、票、状态或执行期限。
                    deadline=time.monotonic()+31.0
                    while time.monotonic()<deadline:time.sleep(.1)
                    print("UVPC114_NATIVE_REAL_ROLE_REVOKED_AND_ORIGINAL_FRESHNESS_ELAPSED_OK")
            finally:
                release.touch()
                if scenario=="reconnect":(w/"uvpc114-release-parent-reconnect").touch()
            outcome=original.result(timeout=75)
        deadline=time.monotonic()+45
        while True:
            view=get("/agent/supervisor/workflows/state?taskId="+run,owner)
            status=view["workflowStatus"]
            if scenario=="reconnect" and status=="COMPLETED":break
            if scenario=="cancel" and status in {"CANCELED","CANCELLED"}:break
            if scenario=="revoke" and (status=="FAILED" if current_projection else status in {"FAILED","CANCELED","CANCELLED","RUNNING","WAITING_USER_APPROVAL"}):break
            assert time.monotonic()<deadline,("原工作实际状态",scenario,status)
            time.sleep(.25)
        current=[x for x in get("/interviews",owner) if x["sessionId"]==sid];assert len(current)==1
        if scenario=="reconnect":
            assert outcome["success"] and current[0]["status"]=="IN_PROGRESS"
            assert "实际访谈入口已核实" in (view.get("finalAnswer") or "")
            # 终态原工作取消是只读回显，不逆转办结，也不产生远端取消。
            terminal=http("/agent/supervisor/runs/cancel?runId="+run,owner,method="POST")[0]
            assert terminal["status"]=="COMPLETED" and terminal["finalAnswer"]==view["finalAnswer"]
            print("UVPC114_NATIVE_REAL_RECONNECTED_ORIGINAL_COMPLETED_RECEIPT_IMMUTABLE_OK")
        elif scenario=="cancel":
            assert current[0]["status"]=="QUESTIONS_CONFIRMED" and cancelled.is_set()
            assert status in {"CANCELED","CANCELLED"}
            print("UVPC114_NATIVE_REAL_CANCEL_DID_NOT_START_INTERVIEW_OK")
        else:
            assert status in {"FAILED","CANCELED","CANCELLED","RUNNING","WAITING_USER_APPROVAL"} and current[0]["status"]=="QUESTIONS_CONFIRMED"
            if outcome["success"]:
                assert outcome["status"] in {"FAILED","OUTCOME_UNKNOWN","CANCELED","CANCELLED"}
                assert status in {"FAILED","CANCELED","CANCELLED"}
            else:
                assert outcome["failure"] in {"401","403","409","503","AUTHORIZATION_UNAVAILABLE","CONTEXT_CONFLICT","PERMISSION_DENIED","EXPIRED","AUTHENTICATION_REQUIRED","AUTHENTICATION_FAILED","AUTHENTICATION_EXPIRED","AUTHORIZATION_EXPIRED"}
            if current_projection:
                assert not outcome["success"] and outcome["failure"]=="PERMISSION_DENIED"
                assert view["taskId"]==run and view["sessionId"]==scene and status=="FAILED"
                assert view.get("pendingApproval") is None and view["orchestration"]["errorCode"]=="OUTCOME_UNKNOWN"
                diagnosis=view["orchestration"]["authorizationStop"]
                assert diagnosis["kind"]=="AUTHORIZATION_INVALIDATED" and diagnosis["approvalConfirmed"] is True
                assert diagnosis["revokedPermissionCodes"]==["interview.report.generate"]
                assert diagnosis["originalCallOutcome"]=="OUTCOME_UNKNOWN"
                actual_call=[x for x in view["orchestration"]["calls"] if x["capabilityId"]=="a2a:interview-agent"]
                assert len(actual_call)==1 and actual_call[0]["status"]=="OUTCOME_UNKNOWN"
                assert "interview.report.generate" in view["finalAnswer"] and "结果未知" in view["finalAnswer"]
                todo=get("/agent/supervisor/approvals/pending",owner)
                assert all(x["taskId"]!=run for x in todo["approvals"])
                print("UVPC116_REAL_OWNER_APPROVED_UPSTREAM_FAILED_CURRENT_EXACT_REVOKED_PERMISSION_AND_UNKNOWN_OK")
            # 原授权已拒绝后允许保留旧工作检查点，但仅在下方独立物理验收原调用确为UNKNOWN时，
            # 才能证明本次真实工作退出；绝不把旧WAITING/RUNNING误当成功或完成。
            print("UVPC114_SAFE_REVOKED_ORIGINAL_RESPONSE",status,
                  outcome["status"] if outcome["success"] else outcome["failure"],flush=True)
            # 当前认证原本人仍可读原已办结报告；被撤的报告生成操作不再获准。
            assert get(f"/interviews/reports/tasks/{expected_report['reportTaskId']}",owner)==original_report
            print("UVPC114_NATIVE_ACTUAL_REVOKED_INFLIGHT_NO_SUCCESS_OWNER_ORIGINAL_READ_OK")
        witness.append(src)
    # 先验证当前正常连接恢复和取消，再撤真实在途角色，不影响之前已办结成功事实。
    for scenario in ("reconnect","cancel","revoke"):run_control(scenario)
    (w/"uvpc114-controls-witness.json").write_text(json.dumps(witness))
    print("UVPC114_NATIVE_ORIGINAL_CONTROL_NORMAL_LIFECYCLE_OK")
    sys.exit(0)

if phase=="uvpc116-cross-group":
    assert os.environ.get("BK_UVPC116_NATIVE")=="1"
    sid,_=session()
    original=claim(sid,respondent,"READ")
    revoked=claim(sid,respondent,"READ")
    sender=claim(sid,respondent,"RESPOND")
    assert original["credential"]!=revoked["credential"]
    (w/"uvpc116-turn-active").touch()
    try:
        body="我把实际记录分为两个批次并逐条核对。"
        result=submit(sid,"uvpc116-original-turn",body,sender["credential"])
        assert "你当时怎么核对这条具体记录？" in result
    finally:
        (w/"uvpc116-turn-active").unlink()
    before=receipt(sid,"uvpc116-original-turn",original["credential"])
    assert before["status"]=="COMPLETED" and before["reply"]=="你当时怎么核对这条具体记录？" and before["closed"] is False
    http(f"/interviews/{sid}/credentials/{revoked['credentialId']}",respondent,method="DELETE",failure="PERMISSION_DENIED")
    assert get(f"/interviews/{sid}",respondent,revoked["credential"])["sessionId"]==sid
    assert get(f"/interviews/{sid}/credentials/{revoked['credentialId']}",owner,method="DELETE")["revoked"]
    report=json.loads((w/"uvpc114-report-receipt.json").read_text())
    report_before=get(f"/interviews/reports/tasks/{report['reportTaskId']}",owner)
    def read_run(run):
        x=get("/agent/supervisor/workflows/state?taskId="+run,owner)
        assert x["taskId"]==run
        return x
    stable_fields=("workflowStatus","sessionId","taskId","artifactIds","finalAnswer","latestApprovalDecision")
    def immutable(x):return {k:x.get(k) for k in stable_fields}
    old_work={r:immutable(read_run(r)) for r in ("uvpc114-report-1","uvpc114-report-2")}
    old_artifacts={r:get("/agent/supervisor/workflows/artifacts?taskId="+r,owner) for r in old_work}
    assert all(v["workflowStatus"]=="COMPLETED" for v in old_work.values())
    (w/"uvpc116-original-ticket-witness.json").write_text(json.dumps({"sessionId":sid,"credentialId":original["credentialId"],"revokedCredentialId":revoked["credentialId"]}))
    def observe(stage):
        # 每一组重启后重新登录当前原人；读取同一未过期/已撤销票，不补签原票，也不重新执行。
        own,_=login("manager")
        reader,rid=login("reader")
        foreign,_=login("foreign")
        assert str(rid)==str(respondent_id)
        assert dt.datetime.now(dt.timezone.utc) < dt.datetime.fromisoformat(original["expiresAt"])
        assert get(f"/interviews/{sid}",reader,original["credential"])["sessionId"]==sid
        assert get(f"/interviews/{sid}/replies/uvpc116-original-turn",reader,original["credential"])==before
        http(f"/interviews/{sid}",reader,ticket=revoked["credential"],failure="INTERVIEW_INVALID_CREDENTIAL")
        http(f"/interviews/{sid}/credentials",foreign,{"purpose":"READ"},status=403,failure="PERMISSION_DENIED")
        assert sid not in {x["sessionId"] for x in get("/interviews",foreign)}
        assert get(f"/interviews/reports/tasks/{report['reportTaskId']}",own)==report_before
        http(f"/interviews/reports/tasks/{report['reportTaskId']}",foreign,failure="INTERVIEW_TASK_NOT_FOUND")
        for run,before_work in old_work.items():
            http("/agent/supervisor/workflows/state?taskId="+run,foreign,failure="PERMISSION_DENIED")
            assert immutable(get("/agent/supervisor/workflows/state?taskId="+run,own))==before_work
            assert get("/agent/supervisor/workflows/artifacts?taskId="+run,own)==old_artifacts[run]
        if stage in ("rollback","returned"):
            x=get("/agent/supervisor/workflows/state?taskId=uvpc114-revoke",own)
            assert x["taskId"]=="uvpc114-revoke" and x["sessionId"]=="uvpc114-control-revoke"
            if stage=="rollback":
                # 旧的已验安全组仅有旧checkpoint，不能将其误作原业务当前结果。
                assert x["workflowStatus"] in {"WAITING_USER_APPROVAL","RUNNING","FAILED"}
                assert "authorizationStop" not in x["orchestration"]
            else:
                assert x["workflowStatus"]=="FAILED" and x.get("pendingApproval") is None
                diagnosis=x["orchestration"]["authorizationStop"]
                assert diagnosis["approvalConfirmed"] is True and diagnosis["originalCallOutcome"]=="OUTCOME_UNKNOWN"
                assert diagnosis["revokedPermissionCodes"]==["interview.report.generate"] and x["orchestration"]["errorCode"]=="OUTCOME_UNKNOWN"
                assert "interview.report.generate" in x["finalAnswer"] and "结果未知" in x["finalAnswer"]
        (w/("uvpc116-"+stage+"-ack")).touch()
        print("UVPC116_REAL_ORIGINAL_TICKET_AND_HISTORY_READ_OK",stage,flush=True)
    observe("baseline")
    for stage in ("candidate","rollback","returned"):
        end=time.monotonic()+600
        while not (w/("uvpc116-"+stage+"-ready")).exists():
            assert time.monotonic()<end,"原制品组未就绪"
            time.sleep(.25)
        observe(stage)
    sys.exit(0)

if phase=="agent-privacy-seed":
    sid,_=session(activate=False)
    state.write_text(json.dumps({"agentSid":sid},ensure_ascii=False))
    print("UVPC84_NATIVE_REAL_CONFIRMED_OWN_INTERVIEW_BEFORE_AGENT_OK")
    sys.exit(0)

if phase=="browser-seed":
    # 复用真实开台、本人接受、按用途签发的既有合成流程，不写入凭据原文或直接插业务行。
    sid,_=session()
    other_sid,_=session(start=False,creator=outsider)
    assert other_sid!=sid
    assert {sid,other_sid} <= {x["sessionId"] for x in get("/interviews",respondent)}
    assert sid not in {x["sessionId"] for x in get("/interviews",outsider)} and other_sid in {x["sessionId"] for x in get("/interviews",outsider)}
    http(f"/interviews/{sid}/credentials",outsider,{"purpose":"READ"},status=403,failure="PERMISSION_DENIED")
    http(f"/interviews/{sid}/credentials",owner,{"purpose":"RESPOND"},status=403,failure="PERMISSION_DENIED")
    state.write_text(json.dumps({"browserSid":sid,"otherBrowserSid":other_sid},ensure_ascii=False))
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
    http(f"/interviews/{sid}/credentials/{r1['credentialId']}",respondent,method="DELETE",failure="PERMISSION_DENIED")
    assert get(f"/interviews/{sid}",respondent,r1["credential"])["sessionId"]==sid
    assert get(f"/interviews/{sid}/credentials/{r1['credentialId']}",owner,method="DELETE")["revoked"]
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
            assert get(f"/interviews/{sid}/credentials/{send_credential['credentialId']}",owner,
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
