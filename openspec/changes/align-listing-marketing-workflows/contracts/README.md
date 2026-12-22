# 一期 A2A 契约

三个文件描述可验证的设计。所有领域使用 [共用信封](a2a-workflow.schema.json)。[房源动作](listing-actions.schema.json)和[营销动作](marketing-actions.schema.json)定义各自的请求、正常结果和待办数据。

## 2026-12-12 新规划与现行 1.0 的边界

LR-454、LR-455 是本轮目标规则，KI-405 跟踪未落地差异。现有 Schema 被 common-a2a 打包为运行资源；本次完整保留现有 `x-actions`、所有原有 `$defs` 及其可达校验语义，未把新能力注册为可执行动作。旧许可按确切图版/用途核验、重复执行前核权、三天处置等记录仅描述现行或历史实现，不代表新规划已通过验收。

`marketing-actions.schema.json#/$defs/PlannedV2*` 是未注册的新规划片段：`PlannedV2MaterialOrigin` 区分业务提取和独立创作，只有前者要求业务来源版本；`PlannedV2PublicationGrant` 绑定用户、作品及渠道，许可覆盖后续版本，可重复使用，`expiresAt:null` 表示无固定期限，`purposeNote` 不参与判定。作者自己的独立创作无需自我授权。

发布申请使用 `PlannedV2PublicationApplicationInput`，服务端生成 `PlannedV2AcceptedApplication`；全量核权失败通过 `PlannedV2PublicationApplicationResult` 返回草稿。申请时三天内将到期仅提醒。受理证据固定当时用户、已审稿图版本、渠道和许可，不因同许可后失效阻断原申请；换人/换稿图版本/换渠道或重发是新申请，重验全体授权。独立身份、账号、内容审核、来源及幂等仍有效。

`PlannedV2LossDisposition` 独立表达站内直接撤回或站外通知成功；后者仅办结通知事项，不表达外部已下架。失权事件与晚到结果须关联；重新获权不自动恢复，须本人重新确认并申请。在售房源及成交案例首版仍走小红书伪渠道 MQ；独立原创纯文字首版按原作者当前有权的部门进入指定内部 MQ，不绑定小红书账号。两类均以可信 Broker ACK 为本期投递完成，不证明已消费或已对外发帖。首版不执行或验收外部登录/扫码、实际发帖、外部结果核实、外部重发和下架。既有外部记录按原事实只读；旧 1.0 兼容合同不扩大首版流程。交易作废另行停止新成功案例，对既有内容仅通知负责人、保留历史。

以下已注册 1.0 端点和旧 `Draft*` 片段的说明保留兼容语义；差异实施完成、按新版本登记及迁移验收前不能将 `PlannedV2*` 当作开放接口。现有待办、历史确切图文包和凭证不自动变为新授权。老房源缺少下架快照的目标处理按最新要求补全当前资料及业主档案、走正常完整上架审批，无额外预审；旧运行契约的拒绝保持为待改差异。

`listing-actions.schema.json#/$defs/PlannedV2RelistCheckInput` 与 `PlannedV2RelistCheckResult` 只描述新老房源按当前要求准备上架的规划片段；旧快照不足不制造“资料一致”，当前资料齐全即可提交新的正常完整审核。它们未注册为动作，不替代现行上架接口。

## 登记发布申请动作 2.0（默认关闭）

同一工作台的发布申请命令、作品许可签名 HTTP 入口和原部门操作不改。只在新旧两端允许且 2950 受管检查通过时，Supervisor 对**新的明确申请**使用已登记的 `marketing.publication.apply-v2@2.0`。A2A 通用信封仍是 `schemaVersion: 1.0`；业务动作版本为 `contractVersion: 2.0`。新版请求用 `reviewedDraft` 代替 `draft`，固定原确切审核稿、原申请键、渠道及现行有权目标；拒绝客户端自报人员、权限、确认或投递字段。新版严格校验完整受理的确切作品、许可、来源和目标，以及原来的全部退回分支。现有 Listing 只读依赖保持 1.0；发布申请不入队、不执行外部渠道。

进入切换后，原 1.0 仅查其原结果或按原检查点安全续接；已有报价、待审、审核结果和其他 1.0 行为不变。旧申请的数据库版本保持空，旧凭证不会升级；同人同原请求键不可能跨合同重建申请。仅目标明确启用两端开关 `marketing.publication.application-contract-2.enabled`；错配、未完成迁移或版本异常拒绝，不降为 1.0。历史兼容、冷启与回退待试点验收。

## 消息与校验

| 信封或状态 | 数据从哪里来 | 谁校验 |
| --- | --- | --- |
| `REQUEST` | Supervisor 发给领域。关联工作、动作为何及本次请求幂等标识 | Supervisor 和领域按 `targetAgent + action + contractVersion` 选择 `x-actions.request` |
| `RESULT / SUCCEEDED` | 领域返回的结构化数据，`inReplyTo` 引用原请求或续接 | Supervisor 按已绑定动作验证 `x-actions.result`，再按业务状态更新任务 |
| `RESULT / WAITING_DOMAIN` | 领域声明本次暂停所需的动作、请求体及依赖 ID | Supervisor 检查依赖登记、动作权限、目标身份和该动作的请求 Schema，再经 A2A 发送 |
| `RESUME_DOMAIN` | Supervisor 回传已关联依赖的最终结果 | 原领域校验原 Task、依赖 ID、消息引用及该依赖的成功输出或失败结构 |
| `RESULT / WAITING_HUMAN` | 领域要求人处理，绑定待办、业务对象、版本、允许选项和页面数据 | Supervisor 校验原动作允许的待办及 `x-humanActions.view`，限制可见人群，再持久化 |
| `RESUME_HUMAN` | Supervisor 校验登录人决策后回转原领域 | 双方检查业务版本、权限、待办、决策名和 `x-humanActions.answersByDecision`，重复提交复用既有结果 |
| `RESULT / FAILED` | 请求或执行未能产生可用的结构化结果 | 接收端按错误码与恢复方式处理。错误描述只给出允许被当前调用人查看的信息 |

`SUCCEEDED` 表示动作产出了契约要求的记录。房源动作仍需判断数据的 `AVAILABLE` / `UNAVAILABLE`。发布动作必须区分冻结计划的模式。首版 MQ 模式只在 Broker 确认并返回 `ENQUEUED` 时显示「发布请求已入队」，不表示小红书已发帖；`PUBLICATION_QUEUE_OUTCOME_UNKNOWN` 仅用原键核对，不能重投。旧直发模式以渠道明确成功作为该目标的外发证据，`OUTCOME_UNKNOWN` 仍须人工核对。等待领域或人工时不发送工作成功结束事件。服务端保存消息和原任务的关联后，才允许消费回执或恢复。

## 一期动作

| 动作 | 执行方 | 正常结果及适用条件 |
| --- | --- | --- |
| `listing.snapshot.read` | Listing Agent | 1.0 的 `AVAILABLE` 仅能承载真实在售快照；记录不存在、无权读取或非在售返回 `UNAVAILABLE`，来源不可达走信封 `FAILED`。该结果不是签约审核通过后禁止样板起草的业务决定，见下文字段边界 |
| `listing.marketing.trade-source.check` | Listing Agent | 独立只读动作，按确切房源、用途、版本和签约／过户依据复核；没有素材、公开用权或发布结果。 |
| `marketing.draft.create` | 营销 Agent | 保存草稿后发起草稿待办。同任务可能经过改稿、调价选择和换房源。最终结果是已审核 revision |
| `marketing.publish.prepare` | 营销 Agent | 根据已审内容准备计划并等待人工确认。首版 MQ 不处理登录，旧直发模式必要时才恢复登录。可附 `followUpTaskId`：它只定位原办理人仍有权且尚无投递尝试的升版待办，由营销域锁定原渠道账号和绑定；仍须传同方案较高的确切审核修订，验证新版图和用权。完成实际调用后才返回尝试回执。 |
| `marketing.publish.mark-not-published` | 营销 Agent | 原确认人或本部门发布管理员提交未刊登结论，返回人工纠正记录 |
| `marketing.publish.mark-published` | 营销 Agent | 原确认人（`MARK_PUBLISHED`）或有账号范围的本部门发布管理员（`MANAGER_MARK_PUBLISHED`）在新运行提交确切未知尝试的版本、理由和外部发布 ID。Supervisor 返回 `PUBLISHED_VERIFIED` 与 `verification`；不改原运行及未知回执，不授权重发。 |
| `marketing.publish.republish` | 营销 Agent | 由 `correctionId` 进入重发确认；可显式附同一方案更高、已独立审核的 `approvedDraft`（`contentId/revision/contentHash`），刷新计划不延长旧计划。缺省仍只走有效的原计划。成功产出新尝试回执，`previousAttemptId` 指向原尝试。 |

房源引用沿用内部来源 `legacy-local` 的 `sourceId`。营销域将 Listing 返回的 `listingVersion`、`observedAt`、`contentHash`、`askingPriceYuan` 映射到自己的审计快照，与自己的草稿版本分开。人民币金额在跨域数据中使用元和十进制字符串，实施时按十进制值比较价格。

Listing 官方 `/a2a` 现接收单个 `DataPart` 内完整的 `listing.snapshot.read@1.0` 请求，使用由 `agent-service` 签名委托的精确 `listing.read` 或 `listing.read.all`，不从请求正文取得身份。返回的独立结果产物保留完整信封及 `inReplyTo`。元价优先读 `asking_price_yuan`；只在该字段为空时换算兼容万元。`listingVersion` 是本动作用的房源行版本，`contentHash` 对应白名单事实，不能与旧 `domain-parallel-v1` 的来源修订互换。Supervisor 的结构化发送和消费已接入下文的在售纯文案切片；全面联调仍属任务 1.2。

### 样板／成交案例依据复核

`listing.marketing.trade-source.check@1.0` 在官方 `/a2a` 只接受单个结构化请求，需精确委派 `listing.read` 并在同一已验签主体上具有 `marketing.draft.write.own`。请求工作流必须匹配签名运行。只用当前平台用户的经办归属，不扩大至全量读取，不按旧经纪号推断所有人，不从载荷接收身份。

`SHOWCASE` 必须使用签约审核依据，`COMPLETED_CASE` 必须使用当前正式过户办结依据。回执只给房源引用、用途、来源版本、当前挂牌主状态、观察时间及不透明依据；接收端必须把引用、用途、版本和依据逐项与原请求比较，不能凭 `SUCCEEDED` 或挂牌状态推定成交。不存在、无权或该用途已不可用统一回 `UNAVAILABLE`。仍可访问但版本或依据不同回 `SOURCE_VERSION_CONFLICT`，要求重新选择，不把旧审核挪过来。不返回原件、图文、成交金额或身份材料，不授予公开使用权。所在文件根校验与旧 `listing.snapshot.read@1.0` 保持原形；新动作只按对应的注册指针校验。Supervisor 可用只读预检 `POST /agent/supervisor/marketing-trade-drafts/{draftId}/source-check`，仅接收 `sessionId`、`requestId`、`revision`、`contentDigest`。只接受已有的本人会话，绑定当前短时签名运行，依次调用营销 `marketing.trade-draft.source.read@1.0`、房源确切依据复核、再回读营销当前修订。旧稿、来源冲突、撤权、错回执或依赖异常不能返回 `SOURCE_VERIFIED`。成功仅回草稿 ID、修订和状态，不发可复用凭据，不写送审、审核或发布，不替代既有 v2 正式提交的最终权威复核。

### 在售纯文案后端

- `marketing.draft.save@1.0` 接收 `listingRef`、`title`、`body` 和可选的 `expectedDraft`，核实在售后返回未审的独立修订。`marketing.draft.submit@1.0` 接收 `draft` 与明确提交的 `selectedAssets: []`；审核完成才返回 `ApprovedDraft`。旧 `marketing.draft.create@1.0` 不变。领域 `RESUME_*` 的 `agentTaskId` 绑定原业务请求的 `messageId`，传输每次新建官方 SDK Task，不恢复旧队列。
- 带图稿在待审结束且未获批准后，可以通过原运行的 `SAVE` 命令提交精确 `expectedDraft` 和 `clearImages: true`，明确另存空素材的文案修订。Studio 应在调用前提示本次不沿用原选图；省略标记时仍拒绝带图稿的普通保存。旧图版、批准记录、退回理由及已发记录均不修改。新修订可重新选图再送审，不自动开待办。
- Supervisor 的本人运行详情与 `DECIDE`／原请求恢复回执在领域确认退回时返回 `failure.code: "DRAFT_RETURNED"` 和 `failure.returnReason`。意见是绑定这次决定的原输入；前端按纯文本展示。待确认、过期、其他错误、近期列表和 SSE 均不含意见；旧回执不补写。
- `POST /agent/supervisor/marketing-draft-runs/{runId}/commands` 使用 `sessionId`、`requestId`、`type` 加该命令的数据。`SAVE`、`SUBMIT` 形状同上；`DECIDE` 发送 `approvalId`、`subject`、`decision`、`answers`。退回须理由；调价更新须提交新文案并重审，沿用须再次确认当前价。`RECOVER` 必须使用原命令的 `requestId`，并重新核对本人、运行、会话、原命令权限与 `listing.read`。未完成时只续接同一在途消息；已完成时只返回原回执，不重派、不发事件、不替换为更新的草稿。原待办已过期时返回 `APPROVAL_EXPIRED`，已办结或被替换时返回 `FAILED`（`DRAFT_APPROVAL_NOT_CURRENT`），均不返回旧审批 ID。真正返回的业务失败与传输结果未知分开。下面是首次保存示例：

  ```json
  {"sessionId":"session-1","requestId":"save-1","type":"SAVE","listingRef":{"sourceSystem":"legacy-local","sourceId":"21"},"title":"在售两房","body":"文案由经纪人提交。"}
  ```

- 保存、调价提示、新修订和批准必须与本次持久化的 Listing 复核结果一致；确认沿用或更新价还须匹配申请人已看到的调价版本和金额。同版本的重新观察时间不影响决定；金额或版本改变需重新确认。不一致时为 `RECOVERY_REQUIRED`（`DRAFT_RESULT_INVALID`），不公开未核实草稿或批准，不重建命令。
- `GET /agent/supervisor/marketing-draft-runs/{runId}` 读自己的修订与运行状态。若原命令仍在途、租约已释放或过期，且本人仍同时具备原命令的精确权限和 `listing.read`，返回可选的 `recoveryRequestId`；不返回原始命令、签名或临时 SDK Task。没有该字段时不能由页面推断恢复权限。`GET /agent/studio/v1/marketing-draft-approvals` 读本人待办概要，追加 `/{approvalId}` 读确切视图与允许决定；原 `/agent/supervisor/stream` 按会话和任务订阅，事件不含正文。`listing.read` 与专项 `marketing.draft.write.own` / `marketing.draft.review.own` 由当前授权校验，迁移只登记权限码，不默认授予。
- `GET /agent/supervisor/marketing-draft-runs?page=1&pageSize=20` 分页列出本人近期草稿，不接收用户或会话过滤条件。要求 `marketing.draft.write.own` 或 `marketing.draft.review.own`。响应 `items`、`page`、`pageSize`、`hasMore`；每项只有 `runId`、当前 `status`、UTC `updatedAt`，已存修订另有 `title` 和 `revision`。先按本人过滤，再按更新时间倒序、同毫秒按运行 ID 升序分页；上限 50。列表不带正文、会话、待办或恢复请求 ID，也不代表可办。进入草稿后重新查询详情及权限。
- 目标环境需以运维配置提供 `agent.supervised-workflow.listing-uri` 和 `agent.supervised-workflow.marketing-uri` 两个固定 HTTPS `/a2a` 端点并启用版本化授权。缺任一端点则不接收命令；不使用 Agent Card 声明的 URI 或客户端 URL。阻塞式交换默认连接上限 3 秒、完整响应上限 10 秒，并受剩余签名授权期限约束；超时不代表远端未提交。在售纯文案审批不授予发布许可，图片入口仍未开放。Studio 纯文案页面不改变发布或素材资格。

**隔离同案纯文字续作。** 完整办结后，现接手人可通过现有交接详情工作视图获得确切原稿对应的 `STORE_DRAFT_CONTINUE` 工作链接；本人在新会话显式 SAVE、送审及决定，使用与普通己稿相同的入口和请求字段，不接续旧会话、旧审批标识、原稿原文或旧素材。指定接手人必须仍具本人草稿权限、房源读取权限，批准另需本人审核权限。Listing 对该专用已签运行，只在本站审核前读本案原房的原归档在售版本，并向 Marketing 复核已完成四域、原稿与原房的确切成员及当前本人；普通房源读写、旧 A2A 1.0 示例和已在途消息保持不变。该隔离能力默认关闭，不可用于外发或其他业务动作。

**1.0 兼容边界。** `SnapshotReadRequest.purpose` 是读取时点；Listing 的 `AvailableSnapshot.listingStatus` 和 Marketing 的 `ListingSnapshot.status` 仍固定为 `ON_SALE`。不把案例伪填为在售，不给 1.0 的注册动作、待办或根 Schema 添加案例分支。Marketing 1.0 没有根载荷判别，必须按注册的 `$ref` 校验，不能以整个文件接受某个对象为准。

## 撤共享后的图文续办（现行 1.0 兼容记录，目标规则见上节）

Supervisor 在原运行内接受 `SUBMIT_WITH_LICENSED_IMAGES`。请求包含确切 `draft`、按预览顺序排列的完整 `selectedAssets`，以及 `publicationTarget`（十进制字符串 `accountId` 与正整数 `bindingVersion`）。营销域须先核对当前账号范围，再按原选用记录和当前发布图版验证已撤共享的图片。仍可从库中读取的确切版本可作为明确替换项。待审视图包含同一个目标。预览及最终批准重查原凭证；用权未核实返回 `DRAFT_IMAGE_USE_NOT_VERIFIED`，不进入发布。现有草稿和选图刷新动作保留原契约。

具备目标账号用权审核操作的录入人可调用 `POST /marketing/publication/channels/{accountId}/rights/pre-review`，传入 `expectedBindingVersion`、`evidenceRef` 和 `use`（`contentId / workingRevision / workingHash / ownerUserId / imageUuid / imageVersion / imageHash`）。此入口仅处理在售宣传，成功返回 `rightId`，不提供草稿或私图预览。录入人根据已核实的依据登记，同一办理人重复提交同一证据返回原凭证。草稿批准时，同一凭证号被关联到本次已审稿和原目标。撤回沿用该账号的 `POST /rights/{rightId}/revoke`，两份记录在同一事务更新。计划仍需另外确认，扫码恢复及实际投递仍复核确切的发布用权。

无需保留已撤共享图片时，Supervisor 接受 `REPLACE_IMAGES`，传入当前 `draft` 和完整 `replacementAssets`。营销域核对每个素材都是当前可用的发布图版，沿用草稿编号并新增工作修订。用户须显式送审，新稿独立审核及确认，旧审查、发布计划和历史回执保留。

旧计划失效且选图不变时，Supervisor 的 `REFRESH_IMAGES` 可随确切 `draft` 显式提交 `reopenForReview: true`。仅原运行已审且所有原图版仍是当前发布版、本人仍可选时另存同文案同选图的未审修订；省略时保持普通跟版，无图版变化仍为 no-op。另存不送审、不生成发布计划，旧修订和用于重发的未刊登核对原样保留。

## 用途与字段草案

除上节单独注册的依据复核外，以下均为两份动作 Schema 中**未注册**的 `$defs`，需单独按 JSON Pointer 校验；双方 Schema 的 `$id` 应加入同一离线解析表。名称不是可调用动作。启用前应另定动作版本、待办视图及权限映射，不回退到 1.0。

| 边界 | 输入 | 输出及消费方式 |
| --- | --- | --- |
| Marketing 选房/选案例 → Supervisor → Listing 候选查询 | 两侧 `DraftCandidateSearchInput` 均接收 `includeStatuses`、`excludeStatuses`，可选 `marketingUse`、`pageSize`（默认 20，上限 50）和 `cursor`；不接收用户、门店、授权或扩大搜索范围的参数 | 两侧 `DraftCandidateSearchResult.items[]` 返回内部 `listingRef`、真实 `listingStatus`、`marketingUse`、`listingVersion`、`observedAt`、当次资格依据 `basisRef`。无命中返回空数组，不回未获权对象、其数量或原因。仅有后页才给 `nextCursor`，服务端绑定原主体、条件并逐页复核 |
| 已选样板/案例 → Listing 取材与确认前复查 | `DraftShowcaseReadInput`：`listingRef` + `purpose`（创建/确认）+ `marketingUse`（`SHOWCASE` / `COMPLETED_CASE`）。不从调用方接收成交决定或用权声明 | `DraftShowcaseReadResult`：`AVAILABLE` 给当次 `source`，以及至少一项当前获准的脱敏素材 `materials[]`（`kind`、受控 `projectionRef`、`version`、`contentHash`）；无权、不存在、用途不符或无合格素材统一 `UNAVAILABLE`，无详情。权威来源不可达为技术失败，不补造结果 |
| Marketing 新建/继续样板或已成交案例 | `DraftShowcasePlanInput`：`listingRef`、`marketingUse` 和所选 `materials[]`；无 `previousRevision` 为新建，有则必须与原任务、房源、当前修订匹配。不得接收原文、原图 URL、权证、过户证明或调用方自证已审 | `DraftShowcasePlanResult` 仅为**已审内部结果**：`revision`、复查的 `source`、最终 `materials`、`rightsReviewRef`、`privacyReviewRef`、`approvedAt`、禁止该房预约的 `allowListingBooking:false`。两条审核记录须绑定确切成稿和图集、用途/渠道、复核人和时间；不通过则不产出已审结果。授权审核页按版本解析已脱敏预览，外部渠道只取通过审核的文案及派生图片，不序列化此结果或任何内部引用 |

状态筛的是挂牌值（`PENDING_REVIEW`、`ON_SALE`、`OFFLINE`、`SOLD`），不是交易节点。**建议默认**：在有权且用途合格的候选中，包含集内任一状态可命中，再减去排除集；重叠时排除优先。省略包含表示不再限制，省略排除表示不减项；显式空数组、重复值或未知状态无效。筛选在分页前执行。`FOR_SALE` 仍须实际可售；`SHOWCASE` 用于签约审核通过但尚未完成的样板，`COMPLETED_CASE` 依据有效的交易成功确认，延续样板用途。挂牌状态或客户端用途都不是该依据。两类样板均不提供该房预约或销售入口。`allowListingBooking:false` 约束的是原房源。已成交案例可引导独立的同区类似在售房推荐：Supervisor 对新请求重新鉴权并向 Listing 实时核实其他目标房源；咨询、预约只关联新选中的合格房源。案例 `listingRef`、`basisRef` 和素材许可均不是新目标的销售凭据。

**现行候选 HTTP/RPC 兼容**：实际运行的 v1 候选和点复查新增 `actualListingStatus`，表示来源挂牌字段，候选包含和排除只以此字段的权威原值为准。旧 `listingStatus` 仍是用途投影，案例为 `SOLD`，只为兼容既有待审和冻结回执；不能从它推定挂牌已售。旧提供者未返回新字段时不补猜。原样板、案例游标重查，不改变已注册的 1.0 A2A 或上表未注册草案。

**首版在售入口**：签名 HTTP `POST /listings/business/v1/marketing-candidates` 默认 `FOR_SALE`，接收本段在售查询字段，不接身份/任意搜索范围输入。按真实性、权限、页大小顺序查询；返回当前在售资格快照引用和版本，不返回地址、证件、其他未命中数量。带有效游标才继续，从原调用人的当前权限重查；游标与用途、过滤集合和页大小绑定。部署多实例须从密钥服务注入相同的 `listing.source.marketing-cursor-key`（至少 32 字节 Base64）；单实例无配置使用内存密钥，重启后旧游标需重新查询。签约样板、成交案例未接时明确返回来源不可用。该 HTTP 入口不改变已注册 A2A 1.0 单房快照。营销端通过 `POST /marketing/draft-listing-candidates` 使用同一在售查询体，必须具备草稿操作和房源读取权限；RPC 带来源操作、确切查询、用户授权上下文及有效期，不传 Bearer、不切换服务身份。Listing 核对主体和请求签名后才搜索，只返回候选及短投影；前端、真实 Dubbo 部署与目标环境尚待联验。

**契约验收样例**（草案，不是 1.0 信封）：

| 输入/输出片段或情境 | 期望及校验层 |
| --- | --- |
| 两侧查询 `{ "includeStatuses": ["ON_SALE", "SOLD"], "excludeStatuses": ["ON_SALE"] }`；仅包含、仅排除或 `{}` | 结构通过。按上述默认，组合例只能命中范围内、用途合格的 `SOLD` 项；只有普通下架或无权房时应返回 `{ "items": [] }` |
| `includeStatuses: []`、`excludeStatuses: ["SOLD","SOLD"]`、未知状态，或查询附 `actorId` / `allStores` | 两侧请求 Schema 拒绝；`UNAVAILABLE` 后附房源或用权细节也应拒绝 |
| 交易已确认成功、所选图文仍有案例用权且已去识别；先新建，后带同任务 `previousRevision` 继续 | 两次请求结构均通过；领域复查后可形成已审结果，以「已成交案例」展示。不能批准旧在售稿或为该房受理预约 |
| 素材附 `rawText`、`originalPhotoUrl`，成稿结果附 `address`、`certificateNo` 或 `allowListingBooking:true` | 封闭结构或常量拒绝。不用自由文本错误消息回显原件 |
| 形状正确但引用他人房源/素材、错用过户资料、权利已撤回，或需结合文案和画面才可定位到门牌/人物；文案暗示在售或可约该房 | **结构可以通过，领域必须拒绝**。按受信身份解析来源/关系、核验实际用权及当前版本、复核最终图文和实际预约入口；哈希、标签和审核引用本身不是授权或匿名证明 |

目标新口径：草稿确认固定事实与成稿，发布申请时核验全部许可；申请时有效即可继续后续发布，失权处置独立。图文版本改变仍需重审及新申请；用途只解释，发布权按用户、作品和渠道判断。现行 1.0 重复核验行为仍须通过新版本迁移任务调整。

### 图片生成、选用与送审

以下片段只按 `marketing-actions.schema.json#/$defs/<名称>` 校验，既不是 `marketing.draft.create` 的新分支，也不是 Supervisor 可派发的动作或待办。

| 片段 | 记录什么 | 不会发生什么 |
| --- | --- | --- |
| `DraftImageBatchResult.origin`（`DraftImageGenerationOrigin`） | `FROM_DRAFT` 固定发起时的房源、`sourceDraft.plan`（方案 ID/版本）和 `sourceDraft.draft`（草稿 ID/修订/哈希）；其成功图只回该修订的候选区。`INDEPENDENT_WITH_LISTING` 只记来源房源；`INDEPENDENT` 不带房源。两种独立来源均不带草稿 | 同房源有草稿 B，或草稿 A 已另存新版，均不得改挂、覆盖定稿或自动选用 |
| `DraftImageBatchResult.items[]`（`DraftImageGenerationItem`） | 每项用 `image.imageUuid` + `version` 标识，保留该版实际依赖的 `grantRefs`。`failures` 按尝试顺序逐次记失败码与时间；`SUCCEEDED` 表示这些失败之后的最后一次尝试成功，成功图逐张带 `displayLabel:"AI示意图"` | 房源来源不等于素材许可；无此类依赖记 `[]`，不是任意用途许可。AI 图可用于销售宣传，但审核预览和对外交付均须逐图显示「AI示意图」，图文组合不得冒充实拍或证明实际房况 |
| `DraftImageSelection` | 经纪人明确选定非空的图片 UUID/版本清单和有权编辑的 `target` 方案/草稿修订，服务端记选用人、时间。独立图到这一步才绑定，保留生成时来源 | 选用不是送审或通过。生成回调没有绑定目标、送审或发布字段 |
| `DraftImageBatchDecision` | 第三次**额外**自动重试仍失败，等经纪人二选一：`MANUAL_RETRY_FAILED` 指定失败项，或 `SUBMIT_SELECTED_SUCCESSES` 指定目标修订及已成功且明确选用的图片版本 | 手动重试关联原失败项并保留原尝试历史；不重做成功项。全失败时只能重试，不能用空图集或失败项送审。没有人工决定，不自动送审；批准时只冻结实际入审的成功版本 |

例如，同批甲首次成功、乙失败一次后成功、丙始终失败：三项 `failures` 长度分别为 **0、1、4**，总尝试数为 **1、2、4**。丙的前三次失败可记 `FAILED_RETRYABLE`；第 4 条（首次 + 3 次自动重试）只能记 `FAILED_AWAITING_BROKER`。甲、乙按批次来源留在原候选区或作为独立素材保存，不随丙重试；无房源独立图不会因批次成功而入共享库。

### 素材共享与版本：方案跟随作品，历史记录固定版本

`DraftImageVersion.imageUuid` 标识作品，`version` 记录**当次实际使用版**。首次选用以 `DraftImageSelection` 绑定作品和目标；服务端按 UUID 为未对外发布的方案解析该作品当前已发布的素材版本。这里的“素材发布”是作者发布一个图版本，不是方案发布到渠道，也不等于开放共享。下表为领域规则，不增加 1.0 动作或信封字段。

| 输入或事件 | 契约结果（以作品甲为例） |
| --- | --- |
| 甲未共享；或只明确共享到本店 | 未共享时，其他成员不能检索、读取或选用；只共享本店时，外店仍不可见。首次共享由创建人明确选择作品及本店或公司范围；记录授权人、范围、授权引用及当时图版本。只开放作品，不开放作者的草稿、会话或工作区。已有受权者在原有效范围内随作品更新，不必逐版重新勾选授权或重新选图；不扩大受众，也不授予市场使用权。 |
| 作者在自己的甲 v1 上裁剪、加字、调色，保存 v2 **素材草稿** | 同一 UUID 的新版本，不覆盖 v1。方案继续用已发布的 v1；保存或预览 v2 不触发切换，素材草稿不向库内受众开放。重新生成不同画面是新 UUID，不是甲的更新。 |
| 作者**发布素材 v2**，引用甲的方案尚未对外发布 | 该方案的当前用图随甲的 UUID 转为 v2；核验实际版本、用途、渠道用权，不因换版扩权。以已审待发 P 为例：保留 v1 的 `DraftRevisionRef`、审核决定和 `PlanRef.snapshotHash`，按 v2 形成新 revision，重新展示、重审并确认新计划；不得借旧批准、旧确认或扫码恢复发布任一版本。已送审的旧修订也不能批准新图。 |
| 同一素材更新时，方案已经对外发布 | 仅向有权的实际发布人或交接后的现负责人通知甲有新版；渠道成品仍是 v1，不自动换图、重发、下架或改写审核快照、回执。结果未知的尝试先按原记录核对，不视为未发。若要更新已发内容，另走新版审核与发布确认。 |

### 系统内衍生与站外边界

**根素材申请切片**：通过签名 HTTP 使用 `/marketing/draft-images/derivative-applications`。申请人 `PUT /requests/{requestId}`，携带源 UUID、明确用途，可选引用自己的原拒绝；此入口没有可信业务用途记录，省略时要求补充。当前管理人 `GET /sources/{source}/pending` 或 `PUT /{applicationId}/decision`，申请人和当前管理人可 `GET /{applicationId}` 读结果。不列或统计创作；拒绝不签发回执，批准没有到期字段。迁移 1160 保存此基础回执。当前根素材管理人可 `PUT /grants/{grantId}/revocation`；随后查询原申请同时返回不可变批准和撤回事实（迁移 1170），重放不新增记录。交接后来源、多级创作和后代通知另接，不能把回执当成营销或实时用权。未注册为 A2A 自动工具。

**根素材的私有创作**：`PUT /marketing/draft-images/derivative-drafts/requests/{requestId}` 以 PNG 为正文，携带 `sourceUuid`、`sourceRevision`、`sourceHash`、`grantId` 和确切的 `requestedUse`。签名身份为创作者；服务端按根许可和实际发布指针确认源，返回新作品 UUID、实际根图版本和直接许可引用。不同请求可分别创作；同请求、同输入不重复创建。原图升版不会改写已创作作品。撤回后不能新建；创作者可从 `GET /{id}` 或 `GET /{id}/image` 读取自己的既有私稿，源作者及同店成员不能访问。迁移 1180 将私稿与可选图库分开，不自动发布、不授权营销，也未开放多级衍生。

**根衍生成品首次发布**：创作者 `PUT /marketing/draft-images/derivative-publications/{id}` 提交确切草稿 `version`、`contentHash` 和名称 `title`。服务端复用根许可并检查原来实际采用的父图发布记录；父图已经升版但旧版确有发布记录时，不把父图改成新版本。迁移 1190 保存冻结成品与字节，以每件作品唯一，重复确认原样返回；变更同一次首次发布内容则拒绝。源管理人 `GET /sources/{source}` 查看成品（`after` 按 `image.imageUuid` 分页），或 `GET /sources/{source}/previews/{publishedPreviewRef}` 读确切冻结图片。没有私稿数量或工作区链接。此入口不授共享、营销或真实发布权；撤回阻止未发稿首次发布，既有成品保留，通知另接。

**已发作品后续私稿**：创作者 `PUT /marketing/draft-images/derivative-drafts/{id}/edit-requests/{requestId}` 上传 PNG 并指定 `expectedVersion`、`expectedHash`，从已发作品当前编辑头追加同 UUID 的新私版。当前许可失效时禁止编辑；创作者读自己的 `/{id}/edit-head` 和 `/{id}/editions/{version}/{hash}`，撤回后历史可读。迁移 1200 不修改首次确认的图、版本或证据。源管理人仍只访问先前的成品预览，不能发现新版私稿；不允许从私稿直接二次发布。

| 操作 | 作品归属、来源和权限 |
| --- | --- |
| 乙请求以甲的已发布作品 S 创作 | `DraftDerivativeGrantApplicationInput` 的 `sourceImageUuid` 是**直接源**。首次仍接受只给 UUID；可选 `requestedUse` 是申请意向，省略时从本次可信业务记录取明确用途，取不到先补充，不能默认全用途。服务端从可信上下文取申请人，保存本次用途快照。共同待办只交决定时 S 的当前管理人（作者或整库交接后的接任人）；不另加管理员，不因超时自动同意。 |
| 管理人拒绝；乙缩小用途重请 | `DraftDerivativeGrantDecisionInput` 拒绝必须给非空白 `reason`，申请人可见；拒绝不签发许可。乙以同一直接源、调整后的 `requestedUse` 及 `previousDecisionId` 提交**新申请**。服务端核对原拒绝确属同一申请人、同一源且用途确已调整，分配新申请 ID 和新待办；从拒绝待办重请而漏填关联或新用途时提示补充，不按 UUID-only 首请绕过。`DraftDerivativeGrantDecisionRecord` 为服务端输出，一次决定一个 ID，关联不可变申请。原用途、拒绝理由、办理人、时间和结果均可追溯，不能在旧申请上改为同意；重放同次提交不新增申请或决定。 |
| 乙获准后以 S 创作两件作品 | `DraftApprovedDerivativeUserGrant` 是服务端回执：关联批准决定、指定用户、直接源、获准用途范围快照及上游许可版本。**不设到期日，可由直接源当前管理人显式撤回**；不是三天有效，也不是永久不可撤回。有效范围内可多次创作，不逐件扣次；每次须复核整链，不跨用户、跨源、不授予营销发布权。 |
| 甲 → 乙 → 丙 | 每件作品归其创作者、另有 UUID。`DraftImageDerivativeRecord` 逐边保存 `image`、`sourceImage`（直接父 UUID + 实际版）、`creatorUserId`、`directGrant`（许可 ID + 版本）。丙申请使用乙的发布版时，只向乙作品当前管理人申请，不向甲重复送审；乙不得授出超出任一祖先允许的用途。新许可的 `upstreamGrants` 按根到父的顺序留存实际依赖，原作无上游时为 `[]`。领域在批准和实际使用时校验整链有效、版本匹配、范围不扩大且无环；父图升版、交接或后续重新授权均不改写历史边。 |
| 源作者查看衍生成品 | 只列站内基于本人源作品且**已经发布**的衍生作品，`DraftPublishedDerivativeSummary` 返回创作者、实际源版本、作品名、已发布状态和该发布版预览。先过滤再计数及分页，草稿连名称、数量和进度都不返回；管理人处理的是授权申请，不是受授人的创作进度。即便创作者本人也不能把未发布素材草稿当作营销可选成品，但可在本人工作区正常编辑。 |
| 下载甲，在站外加工再上传 | 不要求平台强制追踪加工过程或还原源作品、源版和衍生链；不伪造站内衍生记录。上传成功或没有可追溯关系都不表示合法发布，仍须核实该次使用许可并通过审核、发布确认。 |

### 撤权通知与离职续办

**显式撤回衍生许可（与撤库共享、撤发布权分开）**：管理人指定要撤的许可，服务端核实其对直接源的当前管理权，追加 `DraftDerivativeGrantRevocation`，不删除或覆盖原批准。领域沿实际许可依赖遍历**所有深度和分支**，逐个受影响作品版本记 `DraftDerivativeRevocationImpact`；不可按同图、同库或同人波及无依赖的兄弟分支。遍历清单仅供内部核验，不向源作者透露下游私稿的存在或数量。

| 以甲 → 乙 → 丙为例：甲的管理人撤回创作乙时所用的许可 G | 撤回后如何处理 |
| --- | --- |
| 乙有一版已发，另有编辑稿；丙尚未发布，方案已审待首发 | 两份未发稿均立即暂停：保留作品、修订、来源与审核历史，但不能继续加工、选用、送审或首次发布，即使该方案另有渠道发布权也不能绕过。必须重新取得覆盖本次用途及所需上游范围的有效衍生授权，追加新依赖、逐层复核后才可恢复；首发仍须实际发布用权、审核与确认。重新申请、通知已读或仅有下级同意均不等于恢复。 |
| 乙或丙已有发布版，涉及多个实际发布目标 | **所有受影响的已发布衍生作品都通知**有权办理人；涉及渠道尝试时按实际发布人及交接后的有权现负责人送达。只告知各自有权处理的已发版本，不自动改帖、重发或下架。对每一实际展示按图版、方案版本、用途、渠道和目标复核：有独立有效发布权的可继续展示，只提醒、不计时；只有实际发布权也失效的使用才进入下述 目标站内直接撤回/站外通知规程（旧 DraftImageRevocationNotice 结构仅保留兼容）。结果未知的发送先核实原尝试，不当作未发重送。 |
| 另有丁直接使用甲，但不依赖 G | 不暂停丁、不发该撤回通知。重放同一撤回不重复暂停；通知按事件、受影响使用与收件人去重，不重设已有期限。 |

**仅撤素材库共享**：新方案不能再从该库选图。撤共享前已有选用记录、但尚未发布的目标保留原选用关系，不恢复一般库检索或新方案选用。新规划在发布申请时核验授给当前用户、覆盖该作品及渠道的全部独立发布许可；用途文本不判定，作品升版不使许可失效。全部通过才受理，未通过回草稿，允许去掉无权项或重新获权；已受理申请不因其许可后续失效重新阻断，独立处置仍执行。换图或跟版仍须重新审核实际图文并形成新申请。旧按用途、精确图版和目标重复核权的 1.0 结构仅保留兼容。已发成品不因退库而自动改帖或下架，有独立有效发布权时只提示、不触发营销失权处置；仅营销许可失效也不取消独立有效的库共享。

**实际市场用权失效的新口径**：到期与主动撤回等同失权。新发布申请若任一许可不通过就回草稿；已受理申请保留申请时的完整证据正常继续。对真实失权发布目标执行独立处置，站内直接撤回、站外通知实际发布人后完成通知事项；无三天等待，不要求外部下架证明，也不把已通知写成已下架。许可对作品覆盖后续版本，实际稿图仍留确切版本，已有独立有效许可的目标不误撤。

旧 `DraftImageRevocationNotice` 的 `originalDueAt` 和旧 `DraftContinuationAudit` 的期限字段保留为历史结构；新处置使用未注册的 `PlannedV2LossDisposition`，不能把旧 +72 小时时间当成当前执行条件。接手人以本人权限处理，保留实际发布人和原回执，不因交接复制原用户的发布许可，不延后失权处置。原发布人与有权现负责人只取得各自可见事项的通知。

**HR 发起与正式业务交接是两项独立职责。** 本系统只接收经认证和授权的 HR 服务发起业务交接：输入为离职或同公司调店类型、原因、原经办、指定接手人和稳定请求标识。不主动查询 HR，不跟踪、同步、修改人员状态，也不等待人员流程。原店及原经办按本系统可验证的历史组织关系或确切业务归属判定；缺证只记待核，不从当前店或 HR 请求推定。 HR 不获得业务读取、签收或审核权限。正式业务交接（内部证据合同，不视为已接通或部署）的办结动作分别盘点原经办名下的全部素材和全部未结站内事项（含按原消息键的 MQ 待核及站内失权；外部操作不列，已入队原回执只读），不以素材库、方案引用、待办或调用方自报清单代替。即使一张私有图从未共享、从未用于方案且没有待办，也须将素材本身及其后续管理权移交同一接任人，不是只转待办。私有仍私有，本店共享不变为公司共享；不改作品 UUID、实际版本、源作品关系、原创建人/衍生创作者及历次审核、发布、处置留痕，不因交接追加市场许可。

办结时核对接任人在岗、逐项对资源及动作有权、两份清单均已由此人完整接收、本人一次显式确认该完整版本，并由独立审核员复核。例如 A 接收草稿与撤权待办，却漏接上述私有图，或把图拆交 B，均不得办结；办结前新增的素材或事项也须交妥。不默认管理员接管，不代为发布，不延后独立失权处置。独立紧急停权无需等待交接；业务交接未办结不要求恢复原账号权限，不判断 HR 人员流程。

**接手完整性验收（服务端内部合同，当前未接移交入口）**

| 必需证据 | 权威方及核对方式 |
|---|---|
| 单一接任指派 | 来自已认证的 HR 发起请求，仅作为待核指定，不是站内用户自报或人员流程的结果。原案引用、指派版本、交出人、接任人及有效范围必须一致；在本系统核实接任人现时为原门店在岗经纪人，且与交出人不同。 |
| 两份完整盘点 | 素材库枚举全部素材（含未用未共享私图），各业务台账枚举全部未结事项。记录同一交出人、清单引用和版本、每项类型/唯一引用/确切版本及两类完整性证明；当前版本或项目集合变化需重新盘点。现有分页是局部读取，不是完整性证明。 |
| 有效在岗与逐项权限 | 组织/经纪关系给出实际在岗证据；Auth 提供账户状态和实时权限，各资源域提供具体资源/动作的权限核实。须在当前复盘之后核验并在判断时有效。账户 ACTIVE、同店、管理员标签均不代替在岗和逐项权限。 |
| 逐项接收回执 | 接任人以本人身份对同一份完整盘点版本显式确认一次，域台账逐项核对并由服务端留存回执；绑定指派版本、盘点版本、确切项及版本、接任人、时间和唯一回执号。拆给他人、重复、旧版本、遗漏任一项均不能补猜。 |

代码仅对**已认证的内部证据**判定是否一致，不能证明证据来源，不接客户端字段、不签发代办权。正式办结前仍须在提交边界复验同一组版本及实时权威证据；未接提供方不得办结。紧急停权、实际发布人及原处置截止时间与这项只读核对独立。


### 新规划片段的结构与领域验收

- 发布许可接受 `expiresAt:null`；未授给当前用户、跨作品或渠道不符由领域拒绝，不从用途文本推断可用。
- 申请结果不能同时是受理和回草稿；受理证据中的授权必须覆盖正文和全部实际选图，结构通过不代替完整性校验。
- 三天内将到期提醒只在申请时仍有效时产生；已到期/撤回拒绝新申请，受理后到期不能回写原申请为拒绝。
- 站内结果不能写 `EXTERNAL_NOTICE_SENT`；站外结果不能写 `WITHDRAWN_ON_SITE`，通知成功须带原通知回执，不得据此生成外部下架事实。
- `PlannedV2*` 均未被现有 `x-actions` 引用；新增定义不改变已注册根的形状或依赖指纹。

**6.2 默认关闭的隔离 HTTP 合同**：前缀 `/marketing/draft-images/library/{workUuid}/publication-grants`。`PUT /requests/{requestId}` 以 `granteeUserId`（字符串）、`channel`（首版仅 `XIAOHONGSHU`）、可选 `expiresAt` 和 `purposeNote` 授予许可，返回 `grantId`。`PUT /{grantId}/revocation` 由当前管理人撤回；`GET /{grantId}?channel=XIAOHONGSHU` 只给确切受授人查当前有效许可证据。仅接已可信登记的前向原图，复用签名 `marketing.draft.write.own`，不产生图库可见、稿件批准、发布申请或投递。回放授予只返回原号，不表示许可有效。

### 现行与历史结构验收记录（不代替上述新口径）

| 校验层 | 正反例与责任 |
| --- | --- |
| Draft 2020-12（按片段 `$ref`，开启 `uuid`、`date-time` 格式断言） | 有房源的独立生成可通过，附 `sourceDraft` 则拒绝；拒绝非 UUID、缺版本/授权依赖、成功图漏标或冒标实拍、四败仍标可重试、第五次自动尝试、一次决定同时带成功与失败清单。撤权清单缺图版本、`affectedUses:[]`、撤权续办漏原期限均拒绝 |
| 首请、拒绝与重请 | 首请 `{"sourceImageUuid":"00000000-0000-4000-8000-000000000001"}` 通过；同一输入加 `"previousDecisionId":"d1","requestedUse":"仅作门店内培训配图"` 也通过。只加原决定 ID 或填空白用途、客户自报审批人/受授人/件数均拒绝。`{"decision":"REJECT","reason":"所请用途超出内部培训范围"}` 通过；拒绝缺理由或理由全空白均拒绝。引用他人决定或照抄被拒用途，结构可通过但领域不得受理为调整用途重请。 |
| 平台内衍生记录与源作者投影 | 乙 v1、直接源甲 v3、乙作者及 `directGrant:{"grantId":"G","grantVersion":1}` 组成的 `DraftImageDerivativeRecord` 可通过；缺直接许可版本、`sourceImage` 漏实际版、附 `workspaceUrl` 均拒绝。批准回执带 `expiresAt` 也拒绝。源与成品 UUID 相同、漏记祖先或子许可越过祖先范围，即使结构通过，领域也必须拒绝。`DraftPublishedDerivativeSummary` 拒绝 `DRAFT` 及草稿预览/进度；领域另验实际发布和访问权。以上均不是 1.0 请求、结果或待办。 |
| 撤回后的分流 | `DraftDerivativeRevocationImpact` 对已发要求 `notificationRef`，对未发只允许 `UNPUBLISHED_PAUSED`，两者均不收 `originalDueAt`。结构不能证明后代已查全、消息已送达或独立许可仍覆盖该帖子；领域须逐项核实。不可将已发提醒当作 `DraftImageRevocationNotice`，也不能拿三天期限放行未发草稿继续加工。 |
| 领域授权与状态 | 校验当前可信办理人、开放待办及方案/草稿修订；逐项解析图片、真实生成结果和授权依赖，核实用途、渠道、时间和替代许可，检查实际图文与呈现。格式正确的他人 UUID、失败图冒作成功选项、与撤权无关的图或重算后的有效时间戳，均不能生效。不能靠 `uniqueItems` 证明同一批次内 UUID 唯一，也不能靠标签证明成品实际标明示意 |
| 应用幂等 | 发起时将批次和逻辑项绑定到预留图标识；用批次、项及尝试序号识别回调，重放复用结果，不分配新 UUID、不升版、不重复挂图或触发重试。例如丙第 2 次失败回调两次只追加一次 `failures`；丙第 3 次或同批另一项即使同码也各记一次，不按失败码、内容或时间去重。人工选择/重试/送审按决定请求去重，同批已成功项不随失败项重做；撤权按事件及确切使用、发布目标去重，重放不重复处置、不改期限。以上需要服务端持久状态，Schema 通过不代表授权或幂等成立 |

## 最小消息示例

```json
{
  "schemaVersion": "1.0",
  "kind": "REQUEST",
  "messageId": "msg-listing-1",
  "workflowId": "run-marketing-1",
  "sourceAgent": "supervisor",
  "targetAgent": "listing-agent",
  "action": "listing.snapshot.read",
  "contractVersion": "1.0",
  "sentAt": "2026-11-25T10:00:00+08:00",
  "idempotencyKey": "read-listing-1",
  "causationId": "msg-marketing-dependency-1",
  "payload": {
    "listingRef": {"sourceSystem": "legacy-local", "sourceId": "21"},
    "purpose": "MARKETING_DRAFT_CONFIRM"
  }
}
```

会话凭据在服务间的信任机制处理。业务数据里的标识、引用、哈希、决定与号码均须与服务端保存的工作流记录对齐。浏览器的决定内容只描述它选择了什么，办理人从 Auth 签名身份取得。二维码在待办中以短期引用表示，使用受权入口查取。动作权限、审批匹配、租约及去重由运行逻辑校验。

### 已发布衍生父图的签名 HTTP 首段

- `PUT /marketing/draft-images/derivative-applications/requests/{requestId}` 除 `sourceImageUuid`、`requestedUse` 及可选 `previousDecisionId`，对站内衍生父图必带其确切 `sourcePublicationRef`（父作品站内发布回执的 `publishedPreviewRef`）。仅持此引用不能读取预览或创建草稿；只有直接父的当前创作者可通过原 `/{applicationId}/decision` 决定。初始根图申请不传该字段，仍校验可读范围。
- 批准回执的 `upstreamGrants` 列出实际依赖的许可 ID 和版本；`GET /{applicationId}` 的 `effective` 表示读取时的许可链状态，不是写权限或可长期缓存的许可。精确回放可读取历史决定，不视为重新授权。
- 从根到当前成品最多 16 条衍生边，各级只能使用本次冻结的实际发布父版。没有经验证的用途包含关系时，只准相等的规范化用途。尚不开放整库交接、未发布图片、站内素材营销选用或任何渠道发布能力。

### 本人已发布衍生成品撤权清单

`GET /marketing/draft-images/derivative-publications/withdrawal-impacts?limit=20&after={nextAfter}` 需要既有签名 `marketing.draft.write.own`。每页扫描当前签名主体最多 50 个已发布成品；游标按成品 UUID 递增，仅是当前位置，不授予访问权限。即便本页 `items` 为空，只要返回 `nextAfter` 就继续；刷新从无游标开始。只返回已证实受影响的本人冻结图版、标题、站内发布引用、首个适用的撤权事件及时间。多次刷新或多个上游相继撤权不制造重复待办；历史无法验证的记录不作为撤权事实，也不代表仍然有权创作。清单是只读证据，不代表已发送通知、已自动下架、已确认外部发布权失效或已移交给现负责人。

- 可选站内通知准备工作器 `marketing.derivative-withdrawal.notice-preparation-enabled` 默认关闭。只为已发布成品的首个真实撤权及固定创作者创建耐久待发任务；投递入口 `sendAuthorizedDerivativeWithdrawal` 另用 `marketing.derivative-withdrawal.notice-dispatch-enabled` 与 `notification.authorization.derivative-withdrawal-enabled` 两端开关，默认关闭且需已有受信签名调用者。只接受固定文案、当前合格收件人及 `marketing-derivative-withdrawal:{publicationUuid}:{recipient}`；回执为真实收件箱行 ID，丢回包重取原行。不会触发渠道或自动下架。

### 重新获准后恢复从未发布的私稿

`PUT /marketing/draft-images/derivative-drafts/{id}/restore-requests/{requestId}?replacementGrantId={id}` 只接受原作者签名，替代许可须在原直接许可撤回之后批准、覆盖同一创作者及原用途，且当前完整上游许可链有效。新私稿复制原 v1 字节及实际采用的父图版本，不跟随父图新版；回执及本人 `GET /{新稿ID}/restoration` 可追溯原稿、原许可和原撤回。恢复不写图库或发布记录；新稿可继续私下编辑。对已发布作品、仅上游许可撤回、真源异常或跨人请求不进行此类恢复。

- `marketing.trade-draft.pending-review.read@1.0` 单独读取当前 v2 纯文案的本人待审，输入精确草稿 ID、修订及摘要；仅返回同一稿引用、状态和待审时的原审核 ID。要求确切复核操作与同工作台的写稿、房源读权限，不返回历史决定或审核理由。与 `marketing.trade-draft.source.read@1.0` 的房源来源预检互不替代，不产生批准或发布资格。

- `marketing.trade-draft.pending-image-review.read@1.0` 与纯文案动作独立：另要求确切 `packetId` 和冻结预览摘要，检查当前稿、当前图版、原包未作决定以及实际 PNG 摘要。只投影同一草稿引用、状态和待审包 ID，不返回预览、意见或权限。房源实时可审性仍以原图文 `readiness` 为准。

- `marketing.trade-draft.sale-conversions.read@1.0` 读取精确原在售稿已经发生的交易用途转换。原工作的引用由 Supervisor 本人工作或该工作已落账命令回执确定，业务域再核原稿归属、原修订和摘要。回包相关性精确绑定原稿和页，当前审核号与历史状态独立；不携原批准、决定链接、退回理由或发布能力。

### 首版 MQ 发布回执

`marketing.publish.prepare@1.0` 在 MQ 模式仍需原发布权限和显式确认；`PublicationPlan.deliveryMode=ROCKETMQ` 属于冻结快照，不得改成直接渠道投递。代理确认后返回 `PublicationReceipt.status=ENQUEUED`，`queueMessageKey` 即确切尝试 ID；绝不返回外部帖子 ID。入队结果未知返回 `PUBLICATION_QUEUE_OUTCOME_UNKNOWN` 和相同键供核实，不复用小红书人工纠正操作。

消息发到服务端配置的 RocketMQ 主题（标签 `PUBLICATION_REQUESTED`），键为 `queueMessageKey`。JSON 仅含类型/模式版本、消息键、回执、部门及内部目标账号与绑定、计划及摘要、审核编号、确切稿件引用、图版引用和按同顺序排列的 `reviewedImageSha256s`；其值是审核冻结 PNG 的字节摘要，不是 `images[].contentHash` 所指的源图摘要。入队前须读回并核对所有冻结 PNG，缺失、替换、乱序、源图或冒充实拍不入队。不含私聊、登录凭据、素材字节或可由请求方指定的链接。下游消费者将来须据此重新核验、按消息键去重；Broker 接收不代表下游已处理。成交案例消息使用 `CASE_PUBLICATION_REQUESTED`，`caseRef.previewSha256` 是该确切案例包的带标 PNG 摘要，`image.contentHash` 为不同的源图摘要；案例的独立核权与终审不变。已有入队回执和旧消息不回写，不以本次新字段反推历史消息已经做过字节复核。

### 已成交案例的同区替代候选（内部工作台）

`listing.marketing.case-alternatives.read@1.0` 独立于原 `listing.snapshot.read` 和交易来源点核。Supervisor 仅接本人会话、成交案例稿件 ID、当前修订及正文摘要；通过 Marketing 向当前稿取得确切 Listing 引用和办结依据。Listing 按此项当次授权重新核实办结事实，并只从核实通过的房源行取行政区，不接收上游传入的地区、旧候选或成交价。

结果只返回当前独立候选的 `listingRef` 和 `expectedRevision`，最多十条，排除原房、其他已办结/签约获批、无当前访问权、非在售或无有效报价的房源。无候选返回空数组，不能回退到原案例房；锚点过时或无权失败，不接受历史授权。该动作不排名、不代填预算、不登记咨询或预约，也不开放外部读者入口。
