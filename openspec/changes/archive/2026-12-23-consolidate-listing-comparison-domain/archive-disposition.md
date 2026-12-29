# 替代归档处置：房源来源与比较收敛

**归档性质：旧方案被现行内部房源和比较机制替代，不是原计划全部交付。** 原任务表保留 23/29，六项未勾保持原样。原 proposal/design/specs 是可追溯历史；不得把其中的上游 HTTP、旧 Compare 接收/身份或分享场景重新同步成现行主规范。本次只移动历史和登记有效义务，不部署、不切流，也不创建新的授权。

## 仍有效的业务和能力矩阵（原 5.1–5.3）

| 旧义务 | 当下实际合同与调用者 | 已有证据及未证明部分 |
|---|---|---|
| 5.1 房源登记、修改、状态、详情、筛选、摘要、素材/OCR/核验 | [内部房源规范](../../../specs/listing-internal-management/spec.md)和[内部房源业务 API](../../../../docs/internal-listing-business-api.md)为准；对比不改挂牌、原归属或委托链。正式唯一来源是内部 `legacy-local`，历史性质未知为 UNKNOWN，隔离样例为 SIMULATED，不回退成真实。OCR 样例或非空字段不是核验通过。 | [已归档内部真源任务 5.1、6.4](../2026-11-09-implement-internal-listing-business/tasks.md)，`ListingConfigurationMatrixTest`、`ListingV1CompatibilityGoldenSampleTest`、Listing 来源控制器及服务回归。受管模板不证明目标上的配置。 |
| 5.1 来源查询、逐套快照、版本核对和原 RAG 来源边界 | [来源 v1](../../../../docs/listing-business-api-v1.md) 三接口 `search`、`snapshots/batch-read`、`snapshots/check`，以稳定引用/版/hash/量纲/模式标识，验证当前身份和范围；当前事实不得用旧结果或样例顶替。既有 RAG 的维护按内部房源契约与其自己的验收，不是本次归档工作。 | `ListingSourceContractTest`、`ListingBusinessSourceControllerTest`、`ListingBusinessSourceContextAuthorizationTest`、`ListingBusinessSourceServiceTest`。本次没有重跑 RAG、检索评估或目标索引对账。 |
| 5.1/5.3 比较、历史、PDF、权限 | 当前 Listing HTTP 为 `POST /listings/comparisons`、`GET /listings/comparisons/{reportId}` 和 `GET /listings/comparisons/{reportId}/pdf`，报告创建支持现有 2–6 套稳定引用，历史与 PDF 按当前有效本人、owner、逐套权限和来源版本复核。当前不提供匿名或授予他人读取的分享；仅有地址、报告号、裸分享码或旧公开标记不授权。 | `ListingComparisonServiceTest#signedHttpComparisonRetainsOwnerPermissionsSourceVersionsAndPdf`、`#staleInaccessibleAndUnavailableSourcesBlockHistoricalBodyAndPdf`、`ListingComparisonReportStoreTest`、`ListingComparisonControllerMappingTest`。现状不是新历史读取规则；接收人授权分享及撤权另行设计，不标通过。 |
| 5.2 REST/RPC/MCP、领域 Agent、Supervisor、Studio 和现有业务消费者 | 旧 `/compare/**`、`CompareEngineRpcService`、旧 MCP/A2A 接收均已从仓库退役；当前 Listing MCP 提供域内来源/创建/本人读取工具，显式 Supervisor 技能按活动目录调用 `a2a:listing-agent`／`listing-comparison`，不回退旧协议。Studio 用 `StudioListingReader` 读取已签来源，`StudioCommandService` 保存自有工作区工件与回执，目前不等于已关联 Listing 领域原报告。咨询关联使用 Customer → Listing 的签名 owner 核验 RPC，仅在关联入口证明归属，不返回报告正文，也不替代历史/PDF 每次检查。Marketing 和 Media 以现有受信、用途绑定的 Listing RPC 消费当前事实，不复活旧 Compare。 | `ListingMcpToolsTest`、`ListingMcpContextBridgeTest`、`ExplicitSkillAgentWiringTest`、`ConsultationListingComparisonSkillTest`、`StudioListingReaderAuthorizationTest`、`ListingComparisonReportVerifyClientTest`；营销已有[已受理内部入队验证](../../../../docs/acceptance/marketing-accepted-publication-queue-v2.md)。静态目录、装配和隔离证据不能证明所有客户端/动态目录、目标历史数据与调用记录已核净。未验证目标部署时不要写“全部消费者迁完”。 |
| 5.3 老报告、新推荐和重新生成 | [现行卡片主规范](../../../specs/listing-comparison-cards/spec.md)的卡片/表格/PDF 同源和 owner 边界不变。价格/状态变化后读旧快照、`CURRENT / CHANGED / UNVERIFIED`、来源真正撤权仍拒绝、两套新推荐、显式重生成、新旧报告关联和 Studio ↔ Listing 领域报告接续，分别留给[新推荐对比任务](../2026-12-29-align-recommendation-comparison-flow/tasks.md) 1.1–1.3、2.1–2.3、3.1–3.3、4.1–4.3；不从旧归档宣告完成。 | 旧实现状态漂移仍可能拒读，不能用旧快照保持可读要求倒推现在已完成。旧文件/历史任务需要在真实目标另行核对，不允许通过改 owner、重放未知任务或重建报告冒充原历史。 |

现行比较的两个签名基线动作仍为 `compare.report.create`、`compare.report.read.own`，不是新增角色授权。原 4.5 的 450→460 隔离验证仍有效但不代表目标数据库已切换。历史 LR-99/KI-115 的来源/owner 修复不等同后续目标验收或恢复旧分享。未同步的历史 delta 不覆盖主规范。

## 不随归档取消的目标部署门槛

- **0.4**：对实际获准目标逐键核本地配置、受管模板、Nacos 发布清单及 Compose 传递，只记键名/来源/有效性/消费者及差异，不读写、输出或提交秘密；不得用空模板冒充目标配置。
- **3.4**：在实际目标复核内部 provider、签名、能力映射、默认关闭的可选 Memory v2 上下文，核环境配置、旧路由、服务身份和灰度/回退清单。源码删除的模块、旧 Compare 身份及匿名分享不重新启用；实际旧体若仍存在，先隔离盘点和排空。
- **5.4**：实际目标核现行入口与消费者、无未决旧调用、报告卷/原身份只读或有明确无历史证据，备份/回退责任与受管迁移记录齐备后才执行共享 Nacos/正式切流或目标退役。发现旧源历史或未知执行沿原身份只读核对，不替代重发；权限或范围不可核验则停止。旧 Promotion 的 540 空库守卫不是 Compare 报告卷盘点证据。

本次没有访问实际目标配置、报告卷、在线 Nacos 或生产；未检查外部房源或恢复旧外部入口。正式运行边界和后续检查从[当前切换手册](../../../../docs/listing-comparison-cutover.md)进入。


**2026-12-29 接续状态**：上述有效义务随后由[推荐对比专项最终验收](../2026-12-29-align-recommendation-comparison-flow/evidence/4.3-final-same-request-acceptance.md)完成源码与隔离实际联验并归档 12/12；本旧方案仍为替代归档，历史未勾任务和真实目标部署门槛原样保留。不据此恢复旧服务、修改旧身份、开放分享或声称实际目标旧报告已迁移。
