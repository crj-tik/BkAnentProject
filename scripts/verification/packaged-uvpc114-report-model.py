"""只替代合成报告的确定性模型选择。真实用户审批、A2A、领域资料和持久报告由现行服务完成。"""
from http.server import ThreadingHTTPServer, BaseHTTPRequestHandler
from pathlib import Path
import hashlib,json,sys,time

w=Path(sys.argv[1]); port=int(sys.argv[2])
assert w.is_dir() and 1024<port<65536
alias="a2a_"+hashlib.sha256(b"a2a:interview-agent").hexdigest()[:24]
witness=w/"uvpc114-source.json"
observed=w/"uvpc114-observed"
def read_request(h,s):
    if h.get("Content-Length") is not None:
        n=int(h["Content-Length"]);assert 0<n<=2000000
        raw=s.read(n);assert len(raw)==n
        return raw
    assert h.get("Transfer-Encoding","").lower()=="chunked"
    raw=bytearray()
    while True:
        n=int(s.readline(64).strip().split(b";",1)[0],16)
        if n==0:return bytes(raw)
        assert len(raw)+n<=2000000
        raw.extend(s.read(n));assert s.read(2)==b"\r\n"
def receipt(x,depth=0):
    assert depth<24
    if isinstance(x,str):
        if x.strip().startswith(("{","[")):
            try: return receipt(json.loads(x),depth+1)
            except ValueError:return None
        return None
    if isinstance(x,dict):
        if type(x.get("taskId")) is int and x["taskId"]>0 and x.get("disposition") in ("created","reused","idempotent-hit"):
            assert x.get("status") in {"PENDING","RUNNING","SUCCEEDED","RETRYABLE"}
            result={k:x[k] for k in ("taskId","status","disposition")}
            if x.get("reportId") is not None:
                assert type(x["reportId"]) is int and x["reportId"]>0
                result["reportId"]=x["reportId"]
            return result
        vals=x.values()
    elif isinstance(x,list):vals=x
    else:return None
    for v in vals:
        a=receipt(v,depth+1)
        if a is not None:return a
    return None

def find_entry(x,sid,depth=0):
    if depth>20:return None
    if isinstance(x,str):
        if x.strip().startswith(("{","[")):
            try:return find_entry(json.loads(x),sid,depth+1)
            except ValueError:return None
        return None
    if isinstance(x,dict):
        if x.get("entryPath")==f"/interviews/{sid}" and str(x.get("sessionId"))==str(sid) and x.get("status")=="IN_PROGRESS":
            return {k:x[k] for k in ("sessionId","status","entryPath")}
        vals=x.values()
    elif isinstance(x,list):vals=x
    else:return None
    for v in vals:
        a=find_entry(v,sid,depth+1)
        if a is not None:return a
    return None

def control_reply(q,messages,tools,source):
    scenario=source["scenario"];sid=source["sessionId"]
    assert scenario in ("reconnect","cancel","revoke")
    chosen="generateCaseReport" if scenario=="revoke" else "startInterviewSession"
    child=chosen in tools;parent=alias in tools
    assert child != parent
    side="child" if child else "parent"
    call_id="uvpc114-"+scenario+"-"+side
    actual=[m for m in messages if m.get("role")=="tool" and m.get("tool_call_id")==call_id]
    if not actual:
        if child:
            # 本地正常模型等待由真实控制入口确认的原任务，不模拟许可或任何业务结果。
            (w/("uvpc114-held-"+scenario)).touch()
            deadline=time.monotonic()+70
            while not (w/("uvpc114-release-"+scenario)).is_file():
                assert time.monotonic()<deadline,"合成模型等待原控制超时"
                time.sleep(.05)
        if scenario=="revoke":
            instruction=f"请为本人已授权的访谈案例 {source['caseId']} 的同案资料 {source['assetId']} 生成访谈报告，只返回原报告任务回执。"
            args={"caseId":source["caseId"],"assetId":source["assetId"]} if child else {"instruction":instruction}
        else:
            instruction=f"请打开已确认题单的本人访谈场次 {sid}，只返回实际入口与状态。"
            args={"sessionId":sid} if child else {"instruction":instruction}
        fn=chosen if child else alias
        out={"role":"assistant","content":None,"tool_calls":[{"id":call_id,"type":"function","function":{"name":fn,"arguments":json.dumps(args,ensure_ascii=False)}}]}
        return out,"tool_calls","control_"+scenario+"_"+side+"_tool"
    assert len(actual)==1
    original=find_entry(actual[0]["content"],sid)
    if scenario=="reconnect":
        assert original is not None
        if parent:
            # 原远端已完成后暂缓父模型的合成回包，保证只观察实际恢复响应而非另一轮请求。
            deadline=time.monotonic()+35
            while not (w/"uvpc114-release-parent-reconnect").is_file():
                assert time.monotonic()<deadline,"等待原恢复响应超时"
                time.sleep(.05)
        payload={"contentType":"interview.entry-ref","summary":"实际访谈入口已核实",**original}
    else:
        # 取消/撤权后绝不将未知或拒绝回显成成功；若实际产生业务成功，物理真账必须失败。
        assert original is None and receipt(actual[0]["content"]) is None
        payload={"contentType":"interview","summary":"原操作未得到成功回执"}
    return {"role":"assistant","content":json.dumps(payload,ensure_ascii=False)},"stop","control_"+scenario+"_"+side+"_receipt"

class Handler(BaseHTTPRequestHandler):
    def log_message(self,*_):pass
    def do_GET(self):
        self.send_response(200 if self.path=="/fixture-ready" else 404);self.end_headers()
    def do_POST(self):
        stage="framing"
        try:
            assert self.path.endswith("/chat/completions")
            q=json.loads(read_request(self.headers,self.rfile));messages=q["messages"]
            tools={x["function"]["name"] for x in q.get("tools",[])}
            control_source=w/"uvpc114-control-source.json"
            if (w/"uvpc116-turn-active").is_file():
                # 仅原真实访谈正常一话轮；不写原票或原模型私有请求。
                assert q.get("stream") is True and not tools
                assert "Bearer " not in json.dumps(q) and "x-ticket" not in json.dumps(q).lower()
                assert any(m.get("role")=="user" and "我把实际记录分为两个批次并逐条核对。" in str(m.get("content")) for m in messages)
                stage="uvpc116_turn"
                with (w/"uvpc116-turn-model-count").open("a") as f:f.write("authorized-synthetic-turn\n")
                out={"role":"assistant","content":"你当时怎么核对这条具体记录？"};done="stop"
            elif control_source.is_file():
                source=json.loads(control_source.read_text())
                out,done,stage=control_reply(q,messages,tools,source)
            else:
                source=json.loads(witness.read_text());cid=source["caseId"];aid=source["assetId"]
                worker=not tools and any(m.get("role")=="system" and "real-estate case report writer" in str(m.get("content")) for m in messages)
                if worker:
                    stage="report_worker"
                    assert any(m.get("role")=="user" and m.get("content")==source["transcript"] for m in messages),"报告实际源未核实"
                    output={"coreFinding":{"oneLiner":"先核实来源，再记录结果。","summary":["仅合成逐字稿来源"]},
                            "timeline":[{"point":"核对原记录","turningPoint":True}],
                            "coreStrategies":[{"signal":"资料需核实","action":"核对记录","result":"确认信息","boundary":"无真实外部数据"}],
                            "persona":{"quadrant":["合成受访者"]},"quotes":["先核实来源，再记录结果。"]}
                    out={"role":"assistant","content":json.dumps(output,ensure_ascii=False)};done="stop"
                else:
                    child="generateCaseReport" in tools;parent=alias in tools
                    assert child != parent
                    stage="child_report" if child else "parent_report"
                    call_id=("uvpc114-child-report-" if child else "uvpc114-parent-report-")+str(source["round"])
                    actual=[m for m in messages if m.get("role")=="tool" and m.get("tool_call_id")==call_id]
                    if not actual:
                        args={"caseId":cid,"assetId":aid} if child else {
                            "instruction":f"请为本人已授权的访谈案例 {cid} 的同案资料 {aid} 生成访谈报告，只返回原报告任务回执。",
                            "context":{"forceAsyncA2a":True}}
                        fn="generateCaseReport" if child else alias
                        out={"role":"assistant","content":None,"tool_calls":[{"id":call_id,"type":"function","function":{"name":fn,"arguments":json.dumps(args,ensure_ascii=False)}}]};done="tool_calls"
                        stage+="_tool"
                    else:
                        assert len(actual)==1
                        original=receipt(actual[0]["content"])
                        assert original is not None,"工具未返回真实报告任务"
                        payload={"contentType":"interview.report-task","summary":"实际访谈报告原任务已受理",**original}
                        out={"role":"assistant","content":json.dumps(payload,ensure_ascii=False)};done="stop"
                        stage+="_receipt"
                        with observed.open("a") as f:f.write(json.dumps({"stage":stage,"round":source["round"],**original})+"\n")
            if q.get("stream"):
                self.send_response(200);self.send_header("Content-Type","text/event-stream");self.end_headers()
                delta=out if done=="tool_calls" else {"role":"assistant","content":out["content"]}
                for d,finish in ((delta,None),({},done)):
                    frame={"id":"uvpc114-model","object":"chat.completion.chunk","created":int(time.time()),"model":"isolated-loopback","choices":[{"index":0,"delta":d,"finish_reason":finish}]}
                    self.wfile.write(("data: "+json.dumps(frame,ensure_ascii=False)+"\n\n").encode())
                self.wfile.write(b"data: [DONE]\n")
            else:
                frame={"id":"uvpc114-model","object":"chat.completion","created":int(time.time()),"model":"isolated-loopback","choices":[{"index":0,"message":out,"finish_reason":done}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
                raw=json.dumps(frame,ensure_ascii=False).encode()
                self.send_response(200);self.send_header("Content-Type","application/json");self.send_header("Content-Length",str(len(raw)));self.end_headers();self.wfile.write(raw)
            if stage=="report_worker" or stage.endswith("_tool"):
                with observed.open("a") as f:f.write(json.dumps({"stage":stage,"round":source["round"]})+"\n")
            print("UVPC114_MODEL_OBSERVED",stage,flush=True)
        except (BrokenPipeError,ConnectionResetError):
            print("UVPC114_MODEL_ORIGINAL_CONNECTION_CLOSED",stage,flush=True)
        except (AssertionError,ValueError,KeyError,TypeError,AttributeError):
            print("UVPC114_MODEL_CONTRACT_FAILED",stage,flush=True)
            self.send_error(400,"isolated report model contract mismatch")
ThreadingHTTPServer(("127.0.0.1",port),Handler).serve_forever()
