# 隔离 V3 会话 HTTP 契约 v1
外层 ApiResponse(success,code,message,data)，沿用现行 Gateway + StudioIdentity 的实时登录与 agent.workflow.read。前端不提交 actor、权限、sessionId、意图或审批结果。工作关联不提供业务授权。不接受来自模型或请求体的“已审核”事实。
Base = /agent/studio/v3/conversations。所有子路由都先验证当前用户及会话归属。时间用 ISO UTC，ID 字符串，version 为非负整数；Page={items,nextCursor}，分页 limit 默认20、最大100，游标不透明，nextCursor 为 null 表示当前尾页。
| 方法 | 输入 | data |
|---|---|---|
| POST base | {requestId,title?} | Conversation |
| GET base | cursor?,limit? | Page<Conversation>，updatedAt DESC + conversationId DESC |
| GET /{id} | | Conversation |
| GET /{id}/works | cursor?,limit? | Page<WorkSummary>，创建顺序倒序 |
| GET /{id}/messages | cursor?,limit? | Page<Message>，时间和消息编号正序 |
| POST /{id}/messages | {requestId,content,targetWorkId?,businessRefs?:Ref[]} | Receipt |
| GET /{id}/receipts/{requestId} | | Receipt |
| GET /{id}/events | cursor?,limit? | Page<Event> + watermark，正序，尾页也可用 watermark 续读 |
- Conversation={conversationId,title,createdAt,updatedAt,latestWork:WorkSummary|null}；latestWork 仅按发起顺序，不因较早 Work 晚完成而替换；updatedAt 为会话可见活动时间。
- WorkSummary={workId,title,goal,createdAt,updatedAt}。Message={messageId,role,content,createdAt,workId?,runId?}。Ref={type,id,version?}。Receipt={conversationId,requestId,messageId,intent,workId:null|string,runId:null|string}；intent 为 CHAT / NEW_WORK / CONTINUE_WORK / NEW_RUN / WAIT_INPUT / CLARIFY。意图受服务器校验约束；Receipt 不是业务成功凭证。
- Event={eventId,version,conversationId,workId,runId?,kind,status,summary,objectOutcomes,decisionRef?,createdAt}；kind=WORK_RESULT|DECISION_REQUIRED|AUTHORIZATION_STOP；status=SUCCEEDED|PARTIAL|FAILED|WAITING_DECISION；objectOutcomes 的元素={ref,status:SUCCEEDED|FAILED|PENDING,summary,receiptRef?}；decisionRef={id,runId,nodeId} 指向原决策。不得由模型文案、未完成HTTP响应、SSE断开生成成功；每项领域回执独立，重复事件不重复计数。
- 既有 Work、Run、artifact、审批执行及 SSE 仍使用以 Work 为根的现有契约。页面不能把 conversationId 当作执行 sessionId。仅针对当前用户、当前会话、本 Work 做关联；访问不存在/不归本人统一404。401重登、403撤权、409同键异参/状态版本冲突、503依赖不可用；`503 V3_ADMISSION_PAUSED` 专指隔离入口暂停受理新的工作或 Run，没有派发新业务，恢复后可按原键重试。原键已提交的回执、原 WAIT 等不因停收而改写。不可用不等于空清单或成功。
- 原始对象 ID 不进用户偏好，可信业务引用按指令从真实业务入口重取授权与当前版本。业务引用不是 capability、发布凭据或执行授权。

- 仅当用户本轮明确要求打开专业页面且服务端核实对应能力时，Receipt 可选含 presentation={mode:"OPEN_SURFACE",capabilityId,ref?,requestId}；缺少可信证明则省略，不能由模型 URL/text 自行开面。只在当前会话的原请求立即消费；该临时导航提示不写入持久回执，原键重试与历史恢复均不抢焦点。明确打开原房源详情时须持有当前真实管理源及可读能力，不提供模型生成的 URL。

- 通知无事件时仍返回独立 watermark；读不到 /events 不等同会话不存在。终态从原业务回执还原；原决策 nodeId="ApprovalGate" 表示图节点名，decisionRef.runId 对应实际待办 taskId。源已撤权、已处理待办不恢复过时按钮。

- 管理态房源引用：`{type:"LISTING",id:"130",version:0}` 的 version 是管理行版本，不是检索源摘要。受权者可从任何入口指定本人可管理的待审核房源。重新查当前管理范围和行版本，跨账号/下架前越权不暴露存在性，旧版本返回 409。固有业务权限、送审与原审查不变。引用只需类型/编号/版本；标题、是否在售及版本来自 Listing，身份证、精确地址、业主资料、认证凭证均不进对话下游。
- 单独“核实所选房源现在的状态”以每套真实 Listing 管理态读取为结果。先按意图冻结所选对象全集，再按服务签入请求的逐项回执核对；收到模型输出、查过房源、Run 已结束均不能证明申请已上架。现行状态通过本域只读入口回读，一套撤权或变版即不还原旧组的成功通知。查看不是送审，送审不是批准上架。

- 每个 `objectOutcomes[].receiptRef` 与 `ref` 同为结构化 `{type,id,version?}`。首条管理读取使用 `LISTING_READ_RECEIPT` 及其原摘要，不以文本猜业务 ID。

各原业务引用、来源和回执见 [业务最小契约](business-sources.md)。


### 原执行如何界定能力范围
- 由本次已提交的 `/messages` 原回执、原用户消息、命令及 Work/Run 关系证明这是 V3 执行，不以客户端标签、请求号前缀或“旧工作已移入会话”为准。私有范围记录只收紧原权限，不授予或复制权限。
- 同一 Work 的新 Run 重新核实目标；在原 Run 补充输入不换 Run，也不能打开其他能力。没有可验证的目标，原图只请求补充，不回退旧通用角色目录；只读和须由本人办理的原权威结果不由模型猜定。
- 对已核准的推荐，只给出原 `prepareRecommendation` 的参数分支，不开放整个 Listing Agent。每次展示、校验、原审批和执行仍依现行授权；默认审批最终按用户最新确认：仅可信冻结 V3 取消通用默认确认，原显式安全批准及业务人工确认保持，V2不变。
- 历史 V2 Work/Run 可继续读回，普通 V2 的原工具目录不变。实际切换或回滚前须处理未终结的 V3 Run，不得把它们降为 V2 执行。


### 独立营销文案生成（隔离开关）
- 目标 `MARKETING_DRAFT_GENERATE` 仅接受本轮明确的平台和一项本人经办、当前在售的原 `LISTING(id,version)`。未选择、版本有误、未授权或未开启时不生成。平台仅是文案用途，不发送外部渠道。
- 通过现有角色显式配置 `marketing.draft.generate.own`；目录迁移不默认授给任何账号或角色。原建稿权、送审权及全量客户读取均不能替代；同时核实本人真实房源事实与原 Work 工件权限。
- 仅允许本次原 `marketing-draft@1`、冻结版本及当前来源的调用。成功以已存在的本 Work/Run `copy_draft` 工件为准，回执引用 `ARTIFACT(seriesId,version)`；保存、送审、申请发布是另一次显式业务操作。
- 读取：`GET /agent/studio/v3/conversations/{cid}/works/{workId}/runs/{runId}/marketing-generation`；精确版本 `/{seriesId}/{version}?revisionId=...`，当前权限或来源不能证实则不返回原工件。


### 已确认的四类精确办理与原批准恢复
在同一 V3 消息 HTTP 契约接入八个明确目标，真实引用和回执类型见[业务最小契约第10节](business-sources.md)。不新增外部业务提交接口。显式安全批准仍由原 `DECISION_REQUIRED` / `ApprovalGate`、原 Work 与 Run 的待办及旧 `/agent/supervisor/approvals/callback` 办理，原 approvalId、taskId、sessionId、subjectVersion 必须由同一原待办绑定；不可把另一会话/另一批准当本次。审批前无领域结果，接受/预检/草稿、原人工批准/实际结果分别投影。无新通用确认按钮，原显式安全配置仍可需要真实确认。
