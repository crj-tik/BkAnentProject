"""T05-LIVE 只读核查。只收集允许字段，不启动服务、不调用模型或部署。"""
import argparse
import datetime as dt
import hashlib
import json
from pathlib import Path
import re
import subprocess
import zipfile

BASE = "b2b838bb7adfc2950cf6f6fca618a9c596b05bc8"
APPS = ("agent-service", "auth-service", "listing-master-service", "memory-service", "rag-service")
INFRA = ("mysql", "nacos", "elasticsearch", "milvus", "milvus-etcd", "milvus-minio",
         "redis", "rocketmq-namesrv", "rocketmq-broker")
REVISION = "org.opencontainers.image.revision"


def containers(command, project):
    return sorted(command("docker", "ps", "--no-trunc", "--filter", "label=com.docker.compose.project=" + project,
                          "--format", '{{.ID}} {{.Label "com.docker.compose.service"}}').splitlines())


def run(*args):
    result = subprocess.run(args, capture_output=True, timeout=20, encoding="utf-8", errors="replace")
    if result.returncode:
        raise RuntimeError("command unavailable")
    return result.stdout.strip()


def local_jars(root):
    if (run("git", "-C", root, "rev-parse", "HEAD") != BASE
            or run("git", "-C", root, "status", "--porcelain", "--untracked-files=all")):
        raise ValueError("原版 A 必须为干净的冻结提交")
    jars = {}
    for service in APPS:
        files = list((root / service / "target").glob("*.jar"))
        if len(files) != 1 or files[0].name != service + "-1.0.0-SNAPSHOT.jar":
            raise ValueError("制品数量或名称异常 " + service)
        with zipfile.ZipFile(files[0]) as archive:
            mf = archive.read("META-INF/MANIFEST.MF").decode().replace("\r\n ", "")
            main = re.search(r"(?m)^Start-Class: ([\w.]+)", mf)
            if (not main or "BOOT-INF/classes/" + main[1].replace(".", "/") + ".class" not in archive.namelist()
                    or archive.testzip() is not None):
                raise ValueError("不可执行或损坏 " + service)
        with files[0].open("rb") as stream:
            jars[service] = hashlib.file_digest(stream, "sha256").hexdigest()
    return jars


def collect(project, jars, command=run):
    if not re.fullmatch("[a-z0-9][a-z0-9_-]{0,62}", project):
        raise ValueError("无效的 Compose 项目")
    report = dict(gate="T05-LIVE", observedAt=dt.datetime.now(dt.UTC).isoformat(), project=project,
                  sourceSha=BASE, jars=jars, services={}, blockers=[], authorized=False)
    problems = report["blockers"]
    services = report["services"]
    try:
        version, os_type, cpus, memory = command("docker", "info", "--format",
                "{{.ServerVersion}} {{.OSType}} {{.NCPU}} {{.MemTotal}}").split()
        report["engine"] = dict(version=version, os=os_type, processors=int(cpus), bytes=int(memory))
        if os_type != "linux" or int(version.split(".")[0]) < 24:
            problems.append("ENGINE_VERSION")
        compose = command("docker", "compose", "version", "--short")
        report["engine"]["compose"] = compose
        if int(compose.lstrip("v").split(".")[0]) < 2:
            problems.append("COMPOSE_VERSION")
        # 只选择指定项目下的运行实例。检查实例实际镜像与健康，不能以标签替代运行时字节。
        rows = containers(command, project)
        for row in rows:
            cid, service = row.split()
            if service not in APPS + INFRA:
                continue
            if service in services:
                problems.append("AMBIGUOUS:" + service)
                continue
            try:
                fields = ("{{.Image}} {{.State.StartedAt}} {{.RestartCount}} {{.State.OOMKilled}} "
                          "{{if .State.Health}}{{.State.Health.Status}}{{else}}unknown{{end}}")
                image, start, restarts, oom, health = command("docker", "inspect", "--format", fields, cid).split()
                entry = dict(container=cid, image=image, startedAt=start, restarts=int(restarts),
                             oom=oom, health=health)
                services[service] = entry
                if health != "healthy" or oom != "false":
                    problems.append("HEALTH:" + service)
                if service not in APPS:
                    continue
                revision = command("docker", "image", "inspect", "--format",
                                   '{{index .Config.Labels "' + REVISION + '"}}', image)
                entry["revision"] = revision if re.fullmatch("[a-f0-9]{40}", revision) else None
                if revision != BASE:
                    problems.append("REVISION:" + service)
                # 只读取 PID 1 的 -jar 参数匹配结果，不把环境变量或完整启动参数写入报告。
                expected = "/app/" + service + "-1.0.0-SNAPSHOT.jar"
                command("docker", "exec", cid, "sh", "-c",
                        r'''tr '\000' '\n' </proc/1/cmdline | grep -Fx -A1 -- -jar | tail -1 | grep -Fxq "$1"''',
                        "verify", expected)
                digest = command("docker", "exec", cid, "sha256sum", expected).split()[0]
                if not re.fullmatch("[a-f0-9]{64}", digest):
                    raise ValueError("未知摘要")
                entry["jar"] = digest
                if digest != jars[service]:
                    problems.append("JAR:" + service)
            except (OSError, RuntimeError, ValueError, IndexError, subprocess.TimeoutExpired):
                problems.append("UNVERIFIED:" + service)
        if "elasticsearch" in services:
            maximum = int(command("docker", "exec", services["elasticsearch"]["container"],
                                  "cat", "/proc/sys/vm/max_map_count"))
            report["engine"]["maxMapCount"] = maximum
            if maximum < 262144:
                problems.append("MAX_MAP_COUNT")
        if len({services[s]["image"] for s in APPS if s in services}) > 1:
            problems.append("MIXED_APP_IMAGES")
        if rows != containers(command, project):
            problems.append("CONTAINERS_CHANGED")
        for name, entry in services.items():
            current = command("docker", "inspect", "--format", "{{.State.StartedAt}}", entry["container"])
            if current != entry["startedAt"]:
                problems.append("RESTARTED:" + name)
    except (OSError, RuntimeError, ValueError, subprocess.TimeoutExpired):
        problems.append("ENGINE_UNVERIFIED")
    problems.extend("MISSING:" + name for name in APPS + INFRA if name not in services)
    # 即使清单一致，还需要独立 R04 环境、授权、注册、重启和恢复证据。
    report["status"] = "BLOCKED" if problems else "INVENTORY_MATCHED"
    return report


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--original", type=Path, required=True)
    parser.add_argument("--project", required=True)
    parser.add_argument("--out", type=Path, required=True)
    options = parser.parse_args()
    report = collect(options.project, local_jars(options.original.resolve(strict=True)))
    with options.out.open("x", encoding="utf-8") as stream:
        json.dump(report, stream, indent=2, sort_keys=True)
    print(report["status"], *report["blockers"])
    return 2 if report["blockers"] else 0


if __name__ == "__main__":
    raise SystemExit(main())
