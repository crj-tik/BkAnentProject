# T05-LIVE 预检与业务证据复核

**2026-12-28 · 本机 r01 · BLOCKED**。没有 R04 READY，没有五个原版 JVM 的真实业务回放。未发起业务、模型、装载或故障请求，未改变现有容器、数据、凭据和模型配置。T05-DEV 通过条件保持不变。T05、T13 和 T17 均未放行。执行范围以 [RAG-T05-001](rag-t05-001-handoff.md) 和 [RAG-ENV-001](rag-test-environment-handoff.md) 为准。

## 核对结果

| 检查项 | 实测或剩余条件 |
|---|---|
| E0 | Windows 开发机，Docker Desktop Linux 引擎 29.8.0，Compose 5.5.1，24 个逻辑处理器，内存上限 7.47 GiB，内核 `vm.max_map_count=262144`。JDK 17.0.12、Maven 3.9.14。未确认独占环境、正式网络与资源余量。未更改宿主设置 |
| E1 | 原版 A `b2b838bb7adfc2950cf6f6fca618a9c596b05bc8` 独立干净工作树离线构建五服务及依赖。仅作本地制品对照。观察到的远端 dev-fix 为 `471fa3330b94090d97040718c1bc45799731da07`，未部署 |
| E2 | 尚缺独立的服务身份、两套授权配置与回退点核验。A 的原有客户端未包含 T05-DEV 的千问测试层适配。需另外核实原版可用的真实模型协议、维数、评分版本、执行映射、独立索引与账本，不能直接用开发归档代替 |
| E3 | `bk-rag-dev-r01` 的 MySQL、Nacos、ES、Milvus、etcd、MinIO、Redis、RocketMQ NameServer 和 Broker 共 9 个目标容器健康。未验证正式库权限、受管迁移、Nacos 实际发布与注册、业务队列隔离或数据水位 |
| E4 | 开发项目运行 14 个容器。Auth、RAG 镜像修订均为 `dd1cb724a110f4317381b070bc5f1a736896d4e5`，启动 JAR 摘要均与 A 不同。缺 Agent、Listing、Memory。两次只读清点均阻塞 |
| E5、E6 | 未做重启、真源读取、恢复和隔离演练。未签发正式环境回执。恢复前须按执行单单独核准写入、建库范围、身份、模型外发、费用上限和故障时段 |

### 原版构建指纹

本次按五个模块构建，未生成或替换部署镜像。构建时间等元数据可能改变包摘要，正式核对应使用同一次构建及其实际部署包。

| 服务 | 本次原版 A 的 JAR SHA-256 |
|---|---|
| Agent | `03795f3efe3f66d1bc56a1edee0f44e4d6bbce5927c698316c397ed1b7d4ab1e` |
| Auth | `08f2320c6505e63c1cd5702267b9538fa28fcf6b5eaf9bb38f5f119a2e9a4fe3` |
| Listing | `854ea95daa7de9eae3c338333ee9d72d2ed50f71707f08e23dbba8d73641aa79` |
| Memory | `b217e17d7ca3491e3e75bdf1b62f70e45c73162f94ce447abd548bb20edc47a6` |
| RAG | `20e4cec7b3cb51d47df316dca086eefd9b51497a9573180980182c9bcd03a8ed` |

## 真实业务调用路径与 KI-440

1. 房源入口为 `POST /agent/rag/listings/query`。原 Agent 绑定用户与权限，`ListingMilvusService.query` 组装并签名，经 `RagListingDomainRpcService.search` 进入 Listing。`ListingRagFacade` 在检索前后核身份、按版本和状态回查真源。首次满 5 条且回查不足时允许再取一次，使用新请求号、每路 150、返回上限 10。原版 RPC 返回须在服务出口采集。Agent 中的 `retrieval` 已被领域裁剪并重组正文，不能算作 RETURN。
2. 本机从原版 JAR 加载类，核对 HTTP 映射与 RPC 实现。原 Agent 使用临时测试身份签署 100 次独立进程内调用，工具验签后调用原 Listing 的请求构造器，核对真实参数。身份租约和 RPC 传输使用隔离替身，业务派发为 0。100 题的全部过滤及数量一致，其中 10 题的 AND 条件排列变化，签名仍按各次实际请求计算。
3. `dev-access-0` 至 `dev-access-19` 必须按 `listingId EQ` 限制。原版 Agent 与 Listing 请求均无该字段。不得删题、改为文字提示、以客户端事后过滤代替后端约束，或用直接 RAG 响应伪造 DOMAIN。须另行核定保持全部约束的真实业务入口。如果必须修改业务制品，先评审并重新冻结可比基线，不能继续标为原版 A。
4. 普通记忆 HTTP 入口为 `POST /internal/memory/rag/search`。偏好历史经 `MemoryV2RpcService.searchPreferences`、`PreferenceHistoryService.search`、`MemoryRagSearchFacade.searchDomainCandidates` 进入专用 RAG RPC，再由 Memory 回调许可。此调用方固定 STRICT。ALLOW_DEGRADED 须用独立获准的真实兼容入口验证，不能借普通 HTTP 或旧约束空间证明。版本化授权还需核对请求绑定与签署的 Auth 响应，不能把服务注册等同于鉴权实测。

## 复跑只读检查

在工具树根目录执行。原版目录应为新建的独立工作树。已有目录先核归属和状态。使用 Python 3.11+，输出文件必须为新文件。执行下列命令不会启动服务。

```powershell
$base = 'b2b838bb7adfc2950cf6f6fca618a9c596b05bc8'
$root = (Get-Location).Path
$id = Get-Date -Format 'yyyy-MM-dd/HHmmss'
$original = Join-Path $root ".work/$id/original"
$logs = Join-Path $root "runtime-logs/sessions/$id"
New-Item -ItemType Directory -Path $logs | Out-Null
git -c core.longpaths=true worktree add --detach "$original" $base
if ($LASTEXITCODE) { throw '原版工作树不可用' }
Push-Location -LiteralPath $original
try {
    mvn -gs .mvn-settings.xml -s .mvn-settings.xml -o -B -ntp -pl rag-service,auth-service,listing-master-service,memory-service,agent-service -am -DskipTests package
    if ($LASTEXITCODE) { throw '原版制品构建失败' }
} finally { Pop-Location }
python -I -B scripts/verification/t05_live_preflight.py --original "$original" --project bk-rag-dev-r01 --out "$logs/inventory.json"
if ($LASTEXITCODE -notin @(0, 2)) { throw '预检未形成有效清单' }
mvn -gs .mvn-settings.xml -s .mvn-settings.xml -pl rag-service -am -o -B -ntp "-Dsurefire.failIfNoSpecifiedTests=false" "-Dtest=RagLiveEntryIT,RagLiveReviewTest" "-Drag.live.original=$original" "-Drag.live.inventory=$logs/inventory.json" "-Drag.live.result=$logs/entry.json" test
python -I -B scripts/verification/test_t05_live_preflight.py
```

[预检脚本](../scripts/verification/t05_live_preflight.py)只读取指定 Compose 项目。核对引擎、健康、重复实例、实际镜像修订、PID 1 指向的 JAR 与摘要、前后容器 ID 与启动时间。退出 2 表示阻塞，允许继续独立的离线入口诊断。退出 0 只表示清单匹配，未审查 R04 的全部内容。原版入口测试通过表示已如实识别缺口，须单看 `entry.json` 的状态。本机两个结果都是 BLOCKED。

## 正式记录复核接口

[数据结构与复核规则](../rag-service/src/test/java/com/bkanent/rag/evaluation/RagLiveReview.java)及[兼容和许可规则](../rag-service/src/test/java/com/bkanent/rag/evaluation/RagLiveCompatibility.java)供正式采集端对接。当前工具消费独立采集记录，不会装载业务数据、代理 HTTP 流量、注入故障或伪造缺失的阶段。实测采集及审核仍需独立完成。

- 只在隔离端保留 `Snapshot` JSON 文件，运行前独立核对其 SHA-256、环境回执和执行映射摘要。标明 `T05-LIVE`、原版 A、两种授权各两份独立 runId。同一授权固定条件，按原开发题序逐题绑定调用，真实 RPC 编号不得跨轮复用。载入后和每轮前后各 120 条水位，分别核对目标、双路应用版本、投影摘要、删除和可见性。
- `stages` 按原计分器 `Run` 结构分别提交 RECALL、RERANK、RETURN、DOMAIN。首轮各阶段都要记录完整列表，第二次 RPC 的返回列表单列。RECALL 指授权后去重池。另存两路原始排名和原分、向量、Milvus 实参、重排原分、账本和领域回查采集摘要。原始证据须独立留存核验。空数组取实际空序列摘要。观察点、执行身份和摘要字段不能单独证明真实性。
- 每题的 `trace.evidence.DOMAIN` 绑定本机同级 `agent/<摘要>.json` 中的原 Agent 业务应答正文。只在受控端读取，禁止提交或传递原始应答。核对查询、最后一次 RPC、真源候选顺序和版本、各路得分、正文和上下文。兼容清单的 53 项按实际观测分类，独立核对两种授权、两种失败策略下的部分许可、全部撤回、不可用和池外编号。候选引用用 ID、修订号和正文摘要的联合指纹。
- 每题按组件提交 `Meter`，时长单位微秒。进入下一阶段前保留剩余时限，未调用项也要有观测依据。按授权汇总正常请求的 P50/P95/P99、最大值、排队、字节、网络调用、SDK 与网络重试、SQL、超时和并发。兼容场景的详细时序、模式原分、授权签名、故障恢复、物理计量依据和拟锁上限仍需独立复核，不能凭汇总冻结预算。
- 在受控端准备好外部证据后，使用以下只读命令。摘要从经复核的交接记录提供。缺件、计分硬违例、重复轮次或数值漂移会导致测试失败。成功最多生成 `REVIEW_REQUIRED`，无权把 T05-LIVE 标为通过。

```powershell
mvn -gs .mvn-settings.xml -s .mvn-settings.xml -pl rag-service -am -o -B -ntp "-Dsurefire.failIfNoSpecifiedTests=false" "-Dtest=RagLiveReviewIT" "-Drag.live.snapshot=$snapshot" "-Drag.live.snapshotSha=$snapshotSha" "-Drag.live.environmentSha=$environmentSha" "-Drag.live.executionSha=$executionSha" "-Drag.live.result=$result"
```

## 本轮验证

原版 A 的 Auth 66、Agent 18、Memory 45、RAG 56、Listing 39，共 224 项。当前分支 common 214、rag-service 772，共 986 项，含 `RagDevDefaultPathIT` 离线归档和 `RagLiveEntryIT`。另有 3 项容器清单脚本测试。全部无失败、错误和跳过。`RagLiveReviewIT` 仍缺真实四轮记录，未执行。无质量或发布结论。

本机证据在 `runtime-logs/sessions/2026-12-28/dev-t05-live/`，仅保留脱敏摘要供交接。

| 文件 | SHA-256 |
|---|---|
| `build-a.log` | `8f1dd0ade200a65cc835f33698a9f87f4cb1cfde61206acec3faa95f4582bccc` |
| `original-business.log` | `8d11bb9101e73787ebfb362f2043fd5cc57ee1c285902fdad45353b88d0ee839` |
| `inventory.json` | `aa13c36560944efcbc735e7784e6ec79914379bbe323a6e89d91ce83c5419087` |
| `verified-entry.json` | `41cc7a4f1f3b8cd2fcfece1cc13fe0697fdd02fa47b18ff4b70ae073d162323c` |
| `verified.log` | `f4f650d560e0f6d101cd6d7011b7f9353c1951e5b0486b1f779a427fb152362b` |
