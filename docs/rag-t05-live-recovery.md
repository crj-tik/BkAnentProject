# T05-LIVE · r01 候选制品与恢复复核

**2026-12-29　候选 REVIEW_REQUIRED　R04 PARTIAL　T05-LIVE BLOCKED**

验证工具提交 `b7ade1c32e138b0ad78a6234089c3b89f7e5e251`，位于候选分支 `codex/t05-live-listing-candidate`。本页补充[环境回执](RAG-ENV-001-R04.md)和[五服务联调](rag-t05-live-services.md)。本机 r01 已验证候选制品可复现、实际订阅、常驻 RAG 单独重启和千问候选自动回调。后两项使用不同进程。**尚不具备正式回放条件。**

## 制品与基线

冻结 A 为 `b2b838bb7adfc2950cf6f6fca618a9c596b05bc8`。从 A 和[候选适配文件](rag-t05-live-fidelity.md)在独立工作目录重建。保留旧接口、检索、排序和错误语义，差异包括用于原题过滤条件的候选入口、合成源存取校验及千问部署适配。未从答案清单注入过滤。旧入口仍只能表达 100 题。候选进程内验签 100 题和带过滤的 20 题，派发 0，远程许可 0。此项只验证入口。

- 业务构建输入 SHA-256 为 `8b33df642717ed262875615c191de2a4d93e6160926fca7283e2a50f2cb467a2`。新构建 inventory SHA-256 为 `e2775a0c48dfdbd012f7764484b5e973f281c57a67243f1e72e9e3e2e22fd3c6`。
- 五包原始字节摘要均与上次封存值不同。按条目和内嵌项目依赖复算内容，五包均与封存候选一致。完整两组 JAR 摘要和内容摘要见本机 `content.json`。受管临时样本脚本随后从 v1 更新为 v2，单独按清单校验，重新展开后业务构建输入摘要不变。
- 运行范围保留常驻 Auth、RAG 的 `dd1cb724`。工作台的 Agent、Listing、Memory 使用上次封存候选，Agent 和 Memory 分别有开发扩展。未用新构建覆盖任何 JAR，未审批或登记新基线。

| 服务 | 本次重建 JAR SHA-256 | 与封存候选一致的内容摘要前 12 位 |
| --- | --- | --- |
| Agent | `be1030555f1e1a9bf519294a7887b1dec0ad8012769e4336a47640765f2e6108` | `654a899da2c8` |
| Auth | `038408a89cb67705800dd4810de7a491afeec3deeb36fb2c7b7924cb4d361d98` | `869822cf5bed` |
| Listing | `b27da6e25148cd68fbe5171d4aeb1b241cbbbde2e2fccee32b2261aa2845be15` | `ff0db7f04329` |
| Memory | `e2a8dcc22173c7def8a4d6613e2b08c7cef8cab84d628388cc584daab5b3169d` | `15a3f8937a8d` |
| RAG | `4ab2453a0aee75ee1d0c714fcfae0fbeb519a6c9f47ed4f23af48c8ac630ecbd` | `e649de3b8fc4` |

## E4 订阅与 E5 单服务重启

开发机 Docker 引擎此前已停止。先恢复原有 14 个容器及工作台易失目录中的三个候选进程，未新增数据库、网络或卷。待五服务同时在线后另开重启观察窗口。通过 Nacos 管理端只读查询，在 BK-AGENT / DEFAULT_GROUP 按同一个客户端的发布接口和端口核对订阅。Memory 开发扩展只解析延迟引用。未把 RAG 自身监听计为消费方。

| RAG 导出接口 | 复启前、复启后及样本回收后的业务订阅方 |
| --- | --- |
| RagRetrievalRpcService | Agent、Listing、Memory |
| MemoryRagRetrievalRpcService | Memory |
| RagIndexRpcService | Listing、Memory |
| RagSpaceAdminRpcService | Agent |

共四组七条。索引和管理订阅不代表调用过写接口。停用后台索引调度，连续三次检查在途活动、出站表与队列，保留固定滞后样本。只向原 RAG 容器发出一次重启。以启动时间变化取证，Docker 手工重启计数仍为 0。健康检查在 **32.409 秒**时首次通过，含停止等待。**44.865 秒**完成复核。新进程所在容器峰值 367,865,856 字节，限额 1 GiB，累计 CPU 13,503,350 微秒，OOM 杀进程 0。其余四服务、受保护容器、制品、配置和数据快照均未变化。该峰值只覆盖恢复窗口。

房源账本 120 行仍为 APPLIED 110、ACCEPTED 5、RETRY_PENDING 5。ES、Milvus 各 110 条，按各路应有版本核对。数据库摘要为 `64135a1d09dcb7ca7e07506720b978f9c961739460f53774a39d0b76e9505d51`。旧集合仍为 BGE，未将旧向量改标千问。

## 千问非空候选自动许可

独立候选使用封存 RAG 包 `22c5e6c2cfa2249f11137c58ae7a2c495434d4ac776e4015286b8158857a37d2`。开发配置模板摘要 `c76d9de03876c6d6e323033aab2d6980985b3f2b00c1fd0b91ffb4cfc2e39559`。进程不注册、不导出服务，用临时 H2 空账本和现有 ES、Milvus 的千问专用目标。未改常驻模型或 `.env`。当前文件中的确认值与已验证的 2560 维配置不匹配，本轮只在进程内取用校验过的 DEV 双模型确认值，不能作为正式切换许可。

实际执行 34.26 秒。千问北京区发送三次，均 HTTP 200、无重试。分别为 qwen3.7-text-embedding 2560 维 Base64 固定探针、qwen3.7-text-rerank 固定探针、合成正文向量。已保存请求摘要、上游请求号摘要和文档向量摘要 `7fcbc565952faa8872a0e26690bf329517e9086884bfb823895743938c58d02a`。未发送真实用户数据。业务查询只用关键词，未测向量召回和重排质量。

受管 2830 临时授权，2840 v2 仅处理本轮合成来源和修订。使用 `memory.v2.preference-history.marketing.marketing-agent`。候选进程内调用正式索引提交和应用逻辑，账本双路版本 1、状态 APPLIED。ES 刷新后回读一条，Milvus 强一致回读一条。检索走候选进程内的签名 RPC 实现，自动许可走真实 Dubbo 至工作台 Memory，再回查 r01 MySQL。按请求号、文档、来源、修订、模式版本和摘要核验。过期范围预检不计入自动许可。

| 场景 | 融合 | 远程自动许可 | 最终返回 | 业务重排 |
| --- | ---: | --- | ---: | ---: |
| 来源有效、本人查询 | 1 | 1 次，放行 1 | 1 | 0 |
| 改用另一主体 | 0 | 未触发 | 0 | 0 |
| 移除本轮 Memory 来源和关联记录，索引仍命中，要求重排 | 1 | 1 次，放行 0 | 0 | 0 |

复核本轮七张 Memory 表及出站、撤销临时加锁权限。最终复查该账号的库级授权记录和活动或空闲连接均为 0。核对文档归属和物理身份后仅移除本轮索引及集合，回读均不存在。临时进程退出，工作目录已清理，常驻账本未改。没有重新登录开发用户。

## 本机复核与验收边界

原始证据仅保存在本机 `runtime-logs/diagnostics/2026-12-29/live-recovery/`。以下是文件 SHA-256，外部工作区需要相同的封存输入和回执才能复核。

| 文件 | SHA-256 |
| --- | --- |
| candidate-entry.json | `2cc67a6f928d4b8e8f245eeea85d591b702eb2ba3b69d8c2dc375ad6084010d4` |
| content.json | `e2f2702d5e37ac5646ac73a18f4cf349378a0db7bf0cf108880f962b43075d9d` |
| before-restart.json | `ca5c432a633258625613555b0a484d614f36a6e5a05ef05f18cc04da2ab8b056` |
| recovery.json | `98aef433af275d392a507374be5ebbcdb6cb67d2d98965cb0aa7ea89e455bd4c` |
| automatic.attempt | `d3274a91f294c8459801aa7c851ef4dc255c9416c9f2dd8aea9bb8f92f5e6671` |
| automatic.json | `3f635babfa367cfeb6b9fb09486642c8fe452eb19e15a39ae5435bd14fe823a7` |

离线投影证据另存于同目录的 `offline-projection/review/local-result.json`，SHA-256 为 `fbf5058db924f66c232a97a0e42a7b2cb84e1f8c9bff34e62590368c13e97770`。140 个事件与源匹配，绑定后存取摘要差异 0 条，未绑定对照差异 130 条，真实派发 0。

下列离线核对不会重启服务或调用模型。审计输出 `EVIDENCE_VERIFIED LIVE_BLOCKED` 并返回 2，沿用 LIVE 未放行的退出语义。67 项脚本回归通过，另有 279 项清单及 OpenSpec 严格校验通过。

```powershell
python -I -B -X utf8 scripts/verification/r01_live_recovery.py audit --candidate .work/2026-12-29/live-recovery/review --archive runtime-logs/diagnostics/2026-12-29/live-recovery
python -I -B -X utf8 scripts/verification/test_r01_live_recovery.py
python -I -B -X utf8 scripts/verification/test_r01_live_services.py
python -I -B -X utf8 -m unittest discover -s scripts/verification -p "test_t05_live*.py"
python -I -B -X utf8 scripts/deploy/test_retired_migration_runner.py
python -I -B -X utf8 scripts/deploy/test_r01_nacos_sync.py
python -I -B -X utf8 scripts/deploy/test_r01_host_agent_runner.py
python -I -B -X utf8 scripts/deploy/test_init_manifest.py
openspec validate upgrade-isolated-rag-retrieval --strict
```

按[候选构建过程](rag-t05-live-fidelity.md)使用独立输出目录和新的源夹具副本，JDK 17、Maven 3.9.14 离线构建。五服务及上游 `-Dtest=*Rag*Test,ListingMilvusServiceTest,AgentControllerQueryTest,ListingLiveFixtureIT` 共 518 项，通过 517，未提供独立发件箱测试库，跳过 MemoryRagOutboxMySqlTest 1 项。工作区 `-pl rag-service -am -Dtest=RagLiveCandidateIT,RagLiveProjectionIT` 两项通过。

`r01_live_recovery.py matrix` 只读检查。单独的 `restart` 动作会操作常驻服务。真实回调通过受管 `r01-t05-permission`、动作 `qwen-callback` 和独占输出文件运行。授权不自动续用。意外中断时先按[撤权和恢复流程](rag-t05-live-services.md)复核受限账号和样本，再检查残留物理目标。归属不明时保留现场。

按[执行单](rag-t05-001-handoff.md)仍须独立审定候选与回退点、统一五个运行制品和模型绑定，在目标配置重验 E4/E5、资源与 R04 READY。还缺部分许可只重排获准项、许可服务不可用和答复池外编号时两种失败策略的真实证据，以及两种授权各两轮逐题 RECALL、RERANK、RETURN、DOMAIN 与物理预算。正式调用许可、费用与恢复条件另核。冻结 A、历史报告和严格门槛不变。T13 真实对比未放行。
