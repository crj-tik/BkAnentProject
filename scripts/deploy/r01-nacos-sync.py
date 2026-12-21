#!/usr/bin/env python3
"""核对/同步本机 r01 的十二项模板（宿主 Python 3.10+ 和 PyYAML）。

首次：根 .env 的 NACOS_CONFIG_DATA_IDS 必须显式列全十二项。先运行
  python -I scripts/deploy/r01-nacos-sync.py check --base-ref cfe4ec41
确认逐项结果后，将 check 改为 apply，并增加 --backup-dir <本轮已限制权限的目录>。
本轮可复用 .secrets/nacos-r01-sync-01/before；前像不是可信基线，绝不覆盖旧备份。
--base-ref 只接受已人工确认的本地历史提交 SHA，可缩写；不指定时只允许创建或跳过。
单项：check/apply 增加 --only media-worker-service.yaml，且必须指定 --base-ref。仍核验完整十二项；
每项须在基线和线上均存在，且线上内容匹配基线或当前模板。其它项只读，目标相同则不发布。
以后重复执行，相同内容不写；新一轮变更应选上次确认发布的 Git 提交、新建受限目录。
无可信提交匹配或出现并发修改时，保留线上内容，人工审查并独立变更；不要用线上快照充当基线。
写入使用 Nacos 3.1.0 casMd5。该接口是条件 upsert：更新前一刻若被删除，服务端仍可能重建；
请避开并发删改窗口。CAS/网络失败时不重发 POST，重新 check 后再决定，不从备份自动回滚。
退出码：0=一致或成功，1=前置校验/逐项阻断或错误，2=check 发现可安全应用的差异。
"""
import argparse
import hashlib
import http.client
import importlib.util
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys

FAILURES = (ValueError, OSError, RuntimeError, KeyError, TypeError, http.client.HTTPException, subprocess.SubprocessError)

spec = importlib.util.spec_from_file_location("publish_nacos", Path(__file__).with_name("publish-nacos.py"))
pub = importlib.util.module_from_spec(spec)
spec.loader.exec_module(pub)

ROOT = Path(__file__).resolve().parents[2]
PROJECT = "bk-rag-dev-r01"
NETWORK = PROJECT + "_bk"
CONTAINER = PROJECT + "-nacos-1"
PIPES = {"npipe:////./pipe/docker_engine", "npipe:////./pipe/dockerDesktopLinuxEngine"}
# v1 ConfigController 读取 casMd5 请求头；仅允许已核对其 Derby CAS 语义的固定镜像。
IMAGE = "nacos/nacos-server:v3.1.0@sha256:259157f92e9715c4635f776f8f15faf358d8676834e39f21a26ba062fd9457a7"
ABSENT_CAS = "must-not-exist"  # 非空且不可能是存量内容的十六进制 MD5。


class Refused(ValueError):
    pass


def need(ok, reason):
    if not ok:
        raise Refused(reason)


def command(args, *, stdin=None, extra_env=None):
    # 不继承 shell 中的发布变量、Git 重定位、代理、Compose 或 Docker 远端配置。
    env = {k: v for k, v in os.environ.items() if k.upper() in {
        "SYSTEMROOT", "WINDIR", "PATH", "PATHEXT", "TEMP", "TMP", "HOME", "USERPROFILE",
        "APPDATA", "LOCALAPPDATA", "SYSTEMDRIVE", "HOMEDRIVE", "HOMEPATH", "PROGRAMFILES", "PROGRAMDATA"}}
    result = subprocess.run(args, cwd=ROOT, env={**env, **(extra_env or {})}, input=stdin,
                            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=25, check=False)
    need(result.returncode == 0, "Local verification command failed")
    return result.stdout


def docker_pipe():
    host = os.environ.get("DOCKER_HOST", "")
    need(not host or host in PIPES, "Remote Docker host is not allowed")
    context = os.environ.get("DOCKER_CONTEXT")
    args = ["docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}"]
    if context:
        need(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]*", context), "Invalid Docker context")
        args.append(context)
    pipe = command(args).decode().strip()
    need(pipe in PIPES and (not host or host == pipe), "Expected active local Docker named pipe")
    return pipe


def target(pipe):
    def inspect(kind, name, fields):
        args = ["docker", "--host", pipe, kind, "inspect", "--format", "\n".join(fields), name]
        return [json.loads(line) for line in command(args).splitlines()]

    project = '{{json (index .Labels "com.docker.compose.project")}}'
    net_id, net_project, logical = inspect("network", NETWORK, ["{{json .Id}}", project,
                                          '{{json (index .Labels "com.docker.compose.network")}}'])
    info = inspect("container", CONTAINER, ["{{json .Id}}", "{{json .Name}}", "{{json .State.Status}}",
                   "{{json .Config.Image}}", project.replace(".Labels", ".Config.Labels"),
                   '{{json (index .Config.Labels "com.docker.compose.service")}}',
                   '{{json (index .NetworkSettings.Ports "8848/tcp")}}',
                   "{{json .NetworkSettings.Networks}}"])
    cid, name, status, image, owner, service, binding, networks = info
    need(re.fullmatch("[a-f0-9]{64}", net_id) and (net_project, logical) == (PROJECT, "bk")
         and re.fullmatch("[a-f0-9]{64}", cid) and (name, status, image, owner, service)
         == ("/" + CONTAINER, "running", IMAGE, PROJECT, "nacos")
         and binding == [{"HostIp": "127.0.0.1", "HostPort": "8848"}]
         and set(networks) == {NETWORK} and networks[NETWORK]["NetworkID"] == net_id,
         "Docker identity, network, pinned image or loopback binding differs")
    return cid, net_id


# 轻量编排的 config-init 固定仅选 rag-service。此只读 Compose 投影只解析发布所需的键，
# 不渲染整栈或 config-init（其中还有 A2A 等无关凭据），不运行容器，也不自行解释 .env 引号。
PUBLISH_KEYS = ("COMPOSE_PROJECT_NAME", "NACOS_NAMESPACE", "NACOS_CONFIG_GROUP", "NACOS_CONFIG_DATA_IDS",
                "NACOS_AUTH_ENABLE", "NACOS_ADMIN_USERNAME", "NACOS_ADMIN_PASSWORD")


def settings(pipe):
    fields = {k: "${" + k + ":-}" for k in PUBLISH_KEYS}
    fields["NACOS_CONFIG_GROUP"] = "${NACOS_CONFIG_GROUP:-DEFAULT_GROUP}"
    projection = {"services": {"publication": {"image": "scratch", "environment": fields}}}
    model = json.loads(command(["docker", "--host", pipe, "compose", "--project-directory", str(ROOT),
                                "--env-file", str(ROOT / ".env"), "-f", "-", "config", "--format", "json"],
                               stdin=json.dumps(projection).encode()))
    env = model["services"]["publication"]["environment"]
    need(env.keys() == fields.keys() and env["COMPOSE_PROJECT_NAME"] == PROJECT, "Expected r01 publication settings")
    ids = pub.selected_ids(env["NACOS_NAMESPACE"], env["NACOS_CONFIG_GROUP"], env["NACOS_CONFIG_DATA_IDS"])
    need(set(ids) == pub.ALLOWED and len(ids) == 12, "Root .env must select all twelve IDs exactly once")
    need(env["NACOS_AUTH_ENABLE"] in ("true", "false"), "Explicit Nacos authentication mode required")
    return env, sorted(ids)


def base_commit(ref):
    if not ref:
        return None
    need(re.fullmatch("[0-9a-fA-F]{7,40}", ref), "Expected reviewed commit SHA, not a moving ref")
    oid = command(["git", "--no-replace-objects", "rev-parse", "--verify", ref + "^{commit}"]).decode().strip()
    need(re.fullmatch("[a-f0-9]{40}", oid), "Invalid baseline commit")
    command(["git", "--no-replace-objects", "merge-base", "--is-ancestor", oid, "HEAD"])
    return oid


def baseline(commit, name):
    if not commit:
        return None
    path = "nacos/" + name
    entry = command(["git", "--no-replace-objects", "ls-tree", commit, "--", path])
    if not entry:
        return None
    match = re.fullmatch(rb"100644 blob ([0-9a-f]{40})\t" + re.escape(path.encode()) + rb"\n", entry)
    need(match, "Expected tracked regular baseline template")
    return command(["git", "--no-replace-objects", "cat-file", "blob", match[1].decode()])


SECRET = re.compile(r"(?:password|passwd|passphrase|secret(?:key)?|apikey|accesstoken|refreshtoken|authtoken|"
                    r"accesskey(?:id)?|privatekey|signingkey|credential[s]?|bearertoken|clientkey|token)$")
REF = re.compile(r"\$\{[A-Z][A-Z0-9_]*:?\}")


def inspect_template(content):
    try:
        import yaml
    except ImportError:
        raise Refused("Host Python requires PyYAML") from None
    text = content.decode("utf-8")
    need(not re.search(r"-----BEGIN [A-Z ]*PRIVATE KEY-----|://[^\s/@:]+:[^\s/@]+@", text),
         "Template contains credential material")
    # 除明确的非秘密文件路径外，敏感环境占位符不能携带非空兜底；包括复合 URL 内的占位符。
    for var, default in re.findall(r"\$\{([A-Z][A-Z0-9_]*):([^{}]+)\}", text):
        need(not SECRET.search(var.replace("_", "").lower()), "Template has a literal credential default")
    try:
        document = yaml.compose(text, Loader=yaml.SafeLoader)
    except yaml.YAMLError:
        raise Refused("Invalid template YAML") from None
    active, checked = set(), set()

    def walk(node, path=()):
        need(id(node) not in active, "Cyclic YAML alias")
        if id(node) in checked:
            return
        active.add(id(node))
        if isinstance(node, yaml.MappingNode):
            keys = set()
            for k, v in node.value:
                need(isinstance(k, yaml.ScalarNode) and k.tag.rsplit(":", 1)[-1] in {"str", "merge"},
                     "Expected plain YAML keys")
                need(k.value not in keys, "Duplicate YAML key")
                keys.add(k.value)
                key = re.sub(r"[^a-z0-9]", "", k.value.lower())
                loc = (*path, key)
                if key in {"allowrandomsecret", "allowcredentials"}:
                    need(isinstance(v, yaml.ScalarNode) and v.value == "false", "Unsafe credential switch")
                elif loc == ("auth", "token") and isinstance(v, yaml.MappingNode):
                    pass
                elif SECRET.search(key):
                    need(isinstance(v, yaml.ScalarNode) and REF.fullmatch(v.value), "Unsafe template credential field")
                elif key.endswith(("privatekeyfile", "privatekeypath")):
                    need(isinstance(v, yaml.ScalarNode) and re.fullmatch(
                        r"\$\{[A-Z][A-Z0-9_]*(?::|:/run/secrets/[\w.-]+)?\}", v.value), "Unsafe private key path")
                walk(v, loc)
        elif isinstance(node, yaml.SequenceNode):
            for v in node.value:
                walk(v, path)
        active.remove(id(node))
        checked.add(id(node))

    need(isinstance(document, yaml.MappingNode), "Expected YAML mapping")
    walk(document)


ACL = r"""
$ErrorActionPreference='Stop'
$item=Get-Item -Force -LiteralPath $env:R01_BACKUP_PATH
$acl=Get-Acl -LiteralPath $item.FullName
$sid=[Security.Principal.SecurityIdentifier]
$allowed=@([Security.Principal.WindowsIdentity]::GetCurrent().User.Value,'S-1-5-18','S-1-5-32-544')
$rules=@($acl.GetAccessRules($true,$true,$sid))
if ($acl.GetOwner($sid).Value -notin $allowed -or !$rules.Count) {exit 1}
foreach ($r in $rules) {if ($r.IdentityReference.Value -notin $allowed) {exit 1}}
if ($item.PSIsContainer -and !@($rules | Where-Object {($_.InheritanceFlags -band 1) -and ($_.InheritanceFlags -band 2)}).Count) {exit 1}
"""


def private(path, directory=False):
    raw = path.absolute()
    need(not raw.drive.startswith("\\\\") and raw == raw.resolve(strict=True), "Expected a direct local backup path")
    for part in (raw, *raw.parents):
        st = part.lstat()
        need(not stat.S_ISLNK(st.st_mode) and not (getattr(st, "st_file_attributes", 0) & 0x400),
             "Backup path must not traverse links")
    st = raw.stat()
    need(stat.S_ISDIR(st.st_mode) if directory else stat.S_ISREG(st.st_mode) and st.st_nlink == 1,
         "Invalid backup path type")
    if os.name == "nt":
        command(["powershell.exe", "-NoProfile", "-NonInteractive", "-Command", ACL],
                extra_env={"R01_BACKUP_PATH": str(raw)})
    else:
        need(st.st_uid == os.getuid() and not st.st_mode & 0o077, "Backup must be owner-only")


def backup(folder, name, data, changing):
    path = folder / name
    if path.exists():
        private(path)
        if path.read_bytes() == data:
            return
        # 同一轮替换必须匹配已保存的前像。复查已到目标的项或在线定制项不改写旧前像。
        need(not changing, "Existing preimage differs; use a new private backup directory")
        path = folder / (name + "." + hashlib.sha256(data).hexdigest() + ".bak")
        if path.exists():
            private(path)
            need(path.read_bytes() == data, "Backup collision")
            return
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_BINARY", 0), 0o600)
    with os.fdopen(fd, "wb") as output:
        private(path)
        output.write(data)
        output.flush()
        os.fsync(output.fileno())


def state(remote, desired, old):
    if remote is None:
        return "missing/create"
    if pub.normalize(remote) == pub.normalize(desired):
        return "same/skip"
    if old is not None and pub.normalize(remote) == pub.normalize(old):
        return "baseline/update"
    return "drift/blocked"


def sync(api, action, ids, commit, directory, folder, guard, *, only=None):
    if only is not None:
        need(commit, "--only requires a reviewed --base-ref")
        need(only in pub.ALLOWED and set(ids) == pub.ALLOWED and len(ids) == 12,
             "Scoped preflight requires the full twelve IDs and one authorized target")
        # 其它项须先全部只读核验通过；唯一有写权限的目标放在最后，沿用同一份前像备份和 CAS。
        ids = [name for name in ids if name != only] + [only]
    dirty = failed = False
    for name in ids:
        try:
            desired = pub.template(directory, name)
            inspect_template(desired)
            remote = api.read(name)
            old = None
            if only is not None or (remote is not None and pub.normalize(remote) != pub.normalize(desired)):
                old = baseline(commit, name)
            outcome = state(remote, desired, old)
            if only is not None:
                need(old is not None and remote is not None, "Scoped update requires existing baseline and remote item")
                need(outcome != "drift/blocked", "Remote matches neither reviewed baseline nor desired template")
                if name != only:
                    print(name, "read-only/baseline" if outcome == "baseline/update" else "read-only/same")
                    continue
            if action == "apply" and remote is not None:
                backup(folder, name, remote, outcome == "baseline/update")
            if outcome == "drift/blocked":
                failed = True
            elif outcome != "same/skip":
                dirty = True
                if action == "apply":
                    try:
                        guard()
                    except FAILURES:
                        # 目标证明丢失后，后续连只读请求也不能带令牌继续；与单项冲突不同。
                        print(name, "blocked/target-verification")
                        return 1
                    # CAS 使用线上原始字节而非比较用的 LF 摘要。避免基线匹配后改写新出现的定制。
                    need(api.read(name) == remote, "Remote changed before publication")
                    cas = ABSENT_CAS if remote is None else hashlib.md5(remote, usedforsecurity=False).hexdigest()
                    api.publish(name, desired, cas=cas)
                    outcome = "created/verified" if remote is None else "updated/verified"
            print(name, outcome)
        except FAILURES as exc:
            # 异常中的线上正文不进入日志。单项预检失败即停止，默认批量模式仍逐项处理。
            failed = True
            reason = str(exc) if isinstance(exc, Refused) else type(exc).__name__
            print(name, "blocked/error", reason)
            if only is not None:
                return 1
    return 1 if failed else 2 if dirty and action == "check" else 0


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("action", choices=["check", "apply"])
    parser.add_argument("--base-ref", metavar="SHA", help="已确认的变更前 Git 提交（无自动基线）")
    parser.add_argument("--backup-dir", type=Path, help="apply 必填：现存的本机受限目录")
    parser.add_argument("--only", action="append", choices=sorted(pub.ALLOWED), metavar="DATA_ID",
                        help="只允许更新一个既有服务；仍核验十二项，必须提供 --base-ref")
    args = parser.parse_args(argv)
    only = None
    if args.only is not None:
        need(len(args.only) == 1 and args.base_ref, "Specify --only exactly once with a reviewed --base-ref")
        only = args.only[0]
    need((args.action == "apply") == bool(args.backup_dir), "Only apply requires --backup-dir")
    if args.backup_dir:
        private(args.backup_dir, directory=True)
    commit = base_commit(args.base_ref)
    if commit:
        print("baseline", commit)
    pipe = docker_pipe()
    identity = target(pipe)
    env, ids = settings(pipe)
    api = pub.Nacos(pub.LOCAL)
    # KI-416：tenant 可读并不代表实体存在。管理面必须验证；客户端鉴权关闭则不向配置接口带令牌。
    admin = api.login(env["NACOS_ADMIN_USERNAME"], env["NACOS_ADMIN_PASSWORD"])
    if env["NACOS_AUTH_ENABLE"] == "true":
        api.config_token = admin

    def guard():
        need(target(pipe) == identity, "Docker target changed")
        api.require_namespace(admin)

    guard()
    return sync(api, args.action, ids, commit, ROOT / "nacos", args.backup_dir, guard, only=only)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except FAILURES as error:
        print("r01 preflight failed:", str(error) if isinstance(error, Refused) else type(error).__name__)
        sys.exit(1)
