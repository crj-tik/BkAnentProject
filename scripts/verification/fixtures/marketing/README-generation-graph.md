# 已有通用审批门：纯营销真图（仅隔离测试）

`StudioMarketingGenerationGraphActual` 基于已验证的 `StudioMarketingGenerationActual` 原 Auth/Listing/Marketing SDK、原 Memory Mapper 夹具和 `ListingGraphRunFixture` 的原 Supervisor Graph 装配模式。没有修改生产或权限、没有更改默认 `requireApproval=true`，业务角色仍是原纯生成权限且没有营销业务稿写权限。只启动私有 localhost A2A 端口，模型与调度/部分 Memory 上下文传输受控；实际 Auth provider 签入、执行绑定、原 Controller、Graph、原审批、SDK/域技能、Memory 工件存取均真实。不是目标集群网络或外部模型验收。

最终候选从同一仓库的一组已成功报告冻结原产品及测试类，不再混用旧开发分支 overlay。先在最终候选同树按本项目已有 Maven/JDK/本地缓存参数，串行完成四域编译及以下命名测试（若同树完整 reactor 已覆盖，不重复运行）：

```bash
export JAVA_HOME=/path/to/jdk17
export BK_V3_BYTE_BUDDY_AGENT=/path/to/byte-buddy-agent-1.17.5.jar
mvn -o -pl agent-service,listing-master-service,marketing-content-service,auth-service -am \
  -Dtest=StudioConversationIngressHttpTest,StudioManagedListingReadTest,MarketingDraftWorkflowTest,StudioV3AuthorizationMigrationCompatibilityTest \
  -Dsurefire.failIfNoSpecifiedTests=false -DargLine="-javaagent:$BK_V3_BYTE_BUDDY_AGENT" test
# 在相同候选，不再启动 Maven 并发，执行一次组合：
scripts/verification/fixtures/marketing/run-generation-graph-same-tree.sh
```

这个脚本读取以上四份准确 Surefire XML 的成功状态及类路径，确认原候选的各域 class/test-class 目录、真实 Listing `PairProbe` / Marketing `StudioProbe` / Auth provider / 最新 Agent 工件 guard，冻结至本次0700目录；如果使用独立 `BK_V3_REPO`，只有本测试图源从本测试分支取，所有其余源码和原类从指定最终候选取。脚本用原 `StudioMarketingGenerationActual` 基础测试源、`SalesReportAuthFixture`、`StudioMarketingMemoryArtifactFixture` 及四个未改 Memory 源编译独立测试 overlay，在私有SQL副本目录启动真实图组合；不重建 Maven、不复制缓存、不写目标仓库、自动收束本次临时目录。最终同树报告如缺失或失败，停止而不是改用旧二进制。真实 `StudioMarketingGenerationReadGuard` 也按生产 Spring 注入接线，放在原读回路径上。

原 `POST /agent/studio/v3/conversations/{cid}/messages` 明确唯一本人在售合成房源和平台，实际固定原工作/Run/Session、原 role 与源版本，调度交接不伪造处理结果。应先出现 `V3_GENERATION_REAL_GRAPH_WAITING_APPROVAL`，实际等待原通用 `ApprovalGate`，无 SDK 子生成、无产物、无原营销业务稿；本人以原 `AgentController` 的 `POST /agent/supervisor/approvals/callback` 对原 pending approval id/version 明确确认。实际审批回执同键重放不再次触发模型。目标为 `V3_GENERATION_REAL_GRAPH_APPROVED_ONCE`：一次真实签名营销 SDK、原确切 Memory artifact/series/revision 与 `WORK_RESULT`，原 H2 营销稿、审批、发布申请、外部 delivery 均零；通用工具禁用。不存在绕过或移除通用审批的模式。
