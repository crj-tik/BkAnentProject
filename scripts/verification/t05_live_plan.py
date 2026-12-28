"""生成独立的 LIVE 候选部署计划。只展开 Compose，不读开发 .env，不拉镜像、不建资源。"""
import argparse
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import tempfile

import yaml

HERE = Path(__file__).resolve().parent
SOURCE = runpy.run_path(str(HERE / "t05_live_candidate.py"))
APPS, INFRA = SOURCE["APPS"], SOURCE["CHECK"]["INFRA"]
HOST = "cn-beijing.maas.qianwenaiapi.com"
PAIR = "3ff056002cdf36a4629a8f1d10550c9bf9f00c855f1bb7f29cfef803622e3cc0"
SCORE = "qwen3.7-text-rerank-relevance-v1"
SOURCE_SHA = "c22fe38f0fcd7a75428cf33854e504fb45d226f454294ec8f9f0561c24677ebc"
TARGET = "/run/t05/listing-source.json"
IDS = " ".join(name + ".yaml" for name in APPS)
VERSIONS = {"agent-service": "AGENT_RAG_VERSIONED_AUTHORIZATION_REQUIRED",
            "listing-master-service": "LISTING_RAG_VERSIONED_AUTHORIZATION_REQUIRED",
            "memory-service": "MEMORY_RAG_VERSIONED_AUTHORIZATION_REQUIRED",
            "rag-service": "RAG_VERSIONED_AUTHORIZATION_ENABLED"}
PRIVATE = tuple(ipaddress.ip_network(block) for block in ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16"))


def required(key):
    return "$" + "{" + key + ":?LIVE requires " + key + "}"


def definition(root, project, subnet, auth, ledger, image, policy="STRICT"):
    network = ipaddress.IPv4Network(subnet)
    if (not re.fullmatch(r"bk-rag-live-[a-z][a-z0-9-]{2,24}", project)
            or network.prefixlen != 24 or not any(network.subnet_of(cidr) for cidr in PRIVATE)
            or auth not in ("legacy", "versioned")
            or policy not in ("STRICT", "ALLOW_DEGRADED")
            or ledger not in ("fresh", "resume") or not re.fullmatch("live-[a-f0-9]{64}", image)):
        raise ValueError("隔离范围或运行模式不合法")
    base = yaml.safe_load((root / "docker-compose.yml").read_text(encoding="utf-8"))
    services = {name: base["services"][name] for name in APPS + INFRA + ("config-init",)}
    enabled = str(auth == "versioned").lower()
    volumes = {}
    for name, service in services.items():
        for key in ("profiles", "ports", "build", "extra_hosts"):
            service.pop(key, None)
        service["networks"] = ["bk"]
        service["restart"] = "no"
        for mount in service.get("volumes", []):
            path = mount["source"] if isinstance(mount, dict) else mount.split(":")[0]
            if path in base["volumes"]:
                volumes[path] = {}
            elif not path.startswith(("./docker/mysql", "./sql", "./scripts/deploy/", "./.secrets/", "./nacos")) or ".." in path:
                raise ValueError("未核准挂载")
        env = service.get("environment", {})
        if name in APPS:
            service["image"] = "bk-rag-live:" + image
            service["pull_policy"] = "never"
            env.update(MYSQL_HOST="mysql", MYSQL_PORT="3306", MYSQL_USER=required("MYSQL_USER"),
                       MYSQL_PASSWORD=required("MYSQL_PASSWORD"))
        if name in VERSIONS:
            env[VERSIONS[name]] = enabled
        for key in env:
            if key in ("NACOS_SERVER", "NACOS_SERVER_ADDR"):
                env[key] = "nacos:8848"
            elif key == "NACOS_NAMESPACE":
                env[key] = "BK-AGENT"
            elif key in ("DUBBO_REGISTRY_ADDRESS", "RAG_DUBBO_REGISTRY_ADDRESS"):
                env[key] = "nacos://nacos:8848?namespace=BK-AGENT&group=DEFAULT_GROUP"
            elif key in ("REDIS_HOST", "AUTHZ_REDIS_HOST", "SPRING_DATA_REDIS_HOST"):
                env[key] = "redis"
            elif key in ("AGENT_AUTHORIZATION_ENABLED", "AUTH_AUTHORIZATION_ENABLED",
                         "AUTH_AUTHORIZATION_REDIS_ENABLED", "LISTING_AUTHORIZATION_ENABLED",
                         "MEMORY_V2_AUTHORIZATION_CONTEXT_ENABLED"):
                env[key] = enabled
            elif key.endswith("_RAG_RPC_SECRET") or key in ("RAG_AUTH_RPC_SECRET", "AUTH_RAG_RPC_RESPONSE_SECRET",
                                                           "RAG_MEMORY_CANDIDATE_KEY_SECRET"):
                env[key] = required(key)
            elif key == "SYSTEM_MODEL_API_KEY":
                env[key] = "disabled"
            elif key == "SYSTEM_MODEL_BASE_URL":
                env[key] = "http://127.0.0.1:1/v1"
    services["agent-service"]["environment"].update(ROCKETMQ_NAME_SERVER="rocketmq-namesrv:9876",
                                                    MEMORY_SERVICE_BASE_URL="http://memory-service:9011")
    services["config-init"]["environment"]["NACOS_CONFIG_DATA_IDS"] = IDS
    services["config-init"]["volumes"][0] = "./" + project + "-nacos:/config:ro"
    for name in ("agent-service", "listing-master-service", "memory-service"):
        services[name]["environment"]["SPRING_PROFILES_ACTIVE"] = "distributed,t05-live-candidate"
    listing = services["listing-master-service"]
    listing["environment"]["T05_LISTING_SOURCE"] = TARGET
    listing.setdefault("volumes", []).append({
        "type": "bind", "source": "./" + project + "-source.json", "target": TARGET,
        "read_only": True, "bind": {"create_host_path": False}})
    services["memory-service"]["environment"].update(
        T05_PRIVATE_PREFERENCE_POLICY=policy,
        MEMORY_RAG_DOMAIN_SEARCH_ENABLED="true", MEMORY_RAG_SEMANTIC_SCORING_VERSIONS=SCORE)
    rag = services["rag-service"]
    # 仅 RAG 有出口。公网 TLS 白名单和内网 ES 网段由同一份计划派生。
    rag["networks"].append("egress")
    rag["depends_on"].update({name: {"condition": "service_healthy"} for name in ("elasticsearch", "milvus")})
    rag["environment"].update(
        RAG_MODEL_PROVIDER="qwen", RAG_QWEN_EMBEDDING_PROFILE="base64-2560",
        RAG_QWEN_API_KEY=required("RAG_QWEN_API_KEY"), RAG_QWEN_VERIFIED_PAIR=required("RAG_QWEN_VERIFIED_PAIR"),
        RAG_QWEN_LEDGER_MODE=ledger, SILICONFLOW_API_KEY="", RAG_HTTP_ALLOWED_HOSTS="elasticsearch," + HOST,
        RAG_ELASTICSEARCH_URIS="http://elasticsearch:9200", RAG_MILVUS_HOST="milvus", RAG_MILVUS_PORT="19530",
        RAG_MYSQL_USER="rag_runtime", MYSQL_USER="rag_runtime", RAG_MYSQL_PASSWORD=required("RAG_MYSQL_PASSWORD"),
        MYSQL_PASSWORD=required("RAG_MYSQL_PASSWORD"))
    return {"name": project, "services": services, "volumes": volumes,
            "networks": {"bk": {"driver": "bridge", "internal": True, "ipam": {"config": [{"subnet": subnet}]}},
                         "egress": {"driver": "bridge"}}}


def templates(root, subnet):
    selected = {name: (root / "nacos" / name).read_text(encoding="utf-8") for name in IDS.split()}
    original = selected["rag-service.yaml"]
    changed, count = re.subn(r"(?ms)^    allowed-hosts: .*?(?=^  milvus:)",
                             f"    allowed-hosts: [elasticsearch, {HOST}]\n"
                             f"    internal-networks:\n      elasticsearch: [{subnet}]\n", original)
    before = yaml.safe_load(original)
    before["rag"]["http"] = {"mode": "MANAGED_INTERNAL", "allowed-hosts": ["elasticsearch", HOST],
                             "internal-networks": {"elasticsearch": [subnet]}}
    if count != 1 or yaml.safe_load(changed) != before:
        raise ValueError("服务网络约束与模板不一致")
    selected["rag-service.yaml"] = changed
    return selected


def render(root, config):
    # 独立占位环境，既不导入进程中的凭据，也不展开服务身份文件。
    with tempfile.TemporaryDirectory(dir=root) as tmp:
        path = Path(tmp) / "plan.json"
        path.write_text(json.dumps(config), encoding="utf-8")
        keys = set(re.findall(r"\$\{(\w+):\?", path.read_text(encoding="utf-8")))
        env = Path(tmp) / "offline.env"
        env.write_text("".join(key + "=placeholder\n" for key in sorted(keys)), encoding="utf-8")
        allowed = {"PATH", "SYSTEMROOT", "USERPROFILE", "APPDATA", "LOCALAPPDATA", "HOME", "TEMP", "TMP",
                   "PROGRAMDATA", "PROGRAMFILES", "PATHEXT", "WINDIR", "COMSPEC"}
        result = subprocess.run(["docker", "compose", "--project-directory", root, "--env-file", env, "-f", path,
                                 "config", "--no-env-resolution", "--format", "json"], capture_output=True, timeout=30,
                                env={k: v for k, v in os.environ.items() if k.upper() in allowed})
        if result.returncode:
            raise ValueError("Compose 离线展开失败")
        return json.loads(result.stdout)


def validate(config, rendered):
    project = config["name"]
    if (rendered["name"] != project or set(rendered["services"]) != set(APPS + INFRA + ("config-init",))
            or not rendered["networks"]["bk"]["internal"]
            or set(rendered["networks"]) != {"bk", "egress"}):
        raise ValueError("服务或网络不符")
    for group in ("volumes", "networks"):
        for key, resource in rendered[group].items():
            if resource.get("external") or resource["name"] != project + "_" + key:
                raise ValueError("发现共享资源")
    for name, service in rendered["services"].items():
        rag = name == "rag-service"
        env = service.get("environment", {})
        mounts = [item for item in service.get("volumes", []) if item["target"] == TARGET
                  or item["source"].replace("\\", "/").endswith("-source.json")]
        if name == "listing-master-service":
            if (len(mounts) != 1 or mounts[0]["target"] != TARGET or mounts[0]["type"] != "bind"
                    or not mounts[0].get("read_only") or mounts[0].get("bind", {}).get("create_host_path")
                    or not mounts[0]["source"].replace("\\", "/").endswith("/" + project + "-source.json")):
                raise ValueError("房源清单挂载不符")
        elif mounts or "T05_LISTING_SOURCE" in env:
            raise ValueError("房源清单越界")
        if ("T05_PRIVATE_PREFERENCE_POLICY" in env) != (name == "memory-service"):
            raise ValueError("私有许可试验越界")
        if (any(service.get(k) for k in ("ports", "extra_hosts", "build", "container_name", "network_mode"))
                or set(service["networks"]) != ({"bk", "egress"} if rag else {"bk"})
                or any(k.startswith("RAG_QWEN_") for k in env) != rag):
            raise ValueError("服务隔离失效 " + name)
        if name in APPS and (env["SERVICE_ARTIFACT"] != name + "-1.0.0-SNAPSHOT.jar"
                            or service["image"] != config["services"][name]["image"]):
            raise ValueError("服务制品不符")
        if name in APPS + ("config-init",):
            for key, value in config["services"][name]["environment"].items():
                if isinstance(value, str) and "$" not in value and env.get(key) != value:
                    raise ValueError("展开后配置漂移 " + name + "/" + key)


def check_engine(project, subnet, run=SOURCE["CHECK"]["run"]):
    # 只检查首次建栈前的可见冲突。不能替代独占窗口、路由、账号及恢复审查。
    if (run("docker", "ps", "-aq", "--filter", "label=com.docker.compose.project=" + project)
            or any(n.startswith(project + "_") for n in run("docker", "volume", "ls", "-q").splitlines())):
        raise ValueError("已存在同名项目或卷")
    network = ipaddress.IPv4Network(subnet)
    for name in run("docker", "network", "ls", "--format", "{{.Name}}").splitlines():
        if name.startswith(project + "_"):
            raise ValueError("已存在同名网络")
        entries = json.loads(run("docker", "network", "inspect", "--format", "{{json .IPAM.Config}}", name))
        for item in entries or []:
            if item.get("Subnet") and network.overlaps(ipaddress.ip_network(item["Subnet"])):
                raise ValueError("子网与现有 Docker 网络冲突")


def checked_source(file):
    # 只复制精确核定的字段清单，不挂载含评测答案的目录。
    if file.is_symlink() or not file.is_file() or file.stat().st_size > 131072:
        raise ValueError("房源合成源不可用")
    data = file.read_bytes()
    if hashlib.sha256(data).hexdigest() != SOURCE_SHA:
        raise ValueError("房源合成源摘要不符")
    return data


def main():
    parser = argparse.ArgumentParser()
    for key in ("project", "subnet", "auth", "ledger"):
        parser.add_argument("--" + key, required=True)
    parser.add_argument("--candidate", type=Path, required=True)
    parser.add_argument("--source", type=Path, required=True)
    parser.add_argument("--policy", choices=("STRICT", "ALLOW_DEGRADED"), default="STRICT")
    parser.add_argument("--check-empty-engine-scope", action="store_true")
    args = parser.parse_args()
    root = args.candidate.resolve(strict=True)
    inventory = SOURCE["inventory"](root)
    if json.loads((root / "inventory.json").read_text(encoding="utf-8")) != inventory:
        raise ValueError("候选制品已变更")
    image = "live-" + hashlib.sha256(json.dumps(inventory["jars"], sort_keys=True).encode()).hexdigest()
    config = definition(root, args.project, args.subnet, args.auth, args.ledger, image, args.policy)
    source = checked_source(args.source)
    selected = templates(root, args.subnet)
    validate(config, render(root, config))
    if args.check_empty_engine_scope:
        if args.ledger != "fresh":
            raise ValueError("续跑须另行核对已登记资源")
        check_engine(args.project, args.subnet)
    copy = root / (args.project + "-source.json")
    if copy.exists():
        checked_source(copy)
    else:
        with copy.open("xb") as stream:
            stream.write(source)
    directory = root / (args.project + "-nacos")
    if directory.exists():
        # 同一项目的切换仅改变服务启动环境，不能重写上轮的网络或配置。
        if (directory.is_symlink() or set(p.name for p in directory.iterdir()) != set(selected)
                or any((directory / name).is_symlink() or (directory / name).read_bytes() != value.encode("utf-8")
                       for name, value in selected.items())):
            raise ValueError("同名项目的配置或子网发生漂移")
    else:
        directory.mkdir()
        for name, content in selected.items():
            (directory / name).write_bytes(content.encode("utf-8"))
    filename = "-".join((args.project, args.auth, args.ledger, args.policy)) + ".json"
    with (root / filename).open("x", encoding="utf-8") as stream:
        json.dump(config, stream, indent=2, sort_keys=True)
    print("REVIEW_REQUIRED", filename, image, "pair=" + PAIR, "deployed=false")


if __name__ == "__main__":
    main()
