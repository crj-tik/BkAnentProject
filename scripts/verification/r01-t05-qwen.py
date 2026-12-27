"""在独占的 r01 临时依赖上运行 T05-DEV。固定 A 和评测器，仅在测试类路径接入千问。"""
import argparse
import io
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import tarfile
import time

t05 = runpy.run_path(str(Path(__file__).with_name("r01-t05.py")))
git, docker, require, ROOT = (t05[k] for k in ("git", "docker", "require", "ROOT"))
TOOLS = "6dd1d22e4408a9018134356ca963c78f2535050e"
CLIENT = "8fce4ca974948528ec35914397a1670733e519f1"
SOURCE = "rag-service/src/main/java/com/bkanent/rag"
TARGET = "rag_qwen37_v1_98e10b8bf48b47c55e569658cb391787e7572a8f1a1a74ac65bea82504bb5ab8"
EXECUTION = "505e0954be99c0991f370680b8eb319d3514d8c9152ef704dac934edd5954c87"
PAIR = "d8736e32f1d326c88475c12372008d850482985e26ccfca20acf9fe4b011f0c1"
ORIGIN = "https://cn-beijing.maas.qianwenaiapi.com"
MAPPING = {
    "rag_listing_knowledge_sf_bge_m3_v1": TARGET,
    "rag_listing_knowledge_v1": TARGET,
    "siliconflow-bge-reranker-v2-m3-relevance-v1": "qwen3.7-text-rerank-relevance-v1",
    "https://api.siliconflow.cn/v1/embeddings": ORIGIN + "/compatible-mode/v1/embeddings",
    "https://api.siliconflow.cn/v1/rerank": ORIGIN + "/compatible-api/v1/reranks",
    "BAAI/bge-m3": "qwen3.7-text-embedding",
    "BAAI/bge-reranker-v2-m3": "qwen3.7-text-rerank",
    "b358467ed45cae703b7a703425f9f874deceaca0c42285205d1248fc0bd2b250": EXECUTION,
}


def replace(source, old, new, count=1):
    require(source.count(old) == count, "Unexpected frozen source: " + old)
    return source.replace(old, new)


def sources():
    # 固定测试源单独编译。RagDevRun 也需重编，以免兼容检查内联旧评分常量。计分和逐轮停止点不改。
    files = {}
    for name in ("RagDataset", "RagBaselineFlow", "RagBaselineStores", "RagDevBaseline", "RagDevModels",
                 "RagDevCallLog", "RagDevRun"):
        source = git("show", f"{TOOLS}:{t05['EVAL']}/{name}.java").decode()
        for old, new in MAPPING.items():
            source = source.replace(old, new)
        files[name] = source
    files["RagDevModels"] = replace(files["RagDevModels"], "body.size() != 3",
                                    'body.size() != 4 || !body.path("dimensions").isInt()'
                                    ' || body.get("dimensions").intValue() != 1024')
    log = replace(files["RagDevCallLog"], '"x-siliconcloud-trace-id"', '"x-request-id"')
    for helper in ("RagDevOutputGuard", "RagDevEmbeddingEvidence"):
        files[helper] = (ROOT / t05["EVAL"] / (helper + ".java")).read_text(encoding="utf-8")
    log = replace(log, 'String rpc, long started)', 'String rpc, long started, String requestHash)')
    log = replace(log, 'new Call(id, purpose, rpc, System.nanoTime())',
                  'new Call(id, purpose, rpc, System.nanoTime(), digest(bytes))')
    log = replace(log, '"requestSha256", digest(bytes)',
                  '"clientRequestId", request.getHeaders().getFirst("X-Request-ID"), '
                  '"requestSha256", call.requestHash()')
    log = replace(log, 'private int outputs;', 'private final RagDevOutputGuard guard = new RagDevOutputGuard();\n'
                  '    private final RagDevEmbeddingEvidence evidence = new RagDevEmbeddingEvidence();\n'
                  '    private int outputs;')
    log = replace(log, 'outputs++;', '''outputs++;
        try {
            if (embedding && !hash.equals(check.referenceSha256())) {
                throw new IllegalStateException("模型原始响应与实际向量不符");
            }
            guard.check(call.id(), call.purpose(), call.requestHash(), hash);
        } catch (RuntimeException drift) {
            broken = true;
            throw drift;
        }''')
    files["RagDevCallLog"] = replace(log, 'event(call, "OUTPUT", Map.of(', '''var reply = R01T05Qwen.consume();
        RagDevEmbeddingEvidence.Evidence check;
        try {
            check = embedding ? evidence.inspect(call.id(), call.purpose(), call.requestHash(), reply.embeddingBody()) : null;
        } catch (RuntimeException invalid) {
            broken = true;
            throw invalid;
        }
        event(call, "OUTPUT", Map.of("clientRequestId", reply.client(), "vectorCheck", embedding ? check : Map.of(),
                "responseIdSha256", reply.provider(), "responseSha256", reply.payload(), ''')
    runner = replace(files["RagDevBaseline"], '"PREFLIGHT", "VERIFY_LOADED"', '"PREFLIGHT", "VERIFY_LOADED", "CREATE"')
    runner = replace(runner, 'if (window != null) env.setProperty("SILICONFLOW_API_KEY", apiKey);', '')
    runner = replace(runner, 'String apiKey = window == null ? null : input.readLine();',
                     'String apiKey = window == null ? null : input.readLine();\n'
                     '            String proof = window == null ? null : input.readLine();')
    runner = replace(runner, 'ctx.getBeanFactory().addBeanPostProcessor(models);',
                     'ctx.getBeanFactory().addBeanPostProcessor(new R01T05Qwen(ctx, env, apiKey, proof));\n'
                     '                ctx.getBeanFactory().addBeanPostProcessor(models);')
    runner = replace(runner, 'stage = "ES_SCHEMA";', '''if ("CREATE".equals(args[0])) {
                    stage = "CREATE_ES";
                    ctx.getBean(ElasticsearchProjectionStore.class).provision(space);
                    stage = "CREATE_MILVUS";
                    ctx.getBean(SpringAiMilvusDocumentStore.class).provision(SPACE);
                }
                stage = "ES_SCHEMA";''')
    runner = replace(runner, 'sha256-f32be-milvus-v2', 'sha256-f32be-milvus-qwen-v3')
    files["RagDevBaseline"] = replace(runner, "Milvus / SiliconFlow", "Milvus / Qwen " + CLIENT)
    files["R01T05Qwen"] = Path(__file__).with_name("R01T05Qwen.java").read_text(encoding="utf-8")
    for path in ("model/PairedRagModels", "model/ListingModelPlan", "security/http/RagModelBudget"):
        files[Path(path).name] = git("show", f"{CLIENT}:{SOURCE}/{path}.java").decode()
    # A 尚无嵌套派发守卫。保留两处时限检查，额度与外发许可由 A 的逐请求拦截器检查。
    files["PairedRagModels"] = replace(files["PairedRagModels"], "RagHttpDeadline.checkDispatch();",
                                       "RagHttpDeadline.remainingNanos(RagHttpDeadline.capture("
                                       "java.time.Duration.ofSeconds(8)));", 2)
    files["PairedRagModels"] = replace(files["PairedRagModels"], "return result.value();",
                                       'com.bkanent.rag.evaluation.R01T05Qwen.link(id, '
                                       'hash(response.path("id").textValue()), hash(payload), embedding ? payload : null); '
                                       'return result.value();')
    return files


def compile_adapter(cid, module, cp):
    data = io.BytesIO()
    with tarfile.open(fileobj=data, mode="w") as archive:
        for name, source in sources().items():
            encoded = source.encode()
            info = tarfile.TarInfo("qwen-src/" + name + ".java")
            info.size = len(encoded)
            archive.addfile(info, io.BytesIO(encoded))
    docker("exec", "-i", "-w", module, cid, "tar", "-xf", "-", data=data.getvalue())
    subprocess.run(["docker", "exec", "-w", module, cid, "sh", "-ec",
                    'javac -J-Xmx320m -proc:none -encoding UTF-8 -cp "$1" -d qwen-classes qwen-src/*.java',
                    "compile", cp], check=True, timeout=60)
    return module + "/qwen-classes:" + cp


def workbench(project):
    require(re.fullmatch(r"bk-rag-dev-r01-t05-qwen[0-9]{2,6}", project), "Expected isolated Qwen project")
    network = project + "_bk"
    net, = json.loads(docker("network", "inspect", network))
    require(net["Labels"]["com.docker.compose.project"] == project and len(net["Containers"]) == 6,
            "Unexpected network")
    fields = '[{{json .Id}},{{json .Config.Labels}},{{json .Mounts}},{{json .NetworkSettings.Networks}},' \
             '{{json .HostConfig.PortBindings}},{{json .State.Health.Status}}]'
    members = [json.loads(line) for line in docker("inspect", "--type", "container", "--format", fields,
                                                  *net["Containers"]).splitlines()]
    for service, path, volume in (("mysql", "/var/lib/mysql", "mysql-data"),
                                  ("elasticsearch", "/usr/share/elasticsearch/data", "elasticsearch-data"),
                                  ("milvus", "/var/lib/milvus", "milvus-data"),
                                  ("milvus-etcd", "/etcd", "milvus-etcd-data"),
                                  ("milvus-minio", "/data", "milvus-minio-data"),
                                  ("rag-workbench", "/workspace/rag-service/target", "work")):
        matches = [m for m in members if service in (m[3][network]["Aliases"] or [])]
        require(len(matches) == 1, "Missing or duplicate alias " + service)
        cid, labels, mounts, networks, ports, health = matches[0]
        require(labels["com.docker.compose.project"] == project and labels["com.docker.compose.service"] == service
                and list(networks) == [network] and not ports and health == "healthy"
                and any(m["Destination"] == path and m.get("Name") == project + "_" + volume for m in mounts),
                "Unexpected identity " + service)
    return cid


def check_stores(cid, mode):
    password = t05["bench"]["password"]()
    probe = docker("exec", "-i", cid, "java", "-cp", "/home/ubuntu/.m2/repository/com/mysql/mysql-connector-j/8.4.0/*",
                   "scripts/verification/R01ControlProbe.java", data=password)
    expected = (120, 140) if mode == "VERIFY_LOADED" else (0, 0)
    for table, rows in zip(("rag_document_state", "rag_index_event"), expected):
        require(f"bk_rag.{table} rows={rows}\n".encode() in probe, "Unexpected ledger")
    indices = docker("exec", cid, "curl", "-fsS", "http://elasticsearch:9200/_cat/indices?h=index").decode().split()
    collections = json.loads(docker("exec", cid, "curl", "-fsS", "-H", "Content-Type: application/json",
                                    "-d", "{}", "http://milvus:19530/v2/vectordb/collections/list"))
    names = [] if mode == "CREATE" else [TARGET]
    require(indices == names and collections == {"code": 0, "data": names}, "Unexpected physical targets")
    return password


def permit(record, project, sha, now):
    args = t05["permit"](record, sha, now)
    require(record.get("project") == project and record.get("provider") == "qwen"
            and record.get("execution") == EXECUTION, "Unexpected Qwen run")
    previous = record.get("previousAttempts")
    require(type(previous) is int and previous >= 4 and previous + record["maxAttempts"] <= 1300,
            "Probe budget missing")
    require(re.fullmatch(PAIR + r"(\.[0-9a-f]{64}){2}", record.get("verifiedPair", "")),
            "Missing double-probe confirmation")
    return args


def credentials(proof):
    names = ("RAG_MODEL_PROVIDER", "RAG_QWEN_LEDGER_MODE", "RAG_QWEN_API_KEY", "RAG_QWEN_VERIFIED_PAIR")
    projection = {"services": {"probe": {"image": "scratch", "environment": {
        k: "$" + "{" + k + ":?}" for k in names}}}}
    result = subprocess.run(["docker", "compose", "--env-file", ".env", "-f", "-", "config", "--format", "json"],
                            cwd=ROOT, input=json.dumps(projection).encode(), capture_output=True, timeout=20,
                            env={k: v for k, v in os.environ.items() if k.upper() not in names})
    require(result.returncode == 0, "Qwen settings missing")
    env = json.loads(result.stdout)["services"]["probe"]["environment"]
    provider, mode, key, confirmed = [env[k] for k in names]
    require(provider == "qwen" and mode == "fresh" and confirmed == proof
            and re.fullmatch(r"[!-~]{1,4096}", key), "Qwen configuration changed")
    return (key + "\n" + confirmed + "\n").encode()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("project")
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--approval", type=Path, help="已批准且有双轮确认值的本次真实开发组窗口")
    group.add_argument("--create", type=Path, help="凭建库许可创建空索引、集合，不读取模型密钥")
    group.add_argument("--verify-loaded", action="store_true", help="只读复核装载，无模型调用")
    opts = parser.parse_args()
    path = opts.approval or opts.create
    mode = "CREATE" if opts.create else "VERIFY_LOADED" if opts.verify_loaded else "PREFLIGHT"
    sha = git("rev-parse", "HEAD").decode().strip()
    if path:
        require(not git("status", "--porcelain"), "Expected clean tooling")
        record = json.loads(path.read_text(encoding="utf-8"))
        permit(record, opts.project, sha, int(time.time()))
        require(not opts.create or record.get("createTargets") is True, "Missing create permission")
    cid = workbench(opts.project)
    work = docker("exec", cid, "mktemp", "-d", t05["TARGET"] + "/t05.XXXXXXXX").decode().strip()
    require(re.fullmatch(re.escape(t05["TARGET"]) + r"/t05\.[A-Za-z0-9]{8}", work), "Unexpected build path")
    module, cp = t05["build"](cid, work, TOOLS)
    cp = compile_adapter(cid, module, cp)
    require(cid == workbench(opts.project), "Workbench changed")
    secret = check_stores(cid, mode)
    args = [mode]
    if path:
        require(git("rev-parse", "HEAD").decode().strip() == sha and not git("status", "--porcelain"),
                "Tools changed")
        allowed = permit(record, opts.project, sha, int(time.time()))
        if opts.approval:
            args = allowed
            secret += credentials(record["verifiedPair"])
    print("T05 Qwen", "DEV" if opts.approval else mode, "module=" + module, flush=True)
    result = subprocess.run(["docker", "exec", "-i", "-w", module, cid, "java", "-Xmx384m", "-cp", cp,
                             "com.bkanent.rag.evaluation.RagDevBaseline", *args],
                            input=secret, cwd=ROOT, capture_output=True, timeout=7320 if opts.approval else 120)
    for line in result.stdout.splitlines():
        if line.startswith(b"T05 "):
            print(line.decode())
    require(result.returncode == 0, "T05 failed, application logs withheld")


if __name__ == "__main__":
    main()
