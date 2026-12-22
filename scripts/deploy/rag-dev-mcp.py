"""从仓库根目录运行；--verify-only 只验收已启动的 r01 MCP。"""

import argparse
import http.client
import json
import os
import re
import subprocess
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
PROJECT = "bk-rag-dev-r01"
COMPOSE = ["docker", "compose", "--project-directory", ".", "--env-file", ".env", "-p", PROJECT,
           "-f", "docker-compose.r01.yml"]


def require(condition, message):
    if not condition:
        raise SystemExit(message)


def verify(settings):
    def request(path, payload=None, auth=True, version=None):
        headers = {"Accept": "application/json, text/event-stream"}
        if auth:
            headers["Authorization"] = "Bearer " + settings["MYSQL_MCP_TOKEN"]
        if version:
            headers["MCP-Protocol-Version"] = version
        if payload is not None:
            headers["Content-Type"] = "application/json"
        # 只连宿主回环，不走代理、不跟随重定向、不打印请求头或原始响应。
        client = http.client.HTTPConnection("127.0.0.1", 18081, timeout=10)
        try:
            client.request("GET" if payload is None else "POST", path,
                           None if payload is None else json.dumps(payload), headers)
            response = client.getresponse()
            return response.status, response.read()
        finally:
            client.close()

    require(request("/healthz", auth=False)[0] == 401, "Unauthenticated health request was not denied")
    status, body = request("/healthz")
    require(status == 200 and json.loads(body).get("status") == "UP", "Database-backed health check failed")
    version = None
    seq = 0

    def rpc(method, params):
        nonlocal seq
        seq += 1
        status, body = request("/mcp", {"jsonrpc": "2.0", "id": seq, "method": method, "params": params},
                               version=version)
        require(status == 200, f"{method}: HTTP {status}")
        reply = json.loads(body)
        require(reply.get("id") == seq and "result" in reply, f"{method}: unexpected JSON-RPC response")
        return reply["result"]

    result = rpc("initialize", {"protocolVersion": "2025-06-18", "capabilities": {},
                                "clientInfo": {"name": "r01-probe", "version": "1"}})
    require(result["serverInfo"]["name"] == "bk-mysql-readonly", "Unexpected MCP server")
    version = result["protocolVersion"]
    require(request("/mcp", {"jsonrpc": "2.0", "method": "notifications/initialized"}, version=version)[0] == 202,
            "MCP initialized notification rejected")
    tools = {tool["name"] for tool in rpc("tools/list", {})["tools"]}
    require(tools == {"list_databases", "list_tables", "describe_table", "query"}, "Unexpected MCP tool set")
    database = (settings["MYSQL_MCP_DATABASES"] or settings["MYSQL_MCP_DATABASE_CEILING"]).split(",")[0]
    query = {"name": "query", "arguments": {"database": database, "sql": "SELECT 1"}}
    status, _ = request("/mcp", {"jsonrpc": "2.0", "id": seq + 1, "method": "tools/call", "params": query},
                        auth=False, version=version)
    require(status == 401, "Unauthenticated tools/call was not denied")
    result = rpc("tools/call", query)
    require(not result.get("isError"), "Authenticated tools/call returned an error")
    data = result.get("structuredContent") or json.loads(result["content"][0]["text"])
    require(data == {"columns": ["1"], "rows": [[1]], "truncated": False}, "Unexpected SELECT 1 result")
    # 空条件及专用占位表不触及业务行；必须返回解析层拒绝，而不是 MySQL 错误。
    query["arguments"]["sql"] = "DELETE FROM mcp_probe_no_such_table WHERE 1=0"
    result = rpc("tools/call", query)
    require(result.get("isError") and any("Only a single SELECT query" in item.get("text", "")
                                          for item in result["content"]), "Write was not rejected by MCP policy")
    print(f"127.0.0.1:18081 health=200/UP unauthenticated_health=401 MCP={version} tools={len(tools)} "
          "unauthenticated_call=401 SELECT_1=[[1]] write=denied-before-SQL")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--verify-only", action="store_true")
    args = parser.parse_args()
    require(Path.cwd().resolve() == ROOT, "Run from the repository root")
    # 凭据与构建配置只取根 .env，验证入口不能清理同项目的其它服务。
    env = {k: v for k, v in os.environ.items() if not k.startswith("MYSQL_MCP_")
           and k not in {"APP_VERSION", "MYSQL_ROOT_PASSWORD"}}
    env.update(COMPOSE_IGNORE_ORPHANS="true", COMPOSE_REMOVE_ORPHANS="false")

    def compose(*args, capture=False):
        return subprocess.run([*COMPOSE, *args], check=True, env=env, stdout=subprocess.PIPE if capture else None)

    # 配置内含口令，只在内存中取用；不要向终端输出 compose config。
    model = json.loads(compose("config", "--format", "json", "mysql-mcp", capture=True).stdout)
    service = model["services"]["mysql-mcp"]
    require(re.fullmatch(r"python:[\w.-]+@sha256:[a-f0-9]{64}", service["build"]["args"]["PYTHON_IMAGE"]),
            "Expected digest-pinned Python base image")
    settings = service["environment"]
    require(len(settings["MYSQL_MCP_TOKEN"].encode()) >= 32, "MCP token must be at least 32 bytes")
    # 先核对现有 MySQL 的 Compose 归属和网络，再允许 init 使用 root 凭据。
    network = PROJECT + "_bk"
    require(settings["MYSQL_HOST"] == "mysql" and model["networks"]["bk"]["name"] == network,
            "Unexpected MCP database route")

    def running(name):
        cid = compose("ps", "-q", name, capture=True).stdout.decode().strip()
        require(re.fullmatch("[a-f0-9]{12,64}", cid), "Expected a unique running " + name)
        live, = json.loads(subprocess.check_output(["docker", "inspect", "--type", "container", cid]))
        labels = live["Config"]["Labels"]
        require(labels["com.docker.compose.project"] == PROJECT and labels["com.docker.compose.service"] == name
                and Path(labels["com.docker.compose.project.working_dir"]).resolve() == ROOT
                and live["State"]["Health"]["Status"] == "healthy"
                and set(live["NetworkSettings"]["Networks"]) == {network}, "Unexpected r01 identity: " + name)
        return live

    target = running("mysql")
    require(any(m["Destination"] == "/var/lib/mysql" and m.get("Name") == PROJECT + "_mysql-data"
                for m in target["Mounts"]), "Expected original r01 MySQL volume")
    # MYSQL_HOST 改用服务别名，必须排除旧容器仍在同网宣告 mysql 的情况。
    net, = json.loads(subprocess.check_output(["docker", "network", "inspect", network]))
    require(net["Labels"]["com.docker.compose.project"] == PROJECT
            and net["Labels"]["com.docker.compose.network"] == "bk", "Unexpected r01 network owner")
    addresses = subprocess.check_output([
        "docker", "inspect", "--type", "container", "--format",
        '[{{json .Id}},{{json (index .NetworkSettings.Networks "bk-rag-dev-r01_bk").Aliases}}]',
        *net["Containers"],
    ]).splitlines()
    require([cid for cid, aliases in map(json.loads, addresses) if "mysql" in (aliases or [])] == [target["Id"]],
            "Missing or ambiguous r01 MySQL alias")
    if not args.verify_only:
        compose("build", "mysql-mcp")
        compose("run", "--rm", "--no-deps", "-T", "mysql-mcp-init")
        compose("up", "-d", "--no-deps", "--no-build", "--wait", "--wait-timeout", "90", "mysql-mcp")
    mcp = running("mysql-mcp")
    require(mcp["NetworkSettings"]["Ports"]["8000/tcp"] == [{"HostIp": "127.0.0.1", "HostPort": "18081"}]
            and "MYSQL_HOST=mysql" in mcp["Config"]["Env"] and "MYSQL_USER=mcp_ro" in mcp["Config"]["Env"],
            "Unexpected MCP listener or database identity")
    verify(settings)


if __name__ == "__main__":
    main()
