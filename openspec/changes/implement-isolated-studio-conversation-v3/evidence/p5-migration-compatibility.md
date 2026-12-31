# P5：受管加法迁移、原历史读回、开关回退语义（隔离开发层）

验证基准后端 `2e95cface022eccd03aa3612ca9f7e1668c50e6c`。本轮仅新增测试和验收说明，无产品/正式 SQL 变更，不执行部署或切换。实际测试依赖自同产品源码的已编译候选冻结，`1906e98` 与基准只差验收文档，三个新测试单独编译；不复制或变更 Maven 依赖缓存。

## 受管清单与 H2 可复验结果

| 范围 | 结论 |
| --- | --- |
| 受管清单静态约束 | `scripts/deploy/test_init_manifest.py` 核实 397 个当前清单条目（SHA-256、目标、检查文件和既有约束），其中 V3 顺序 3950–4050 共 11 项。不是 397 次数据库执行。 |
| 原受管执行器 | `test_retired_migration_runner.py` 4/4；`test_sales42_managed_runner.py` 验证合成执行器失败不记回执、同键恢复、完成跳过、哈希变更拒绝，不代表真实 MySQL 执行。 |
| Agent 3950、3960、3970、3980、3990、4000、4020、4040 | 实际 H2 3 次执行原 8 条加法迁移；10 张新表。保留旧工作、原 session/run、请求/消息/检查点、审批 claim 和原成果各行。默认关闭和显式关闭时实际 Spring V3 控制器/组件不装配，V3 GET 404；原 V1 实际 H2 HTTP 返回原 Work/Run/待审批 ID 与版本、原成果 ID/修订/正文。重新开启可读取同一原会话和 V3 聊天回执；同键重放一致，关闭期间新增的合法旧工作再迁移只补建一对一会话，不改变既有历史。 |
| Auth 4010、4050 | 原 Auth H2 绑定账、角色仓库与原 SQL 3 次执行；新增单操作执行签发账、独立 `marketing.draft.generate.own` 权限目录及迁移账。零默认角色授权，原 role_permission、user_role、用户授权状态、三位合成主体的纯角色权限快照、原执行绑定保持原值；测试收件行不代表真实 Auth 签发。 |
| Interview 4030 | 真实原历史 DDL/新收件 DDL，3 次 H2 执行，旧 case/session 与测试收件唯一键保留；原业务准备、确认、启动及角色/幂等真实 SDK/原域由既有 `StudioInterviewDomainContractTest` 独立验证。 |

本轮三域 JUnit 逻辑结果：**105 项通过，1 项真实数据库条件门禁未执行**。最终 Agent 批次 69 通过、1 条有意不连接目标数据库的条件中止；Auth 30/30，Interview 6/6。H2 仅调整存储引擎、字符集及初始化语法等兼容层，不替换领域判定。新迁移试验首次测试装配错误已纠正并复测通过，不属于领域结果。

## Maven Surefire 复验与夹具根因

同树 Java 17 离线 Maven Surefire 3.5.4 reactor（`-pl agent-service -am`）首次复现中央回归：7 项发现、6 项通过、1 项迁移夹具错误，原三 JVM 冷恢复仍通过。两地实际 `20261230_studio_v3_conversations.sql` SHA-256 一致，Maven 项目根为实际 checkout，文件及 JVM 编码为 UTF-8。进一步在真实 Maven 中逐步核前置表：第一条 DDL 后 H2 `information_schema` 已显示三张 V3 表，紧接后续 JdbcTemplate 新连接查询 `studio_v3_work_link` COUNT 却报表不存在。说明错误发生在试验库各次连接回收/重开之间，不是锚表 FK 定义、错误路径或漏执行 DDL。

测试修复仅保持每个 H2 文件库阶段的一个实体连接，避免普通 JDBC 读写使数据库自动关闭/重开；显式 SQL 资源路径和 UTF-8；每一步核前置表真实存在与 COUNT。仍保留两阶段之间真实 SHUTDOWN 后重新连接磁盘、原 FK 约束、原历史/审批/回执的所有断言及三独立 JVM 冷恢复，无产品、SQL 或权限变更。

最终真实 Maven **75 项发现、74 项通过、1 项有条件真实数据库测试跳过、0 失败、0 错误，BUILD SUCCESS**。与上述 70 项 Agent 原逻辑测试相比，本批额外包含原 `StudioListingReaderAuthorizationTest` 5 项。8 个原 SQL 的3轮24步全部通过：首次新增表从 3 增至 10，显式关库重开后的后二轮仍为 10；原 V1 HTTP 审批/成果正文及 V3 历史回执保持，原三 JVM 冷启动 1/1。此复验仅 Agent 测试，不重复累计先前 Auth/Interview 36 项，也不代表真实 MySQL 门禁完成。原失败、逐步诊断、修复通过日志依次为隔离工作目录 `.work/p5-surefire/prepatch.log`、`diagnostic.log`、`fixed.log`。

## 精确用例及执行方式

- Agent 新增 `StudioV3AdditiveRollbackReadTest.allEightAgentAddsOldReadOnlyOnOffOnAndReplay`；H2 文件库 SHUTDOWN/重开及实际 Spring default/off/on，MockMvc 读取原领域检查点和 H2 工件，无新旧执行切换。
- 既有 `StudioV3ColdRecoveryTest.previousDataAndNewReceiptSurviveIndependentColdStarts`：seed、migrate、reopen 三个独立 JVM 经同一 H2 磁盘库，原 Work/Run/消息/审批/成果不变及原回执恢复。
- Agent 既有类：`StudioConversationHttpTest`、`StudioConversationIngressHttpTest`、`StudioConversationEventsHttpTest`、`StudioV3RunScopeTest`、`StudioRepositoryProxyHttpTest`、`StudioMediaHistoryHttpTest`、`ApprovalResumeClaimStoreTest`、`DatabaseCheckpointSaverOrderTest`、`DbGraphCheckpointStoreTest`、`SupervisorAsyncStartupReconciliationTest`、`SupervisorAsyncTaskApprovalReconciliationTest`、`SupervisorAsyncWorkflowResumeReconciliationTest`。另保留有条件的 `ApprovalClaimDatabaseConcurrencyTest`，本轮显式无 BK_AGENT_DB_URL/USER/PASSWORD，未连接真实目标。
- Auth 新增 `StudioV3AuthorizationMigrationCompatibilityTest.additiveGrantLedgerAndPureGenerationCatalogueNeverGrantRoleOrUser`；既有 `StudioListingSubmissionBindingTest`、`AuthorizationRepositoryTest`、`VersionedAuthorizationMigrationTest`。
- Interview 新增 `StudioV3InterviewReceiptMigrationCompatibilityTest.receiptMigrationRepeatedWithOriginalCaseSessionAndImmutableKeys`；既有 `StudioInterviewDomainContractTest`。

可在同树 Java 17 reactor 中按上述精确类名运行模块测试，`-Dsurefire.failIfNoSpecifiedTests=false`；本轮用 JUnit launcher 对原已编译类及三个新独立类运行，不使用真实 MySQL 环境变量。受管检查三个原 Python 脚本均可从当前仓库根单独重放。

前端证据另见前端专项目录的 `validation.md`：真实 `studio-conversation-v3-history.loopback.mjs` 已验证原迁移 old Work/session/run/message、他人隔离、原工作路由与冷刷新；本轮后台新增了实际旧 V1 原成果正文与原审批信息的 H2 HTTP 读回。默认 V2 `studio-v2-54-existing-consumer.browser.mjs` 原路径控制回放已通过。前端受控回放不等于部署网关/真实业务消息。

## 回退只能保留原事实，不做破坏性降级

关闭 V3 总开关**仅证明停止注册 V3 入口**，不表示允许所有在途新版运行在旧入口安全恢复。当前原范围组件也随开关关闭，因此切换前必须先停止新 V3 受理，并核实真实各域在途 Run、消息/异步队列、原待决审批已排空或由原权限和原流程安全收束；完成后才允许关闭总开关。不得把没有依据的会话、重复原命令、未处理审批或历史关联转写到 V1；旧 V1 待审批的本轮测试仅作原数据只读展示，不执行审批。无任何 down SQL、删历史或重建业务编号。保留全部新增表和原回执，恢复开启后重读原账。

**不能勾的真实环境门禁**：目标 MySQL 原生11条SQL与实际 scalar 检查/索引/外键/DDL重试/并发审批唯一键及真实库冷恢复；生产/目标 Gateway、Auth/Redis 和域 RPC/MQ/真实角色配置联合；实际目标环境跑完在途排空/安全收束以及切换或回退；正式生产启用。H2、MockMvc、受控授权/编排、静态 SHA 或浏览器均不能替代以上。系统当前未上线，本轮不切 V2、不实际回退目标环境。


## 2026-12-31 终轮补证
最终实际产品候选 `44951c83eb221a24b87202ef82c761d7bfed14ea`，13-module Maven 171 项发现/170 通过/1 条真实 MySQL 假设跳过/0失败；Agent 8 条原迁移3轮与 10 表保持及三个独立 JVM 冷恢复；Auth 扩至4条原迁移3轮（新增受限动作与原明确批准专账，无默认角色授予）；Interview 原迁移3轮。399条受管清单静态 SHA 全核验。四领域真实原图默认/显式各8、原房源三模式、前端跨版本原回执保持与新受理停止均按隔离层验证，详见[p4证据](p4-scoped-delegation.md)。5.1 开发验收完成；5.2 固定为目标部署和实际多实例在途排空/冷恢复门禁。保留实际 MySQL 未运行，绝不将静态/文件 H2 作为生产数据库凭证。
