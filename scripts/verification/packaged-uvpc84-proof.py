"""实际 Gateway/Auth Agent 审批和本人原结果；不记录任何票、请求签名或消息正文。"""
from pathlib import Path
import json,sys,time,urllib.request,threading,hashlib
w=Path(sys.argv[1]); port=sys.argv[2]; assert port.isdecimal()
sid=json.loads((w/"interview52-witness.json").read_text())["agentSid"]
opener=urllib.request.build_opener(urllib.request.ProxyHandler({}))
def call(path,body=None,token=None):
    headers={"Content-Type":"application/json"}
    if token:headers["Authorization"]="Bearer "+token
    r=urllib.request.Request("http://127.0.0.1:"+port+path,None if body is None else json.dumps(body,ensure_ascii=False).encode(),headers)
    with opener.open(r,timeout=90) as res:
        x=json.loads(res.read())
    assert x.get("success") is True,("real authorized response",x.get("code"))
    return x.get("data")
auth=call("/auth/login",{"username":"review73-manager","password":(w/"review73-pass").read_text().strip()})
token=auth["accessToken"]; assert str(auth["userId"])=="87007301"
run="uvpc84-run"; scene="uvpc84-session"
def view():return call("/agent/supervisor/workflows/state?taskId="+run,token=token)
body={"sessionId":scene,"requestId":run,"traceId":run,"allowMcp":False,"stream":True,
      "context":{"requireApproval":True},"userMessage":"请在已确认题单的本人隔离访谈场次打开访谈入口。"}
submitted=call("/agent/supervisor/workflows",body,token)
assert submitted["taskId"]==run and submitted["status"]=="WAITING_USER_APPROVAL",("actual approval state",submitted.get("status"))
p=view()["pendingApproval"]
assert p["taskId"]==run and p["sessionId"]==scene
calls=p["payload"]["calls"];assert len(calls)==1 and calls[0]["capabilityId"]=="a2a:interview-agent"
assert calls[0]["arguments"]["instruction"]==f"请打开已确认题单的本人访谈场次 {sid}，只返回实际入口与状态。"
# 同一真实认证发起人明确办理原具体审批；不得省略原subjectVersion，不用模拟批准。
decision={"approvalId":p["approvalId"],"taskId":run,"sessionId":scene,"approvalVersion":p["subjectVersion"],
          "traceId":p["traceId"],"status":"APPROVED","feedback":"本次隔离已确认原访谈入口操作"}
# 本人以真实现行 SSE 入口先订阅原会话和原父运行，实际接收子事件，不从 DB 代替用户可见结果。
child="call-"+hashlib.sha256((run+"\0"+calls[0]["callId"]).encode()).hexdigest()
assert len(child)==69
ready=threading.Event(); finished=threading.Event(); observed={}; failures=[]
def observe():
    try:
        stream=urllib.request.Request("http://127.0.0.1:"+port+
             "/agent/supervisor/stream?sessionId="+scene+"&taskId="+run,
             headers={"Authorization":"Bearer "+token,"Accept":"text/event-stream"})
        with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(stream,timeout=35) as response:
            assert response.status==200 and "text/event-stream" in response.headers.get("Content-Type","")
            ready.set()
            data=[]
            for raw in response:
                line=raw.decode("utf-8").rstrip("\r\n")
                if line.startswith("data:"): data.append(line[5:].lstrip(" "))
                elif not line and data:
                    event=json.loads("\n".join(data));data=[]
                    if not isinstance(event,dict) or event.get("agentId")!="interview-agent":continue
                    # 原任务/父运行关联必须精确且确为实际已持久事件。
                    assert event.get("sessionId")==scene and event.get("taskId")==child and event.get("parentTaskId")==run
                    sequence=event.get("sequence"); assert isinstance(sequence,int) and sequence>0
                    kind=event.get("eventType"); text=event.get("content") or ""; meta=event.get("metadata") or {}
                    assert "synthetic-loopback" not in json.dumps(event,ensure_ascii=False)
                    assert ":progress:" not in str(meta.get("artifactId",""))
                    if kind=="agent.progress" and text=="访谈处理中":
                        assert meta.get("status")=="RUNNING"
                        remote=meta.get("childTaskId"); assert isinstance(remote,str) and remote
                        if "remote" in observed: assert observed["remote"]==remote
                        observed.setdefault("remote",remote)
                        observed.setdefault("stage",sequence)
                    if kind=="agent.delta" and "实际访谈入口已核实" in text:
                        assert meta.get("artifactId")=="interview-agent:"+observed["remote"]+":result"
                        observed.setdefault("terminal_text",sequence)
                    if kind=="agent.completed":
                        assert observed["stage"] < observed["terminal_text"] < sequence
                        observed["completed"]=sequence
                        return
        raise AssertionError("stream ended")
    except Exception as exc:
        failures.append(type(exc).__name__)
    finally:
        ready.set();finished.set()
watch=threading.Thread(target=observe,daemon=True);watch.start()
assert ready.wait(35) and not failures and not finished.is_set(),"真实访谈流未就绪"
call("/agent/supervisor/approvals/callback",decision,token)
deadline=time.monotonic()+80
while True:
    result=view(); state=result["workflowStatus"]
    if state=="COMPLETED":break
    assert state not in {"FAILED","CANCELED","WAITING_USER_APPROVAL"} and time.monotonic()<deadline,("actual workflow",state,result.get("orchestration",{}).get("errorCode"))
    time.sleep(.25)
artifacts=call("/agent/supervisor/workflows/artifacts?taskId="+run,token=token)
assert isinstance(artifacts,list) and artifacts
safe=json.dumps(artifacts,ensure_ascii=False)
assert f"/interviews/{sid}" in safe and "entryPath" in safe
assert "synthetic-loopback" not in safe
assert "实际访谈入口已核实" in (result.get("finalAnswer") or "")
stages=(w/"uvpc84-model-observed").read_text().splitlines()
assert all(stages.count(x)==1 for x in ("parent_tool","child_tool","child_post_tool","parent_post_tool","child_post_tool_stream")),("model stage counts",len(stages))
print("UVPC84_NATIVE_REAL_AGENT_APPROVAL_REACTAGENT_TOOL_POST_MODEL_AND_TERMINAL_OK")
assert finished.wait(25) and not failures and set(observed)=={"stage","remote","terminal_text","completed"},"真实本人流阶段或终态未核实"
print("UVPC84_NATIVE_REAL_OWNER_SSE_FIXED_STAGE_EXACT_CHILD_AND_TERMINAL_OK")
# 现行产物接口从 Memory 真账源读取；同一本人、父运行、场次及原远端终态来源均须精确。
matches=[item for item in artifacts if item.get("taskId")==run and item.get("sessionId")==scene
         and item.get("agentId")=="interview-agent" and item.get("artifactType")=="interview.entry-ref"]
assert len(matches)==1,"原访谈产物不唯一"
artifact=matches[0]
content=json.loads(artifact["contentJson"]); meta=json.loads(artifact["metadataJson"])
source="interview-agent:"+observed["remote"]+":result"
assert content["entryPath"]==f"/interviews/{sid}" and str(content["sessionId"])==str(sid)
assert content["status"]=="IN_PROGRESS" and meta["sourceArtifactId"]==source
assert artifact["versionNo"]==1
# 只保留本轮合成非凭据关联编号，供实际 Memory 物理对账；不保存任何原产物正文。
import re
assert re.fullmatch(r"[0-9a-f-]{36}",artifact["artifactId"]) and re.fullmatch(r"[A-Za-z0-9._:-]{1,255}",source)
(w/"uvpc84-artifact-witness.json").write_text(json.dumps({"artifactId":artifact["artifactId"],
    "sourceArtifactId":source,"versionNo":artifact["versionNo"],"interviewId":sid}))
print("UVPC84_NATIVE_REAL_OWNER_MEMORY_ARTIFACT_EXACT_ORIGINAL_REMOTE_SOURCE_OK")
