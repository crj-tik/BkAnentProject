"""只生成待评审的对比制品目录，禁止作为冻结原版 A 的工作树或实跑回执。"""
import argparse
import hashlib
import json
from pathlib import Path
import runpy
import subprocess
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
CHECK = runpy.run_path(str(HERE / "t05_live_preflight.py"))
BASE, APPS = CHECK["BASE"], CHECK["APPS"]
RAG = "rag-service/src/main/java/com/bkanent/rag/"
# 检索、融合和旧 RPC 使用 A。业务差异限于下方清单，候选入口和投影来源单独核验。
ADAPTERS = """RagApplication config/ManagedRagSpaceRegistry config/RagRuntimeConfiguration
index/IndexSink index/JdbcRagIndexRepository index/LedgerDocument index/ListingRecovery
index/ListingRestartAudit index/RagIndexService index/RagIndexWorker
model/ListingModelCheck model/ListingModelPlan model/ListingModelSwitch model/PairedRagModels
rerank/BgeRerankService security/http/RagHttpDeadline security/http/RagHttpTransportConfiguration
security/http/RagModelBudget security/http/RagModelProbeGate storage/DimensionCheckedEmbeddingModel
storage/ElasticsearchProjectionStore storage/ListingProjection storage/ProjectionFilters
storage/SpringAiMilvusDocumentStore""".split()
FILES = [RAG + name + ".java" for name in ADAPTERS] + [
    "common/src/main/java/com/bkanent/common/rag/RagListingIdFilter.java",
    "common/src/main/java/com/bkanent/common/rpc/RagFilteredListingRpcService.java",
    "agent-service/src/main/java/com/bkanent/agent/controller/AgentController.java",
    "agent-service/src/main/java/com/bkanent/agent/controller/FilteredListingController.java",
    "agent-service/src/main/java/com/bkanent/agent/milvus/listing/ListingMilvusService.java",
    "listing-master-service/src/main/java/com/bkanent/listing/rpc/RagFilteredListingRpcServiceImpl.java",
    "memory-service/src/main/java/com/bkanent/memory/service/PrivatePreferencePolicy.java",
    "memory-service/src/main/java/com/bkanent/memory/service/MemoryRagSearchFacade.java",
    "listing-master-service/src/test/java/com/bkanent/listing/rag/RagFilteredListingTest.java",
    "agent-service/src/test/java/com/bkanent/agent/controller/FilteredListingRagControllerTest.java",
    "memory-service/src/test/java/com/bkanent/memory/service/PrivatePreferenceRagPolicyTest.java",
    "listing-master-service/src/main/java/com/bkanent/listing/rag/ListingProjectionSource.java",
    "listing-master-service/src/main/java/com/bkanent/listing/rag/ListingRagOutbox.java",
    "listing-master-service/src/main/java/com/bkanent/listing/rag/ListingRagFacade.java",
    "listing-master-service/src/test/java/com/bkanent/listing/rag/ListingLiveFixtureIT.java",
    "rag-service/src/main/resources/application.yml", "docs/examples/rag-qwen-live.yml",
    "docker/mysql/init-manifest.tsv", "scripts/deploy/run-init-manifest.sh",
    "scripts/deploy/publish-nacos.py", "docker-compose.yml",
    "docker/mysql/checks/rag-listing-binding.sql", "sql/migrations/20261224_rag_listing_binding.sql",
    "docker/mysql/checks/r01-t05-listing.sql", "sql/migrations/20261228_r01_t05_listing.sql",
    "docker/mysql/checks/rag-dev-runtime.sql", "sql/migrations/20261221_rag_dev_runtime.sql",
    "docker/mysql/checks/r01-host-agent-runtime.sql", "sql/migrations/20261221_r01_host_agent_runtime.sql",
    "nacos/mysql-common.yaml", *("nacos/" + name + ".yaml" for name in APPS)]
GATE = "T05-LIVE-CANDIDATE"


READER_FILES = ["sql/migrations/20261229_r01_t05_reader.sql", "docker/mysql/checks/r01-t05-reader.sql",
                "scripts/deploy/r01-t05-reader.sh"]
PERMISSION_FILES = [f for k in ("lock", "sample") for f in
                    (f"sql/migrations/20261229_r01_t05_{k}.sql", f"docker/mysql/checks/r01-t05-{k}.sql")]
SERVICE_FILES = ["sql/migrations/20261229_r01_t05_services.sql", "docker/mysql/checks/r01-t05-services.sql"]


COMPOSE_FILES = [f for k in ("addresses", "qwen") for f in
                 (f"sql/migrations/20261230_r01_t05_{k}.sql", f"docker/mysql/checks/r01-t05-{k}.sql")]


SNAPSHOT_FILES = [
    "rag-service/src/main/resources/t05-snapshot.sql",
    "rag-service/src/test/java/com/bkanent/rag/index/RagSnapshotPermitTest.java",
    "memory-service/src/test/java/com/bkanent/memory/service/MemoryIndexAuthorizationTest.java",
    RAG + "index/MemoryIndexPermit.java",
    "common/src/main/java/com/bkanent/common/rag/RagIndexAuthorizationRequest.java",
    "common/src/main/java/com/bkanent/common/rag/RagCanonicalHash.java",
    "common/src/main/java/com/bkanent/common/rag/RagOperation.java",
    "common/src/main/java/com/bkanent/common/rpc/RagIndexAuthorizationRpcService.java",
    "memory-service/src/main/java/com/bkanent/memory/rpc/RagIndexAuthorizationRpcServiceImpl.java",
    "memory-service/src/main/java/com/bkanent/memory/service/MemoryRagCandidateAuthorizationService.java",
    "memory-service/src/main/java/com/bkanent/memory/service/MemoryRagSecurity.java",
]
# 只覆盖授权边界和对应的验证代码，检索实现仍从冻结 A 提取。
VERSIONED_FILES = [
    "common/src/main/java/com/bkanent/common/rag/RagScopeSigner.java",
    "agent-service/src/main/java/com/bkanent/agent/config/AgentRagConsumerProperties.java",
    "agent-service/src/main/java/com/bkanent/agent/security/AgentRagRequestAuthentication.java",
    "auth-service/src/main/java/com/bkanent/auth/rpc/RagPrincipalRpcServiceImpl.java",
    "listing-master-service/src/main/java/com/bkanent/listing/config/ListingRagProperties.java",
    "listing-master-service/src/main/java/com/bkanent/listing/rag/ListingRagGrantService.java",
    "listing-master-service/src/main/java/com/bkanent/listing/rag/ListingRagIdentity.java",
    "memory-service/src/main/java/com/bkanent/memory/config/MemoryRagProperties.java",
    RAG + "config/RagSecurityProperties.java",
    RAG + "security/RagAccessControl.java",
    *(app + "/src/main/resources/application.yml" for app in
      ("agent-service", "listing-master-service", "memory-service")),
    "common/src/test/java/com/bkanent/common/rag/RagSigningTest.java",
    "agent-service/src/test/java/com/bkanent/agent/authorization/AgentRagContextPropagationTest.java",
    "agent-service/src/test/java/com/bkanent/agent/authorization/StudioListingReaderAuthorizationTest.java",
    "auth-service/src/test/java/com/bkanent/auth/RagPrincipalRpcServiceImplTest.java",
    *("listing-master-service/src/test/java/com/bkanent/listing/rag/" + name + ".java" for name in
      ("ListingRagIdentityTest", "ListingBusinessAuthorizationTest", "ListingRagFacadeTest", "ListingRagOutboxTest")),
    *("memory-service/src/test/java/com/bkanent/memory/service/" + name + ".java" for name in
      ("MemoryRagTestSupport", "MemoryRagSecurityTest", "MemoryRagLifecycleTest")),
    "rag-service/src/test/java/com/bkanent/rag/security/RagAccessControlTest.java",
    "rag-service/src/test/java/com/bkanent/rag/evaluation/RagReplayAuthorization.java",
]
REGION_FILE = "sql/migrations/20261230_r01_t05_region.sql"


def digest(file):
    with file.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def source_digest(out):
    # 绑定构建输入，包含未改动的检索代码及业务契约，不包含构建输出和运行凭据。
    sha = hashlib.sha256()
    files = list(out.glob("*/src/**/*.java")) + list(out.glob("*/src/main/resources/**/*"))
    files += [out / "pom.xml", *out.glob("*/pom.xml"), out / "Dockerfile.prebuilt"]
    for item in sorted((p for p in files if p.is_file()), key=lambda p: p.relative_to(out).as_posix()):
        sha.update((item.relative_to(out).as_posix() + "\n" + digest(item) + "\n").encode())
    return sha.hexdigest()


def verify_manifest(out):
    versions = set()
    for row in (out / "docker/mysql/init-manifest.tsv").read_text(encoding="utf-8").splitlines():
        if not row or row.startswith("#"):
            continue
        _, phase, version, _, sql, expected, check, verified = row.split("\t")
        for name, sha in ((sql, expected), (check, verified)):
            if hashlib.sha256((out / name).read_bytes().replace(b"\r", b"")).hexdigest() != sha:
                raise ValueError("受管迁移或检查文件不符 " + version)
        if phase == "upgrade":
            versions.add(version)
    if "rag-listing-binding-20261224-v1" not in versions:
        raise ValueError("账本绑定迁移缺失")


def prepare(out):
    out = out.resolve()
    if not out.is_relative_to((ROOT / ".work").resolve()):
        raise ValueError("只在独立 .work 子目录生成候选源码")
    out.mkdir(parents=True, exist_ok=False)
    with tempfile.TemporaryDirectory(dir=out.parent) as tmp:
        archive = Path(tmp) / "frozen.zip"
        subprocess.run(["git", "archive", "--format=zip", "-o", archive, BASE], cwd=ROOT, check=True)
        with zipfile.ZipFile(archive) as source:
            source.extractall(out)
    # 绑定账本后可见性读取会列出字段。只校正 H2 计数器，不改断言或原版业务入口。
    fixture = out / "rag-service/src/test/java/com/bkanent/rag/evaluation/RagReplayFixture.java"
    text = fixture.read_text(encoding="utf-8")
    selector = "WHERE SQL_STATEMENT LIKE 'SELECT * FROM rag_document_state WHERE space_id=%'"
    if text.count(selector) != 1:
        raise ValueError("账本计数器与冻结版不符")
    fixture.write_text(text.replace(selector,
        "WHERE SQL_STATEMENT LIKE 'SELECT % FROM rag_document_state WHERE space_id=? AND document_id%'"
        " AND SQL_STATEMENT NOT LIKE '%INFORMATION_SCHEMA.QUERY_STATISTICS%'"), encoding="utf-8", newline="\n")
    inputs = FILES + READER_FILES + SERVICE_FILES + PERMISSION_FILES + COMPOSE_FILES + [REGION_FILE] + SNAPSHOT_FILES + VERSIONED_FILES
    for name in inputs:
        dest = out / name
        dest.parent.mkdir(exist_ok=True, parents=True)
        dest.write_bytes((ROOT / name).read_bytes().replace(b"\r\n", b"\n"))
    verify_manifest(out)
    return {"gate": GATE, "parent": BASE, "status": "REVIEW_REQUIRED", "authorized": False,
            "authorization": "versioned", "sourceDigest": source_digest(out),
            "adapters": {name: digest(out / name) for name in inputs}}


def inventory(out):
    verify_manifest(out)
    metadata = json.loads((out / "candidate.json").read_text(encoding="utf-8"))
    # 旧封存清单没有 2810，按封存时的受管文件集复核，禁止为复验回写旧目录。
    manifest = (out / "docker/mysql/init-manifest.tsv").read_text(encoding="utf-8")
    inputs = FILES + (READER_FILES if "\tr01-t05-reader\t" in manifest else [])
    if "\tr01-t05-services\t" in manifest:
        inputs += SERVICE_FILES
    if "\tr01-t05-permission\t" in manifest:
        inputs += PERMISSION_FILES
    if "\tr01-t05-addresses\t" in manifest:
        inputs += COMPOSE_FILES
    if "r01-t05-region-20261230-v1" in manifest:
        inputs.append(REGION_FILE)
    if (out / SNAPSHOT_FILES[0]).exists():
        inputs += SNAPSHOT_FILES
    if "authorization" in metadata:
        if metadata["authorization"] != "versioned":
            raise ValueError("候选只支持版本化授权")
        inputs += VERSIONED_FILES
    if (metadata["gate"] != GATE or metadata["parent"] != BASE
            or metadata["status"] != "REVIEW_REQUIRED" or metadata["authorized"] is not False
            or metadata["sourceDigest"] != source_digest(out)
            or metadata["adapters"] != {name: digest(out / name) for name in inputs}):
        raise ValueError("候选清单不符")
    metadata["jars"] = {name: digest(out / name / "target" / (name + "-1.0.0-SNAPSHOT.jar")) for name in APPS}
    return metadata


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["prepare", "inventory"])
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    initial = args.action == "prepare"
    result = prepare(args.out) if initial else inventory(args.out)
    with (args.out / ("candidate.json" if initial else "inventory.json")).open("x", encoding="utf-8") as stream:
        json.dump(result, stream, indent=2, sort_keys=True)
    print(GATE, result["status"])
