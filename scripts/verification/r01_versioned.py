"""复用 r01 千问只读快照，绑定版本化候选及关闭外发的运行条件。"""
import json
from pathlib import Path
import runpy

N = runpy.run_path(str(Path(__file__).with_name("r01_restart.py")))
C, P, APPS, h, require = (N[k] for k in ("C", "P", "APPS", "h", "require"))
TOOLS = N["L"]["TOOLS"]


def candidate(src):
    inv = TOOLS["inventory"](src)
    require(inv["parent"] == TOOLS["BASE"] and inv.get("authorization") == "versioned"
            and not inv["authorized"] and inv == json.loads((src / "inventory.json").read_bytes()), "CANDIDATE")
    for path, sha in inv["adapters"].items():
        require(h((C["ROOT"] / path).read_bytes().replace(b"\r\n", b"\n")) == sha, "DRIFT_" + path)
    return inv


def prepare(src, image, folder):
    inv = candidate(src)
    require(folder.is_relative_to(C["ROOT"] / "runtime-logs/sessions") and (folder / "STOP").is_file(), "CLOSED")
    require(image["source"] == inv["sourceDigest"] and image["jars"] == inv["jars"]
            and image["gateway"] == TOOLS["digest"](src / "gateway/target" / C["jar"]("gateway")), "BINARY")
    # 复核回退镜像、千问绑定、负例水位与历史向量，沿用已核验的快照启动器。
    cid, values, _, _, rollback = N["prepare"]("review3")
    require(rollback["seal"] == N["SEAL"], "SEAL")
    values["gateway"]["GATEWAY_SHA"] = image["gateway"]
    agent = values["agent-service"]
    agent["AGENT_AUTHORIZATION_ENABLED"] = "true"
    values["listing-master-service"]["LISTING_AUTHORIZATION_ENABLED"] = "true"
    agent["JAVA_OPTS"] += (" -Djavax.net.ssl.trustStore=/run/secrets/redis-truststore.jks"
                           " -Djavax.net.ssl.trustStoreType=JKS")
    secret = P["compose"](["R01_REDIS_TRUSTSTORE_PASSWORD"])["R01_REDIS_TRUSTSTORE_PASSWORD"]
    require(secret.isascii() and secret.isalnum(), "TRUSTSTORE_ARGUMENT")
    agent["R01_AGENT_TRUST_PASSWORD"] = secret
    cfg = dict(revision=image["revision"], review=src.as_posix(), authorization="versioned",
               closed_log=folder.as_posix())
    config = json.loads(C["compose"](values, ["config", "--format", "json"], snapshot=cfg))
    require(config["name"] == C["PROJECT"], "PROJECT")
    for app in APPS:
        service = config["services"][app]
        env = service["environment"]
        require(service["image"] == "bk-rag-live:" + image["revision"] and not service.get("build")
                and all(env[k] == v for k, v in values[app].items())
                and env.get("AUTH_SERVICE_IDENTITY_PUBLIC_KEY"), "SERVICE_" + app)
        require(("AUTHZ_REDIS_WRITER_PASSWORD" in env) == (app == "auth-service")
                and ("AUTHZ_REDIS_READER_PASSWORD" in env) == (app == "agent-service"), "REDIS_IDENTITY")
        for flag in {"auth-service": ["AUTH_AUTHORIZATION_ENABLED", "AUTH_AUTHORIZATION_REDIS_ENABLED"],
                     "gateway": ["GATEWAY_AUTHORIZATION_ENABLED"], "agent-service": ["AGENT_AUTHORIZATION_ENABLED"],
                     "listing-master-service": ["LISTING_AUTHORIZATION_ENABLED"]}.get(app, []):
            require(env.get(flag) == "true", flag)
    mounts = {m["target"]: m for m in config["services"]["rag-service"]["volumes"]}
    require(Path(mounts["/run/t05-log"]["source"]) == folder, "CLOSED_LOG")
    return cid, values, cfg, config, image
