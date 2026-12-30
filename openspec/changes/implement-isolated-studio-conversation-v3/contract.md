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
- 既有 Work、Run、artifact、审批执行及 SSE 仍使用以 Work 为根的现有契约。页面不能把 conversationId 当作执行 sessionId。仅针对当前用户、当前会话、本 Work 做关联；访问不存在/不归本人统一404。401重登、403撤权、409同键异参/状态版本冲突、503依赖不可用；不可用不等于空清单或成功。
- 原始对象 ID 不进用户偏好，可信业务引用按指令从真实业务入口重取授权与当前版本。业务引用不是 capability、发布凭据或执行授权。

- 仅当用户本轮明确要求打开专业页面且服务端核实对应能力时，Receipt 可选含 presentation={mode:"OPEN_SURFACE",capabilityId,ref?,requestId}；缺少可信证明则省略，不能由模型 URL/text 自行开面。只在当前会话的原请求立即消费；该临时导航提示不写入持久回执，原键重试与历史恢复均不抢焦点。明确打开原房源详情时须持有当前真实管理源及可读能力，不提供模型生成的 URL。

- 通知无事件时仍返回独立 watermark；读不到 /events 不等同会话不存在。终态从原业务回执还原；原决策 nodeId="ApprovalGate" 表示图节点名，decisionRef.runId 对应实际待办 taskId。源已撤权、已处理待办不恢复过时按钮。

- 管理态房源引用：`{type:"LISTING",id:"130",version:0}` 的 version 是管理行版本，不是检索源摘要。受权者可从任何入口指定本人可管理的待审核房源。重新查当前管理范围和行版本，跨账号/下架前越权不暴露存在性，旧版本返回 409。固有业务权限、送审与原审查不变。引用只需类型/编号/版本；标题、是否在售及版本来自 Listing，身份证、精确地址、业主资料、认证凭证均不进对话下游。
- 单独“核实所选房源现在的状态”以每套真实 Listing 管理态读取为结果。先按意图冻结所选对象全集，再按服务签入请求的逐项回执核对；收到模型输出、查过房源、Run 已结束均不能证明申请已上架。现行状态通过本域只读入口回读，一套撤权或变版即不还原旧组的成功通知。查看不是送审，送审不是批准上架。

- 每个 `objectOutcomes[].receiptRef` 与 `ref` 同为结构化 `{type,id,version?}`。首条管理读取使用 `LISTING_READ_RECEIPT` 及其原摘要，不以文本猜业务 ID。

各原业务引用、来源和回执见 [业务最小契约](business-sources.md)。
