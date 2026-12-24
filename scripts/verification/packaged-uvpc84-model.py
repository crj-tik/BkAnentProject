"""仅替代本轮合成模型选择，合法已确认访谈与真实工具/归档不模拟。只输出固定阶段，不输出任何消息/原凭据。"""
from http.server import ThreadingHTTPServer, BaseHTTPRequestHandler
from pathlib import Path
import hashlib, json, re, sys, time

w=Path(sys.argv[1]); port=int(sys.argv[2])
assert w.is_dir() and 1024<port<65536
alias="a2a_"+hashlib.sha256(b"a2a:interview-agent").hexdigest()[:24]
observed=w/"uvpc84-model-observed"
sensitive={"credential","ticket","token","accesstoken","refreshtoken","authorization","authproof","requestproof","authbeacon","privatekey"}

def read_request(h, stream):
    length=h.get("Content-Length")
    if length is not None:
        assert length.isdecimal() and 0<int(length)<=2000000
        data=stream.read(int(length)); assert len(data)==int(length)
        return data
    assert h.get("Transfer-Encoding","").lower()=="chunked"
    data=bytearray()
    while True:
        line=stream.readline(32)
        assert re.fullmatch(rb"[0-9a-fA-F]{1,8}\r\n",line)
        n=int(line,16)
        if not n:
            assert stream.read(2)==b"\r\n" and data
            return bytes(data)
        assert len(data)+n<=2000000
        part=stream.read(n);assert len(part)==n and stream.read(2)==b"\r\n"
        data.extend(part)

def scan(value, sid, depth=0):
    assert depth<24
    if isinstance(value,dict):
        for k,v in value.items():
            key=re.sub(r"[^A-Za-z0-9]","",k).lower()
            if key in sensitive: assert v in (None,"")
            if key=="credentialclaimpath": assert v==f"/interviews/{sid}/credentials"
            scan(v,sid,depth+1)
    elif isinstance(value,list):
        for v in value:scan(v,sid,depth+1)
    elif isinstance(value,str):
        assert "synthetic-loopback" not in value
        # 只解析工具返回的真实业务 JSON 投影，不生成/读出票据。
        if value.strip().startswith(("{","[")):
            try: decoded=json.loads(value)
            except ValueError:return
            if not isinstance(decoded,str):scan(decoded,sid,depth+1)

def find_original(value,sid,depth=0):
    if depth>20:return None
    if isinstance(value,str):
        if not value.strip().startswith(("{","[")):return None
        try:return find_original(json.loads(value),sid,depth+1)
        except ValueError:return None
    if isinstance(value,dict):
        if value.get("entryPath")==f"/interviews/{sid}" and str(value.get("sessionId"))==str(sid) and value.get("status")=="IN_PROGRESS":
            return {k:value[k] for k in ("sessionId","status","entryPath")}
        for v in value.values():
            found=find_original(v,sid,depth+1)
            if found:return found
    if isinstance(value,list):
        for v in value:
            found=find_original(v,sid,depth+1)
            if found:return found
    return None

class Handler(BaseHTTPRequestHandler):
    def log_message(self,*_):pass
    def do_GET(self):
        self.send_response(200 if self.path=="/fixture-ready" else 404);self.end_headers()
    def do_POST(self):
        stage="framing"
        try:
            assert self.path.endswith("/chat/completions")
            data=read_request(self.headers,self.rfile)
            assert b"synthetic-loopback" not in data
            q=json.loads(data); messages=q["messages"]
            sid=json.loads((w/"interview52-witness.json").read_text())["agentSid"]
            tools={x["function"]["name"] for x in q.get("tools",[])}
            child="startInterviewSession" in tools
            parent=alias in tools
            assert child != parent
            stage="normal_tool_contract"
            actual=[m for m in messages if m.get("role")=="tool"]
            call_id="uvpc84-child-tool" if child else "uvpc84-parent-tool"
            result=next((m["content"] for m in actual if m.get("tool_call_id")==call_id),None)
            if result is None:
                args={"sessionId":sid} if child else {"instruction":f"请打开已确认题单的本人访谈场次 {sid}，只返回实际入口与状态。"}
                fn="startInterviewSession" if child else alias
                out={"role":"assistant","content":None,"tool_calls":[{"id":call_id,"type":"function",
                     "function":{"name":fn,"arguments":json.dumps(args,ensure_ascii=False)}}]}
                done="tool_calls"; stage="child_tool" if child else "parent_tool"
            else:
                stage="actual_tool_response"
                scan(result,sid)
                found=find_original(result,sid)
                assert found is not None
                # 正常安全导航来自原工具真实返回，未自行假造会话、状态或凭据。
                payload={"contentType":"interview.entry-ref","summary":"实际访谈入口已核实",**found}
                out={"role":"assistant","content":json.dumps(payload,ensure_ascii=False)}
                if child: assert q.get("stream") is True
                done="stop"; stage="child_post_tool" if child else "parent_post_tool"
            if q.get("stream"):
                self.send_response(200);self.send_header("Content-Type","text/event-stream");self.end_headers()
                delta=dict(out)
                if "tool_calls" in delta: delta["tool_calls"]=[dict(c,index=i) for i,c in enumerate(delta["tool_calls"])]
                if child and result is not None:
                    content=out["content"]
                    half=len(content)//2
                    # 合法普通结果自然分片，确认真实子模型流而非阻塞适配。
                    frames=(({"role":"assistant","content":content[:half]},None),({"content":content[half:]},None),({},done))
                else: frames=((delta,None),({},done))
                for d,finish in frames:
                    chunk={"id":"uvpc84-local","object":"chat.completion.chunk","created":int(time.time()),
                           "model":"isolated-loopback","choices":[{"index":0,"delta":d,"finish_reason":finish}]}
                    self.wfile.write(("data: "+json.dumps(chunk,ensure_ascii=False)+"\n\n").encode())
                self.wfile.write(b"data: [DONE]\n\n")
            else:
                full={"id":"uvpc84-local","object":"chat.completion","created":int(time.time()),
                      "model":"isolated-loopback","choices":[{"index":0,"message":out,"finish_reason":done}],
                      "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
                output=json.dumps(full,ensure_ascii=False).encode()
                self.send_response(200);self.send_header("Content-Type","application/json")
                self.send_header("Content-Length",str(len(output)));self.end_headers();self.wfile.write(output)
            with observed.open("a") as f:
                f.write(stage+"\n")
                if child and result is not None and q.get("stream") is True:f.write("child_post_tool_stream\n")
            print("UVPC84_MODEL_OBSERVED",stage,flush=True)
        except (AssertionError,ValueError,KeyError,TypeError,StopIteration,AttributeError):
            print("UVPC84_MODEL_CONTRACT_FAILED",stage,flush=True)
            self.send_error(400,"isolated model contract mismatch")

ThreadingHTTPServer(("127.0.0.1",port),Handler).serve_forever()
