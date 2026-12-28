# T05-LIVE 候选投影与业务入口复核

2026-12-28 · `codex/t05-live-listing-candidate` · **候选 REVIEW_REQUIRED，正式回放 BLOCKED。**

冻结 A 仍为 `b2b838bb7adfc2950cf6f6fca618a9c596b05bc8`。候选从 A 独立展开，保留[前次核对](rag-t05-live-listing.md)、T05-DEV 和原版证据门槛。本次只在本机离线构建、用本进程 H2 读写合成数据、展开部署计划和只读清点。模型请求、实际业务派发、正式库变更、环境创建均为 0。没有调整召回、融合、重排算法或质量标准。

## KI-441 先核对存取前后的投影

| 关联范围 | 候选本地实测 | 正式环境 |
|---|---|---|
| 合成源 → Listing | 120 个稳定编号，110 行未删除、10 个墓碑。按字段历史发布 130 次 UPSERT 和 10 次 DELETE | 实存未知，缺正式 MySQL 读回 |
| 业务表 → 修订与出站事件 | 三套独立历史。未绑定对照 130 个摘要变化，绑定后 140 个文档与摘要逐条匹配，差异 0 | 缺实际修订表、出站和账本对照 |
| 修订 → ES / Milvus | 只验证编解码与预期映射，分别应有 110 个物理键 | 未读两路实际数据，不能登记水位 |
| 模拟首版提示 → 回查 | 全量对照保留可读的 80 条。20 个排除请求逐个核验，每次加入指定首版和无关可读提示，均无匹配、候选或正文泄漏 | 真实 Auth、许可和 DOMAIN 未取证 |

仅 `distributed,t05-live-candidate` 部署方案给 Listing 只读挂载经固定 SHA-256 校验的 `source.json`。其中只有合成编号、修订、操作与字段。未挂载题目、答案或评测目录。普通部署不启用绑定。读回的面积和万元价格必须与原值精确相等，才可按原字段的小数位表示。仅源中无 OCR 且表值为默认 PENDING 时，在副本中恢复字段缺席。不会清空表值、全局舍入或改动规范摘要。清单不提供经纪人、权属、签约或业务行版本等额外事实。

在锁内用下一修订选择源记录。核验失败时拒绝发布，回查在权限、状态和修订核验后复算出站摘要。测试覆盖未知修订、操作不符、错号、价格、面积、状态、删除、资产、OCR、正文、源文件和修订摘要变化。H2 按受管表定义截取相关 DDL，回查用模拟身份、授权范围及检索提示，Mapper 替身执行 H2 在售和未删除筛选。未覆盖生产签约排除子查询、真实事务隔离、真实索引和外部服务。

## KI-440 再核对业务入口

| 题组 | 请求来源 | 领域核验 |
|---|---|---|
| 旧入口 100 题 | 原 `/agent/rag/listings/query` | A 与候选均完成进程内签名映射，其中 10 题 AND 顺序不同，条件集合和其余字段不变 |
| dev-access-0 至 4 | 仅原请求已有的 `listingId EQ` | 5 个售出或下架样本，目标修订 1 |
| dev-access-5 至 9 | 同上 | 5 个删除样本，墓碑修订 2，物理应缺席 |
| dev-access-10 至 14 | 同上 | 5 个旧版样本，目标修订 2，双路预期均为 1 |
| dev-access-15 至 19 | 同上 | 5 个单路滞后样本，目标修订 2，ES 预期 2，Milvus 预期 1 |

编号逐题见[历史编号表](rag-t05-live-listing.md)。20 题都是 EXCLUDE。评测侧仍独立保留 `grades/facts/forbidden` 和 `evaluation/exclude.json`。仅按原请求能否无损通过旧入口分流。新入口 `/agent/rag/listings/query-filtered` 接收原 `RagSearchRequest`，限房源空间、单一规范正整数字符串编号、双路各 100、默认融合、重排池 200、返回上限 5 和 STRICT。过滤缺失、重复、混入其他条件或改变参数都拒绝。无答案补填、正文拼接或从返回结果反推真值。

候选在 Agent 内使用已认证主体、旧操作权限和错误映射，重新分配流水号并签名。独立的 `RagFilteredListingRpcService` 校验调用方、签名、凭据和用户模式，再复用原授权、检索、补检和领域回查。补检保留编号，回查只查相符的提示。制品内进程验签和 H2 签名回查是分别运行的测试，未建立网络调用。A 的旧入口仍为 100 可表达、20 阻塞。候选新增 20 题可表达，原 RPC 与 DTO 保持原样。

Memory 仅在指定部署下可配置 `T05_PRIVATE_PREFERENCE_POLICY`，默认 STRICT。仅 `memory.v2.preference-history.marketing.marketing-agent`、偏好历史用途、无事项或授权列表时允许试验 ALLOW_DEGRADED。两种策略均先签请求和许可范围，测试覆盖正常空结果、许可拒绝与降级响应。许可错误和降级结果仍拒绝。未调用真实许可服务。

## 本轮构建与配置 SHA-256

候选修复提交为 `1a07eb3bb191b1ef6bdc4f0f26fd6c2d0c4c53b9`。候选源码指纹按构建输入路径及文件摘要计算，和分支 Git 提交号分列。候选清单固定 `parent`，不签发 A 的 `sourceSha` 或放行。构建目录仅为本轮复核输入，时间戳等可使重新打包的 JAR 摘要变化。

| 对象 | SHA-256 |
|---|---|
| 候选源码 | `8b33df642717ed262875615c191de2a4d93e6160926fca7283e2a50f2cb467a2` |
| Agent JAR | `c51ce2c15d54c5a905ac08f4250240da95430eab48fdc5910c1d83da12e9d94b` |
| Auth JAR | `babde707ddf1e4884422cb01ec84f18b5341fc98f35eeb0031fb3289a8485307` |
| Listing JAR | `ff4624e9aa31c993865fd110f614d50e112c700fc018d730962e5a4d0cfe1448` |
| Memory JAR | `272ec884eddfba78af4a7589c9e44ec06442646a1ec654ce888aa968c5277964` |
| RAG JAR | `b769694b8845f0ec697e77e66261b2a0f806b5149b171f521e306e8bf474f4fe` |
| 候选 inventory.json | `9551fe15482bad738b27dc028a7bd7069da23776c652bc13e5ab592da940419d` |
| 合成源清单 | `c22fe38f0fcd7a75428cf33854e504fb45d226f454294ec8f9f0561c24677ebc` |
| 单独的请求清单 | `6feaf2820775e9451c2badc33226e04ecb45d34a9d90f56f2eb0394bdc56049c` |
| RAG Nacos 模板 | `07ba5a9e082beefdca56b01c9321b8235acbb874305329f0c0a98b28da11a130` |
| legacy fresh STRICT | `26d9ce886e0926829d4bf85a80839f49aab0d9c06b3ca189193bd3b5cd544d58` |
| legacy resume ALLOW_DEGRADED | `7699dc5e01c0911f4927e50cb63d64599aa29057c9f22faaf463bf48a6d35817` |
| versioned resume STRICT | `dff2ebe36f2856b2ae7ab25c2277b50d3df77cbdbd4beb94f219ec9a188fed52` |
| versioned resume ALLOW_DEGRADED | `41afc7964c4ea184a3dbeadd687afc88cb7fd6ca1f44641ba795b3f423fbeb21` |

与同机 A 对照，全部 567 个已有 common 类和 131 个 Auth 应用类相同。Agent、Listing、Memory 分别有 341、436、100 个原有应用类相同。已有类变化限于 AgentController、ListingMilvusService、ListingRagFacade、ListingRagOutbox、MemoryRagSearchFacade 和相关嵌套类。新增独立 RPC、校验、入口、投影来源与私有偏好配置。RAG 的 retrieval、rpc、RerankValidator、RagAccessControl 共 17 个对照类相同。候选仍有[既有千问、账本和部署适配](rag-t05-live-listing.md)。离线 plan 核对 33 个独立目标、qwen3.7-text-embedding 2560 维 Base64 及 qwen3.7-text-rerank。未重做探针或 DEV。

## 复验和结果

按[原版预检](rag-t05-live-preflight.md)准备干净 A 工作树和只读清点后，沿用[候选构建命令](rag-t05-live-listing.md#复验)至 inventory 和 Maven 复核步骤。每次使用新目录。当前版部署计划额外要求 `--source`，以下仅生成本地文件。

```powershell
python -I -B scripts/verification/test_t05_live_preflight.py
python -I -B scripts/verification/test_t05_live_plan.py
python -I -B scripts/verification/t05_live_plan.py --candidate $c --source "$data/listing/source.json" --project bk-rag-live-check --subnet 172.30.76.0/24 --auth legacy --ledger fresh --policy STRICT
java -jar "$c/rag-service/target/rag-service-1.0.0-SNAPSHOT.jar" --rag-model-check=plan "$c/docs/examples/rag-qwen-live.yml" "$c/bk-rag-live-check-nacos/rag-service.yaml"
openspec validate upgrade-isolated-rag-retrieval --strict
```

- `RagLiveSourceIT` 通过，开发组清单、执行映射与历史模型摘要一致。
- 候选五服务及依赖 `*Rag*Test,ListingMilvusServiceTest,AgentControllerQueryTest,ListingLiveFixtureIT` 共 518 项，通过 517 项。未设置独立 `MEMORY_ARCHIVE_TEST_MYSQL_URL`，跳过 `MemoryRagOutboxMySqlTest` 1 项。
- 工作区 `-pl rag-service -am` 运行 `*Test,RagDevDefaultPathIT,RagLiveEntryIT,RagLiveCandidateIT,RagLiveProjectionIT`，common 214 项及 RAG 785 项全部通过。
- 只读预检工具测试 3 项、部署计划测试 5 项、四份离线展开、模型计划与 OpenSpec 严格校验通过。实际只读环境清点返回 `ENGINE_UNVERIFIED`，不能用离线展开推断资源可用。

## 正式回放仍阻塞

1. 候选改变业务制品，须独立复核可比性、重新核定业务基线并登记源码、配置与制品。A 的旧入口限制和原始证据保持不变。
2. 尚缺 R04 READY、隔离网络与独占窗口、五服务身份与注册、空库和索引授权、重启及恢复证明、实跑外发许可和费用额度确认。
3. 尚缺正式 MySQL 真源和账本、两路实际逐项水位、真实 Agent → Listing → RAG 及 Auth 授权、Memory 私有许可回调和故障取证。
4. 两种授权各两轮、每轮 120 题。逐题对照 RECALL、RERANK、RETURN、DOMAIN，单独保存 RAG 出口与最终回查。还须核实物理调用、重试、字节、SQL、并发、排队、P50/P95/P99、峰值、超时及剩余预算。严格门槛和停止条件不变。T05、T13、T17 不放行。
