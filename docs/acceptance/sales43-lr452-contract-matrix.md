# 销售 4.3 · LR-452 当前契约、原事实与动作回归

## 范围与基准

以 `a3d93473335913643de61d7b99a83cd5557f1b4d`（生产对应树 `88c372a4594c58587e0eeddafc21eaf5cd74d5e0`）为4.3输入。仅校正原候选佣金 Schema/契约、LR-452现行摘要及定向验证，不修改 Listing、Platform 或 Auth 的业务实现，不扩大到支付、HR、外部访谈自动摄取、Agent跨域签入或五层组织改造。

对应前置真实证据：[4.1 同一实际交易到报告链](sales41-actual-linked-business-acceptance.md)、[4.2 迁移与冷重启/同语义回退](sales42-managed-migration-restart-and-rollback.md)。本次与4.2精确已验基座对比生产路径/文件模式/blob，无差异；不把原专项测试数量相加成4.3新全仓回归。3.1–3.5原开发验收文档仅作方法和历史定位。

## 契约/输入/结果/SSE/历史矩阵

| 真实入口 | 输入/权限/状态边界 | 原结果与历史 | 4.3证据及 SSE |
| --- | --- | --- | --- |
| `ListingCommissionRateController`：签约前本人计划/提报，本店或直属上级独立审核；正式签约入口消费最新批准 | 真实角色+当前经办和门店；从未提报一侧150bps免额外审批；已提报恢复150也须新审批。经理经纪本人侧须真实独立直属上级，不自审；原房源锁内确认精确计划、当前批准及签名有效 | 双侧独立版本/原提报与决定历史；迟到、关系变化或错版不能冻结；正式发起后只读原费率，审核前金额补正只追加金额版 | 现行 `RateAdjustmentInput/RateDecisionInput/Receipt` 独立定义，实际HTTP JSON，无SSE。4.2已定向复验 `ListingCommissionRatePlanHttpTest` 三类围栏；原5个真实用例含直属关系、中央交接漂移及孤立审批。 |
| `ListingCommissionTerms` / 正式完成产生 `ListingCommissionService` 双侧佣金 | 精确双方签约日店、最后获批合同金额版、有效完成事实；每侧独立分舍入和唯一生成，未知原证据不从现默认猜 | 原事实与冻结版本保留；已获权接手人只变当前办理人、不变原归属。原草案 `CommissionTerms` 是历史业务概念，不是HTTP可直接读取/写入的DTO | 4.1真实签约/过户、双侧生成，4.2真实冷启原ID保持；3.1现行 `GeneratedCommission/UnknownCommission` 数据结构分别核对，无SSE。 |
| `ListingCommissionController`：`GET /listings/commissions/mine/v1`、`/issues/store/v1`、`/{commissionId}/v1` | 本人或独立经理审阅权+实际范围；分页游标不透明，不跨经办，未知侧真实null；列表无详情历史时actions=[] | 详情原生成、当前门禁、准确历史动作分离；作废未确认显示 `VOIDED_UNCONFIRMED`，已确认金额不自动扣，未知缺源不虚构 | 实际HTTP JSON，本次真实 `CommissionPage/GeneratedCommission/ConfirmedCommission` 采样；原 `ListingCommissionHttpTest` 分侧/游标/失权/缺源用例。 |
| `POST .../{commissionId}/confirm/v1` 与 `/issue/v1`、`/review-issue/v1` | ID仅在路径；body只允许requestId、expectedVersion、原commissionDataHash及真实confirmDecision=true或非空reason。旧概念body commissionId、额外金额、假身份拒绝；经理仅核对异议并恢复待经纪确认 | 原Receipt为decisionId、reviewedVersion、resultingVersion、operatorUserId、decidedAt、kind/status/hash和reason；detail的actions原回执保留。同键同内容现权重核后只读，不冒称当前状态；正式作废后未确认不新办 | 新Schema现行输入/原回执和详情分别验证；本轮真实旧body与额外金额HTTP400；4.2一次确认围栏、原3.1独立同侧/异议/接手与作废同锁的实际测试。无业务SSE。 |
| `GET .../mine/months/{month}/v1` | 当前本人真实获权，仅已知独立侧数值小计，未知不当作完整总额 | 原完成月毛额、确认退款、净额、未知/待确认/异议/作废停办侧计数及asOf；规则2 confirmedAmountYuan与净额同口径 | 本轮实际 `CommissionMonth` JSON。4.1与4.2真实原11月确认/退款及12月不重复。 |
| `ListingCommissionRefundController`：本人申请、实际店经理初审、本人获批 `POST .../actual/v1` | 仅正式双人作废原已确认侧，版本、原笔、独立金额/凭证明确；未经审批、越权及不一致查询禁止登记，初审不扣。真实外部只读适配器在隔离为明确模拟，无真实财务出款或第二人工确认 | 合法核实响应自动创建原事实版本3确认回执，失败保持批准同键可重试，已确认原键复读不重查；累计余额串行，同笔原月扣一次并发真实事件 | 原3.5 Schema保持实际HTTP inputs/receipts；新定向取实际 `ConfirmedActualRefund`；4.2已真实验证未批/核实不可用、一次合法确认、跨进程同键不再核实。无SSE。 |
| `SalesReportController` 当前/刷新/版本列表/精确历史 | 实际个人/店/公司显式独立角色，month+scope准确、刷新requestId；公司读码不默认授予，报表聚合不授交易原件读。真实源期限、事实水位、已登记原月范围 | Snapshot当前字段month、scope、scopeRef、previousReportRef、ruleVersion、factWatermark、metrics、changeRefs等真实业务引用；规则2净额，旧规则1原金额只读且拆分未知null。重放、旧水位不增版，历史按当前授权查。 | 新 `PerformanceReportSnapshot` 对实际当前/旧版HTTP数据，结构不猜金额。4.1实际签约/过户/确认/作废/退款6事件、原月版本与撤权；4.2真实冷启持久回执、原签名重投、历史不变。实际JSON无SSE；Agent跨域签入仍后置。 |
| `SalesReportEventConsumer.consumeMessage`、`SalesReportRefreshWorker.refreshDue`、`SalesReportRepository.publish` | 同事务真实原公司/原业务/原期间事件、受信来源签名；消费持久入箱再ACK；有限待办不扫描无待办报告，不注册任意范围，不保存用户票 | 实际原公司归属恢复仅凭明确证据，缺/冲突UNKNOWN；原月精确来源、旧版、水位、过期/反序及重复不覆盖，同一事件重投不增版 | 4.1生产MQ适配器仅网络受控；4.2实际独立JVM同三物理file H2、待办重启、完全同字节重投；非真实Broker/目标部署。 |
| `ReviewApplicationService` 同域复盘/行动：`create`、`refresh`、`writePlan`、`confirm`、`feedback`、`observe` | 实际获权当前本店正式报告精确版本，当前规则2；经理/本人行动独立scope，逐项真实负责人/期限和最新诊断/计划版本，不能借旧版、猜工作或把经理确认当被指定人反馈 | 同案刷新追加诊断历史、旧待确认计划失效、已确认原行动保留；确切原键、独立本人反馈、脱敏经验和3/4轮的精确来源状态。旧规则1历史复盘不改，当前源需真实规则2。 | 原3.3实际 Auth/Listing/Platform 组合与 `ReviewApplicationServiceTest`、`ExperienceServiceTest`；3.5规则2源门禁追加测试。前端同源4.1/4.2受控验收。真实跨域访谈/逐笔来源/Agent自动交付仍关闭独立授权门禁，不声称SSE/模型接通。 |

## KI-2 对真实动作/状态调用点

KI-2 的致命问题是运行状态机调用方与权限表/前置状态不匹配。LR-452 不新增 Interview 的通用 `transition(...)` 调用；本轮仅契约澄清。实际佣金及报表状态分别由真实事务方法的前置状态、锁与权限校验控制，对照以下既有正反用例；不把简单状态枚举当运行验证。

| 实际方法及前置/结果 | 真实回归 |
| --- | --- |
| `ListingCommissionService.confirm/issue/reviewIssue → act`：待经纪确认→确认或异议；异议→待经纪确认；作废停止新未确认动作、旧键持现权读回 | `ListingCommissionHttpTest.actualSideAmountAndOriginalMonthAreImmutableAcrossIndependentConfirmation`、`samePersonTwoSidesUnknownHistoryAndIssueReviewCannotOverwriteFrozenFacts`、`formalVoidStopsOnlyUnconfirmedSideAndKeepsExactHistoricalReceipts`、`confirmationAndActualVoidSerializeOnSameListingInBothOrders`、`inheritedCurrentHandlerFindsNewCommissionWithoutChangingOriginalIncome`。包含真实当前授权拒绝、错误状态、对照成功及同键。 |
| `ListingCommissionRateService`提报/审核/签约锁前后 `prepareFreeze/requireFreezeCurrent`：独立最新批准、默认免审仅未提报、已签不可写 | `ListingCommissionRatePlanHttpTest.exactSideApprovalRestoreDefaultFreezeAndReplay`、`staleStoreAndDefaultWithoutFeeRightsAndOtherPrimarySlot`、`managerSideOnlyActualSupervisorAndRelationDrift`、`actualCentralHandoffRequiresProofAndInvalidatesOriginalSidePlan`、`orphanOrChangedApprovalReceiptNeverFreezes`。 |
| `ListingCommissionRefundService.request/decision/register`：PENDING_STORE_MANAGER→APPROVED/REJECTED；审批通过合法核实到CONFIRMED | `ListingCommissionRefundHttpTest.approvedAndRecordedDoNotDeductFinalExactConfirmationOnlyOnce`、`concurrentApprovalsCannotOverspendAndRejectReleases`、`multiplyConfirmedOnlyActualSideAndWrongSourceDenied`、`onlyFormalVoidAndExactExternalEvidenceNeverDeductOnUnavailable`；4.2独立JVM同原实际回执不重查外部。 |
| `SalesReportRefreshWorker.refreshDue`/实际签名收件与报告持久发布：事件触发已登记范围，版本CAS和租约有效时才写 | `SalesReportRefreshWorkerTest.durableSignedConsumerOnlyRegisteredOriginalPeriodAndExactRoutesNoVersionOnReplay`、`failedProofAndExpiredLeaseRecoverWithoutNewReportOrFakeZero`、`eventArrivalAndAuthorizedClassificationChangeCannotBeOverwrittenByInflightWorker`、`transactionFailureDoesNotAckAndPartialBatchReplayIsExact`；`SalesReportRepositoryTest.actualPersistedRuleOneHistoryRemainsImmutableWhileNewRuleTwoReplacesCurrent`，4.1/4.2同源真实运行。 |
| `ReviewApplicationService`实际创建/刷新/草稿/确认/本人反馈/观察；`ExperienceService`独立来源、评价、观察、暂停与独立治理 | `ReviewApplicationServiceTest.actualFormalReportPlanAndIndependentOwnerFeedbackDoNotChangeMetrics`、`ownerMustBeEligibleAtSaveAndConfirmAndShortReceiptMustStillBeValid`、`legacyReviewIsReadOnlyAndOwnCursorCannotCrossCurrentActorOrStore`、`oldGrossRuleReviewHistoryReadableButCurrentNeedsAuthorizedNetRuleReport`；`ExperienceServiceTest`实际四路径含重复/未知/治理及无来源拒绝。旧Agent/跨域数据未连接不冒称已完成。 |

## 最终定向证据

新增 `scripts/verification/run-sales43-lr452-contract-acceptance.sh`：同源生产路径/模式/blob检查，复用真实4.2基础测试编译结果，再实际编译并执行当前合成签名HTTP完整交易、原报告来源及真实采样；对实际服务端JSON按当前Schema取正确独立定义并验证根输出分支；明确拒绝原旧body、额外金额以及伪造回执/状态/月份字段。独立结构样例用于历史rule1拆分null、缺源null和异议两动作，不冒称新增真实业务调用。结构不能证明真实身份、锁、余额或跨域权限，实际正反场景由上表既有同源业务证据补足。

实际终轮同源脚本 EXIT=0：
- `SALES43_LR452_ACTUAL_HTTP_WIRE_CAPTURED_NO_OLD_BODY_OK`
- `SALES43_LR452_SCHEMA_ACTUAL_16_NEGATIVE_9_HISTORY_AND_ISSUE_4_OK`（16份真实签名HTTP输入/响应实采样、9项独立拒绝形态、4项明确的历史/UNKNOWN/异议结构正例；后两类仅结构，不虚报真实业务运行次数）。
- 实际日志 SHA-256 `16ecf415c1d42d0795f6b8f72107e4544ea28cdd6cef31a21f7d35e4ee65e2d8`。最初浅克隆的另一提交历史对象不可达，改用精确路径/模式/blob清单比较后同源验证通过；没有联网补历史、改业务或降低验收。真实4.2基础24项及9模块构建既有结果未重复计入本次。
- 3.4/3.5已有10个命令/回执定义与11个共享基本类型在本次修改前后JSON语义完全相同；旧费用概念规划 `CommissionTerms` 和 `ExternalFinanceConfirmationCandidate` 保留释义但不作为现行根输出/命令。历史报告规则1只读，当前2真实拆分，绝不重新提供旧写接口。

真实原MySQL、RocketMQ Broker、目标部署、Gateway实际账号/密钥、外部只读核实适配及独立跨服务授权门禁保留。此专项证据不声称真实财务/身份/访谈外部系统已上线，也不修改其他专项。
