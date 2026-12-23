"""只替代模型选择，真实 Supervisor 工具、身份、存储均由正常服务执行。"""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import hashlib
import json
import re
import sys
import time

w = Path(sys.argv[1])
assert (w / "promotion76-isolated").is_file()

def capability(tool):
    return "mcp_" + hashlib.sha256(("mcp:marketing-mcp-server:" + tool).encode()).hexdigest()[:24]

current = {capability(tool) for tool in ("createMarketingContentDraft", "getMarketingCampaignReceipt")}
retired = {capability(tool) for tool in ("prepareMarketingCampaign", "confirmMarketingCampaign",
                                       "reconcileMarketingCampaignAttempt")}
tag = "PROMOTION76 "
max_body = 2_000_000


def read_body(headers, stream):
    lengths = headers.get_all("Content-Length", [])
    encodings = headers.get_all("Transfer-Encoding", [])
    if lengths and not encodings:
        if len(lengths) != 1 or not re.fullmatch(r"[0-9]{1,7}", lengths[0]):
            raise ValueError("fixed_length")
        size = int(lengths[0])
        if not 0 < size < max_body:
            raise ValueError("fixed_length")
        data = stream.read(size)
        if len(data) != size:
            raise ValueError("fixed_length")
        return data, "fixed"
    # Spring/Apache 的流式 JSON 写入通常没有 Content-Length。夹具须按真实 HTTP 分块读取。
    if lengths or len(encodings) != 1 or encodings[0].lower() != "chunked":
        raise ValueError("framing")
    data = bytearray()
    while True:
        line = stream.readline(14)
        if not re.fullmatch(rb"[0-9a-fA-F]{1,8}\r\n", line):
            raise ValueError("chunk_header")
        size = int(line, 16)
        if size == 0:
            if stream.read(2) != b"\r\n" or not data:
                raise ValueError("chunk_end")
            return bytes(data), "chunked"
        if len(data) + size >= max_body:
            raise ValueError("chunk_limit")
        part = stream.read(size)
        if len(part) != size or stream.read(2) != b"\r\n":
            raise ValueError("chunk_body")
        data.extend(part)


class Model(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass  # 不能输出请求、正文、会话内容或凭据。

    def do_POST(self):
        stage = "path"
        framing = "unknown"
        try:
            assert self.path.endswith("/chat/completions")
            stage = "http_framing"
            body, framing = read_body(self.headers, self.rfile)
            stage = "request_json"
            query = json.loads(body)
            assert query.get("stream") is not True
            stage = "submitted_user_message"
            messages = query["messages"]
            user = next(m["content"] for m in reversed(messages)
                        if m.get("role") == "user" and isinstance(m.get("content"), str))
            is_studio = ((w / "studio41-approval-binding").is_file() or (w / "studio54-pagination").is_file()) and user.startswith("STUDIO41 ")
            if is_studio:
                sequence = json.loads(user[len("STUDIO41 "):])
                assert isinstance(sequence, list) and 1 <= len(sequence) <= 2
                # 两轮实际工具响应源自真实 Graph；只替代合成模型的下一步选择。
                seen = {m.get("tool_call_id") for m in messages if m.get("role") == "tool"}
                index = sum(f"studio41-call-{i}" in seen for i in range(len(sequence)))
                done_already = index == len(sequence)
                tool, args = sequence[min(index, len(sequence) - 1)]
                call_id = f"studio41-call-{index}"
            else:
                assert user.startswith(tag)
                tool, args = json.loads(user[len(tag):])
                done_already = any(m.get("role") == "tool" for m in messages)
                call_id = "promotion76-call"
            name = capability(tool)
            stage = "visible_tool_contract"
            found = {f["function"]["name"] for f in query["tools"]}
            # 即使远端兼容目录仍列旧工具，正式 Supervisor 不能将它们交给模型。
            assert not found.intersection(retired)
            assert name in current
            output = {"role": "assistant", "content": "promotion76-observed"}
            done = "stop"
            if name not in found:
                output["content"] = "promotion76-capability-unavailable"
            elif not done_already:
                output = {"role": "assistant", "content": None, "tool_calls": [{
                    "id": call_id, "type": "function",
                    "function": {"name": name, "arguments": json.dumps(args, ensure_ascii=False)}
                }]}
                done = "tool_calls"
            result = {"id": "isolated-promotion76", "object": "chat.completion", "created": int(time.time()),
                      "model": "isolated-model", "choices": [{"index": 0, "message": output, "finish_reason": done}],
                      "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}}
            data = json.dumps(result).encode()
            print("PROMOTION76_MODEL_FIXTURE_ACCEPTED", framing, flush=True)
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
        except (AssertionError, AttributeError, KeyError, StopIteration, ValueError, TypeError):
            # 只记录固定阶段和报文类型，不输出序列化请求或工具参数。
            print("PROMOTION76_MODEL_FIXTURE_REJECTED", stage, framing, flush=True)
            self.send_error(400, "isolated fixture contract mismatch")


with ThreadingHTTPServer(("127.0.0.1", 0), Model) as server:
    (w / "promotion76-model-port").write_text(str(server.server_port))
    server.serve_forever()
