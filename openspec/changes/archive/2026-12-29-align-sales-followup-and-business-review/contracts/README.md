# 带看、佣金与受访参与契约

2026-12-12 业务问答确认，2026-12-14 整理。以下是 LR-451/452/453/454/455 的目标契约，KI-403/404/405 跟踪实施差异；未实施部分仍为规划；2026-12-29 4.3 核对实际 3.1/3.2/3.4/3.5 HTTP 输入、回执及报告，旧概念定义只作历史解释，不等于目标部署。Agent跨域授权仍独立门禁。沿用[共同 A2A 信封](../../2026-12-23-align-listing-marketing-workflows/contracts/a2a-workflow.schema.json)，不另建领域信封。

## 佣金契约 2.0

[commission-facts.schema.json](commission-facts.schema.json) 的 ID 为 `urn:bkanent:domain:commission-facts:2.0`。本期由交易完成生成佣金、对应侧经纪人确认，替代原 1.0 逐笔到账及管理员确认佣金草案。旧到账/通用业绩字段保留原语义，不能直接改名变成本期确认佣金；当前3.5仅获批的只读外部核实自动站内确认，隔离模拟非真实支付或到账，真实目标适配仍关闭。原 2026-11-27 的 36 个字段正反例记录只适用于旧1.0，不代表2.0已验运行功能。

**根 oneOf 只用于表中精确 HTTP ApiResponse.data 输出分支**，不是完整API目录或A2A调用许可；独立分页定义分别用于各自端点（空分页形态相同，不混入根oneOf）。客户端写入必须选下表对应的独立定义，不能以输出 `CONFIRMED` 自称已确认，不能指定操作者、登记/确认时间、归属、计算佣金或业绩月份。现行HTTP命令通过独立严格 body 的稳定requestId 去重，同号同内容回原回执，同号异内容拒绝，旧版本不能覆盖新版本。

| 定义 | 输入/输出及状态 |
| --- | --- |
| `CommissionTerms` | 原费用快照概念图（历史规划，非实际HTTP数据，不在根输出）；现行由实际Plan/冻结真源及佣金详情表示，不提供凭它写入的命令 |
| `RateAdjustmentInput` | 现行签约前单侧提报命令，请求 ID、当前侧版本（未曾提报为0）、拟用基点、非空原因；未签来源及侧别由路径确定 |
| `RateAdjustmentReceipt` | 原动作 `RATE_REQUESTED/PENDING`；上调、下调及已经提报过的侧恢复默认，均新申请 |
| `RateDecisionInput` / `RateDecisionReceipt` | 原申请ID路径、请求ID、预期提报版本、原摘要、明确批准/拒绝与原因；原动作 `RATE_APPROVED/APPROVED` 或 `RATE_REJECTED/REJECTED`。普通经纪找当前侧店经理，经理本人侧仅由实际直属上级独立审批；签约锁内核最新双侧且重新核权 |
| `GeneratedCommission` / `UnknownCommission` | 现行同一 Item 输出：已知原冻结、实际当前经办、独立门禁及历史动作；待确认/异议/作废停办明确状态，缺可信来源仅UNKNOWN且金额、佣金ID等为null，不猜费率 |
| `CommissionConfirmationInput` / `CommissionConfirmationReceipt` / `ConfirmedCommission` | commissionId在路径，body仅requestId＋expectedVersion＋原hash＋confirmDecision=true；原动作回执与当前详情分离，详情历史在actions，同人双侧分别确认、跨月归原完成月 |
| `CommissionIssueInput` / `CommissionIssueReceipt` | 对生成金额有异议时保持待确认，经理核查原事实，不能借异议改签约后费率 |
| `VoidRefundRequestInput` / `SubmittedVoidRefundRequest` | 对应侧经纪人说明原因、原确认佣金及拟退金额；申请不代表批准、退款或扣业绩 |
| `RefundDecisionInput` / `RefundDecisionReceipt` | 该侧所属门店经理审批精确退款申请；拒绝必须给非空理由，批准本身不扣业绩 |
| `ActualRefundRegistrationInput` / `ConfirmedActualRefund` | 本人获批后同一实际登记接口附原审批、精确版本、退款独立编号、金额及实际退回时间；只读外部核实合法响应直接生成版本3确认，失败保持批准不扣并可同键重试，已确认原键重放不再查询；无第二人工确认或支付指令 |
| `PerformanceReportSnapshot` / `PerformanceReportMetadata` / `PerformanceReportPage` / `PerformanceReportRefreshInput` | 实际 reportId、previousReportRef、month、scope、scopeRef、规则版本、水位；明确毛额/确认退款/净额，真实有界来源引用、未知值及旧版。Metadata仅公共字段，非独立端点 |
| `ExternalFinanceConfirmationCandidate` | 仅扩展预留，不在根输出或本期命令分支；不能凭自报财务确认入账 |

金额均为 CNY 元两位十进制字符串，按侧以冻结交易额和费率计算，分以下 HALF_UP；基点 `150` 为 1.5%。默认买卖侧各1.5%是项目配置，不是法定收费声明。默认值注解不自动填写持久事实；零费率可生成零佣金，实退必须为正且累计不超对应已确认佣金。手续费上限或允许的具体费率仍由项目当前政策和精确审批决定。

Schema 只校验结构；下列条件须在服务端事务及当前授权下核验：费率审批发生在正式发起前、审的是当前版、双方调整均通过；完成依据为权威有效事实；确认人是对应侧获准负责经纪人；退款经批准且原佣金同交易同侧、申请及原笔不自引用、实际金额符合批准范围；累计已确认退款余额、版本/摘要、当前经理与门店资源范围、幂等和事件持久化。用户停权或换店不能靠旧签名继续审批/确认。

**确认输入例子**（不接收客户端金额或身份）：

```json
{
  "requestId": "confirm-side-1",
  "expectedVersion": 1,
  "commissionDataHash": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
  "confirmDecision": true
}
```

### 现行销售 3.1 与 3.2 HTTP 边界

- Listing：`GET /listings/commissions/mine/v1`、`GET /listings/commissions/issues/store/v1`、`GET /listings/commissions/{commissionId}/v1`、`GET /listings/commissions/mine/months/{month}/v1`。动作 `POST .../{commissionId}/confirm/v1`、`/issue/v1`、`/review-issue/v1`：commissionId只在路径。旧body含commissionId、用户ID、金额或额外字段均拒绝。动作回执含decisionId、operatorUserId、decidedAt、精确 reviewedVersion/resultingVersion、原hash、status及reason；它是原历史而非当前门禁，详情的actions保存原动作。
- Platform：`GET /platform-operations/analytics/sales-reports/v1/months/{month}?scope=PERSONAL|STORE|COMPANY`、`POST .../refresh?scope=...`、`GET .../versions?scope=...`、`GET .../versions/{version}?scope=...`，同店 `GET /platform-operations/analytics/sales-reports/v1/rankings` 为独立范围及指标有限投影。实际当前规则2，旧规则1真正历史只读，缺证拆分为null；当前报告以实际原月消息触发或真实用户授权刷新，同水位不增版。无SSE端点：此处所有读写都是签名HTTP JSON业务响应，不把Agent生成文字或任意SSE当成佣金决定/报告。未来真实跨服务签入仍独立；不从聚合报告取得客户/材料/原件权。

### 现行销售 3.4 HTTP 边界

- Listing：`GET /listings/{listingId}/signing/fee-rates/{sourceKind}/{sourceId}/v1`；`POST .../{side}/request/v1`；sourceKind 为 `DRAFT` 或 `COLLABORATION`，sourceVersion 是实际房源版本。本人侧历史独立读/请求权。列表/详情/动作沿 `/listings/commission-rate-reviews/store/v1`、`/{proposalId}/v1`、`/{proposalId}/review/v1`，以及独立 `/supervisor/v1`、`/{proposalId}/supervisor/v1`、`/{proposalId}/supervisor-review/v1`。Listing 使用原 ApiResponse 信封。
- 只读 Plan 逐侧包含 DEFAULT/PENDING/APPROVED/REJECTED/STALE/FROZEN、精确 proposalId/hash/version、实际本人历史及动作门禁。已批准本地计划可准备提交，不替代最后签约事务中实时短签验证；关系/授权/门店变化可导致最终拒绝。默认从未提报两侧时旧资格的 `commissionRateReady=true`、`commissionRatePlanHash=null`；已提报仅以服务端当前准确摘要发起原签约，保存原提交摘要供同键重放。禁止新调用将前端自算或最新版本代入已落库的旧原键。
- Auth 沿现行管理端 raw DTO：`GET /auth/authorization/commission-rate-supervisors/v1`、`GET .../candidates/v1`、`GET .../{relationId}/v1`、`POST .../v1`、`POST .../{relationId}/review/v1`。明确原请求 ID/预期关系版本/摘要，独立有权配置与第二人复核，ASSIGN或REVOKE；仅实际有效生效关系授予本次审阅范围，独立角色码不默认授予。具体治理历史与门槛见本轮验收文档，未部署也不新增五层组织模型。

### 当前 3.5 最小退款 HTTP 边界

只接受已正式作废、原侧真实已确认佣金。本人真实现行经纪通过 `GET /listings/commissions/{commissionId}/refunds/v1`、`POST .../refunds/requests/v1`、`GET /listings/commission-refunds/mine/v1`、`GET /listings/commission-refunds/{refundRequestId}/v1`；实际店经理独立 `GET .../store/v1`、`GET .../{refundRequestId}/store/v1`、`POST .../{refundRequestId}/decision/v1` 仅初审；获准本人 `POST .../{refundRequestId}/actual/v1` 同一请求触发只读外部核实，成功直接原事务确认版本3。服务端以真实身份、原佣金/原侧版本摘要、独立实际凭证、余额及核实响应为准，客户端不得自称核实/确认人或写金额以外的业绩字段。只有五个独立角色许可：本人read/request/register和实际店read/review，不添加主管或人工确认。当前无外部系统，隔离模拟合法查询统一核实；正式无适配器拒新确认，不接支付、不上传强制原件。报告规则2当前净额、旧版本1历史保留；当前Agent跨域退款缺真实签入桥，按既有独立授权门禁，不能伪造Gateway。

### 状态、归期与可靠事件

- 正式发起签约先锁当前费用及两侧关系，费率审批与发起竞争同一版本；发起后拒绝迟到审批修改费用。仅从未提报一侧默认免额外审批，不等于免签约审核；已有调费恢复默认亦必须精确新版本获批。
- 权威完成事件按 `(dealId, feeSide)` 唯一生成佣金；经纪人确认后发出原完成月报告刷新事件。重复事件或写成功回执丢失按原事实恢复，不再生成一笔。
- 佣金异议保持未确认，退款申请为 `PENDING_STORE_MANAGER → APPROVED/REJECTED`；获批同一实际登记＋独立外部核实成功直接成为 `CONFIRMED`，无额外人工确认。申请/批准不扣，合法核实后站内确认才扣。拒绝、冲突和依赖失败不当成已确认。
- 报告分列签约套数/总价、完成套数和已确认净佣金，按签约月、完成月分别归期。所有报告带统计时间、可刷新、原版本保留。11月完成佣金1万元在12月确认或退款，均刷新11月，12月不重复增减。
- 取消/终止刷新原签约期，完成后作废还刷新原完成期，不自动扣佣金、不删除交易历史。带看原封存记录不可改，但经理获批历史新增会刷新原月报告。

常见拒绝应区分：`SIGNING_TERMS_LOCKED`、`TERMS_VERSION_CONFLICT`、`RATE_APPROVAL_PENDING`、`COMMISSION_VERSION_CONFLICT`、`COMMISSION_NOT_CONFIRMED`、`REFUND_REQUEST_NOT_APPROVED`、`REFUND_BALANCE_INSUFFICIENT`、`REVIEWER_SCOPE_CHANGED` 和依赖不可用。名称为规划动作结果，不声明已有端点已返回这些错误。

### 各层归属与去重

正式发起签约时从可信关系冻结两侧人员及门店。签约套数/全额按人员＋交易、门店＋交易、公司范围内交易分别去重：两人各一套/全额，两店各一次，同人或同店只一次，公司一次，不向上加总。查询时本人当前店仅用于“当前店/其他门店参与”分类，不搬动历史业绩；两侧佣金则按侧别分别确认，不受套数去重合并。

| 场景 | 业务结果 |
| --- | --- |
| 300万元默认费率完成 | 系统生成买方4.5万元、卖方4.5万元待确认，不宣称银行已到账；只确认买方则先只计买方侧 |
| 买方调1.2%、卖方调1.6%，只有一侧批准 | 不能正式发起；两侧当前申请均批准后才锁费率，签约后不可再调 |
| 11月完成、12月经纪人确认 | 归11月已确认佣金，自动刷新11月并保留旧版 |
| 11月佣金1万元、12月已获经理初审且独立只读核实返回合法退2000元并自动站内确认 | 最新11月净额8000元，旧1万元版保留；12月不另扣 |
| 已退8000元的1万元佣金，再并发确认两笔各2000元 | 最多一笔成功，另一笔余额不足；重试不再扣 |
| 有效交易完成后作废、没有实退 | 刷新原月相应签约/完成指标，佣金保持，退款另行办理 |

## 带看输入、审核与报告边界

以下字段使用已有共同引用类型，作为未来对应动作 Schema 的字段约束；本轮不新增文件或注册动作。Customer 承载实看/反馈/封存/补录，Listing 核房源时点及销售周期，Platform Operations 消费生效事实。

| 操作 | 输入及结果要求 |
| --- | --- |
| 实际登记 | `requestId`、获准正式/临时买方引用、逐套房源引用/来源版本、实际 `occurredAt`、明确确认；服务端给 `tripId/visitId/recordedAt`，不取客户端身份或计数状态 |
| 可选反馈 | 每套 `rating` 为1–5整数或未知，`intention/concerns` 为非空内容或未知；登记后各字段最多一次明确补充，保存前后值/操作回执，重试不重复耗机会 |
| 实际时间更正 | 仅未封存记录、精确预期版本；服务端登记时间不动；当月移历史先退出当月统计并转经理审核 |
| 历史补录审核 | 待审、退回可重提、通过立即封存；经理与负责经纪人所属门店及所审版本由当前可信上下文核验，不据客户填写店号放行 |
| 月结及错误说明 | 北京时间月底封存已有生效记录；封存后拒绝修改/删除/补反馈，仅附问题说明，不能以说明修正贡献 |
| 签约批准后 | 批准当日预约保留，次日起本房预约取消并通知；当日实看计数、批准后发生标违规；次日起只异常留档不计数，仍执行停止组织带看规则 |
| 报告输出 | 逐套和行程分列，同房多行程独立；含统计时间和版本，历史新增批准后自动刷新原月，旧版保留 |

## 业主邀请与参与边界

Interview 使用独立的、不透明邀请引用，服务端绑定 `customerProfileRef, dealRef, sessionRef, participantRef, participationState, revision`。经纪人在签约环节核身份证补档案并作提示；仅曾成功交易的卖方有访谈资格，成功后作废仍可访谈但分析为失败经验。手机号仅发送目的地，不唯一、不合并、不用短信验证码决定主体。

链接/二维码只带不可猜测的参与入口凭据，不带身份证或旧平台运行票据；服务端保存摘要并按确切关系受限交换参与能力，秘密不进模型、日志或共享Memory。持有人仅有对应场次的作答权，不得读取逐字稿或其他业务；绑定主体不等于实际操作人已被独立认证，转发代答局限不虚报解决。平台用户原认证与票据路径继续独立使用。一个业主同一交易多次访谈各自保存，分析按同一交易关联，不把访谈次数计为成交。 2026-12-29 明确：原正式卖方和真实交易绑定不变，仅新增确切受访场次不透明凭据、真实同一话轮事务与持久回执。匿名能力只能提交和获取自己确切回执、显示当前题状态，不能读逐字稿。外部投递仅端口与隔离模拟，非真实短信、不另开发身份认证；已发邀请、在途及历史不会因成交作废自动撤销，原真实授权失效仍拒新办理。

原经纪人管理入口 `GET/POST /interviews/{sessionId}/owner-invitations` 与 `POST /interviews/{sessionId}/owner-invitations/{invitationId}/revoke` 仍用已核签现行 `interview.initiate`、真实发起关系及原公司/经纪人/场次；新增邀请重核原成交及正式卖方。首次发出不透明 `oi1_` 秘密，只有首次响应含该秘密，已创建原键只回读元数据，不重复投递。邀请最多 24 小时；若需重发先撤销旧关系或等待其自然失效，保持本场稳定参与主体和新关系版本。手机号只用于可选投递参数，模拟、未请求与不可用明确分开；不保留手机号或电话摘要。

外部固定页面 `/interviews/external/respond` 仅以地址片段接收本场引用（不含旧运行票、姓名、证件或手机号），立即清除片段；独立 `POST /interviews/external/owner-invitations/exchange` 对确切场次交换最多15分钟的 `or1_` RESPOND 能力。之后 GET `/interviews/external/owner-sessions/{sessionId}/current`、POST `.../turns` 与 GET `.../replies/{requestId}` 仅通过 `X-Interview-Respond-Credential` 头，精确原键和用途独立，无平台Bearer、旧票、URL参数或用户伪造字段。网关和Interview双端精确路径/方法守门，开关 `INTERVIEW_OWNER_GUEST_ENABLED` 默认关闭；响应 no-store，秘密不持久化在浏览器，不汇入模型、通用日志或Memory。

## 营销及房源的衔接

本轮营销新规则由相邻变更承载。业务提取内容追踪来源版本，独立个人创作不因缺该链拒绝；授权给具体用户/作品/渠道，跨后续版可多次用，用途只解释。发布申请时全量授权通过才受理，三天内到期只提醒；同许可后失效不阻断原受理流程。失权站内直接撤回、站外通知即完成系统处置，独立覆盖晚到发布；草稿和历史保留，重新授权需本人确认申请恢复。交易作废对已发案例仅通知，不混为授权失权；案例去识别且素材有发布权不额外索取双方同意。首期MQ ACK仅代表入队。

过户资料仍按当前版本人工审核、原件独立授权，不因送审/获批变成营销素材。重新上架的新老房源都按最新资料及业主档案要求完整审批；旧快照不足记录为不可比，不额外经理预审、不永远挡住申请。

## 迁移与规划验收

旧1.0及现有业务流水按原语义只读保留，不补造完成依据、经纪人确认或收款事实。现行受管清单已依次新增真实事实/唯一键/事件和报告版本；在未上线系统中采用新版当前标准，旧历史只读，不提供旧写口径双轨。4.1/4.2 实际隔离链及4.3契约矩阵分别记录开发验收、原历史、重启、回退和KI-2调用点证据，不能代替真实目标环境的 fresh/upgrade/repeat、部署、权限、实际外部只读核实适配及真实消息验证；目标门禁保持。

## 独立草案：建议反馈与后续提问观察（非佣金）

本节只定义[建议反馈与后台提问分析](../design.md#41-建议反馈与后台提问分析)的字段和验收口径；不扩展佣金 Schema，不登记或修改既有动作。

**人工反馈。** 员工可不反馈；提交时只选“有帮助”或“没用”。两种选择均可省略原因。“没用”可轻提示补充理由；没有输入时只保存评价，不推断理由。以下独立 JSON Schema 2020-12 只校验客户端输入：

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "title": "AdviceFeedbackInput",
  "type": "object",
  "additionalProperties": false,
  "required": ["deliveryRef", "choice"],
  "properties": {
    "deliveryRef": { "type": "string", "minLength": 1 },
    "choice": { "enum": ["HELPFUL", "NOT_USEFUL"] },
    "reason": { "type": "string" }
  }
}
```

`deliveryRef` 定位同条回复中**某一条实际交付的建议**，不是授权凭证。服务端认证反馈人，在当前业务内核对其对该次交付的权限；由交付记录解析 `adviceVersionRef`、`topicRevisionRef`、`replyRef` 及 `scopeRef`（员工、会话、获准业务），不取主题最新版。服务端不接受客户端指定身份、权限、风险或任务状态。同一回复中的每条建议可分别评价或不评；当前意见按 `(actorId, deliveryRef)` 唯一。改选或补充原因时保留原意见、修订号、提交时间及实际操作者；相同请求重放复用原回执，不覆写之后的改选。写入成功才就地显示“反馈成功”，不向反馈人另发处置通知。一般在凌晨执行分析，不指定固定钟点；封窗入队不冻结反馈，任务开始时按可信截止点取每个键最新已提交的意见，记录所用 `feedbackRevisionRef` 和 `analysisCutoffAt`，同一次执行重试复用这一输入。历史修订不算多票，未评价不是负反馈。

| 后台记录（非反馈入参或回执） | 字段与约束 |
| --- | --- |
| 观察窗口 | `windowRef`、`scopeRef`、`initialDeliveryRef`、逐条 `deliveryRefs`、有序去重的 `questionRefs`、首次触发延长的 `extensionReplyRef`（可空）。实际交付即开窗，无须点击反馈。收集真实业务提问；没有续给建议时目标为 3，首次续给时改为 4，整个窗口不再增加。 |
| 封窗与分析 | 先记录该轮实际交付的全部建议；首次续给才延长，不清零、不另开重叠窗口。Q4 即使又交付多条建议或发生回执重放，也以四轮封窗。按 `windowRef` 仅生成一个就绪任务，一般由凌晨批次处理；到批次时仍未收满的窗口不强制封窗。 |
| 离开与收集终止 | 暂离不算结束，保留已收轮次，返回同一会话及获准业务可续收。明确结束会话或当前对话切换业务且未收齐，记录 `outcome=INSUFFICIENT_SAMPLE`、`endReason=SESSION_ENDED 或 BUSINESS_CHANGED` 及已收/目标数；不建分析任务、不产生相关性结论。其他并发会话的消息不影响本窗口。 |
| 粗判与结果 | 任务以 `windowRef` 关联证据。低相关只记结束状态，无分析正文；高相关须保存内部 `analysisText`、`evidenceRefs`（相应交付与提问）、`applicableScope`（适用或不适用情境），保存成功才算完成。依赖失败、无法判定或失权均不得记为低相关或成功。 |
| 风险复核 | 发现疑似泄密或与现行规则冲突，Agent 可立即暂停精确 `topicRevisionRef` 的跨店展示和引用（含缓存/RAG），不等收满、粗判或凌晨。有复核权的经营或知识运营人员对该修订和证据作决定，记录实际复核人、决定、版本和依据；误报可恢复经核实的原版，属实则保持旧版停用、只开放经核实的修正版。Agent 不可自行解禁，改选反馈也不会解禁。 |
| 普通修订 | 仅影响后续新业务采用的建议，不回写旧交付、不要求在办事项重生成或主动提示换版。风险暂停是当前使用资格的限制，不改写历史审计，也不能拿旧内容或缓存绕开限制。 |

**离线验收示例**

| 输入或事件 | 预期结果 |
| --- | --- |
| 有权员工对已交付 v1 选 `HELPFUL` 不写原因，或选 `NOT_USEFUL` 并说明原因；主题已更新到 v2 | 两种输入均合法，只记在 v1；第三种选项、夹带 `risk` 或 `taskStatus` 拒绝。换业务提交即使字段合法也不受理。 |
| Q1 重放，夹有工具消息；Q3 的回复交付两条新建议，Q4 的回复再次交付建议 | 对应建议各有独立 `deliveryRef`，可只评一条。Q3 把目标从 3 改为 4，Q4 结束后封窗一次，不收 Q5；回执重放不多计轮或建任务。 |
| 员工晚间给建议 A 点“没用”，窗口已封；凌晨任务开始前改为“有帮助”并补原因，同条回复的建议 B 未评 | 批次只取 A 的最新意见一次、B 无评价。A 的两次修订都可审计；同一分析任务重试不因新写入的反馈偷偷换输入。 |
| 收齐后粗判低／高／超时；或在 Q1 后发现 v1 的隐私风险 | 低无正文；高缺证据或适用范围不能完成；超时不能当低相关。风险只暂停 v1 并立即送授权复核，不暂停 v2，也不通知反馈人。 |
| “谢谢”；接着一条“换成天河，再列首付”；较长时间后回到同一会话同一业务 | 前者零轮，后者一轮；续收时从原数继续。若当事人在未满时明确结束或当前对话改办另一笔，则记录样本不足，不产出分析任务。 |
| 多人反映“先准备贷款材料”误导全款买方，但不涉及违规 | 形成有依据的新主题修订，限定适用贷款买方并保留全款反例；原版与修订依据留存，不因票数直接删主题，也不另通知反馈人。 |

相关性阈值、数据保留期限和复核权限的具体操作码未定；不能拿闲置时长替代明确结束、业务切换或低相关判断。凌晨是一般处理时段，不据此承诺某一钟点或将未收满的窗口强行送分析。
