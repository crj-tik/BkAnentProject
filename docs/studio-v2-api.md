# Studio V2：已实施接口与交付边界

**统一契约入口**：[前后端接口契约 v1](contracts/README.md)。本文是 Studio 域详细补充。

日期：2026-10-15。变更 `implement-studio-v2`。本文件描述当前源码，完整目标仍见同名 OpenSpec 未完成任务及前端仓库的后端实施 Prompt。

源码交付：`35afd8d`，经用户明确授权已推送 `origin/dev-fix`。该提交不等于数据库迁移、部署或业务联调完成。

## 身份与存储

浏览器只经过 Gateway；Studio 位于 `/agent/studio/v1`。入口与输出均重新校验真实 Bearer/principal，工作、成果、消息和回执只允许原 owner。ADMIN 的业务房源读范围不扩展到其他人的工作。所有 SQL 均先绑定 owner/work；模型或客户端提供的 owner、角色、URL 不会授予权限。

新增六张表位于 `bk_agent`：studio_work、studio_command、studio_run、studio_message、studio_artifact_series、studio_artifact_revision。创建/修订/命令按 work/requestId/请求哈希幂等，同号不同内容 HTTP409。人工草稿不可变修订和回执同事务，不反向修改 Memory 生成成果。参见 LR-53。

所有普通响应沿用 `ApiResponse`。新增 ID 为字符串、时间为 ISO8601。旧 listing.totalPrice 是万元；Studio 金额为 `{amount:"3200000",currency:"CNY"}`，对应320万元。单价为 `万元×10000/㎡` 元/㎡。参见 LR-54。

## 当前接口

| 方法 | 路径（相对 Studio 根路径） | 语义 |
| --- | --- | --- |
| GET | /capabilities | 受控业务目录；`availability` 不代表健康或授权；普通业务项按目标接口逐请求验权，复盘仅对已签具体门店和操作权限投影直接操作；不返回已退役的合同和结算能力 |
| POST | /works | 幂等保存工作草稿；不会自动启动 |
| GET | /works?keyword=&cursor=&limit=20 | 本人工作，更新时间/ID倒序，最多100条；status/needsDecision 当前返回400，不静默忽略 |
| GET | /works/{id} | 上下文、最新执行、待输入/审批、首100成果摘要及状态读取前的事件水位 |
| POST | /works/{id}/context | expectedContextRevision；只允许 refs/criteria，独立条件版本 |
| POST | /works/{id}/ui-state | expectedUiRevision；activeSeriesId须属于本工作，pinnedViews有界 |
| POST | /works/{id}/runs | mode=NEW/CONTINUE、message、requestId、expectedContextRevision、baseArtifactRefs |
| GET | /works/{id}/runs | cursor/limit，按创建时间/请求编号升序 |
| GET | /works/{id}/messages | cursor/limit，按创建时间/消息编号升序 |
| GET | /works/{id}/artifacts | cursor/limit，按系列创建时间/ID升序 |
| GET | /artifact-series/{seriesId}?version= | 当前或指定不可变修订，重新检查来源访问 |
| GET | /artifact-series/{seriesId}/revisions | 版本倒序；nextCursor为下一页的排他版本上界 |
| POST | /artifact-series/{seriesId}/revisions | 营销正文保存或恢复；expectedVersion，追加新版本 |
| POST | /works/{id}/commands | 受控只读比较与候选展开；返回真实结果引用，旧发布计划命令已关闭 |
| GET | /works/{id}/commands/{requestId} | 查询原回执；结果来源仍重新授权 |

### 请求参数

所有路径相对 `/agent/studio/v1`，`id`、`seriesId`、`requestId` 路径值为字符串。下表中的写入均要求 JSON body；`requestId` 须为非空白字符串、最多 128 字符，版本值接受整数或可解析为整数的字符串。

| 接口 | 参数和约束 |
| --- | --- |
| `POST /works` | `{requestId,goal,title?,context?}`；`goal` 非空白且最多 8000 字符。`title` 缺省或空白时取 `goal`，最终截取前 100 字符 |
| `GET /works` | 可选 query `keyword:string`、`cursor:string`、`limit:int32`，`limit` 默认 20；`keyword` 最多 200 字符。`status` 或 `needsDecision` 一旦提供即拒绝 |
| `POST /works/{id}/context` | `{requestId,expectedContextRevision,changes?}`；`changes` 为含 `refs` 和/或 `criteria` 的对象，省略按空修改处理；仍会推进上下文版本 |
| `POST /works/{id}/ui-state` | `{requestId,expectedUiRevision,activeSeriesId?,pinnedViews?}`；`activeSeriesId` 须为当前工作成果的非空字符串、最多 64 字符；`pinnedViews` 最多 20 个字符串，每个最多 80 字符 |
| `POST /works/{id}/runs` | `{requestId,expectedContextRevision,message,mode,continueRunId?,baseArtifactRefs?,skill?}`；`message` 非空白、最多 12000 字符，`mode` 为 `NEW` 或 `CONTINUE`；`CONTINUE` 要求 `continueRunId` 非空白、最多 128 字符并指向本工作等待补充的执行 |
| `GET /works/{id}/runs` | 可选 `cursor:string`、`limit:int32`；`limit` 默认 20 |
| `GET /works/{id}/messages`、`/works/{id}/artifacts`、`/artifact-series/{seriesId}/revisions` | 可选 `cursor:string`、`limit:int32`；`limit` 默认 100 |
| `GET /artifact-series/{seriesId}` | 可选 query `version:int64`；省略时读取当前版本 |
| `POST /artifact-series/{seriesId}/revisions` | `{requestId,expectedVersion,content?,derivedFromVersion?,note?}`；非空 `derivedFromVersion` 从历史版本恢复，否则 `content.body:string` 必填且最多 100000 字符 |
| `POST /works/{id}/commands` | `{requestId,actionId,expectedContextRevision,input?,artifactRefs?}`；`actionId` 非空白、最多 160 字符，仅支持候选展开和比较等当前受控操作；已关闭的旧发布计划命令不写入 |
| `GET /works/{id}/commands/{requestId}`、`GET /works/{id}`、`GET /capabilities` | 仅使用路径参数，无 query 或 body |

所有分页 `limit` 经服务端限制在 1–100。`NEW` 的 `baseArtifactRefs` 为可选数组，最多 20 个对象，每项包含 `seriesId:string`（非空白、最多 64 字符）、`version` 和可选 `revisionId`；服务端验证其属于当前工作并核验来源。`skill` 可为 `{name:string,version:string|null}`，`name` 非空白且最多 200 字符。`CONTINUE` 沿用原执行的上下文、技能和 MCP 设置，不采用新传的这些选项。

`context.refs` 最多 100 项，每项 `type` 非空白、最多 64 字符，`id` 非空白、最多 128 字符；`label`、`sourceSystem`、`sourceRevision`、`contentHash`、`dataMode` 仅在是最多 500 字符的字符串时保留，其他引用字段被忽略。`criteria` 只允许 `region`、`areaCode`、`budget`、`bedrooms`、`platform`、`period`、`scopeLabel`、`requirements`；字符串条件最多 8000 字符，`bedrooms` 为 0–30 的整数或整数字符串。

能力目录的 `AVAILABLE` 仅表示 Agent Card 声明的领域能力已发现，不表示依赖健康，也不表示当前用户获准执行操作。普通业务能力返回 `authorization={status:NOT_EVALUATED,checkMode:PER_OPERATION}`；每次实际请求仍由目标接口核验操作权限和资源范围。账号管理项仅在当前用户通过 `auth.users.manage` 检查后出现，并返回 `authorization.status=AUTHORIZED`。`directOperations` 通常为空。发现平台经营域，且当前签名带有效门店和 `business.review.read.store` 时，`reviews` 可投影 `READ`，以及本人已具备的 `business.review.plan.write.store`／`business.review.plan.confirm.store`；复盘服务每次仍独立核门店、资源与真实操作权限。

平台经营 Agent 在 Agent Card 中使用统一 `platform-operations` 域，目录分别列出 `business`（经营分析）、`reviews`（门店复盘）和 `knowledge`（知识运营）；`interviews` 只代表访谈，不再与复盘合并。示例：`{"id":"reviews","availability":"AVAILABLE","authorization":{"status":"NOT_EVALUATED","checkMode":"PER_OPERATION"},"directOperations":[]}`。

NEW 使用现有 async 执行，事务提交前派发器看不到半关联请求。CONTINUE 只接受原执行 WAITING_USER_INPUT，冻结 context/skill/allowMcp，沿用原有效 contextRevision；已完成追问必须 NEW。为避免未定义写策略，本批 Studio 发起的模型调用使用现有 requireApproval=true 门。该门不代替旧领域接口自身授权。

baseArtifactRefs 由服务端检查 owner/work/series/version/revisionId并装配不可变内容快照，避免将 Studio ID 当成 Memory ID。AI 建议另建系列，保留 baseArtifactRefs；前端不覆盖 dirty 缓冲。

事件水位来自现有 audit，读取在状态快照之前，允许重放重叠。原持久 SSE 可回放，若依赖回退到进程内事件，游标不作全局成功证明；前端每十秒及重连后重新读取权威状态。UI偏好不推进工作条件版本。

## 命令样例

创建后先提交 run，或者为工作引用房源后直接展开候选：

```json
{
  "requestId": "request-001",
  "goal": "比较这两套房源，再由我选择主推",
  "context": {"refs":[{"type":"listing","id":"101"},{"type":"listing","id":"102"}],"criteria":{}}
}
```

```json
{
  "requestId":"request-002",
  "actionId":"load-context-listings",
  "expectedContextRevision":1,
  "artifactRefs":[],
  "input":{}
}
```

该命令按现有签名 READ 获取真实房源，受 LR-40 ADMIN/BROKER 范围约束。比较操作再绑定候选版本及每套来源指纹：

`load-context-listings` 只要求 `requestId`、`actionId`、`expectedContextRevision`；示例中的 `input` 和 `artifactRefs` 可以省略。比较命令需要自己的输入；`expectedContextRevision` 可为整数或可解析为整数的字符串。

工作上下文输入可省略 `refs` 和 `criteria`，分别归一化为空数组和空对象；人民币预算的 `amount` 为可解析且大于零的十进制字符串。保存草稿时 `expectedVersion` 和 `derivedFromVersion` 也接受整数格式的字符串；`note` 超过 500 字符时截断，超过 500 字符的 `headline` 会被忽略。

```json
{
  "requestId":"request-003",
  "actionId":"compare:<候选seriesId>",
  "expectedContextRevision":1,
  "artifactRefs":[{"seriesId":"<候选seriesId>","revisionId":"<revisionId>","version":1}],
  "input":{
    "listingRefs":[
      {"sourceSystem":"legacy-local","sourceId":"101","sourceRevision":"<revision>","contentHash":"<64位SHA-256>","dataMode":"UNKNOWN"},
      {"sourceSystem":"provider-a","sourceId":"A-102","sourceRevision":"<revision>","contentHash":"<64位SHA-256>","dataMode":"SIMULATED"}
    ]
  }
}
```

新调用使用 `listingRefs` 中的完整稳定来源身份和当前版本；每套引用必须与指定候选成果完全一致，并在比较前后通过 Listing 来源 `check` 核验。只接受候选中的2–6套不同房源；来源变化返回 SOURCE_VERSION_CONFLICT，撤权不返回历史内容。旧版 `listingIds`/`sourceVersions` 暂作兼容输入，只能在候选成果中唯一映射到对应来源，缺少稳定来源元数据时要求重新加载候选，不能把 Long ID 当成跨来源身份。成功回执示意：

```json
{"success":true,"code":"0","message":"OK","data":{"requestId":"request-003","workId":"<workId>","status":"COMPLETED","artifactRefs":[{"seriesId":"<新seriesId>","revisionId":"<新revisionId>","version":1}]}}
```

比较成果仍写入 Studio 自己的 `listing.comparison` 工件并保留幂等回执，含 columns/rows/snapshots/snapshotHash/analysisMode/generatedAt；列及快照补充 `sourceSystem/sourceId/sourceRevision/contentHash/dataMode`，金额明确使用 CNY 元、面积使用平方米，未知事实标为未知。来源经精确 `listing.read` 签名 RPC 读取并在报告前后核验，不使用旧无凭据比较 RPC。共享 `ListingComparisonFacts` 负责元/㎡计算和稳定版本指纹。房源域独立的报告与 PDF 读取使用 `/listings/comparisons/{reportId}` 及其 `/pdf` 路径，须复核当前 owner 与来源权限；旧 `/compare` 和匿名分享都不再提供。

`publish-plan:<草稿seriesId>` 是已关闭的旧通用命令，当前返回 503 `CAPABILITY_UNAVAILABLE`，不新增计划、快照或执行。原已存快照或命令回执只作历史，原 `COMPLETED` 只表示当时准备记录写入。现行工作台和 Studio 对话共用 V2 面板：本人从真实已审稿按原运行提交 `APPLY_PUBLICATION`；具名有权的原部门人员从同一应用的 `GET /marketing/publication/v2/applications/{applicationId}/queue-confirmation` 核原件，另行明确确认入队。现行合同、原键与暖冷边界见 [Studio 源码及已有证据核对](../openspec/changes/archive/2026-12-23-implement-studio-v2/current-entry-audit.md#42-可复核的现行发布合同)。真实 Broker ACK 仅表示已入队，不是展示或外发。

正文保存 input 为 requestId/expectedVersion/content.body/可选content.headline/note；恢复带 derivedFromVersion，从服务端历史读取正文并追加，忽略客户端伪造历史内容。依赖的条件、房源或基准成果变化标记 STALE；来源不全标记 UNKNOWN。发布计划不能直接编辑。

## 成果投影与限制

- copy_draft/copy_draft_body/marketing_result/marketing 在实际含 draftText 时投影 marketing.draft。
- listing_candidates/listing_result/listing_search/listing 仅在有 listings 集合时重新授权读取，投影真实候选；只有 summary 时保持 text.result，不从正文猜ID。
- 现存历史 `contract_summary`／`contract_review_detail` 可降为 `contract.status-check`；不把状态/seal 文本转换成条款证据，不恢复已退役的合同或结算入口。
- 不支持或未知格式保留安全文本及脱敏数据，不能声称已接入该域的结构化结果。
- 原始 artifacts 不重写；sourceArtifactId 用于溯源，seriesId/revisionId 是另一种身份。

## 错误

401 AUTH_401/AUTHENTICATION_FAILED/AUTHENTICATION_EXPIRED；403 ACTION_NOT_ALLOWED/FORBIDDEN；404 WORK_NOT_FOUND统一表达不存在或无权访问；409 COMMAND_CONFLICT/CONTEXT_CONFLICT/UI_CONFLICT/VERSION_CONFLICT/SOURCE_VERSION_CONFLICT/RUN_ACTIVE；400 INVALID_ARGUMENT；503 CAPABILITY_UNAVAILABLE/STUDIO_STORAGE_UNAVAILABLE/STUDIO_DEPENDENCY_UNAVAILABLE及安全RAG错误码。没有向前端返回SQL、provider异常或凭据。

## 未完成对接

旧版账号发布和选定结算不再作为实施范围；现行 V2 发布证据与原计划差异见 [Studio 核对表](../openspec/changes/archive/2026-12-23-implement-studio-v2/current-entry-audit.md)。保留直写的现行范围见核对表；Studio 到访谈场次的正式关联与其他领域对象统一留后续设计；工作和待决策按已确认的独立数据源及独立列表入口处理；受保护文件和媒体投影按确认的现行领域入口处理。`/works/{id}/interview-entry`、`/files/{id}/content` 当前不存在；不得提供公开存储或 ticket URL 作为替代。

访谈使用现行本人的授权场次列表、按用途领取内存凭据，并从 `GET /interviews/{sessionId}/replies/{reqId}` 读取原请求。本版统一新旧回执标准：能核实来源的旧历史迁移到统一回执，只读 GET，明确未知的事实不造；原历史号 POST 返回 `INTERVIEW_TURN_LEGACY_READ_ONLY`，不回显正文或重执行。查询不会推进状态或调用模型；找不到或结果未明不能换新编号盲重发。见[客户端契约](interview-credential-client-contract.md)及[实际验收](../openspec/changes/archive/2026-12-23-implement-studio-v2/interview-receipt-acceptance.md)。5.2 按此现行入口验收；统一 Work 与业务对象关联属后续设计，不在本版实施。

## 本人工作和独立待决策

`GET /agent/studio/v1/works` 使用现行本人标题/目标关键词与游标。独立待决策用现行 `/agent/supervisor/approvals/pending` 等各域实际授权分页，摘要缺字段不能当作未有待办；处理时按原任务/运行、会话、审批及 subjectVersion 复核。不新增工作列表的 `status` 或 `needsDecision` 组合筛选，当前仍返回 400。其他专业入口仅按服务端真实分页或数组及来源模式展示。

当前 Studio Work 已有多 Run 关联，但创建 Work 时分配新 Session，原工作表的 `session_id` 仍为唯一。已确认的后续设计方向是一个 Session 可容纳多个 Work，Work 可关联多个类型化业务对象（访谈一/多场同一列表），同一目标追加 Run，独立目标新建 Work，待决策关联实际运行节点；最新显式选择决定当前 Work，后台旧 Run 结束不抢视图。跨 Work 对话自动拆分及可信关联尚未实现，不作为本版 5.2/5.4 已接通的能力，不改变现行唯一约束或身份权限。见[5.4 实证](../openspec/changes/archive/2026-12-23-implement-studio-v2/professional-pagination-acceptance.md)。

## 现行私有资料和媒体历史

工作内 `media.task` 是本人旧媒体成果的只读状态视图，不提供文件、真实生成任务授权或可执行动作。不能用普通 Studio 工件号访问媒体对象库；当前真实媒体批次仍在营销素材流程按已绑定批次读取。本人 Listing 对比报告/PDF、营销确切私有 PNG 和访谈私有资料维持各自保护入口，见[5.3 隔离证据](../openspec/changes/archive/2026-12-23-implement-studio-v2/protected-assets-acceptance.md)。访谈资料 POST 是结构化 JSON，不提供原文下载；首版按用户确认不新增通用工作附件；实存储和目标 Media 运行验收仍为独立部署门禁（KI-239），不由 Studio 历史状态和签名投影测试替代。

## 发布、验证与回退

新增 manifest 版本 `studio-workspace-20261015-v1`，采用原 `scripts/deploy/run-init-manifest.sh` 流程及规范 LF SHA-256/schema check。未修改任何已应用版本校验值，未应用运行数据库迁移。上线前先备份并检查目标库权限和历史版本，再执行新增版本。公用 RPC 声明 RagException 需消费者/提供者使用匹配 common 制品，保留 STRICT，不放宽包白名单。

本次执行前端类型检查/生产构建、OpenSpec严格校验、相关 Java 模块 compile（跳过测试）；未跑测试套件或真实环境请求，未执行外部发送、发布、付款或业务回放。源码通过不等于迁移、事务、权限矩阵或真实 provider 已验收。

回退代码时保留新增 Studio 表及已有用户草稿，恢复原前端/agent/gateway制品；不删除个人工作，不回放命令。新功能关闭后可使用原临时任务入口。KI-110/111已修的事实保持，当前环境状态另行核实。

## 手工在售草稿：保存、刷新、另行送审

走 Gateway 的已认证会话，无须模型产物、Studio 页面或渠道登录。手填的工作稿不是 `/agent/studio/v2/artifact-series` 产物保存，也不是成交案例稿。以下相对路径均以 `/agent/supervisor/marketing-draft-runs` 为前缀：

1. `POST /{runId}/commands`，提交 `{type:"SAVE",sessionId,requestId,listingRef:{sourceSystem:"legacy-local",sourceId},title,body}`。房源取本人当前可用的候选。首次不传 `expectedDraft`；改稿带上已读取的完整 `draft.ref` 作为 `expectedDraft`，继续使用原运行和会话，换一个本次保存的请求号。业务 `data.status=SAVED`、`data.draft.ref={contentId,revision,contentHash}` 才表示保存完成；不产生待办。
2. 前缀本身加 `?page=1&pageSize=20` 后发 GET在本人工作中找运行；`GET /{runId}` 读当前完整引用。同店也不共享本人稿；读列表、详情和刷新都不送审。断线时同号同请求读原结果，若提示恢复则按原号显式 `RECOVER`，不要另起重复稿。
3. 确认后另行 `POST /{runId}/commands`，纯文案用 `{type:"SUBMIT",sessionId,requestId,draft:<本次读取的 draft.ref>,selectedAssets:[]}`。这里明确调用 `SUBMIT` 本身就是送审动作，不另外传 `confirmSubmit`。需要图文时显式提交 `SUBMIT_WITH_IMAGES` 和用户实际选定的当前 `selectedAssets:[{assetId,version,contentHash}]`，不能传素材 URL。旧修订或错误摘要会冲突，刷新后让用户重选，不自动重送新版。
4. 以 `data.status=WAITING_HUMAN` 和 `data.approvalId` 为待办事实。具有审核权限的原经办人从 `GET /agent/studio/v1/marketing-draft-approvals` 查同一待办。重放原送审返回同一回执；HTTP 200 或待办本身不表示批准或发布。

保存和送审需要 `marketing.draft.write.own` 与 `listing.read`，读取审核待办需要 `marketing.draft.review.own`。服务端使用签名本人身份与原会话和版本，不代填代理身份。浏览器如接入，只调用以上 HTTP 接口，不代替用户确认。

## 将营销 Agent 的本次产物明确保存为在售草稿

先用 `GET /agent/supervisor/workflows/artifacts?taskId=…` 读取本人已完成任务的产物。由经纪人选中一份营销文案、确认在售房源及标题后，再向 `POST /agent/supervisor/marketing-draft-runs/{runId}/commands` 提交：

```json
{
  "type": "SAVE",
  "sessionId": "source-session",
  "requestId": "save-this-copy",
  "listingRef": {"sourceSystem": "legacy-local", "sourceId": "21"},
  "title": "经纪人确认的标题",
  "generatedDraft": {"taskId": "source-task", "artifactId": "source-artifact", "version": 1}
}
```

`version` 对应产物的 `versionNo`，`sessionId` 必须与来源任务同一会话；不要使用 Studio 的 `seriesId/revisionId` 代替。此方式只用于新草稿，不传 `body`、`expectedDraft` 或 `clearImages`。原手写/改稿请求不变。代理只取同一版本正文；客户端、模型声称的稿号、房源事实、发布状态或图片一概不能成为业务凭据。房源快照由保存流程重新取权威事实。

`SAVED` 只表示已保存，并无素材、待办或发布权。用业务稿件的准确 `draft.ref` 和经纪人选中的当前素材，主动调用原 `SUBMIT_WITH_IMAGES`；只在 `WAITING_HUMAN` 后显示原审核待办。找不到、跨会话或版本错配统一返回 `DRAFT_GENERATED_SOURCE_NOT_FOUND`；依赖故障不宣称保存成功。原始请求和确切产物仍可读取时，同号重放读回原稿；同号换产物报 `DRAFT_REQUEST_CONFLICT`。已保存稿也可直接按运行读取，进行中的请求按现有 `RECOVER` 路径，不重新生成。交接和真实 Studio 前端仍未验收。

## 从本人原在售运行找回转换稿

`POST /agent/supervisor/marketing-draft-runs/{runId}/trade-conversions`，提交 `{requestId,page,pageSize,sourceRequestId?}`。默认使用原工作中保存的当前稿；若用户从该工作的一条已保存命令回执进入，给出该条 `sourceRequestId`，可查那版原稿的转换历史。不要传房源号、稿号、摘要或另一会话：这些以 Supervisor 实际保存的本人工作和 Marketing 原稿记录为准。分页上限 500 页，每页最多 50 条。

结果包含原运行、原修订及精确关联的转换稿。当前纯文案审核单独标 `tradeReviewId`；上一版的审核只列历史状态，不能代替新稿的待审、决定或发布许可。原工作和转换稿都不写入，不生成或恢复审批。尚未关联真实 Studio 页面。

### 从原审核任务继续做签约样板

当本人在售稿确认因当前房源不可选失败时，原工作结果可包含 `failure.showcaseCommand`，其中有 `path`、原审核回执的 `sourceRequestId`，以及 `requiresExplicitChoice=true`。这是用户可主动选择的确切命令，**不代表已核实签约，也不能由页面自动执行**。普通保存失败或房源依赖失败不给该命令。

用户选「核对并继续做样板」后，请求 `POST /agent/supervisor/marketing-draft-runs/{runId}/trade-conversions/showcase`，提交 `{requestId,sourceRequestId}`。只认本人原工作里已完成的审核失败回执，不传房源、原稿 ID、摘要或正文。普通下架或尚无样板资格返回 `NO_SHOWCASE` 和 `SELECT_REPLACEMENT_LISTING` 且不落稿，不应自动重试；按原流程让用户选一套本人仍在售的房源。依赖异常返回 503，保持未推进，不当作普通下架。

`SHOWCASE_DRAFT_SAVED` 带 `SUBMIT_REVIEW` 和私稿 `draftId,revision,contentDigest`。显示该新稿并等待经纪人明确送审；不得继承在售文案、图片、旧审批或发布资格。响应丢失可重用原动作 `requestId` 找回同一稿，不能拿该请求号改作另一原任务；成功后重新打开原任务也可查到该转换稿。尚未接入真实 Studio 页面。

## 签约样板与成交案例：本人待审（Marketing V2）

后端已实现，尚未在前端仓库接入。浏览器通过 Gateway 对 `GET /marketing/drafts/v2/trade/reviews/pending?page=1&pageSize=20` 发起认证请求，不转发 Agent 服务签发的上下文。只列原作者自己的当前、已送审且尚无决定的纯文案；需要 `marketing.draft.write.own`、`marketing.draft.review.own` 与房源读取。使用独立的 `TRADE_DRAFT_TEXT_REVIEW` 类型，不把它并进旧 `/agent/studio/v1/marketing-draft-approvals` 的通用待审批 ID。

在 Supervisor 已有本人会话内，可用 `POST /agent/supervisor/marketing-trade-drafts/{draftId}/pending-review-check` 点查已知稿件，提交 `{sessionId,requestId,revision,contentDigest}`。`PENDING_REVIEW` 带准确 `reviewId`；本人当前稿尚未送审或已有决定时为 `NO_PENDING_REVIEW`，不返回历史决定或理由。旧稿或摘要错配报 409；非本人或无权不能读取。点查不产生任务、草稿、送审或批准，也不表示当前房源允许批准；实际确认仍独立核验。不要把查询的签名执行上下文显示为原业务运行或用来关联旧审批。

图文包通过独立 `POST /agent/supervisor/marketing-trade-drafts/{draftId}/pending-image-review-check` 回读，在上述参数上另带原送审的 `packetId` 与 `previewSha256`。只在这份包仍对应本人当前草稿、当前图版、冻结字节完好且未办时返回 `PENDING_DEIDENTIFICATION_REVIEW` 与原包 ID；图版升版、包不属于该稿或已经退回/内部确认时返回 `NO_PENDING_IMAGE_REVIEW`，不返回旧信息。该读取不检查当前房源是否允许批准，仍须到原 `readiness` 入口验权威房源。不要将此状态用作送审、批准或发布凭证。



- `data` 含 `items,page,pageSize,hasMore`，页码 1–500、每页 1–50，按送审时间及唯一 ID 倒序。队列不是可发布清单；`publishable=false`。失败返回错误而非空数组，刷新从第 1 页重新读取。
- 点开一行，通过 `draftPath` 和 `reviewPath` 读取**该修订**和送审回执。用户明确选「内部批准」或「要求修改」时，POST 该行的 `decisionPath`，请求 `{requestId,reviewId,revision,contentDigest,decision}`，其中决定值只能是 `APPROVE_INTERNAL` / `REQUEST_CHANGES`。重试同一动作沿用 requestId。
  - 新的 `REQUEST_CHANGES` 必须附 `reason`（1–500 个字符，不能全空白或带控制字符）；`APPROVE_INTERNAL` 不传理由。只在动作结果和本人精确修订的 `decisionReceiptPath` 回读理由，待办、普通送审回执及流事件不带理由。旧退回可能没有该字段，只能按原输入重放，不能补改历史。新稿需独立送审，不沿用旧决定。
- 由决定回执确认是否写入。丢失响应后，GET `decisionReceiptPath` 可回查该修订的决定。决定成功或保存新修订后，原行不再待审；房源复核失败不会被当成已处理，失败期间仍留在列表。403/409 后刷新，不自动重送或改判。此路不触发渠道、通知或公开授权。

### 从原在售工作找回转换稿

如果原工作已读取到本人旧稿的 `ref.contentId`、`ref.revision` 和 `ref.contentHash`，通过 Gateway 请求：

`GET /marketing/drafts/v2/trade/from-sale/{contentId}/revisions/{revision}/conversions?contentHash={原摘要}&page=1&pageSize=20`

- 只读准确旧版创建的本人转换稿，包含其**当前**样板/案例修订、内审状态和下一步地址。有多个均列，不自动选择；第 1 页的空列表表示该准确旧版没有转换稿。调用者无 owner 权返回 403；原修订或摘要不一致返回 409；存储失败返回错误而不是空列表。
- `sourceCurrent=false` 表示正在读取旧版的续作，仍可以查看已转草稿及其历史；不表示可以拿旧版新增转换。新建转换必须重新通过原稿当前版本、房源用途及归属验证。
- `nextAction` 为 `SUBMIT_REVIEW`（POST），`DECIDE_REVIEW`（有权限时 POST），`VIEW_REVIEW`／`VIEW_DECISION`（GET），或 `REVISE_DRAFT`（按当前版本用原保存接口）。用 `draftPath` 查看准确修订后再操作。前端按既有 API 请求字段组装；状态和链接不授权限，也不代替确认。
- `previousReview` 如存在，只是同一转换根的上一份较旧送审及其决定，不能套给当前修订。无历史决定时只标历史已提交，不标当前待办。接口不读出旧正文、房价、图片、旧审核或发布权限，不接收 runId。Studio 前端需要用原工作里的已验证引用接入。

### 样板或案例的内部 AI 示意图候选

`POST /marketing/drafts/v2/trade/{draftId}/image-candidates` 需要 `{requestId,revision,contentDigest,marketingUse,imageUuid,imageVersion,imageHash}`。仅接受本人当前未送审的稿件、本人在同一房源下、未绑定任何原稿的独立生成初版及图库当前发布指针；不能通过共享、旧原稿图片、编辑上传或传图片地址来用。复核通过只登记候选，不改变正文、送审内容或决定。按 `GET /marketing/drafts/v2/trade/{draftId}/image-candidates/{candidateId}` 可读原回执（并非当前资格）。展示「AI 示意图」和待去识别，不从候选提供像素/预览链接/外发能力。

若要显示私有候选的带标预览，以已认证会话 `GET /marketing/drafts/v2/trade/{draftId}/image-candidates/{candidateId}/preview` 并从 `image/png` 响应显示，不把凭证写入图片 URL，也不在失败时回退到原图。此接口只允许本人当前未送审稿；房源资格、稿件或图版变化时刷新，不沿用旧响应。响应为不可缓存的服务端标识图，仍须完成授权和人工去识别，本接口不构成图文审核或可发布证明。

若要提交一张图与当前文案供内部去识别复核，从预览响应取 `X-Marketing-Preview-SHA256`。在用户确认后 `POST /marketing/drafts/v2/trade/{draftId}/image-review-packets`，参数 `{requestId,candidateId,revision,contentDigest,previewSha256}`。摘要不同、稿件或图版变化时提示刷新，不自动提交。每个修订只冻结一份包，重复原请求返回原收据。本人可通过 `GET .../image-review-packets/{packetId}` 查看绑定材料，通过其 `/preview` 读取冻结的带标图。该读取不重新渲染或提供原图链接；状态 `PENDING_DEIDENTIFICATION_REVIEW` 不进入纯文案批准且不准发布。

`GET .../image-review-packets/{packetId}/use-status` 返回原包的准确图版和审核状态，并明确 `NO_APPLICABLE_PUBLICATION_RIGHT`：图库、衍生许可、旧在售授权均不能用于该包。发起人有独立审核权限、检查实际图文后，可以 `POST .../image-review-packets/{packetId}/findings` 提交 `{requestId,previewSha256,reason}`：地址定位、人脸或联系方式、原件、组合定位、缺少用权、可售或预约误导，见 API 的 `FindingReason` 固定枚举。不填具体身份或地址，服务端按类别给整改建议。成功回执为 `CHANGES_REQUESTED`，不会生成通过或发布权；改稿后从新包重新开始，不改写历史。

从准确打回开始整改：`POST .../image-review-packets/{packetId}/revisions`，提交 `{requestId,findingId}`；当挂牌换版或样板所属交易已办结时，可附同一当前草稿 `GET .../continuation?revision=...&contentDigest=...` 返回的完整 `candidate`，例如 `{requestId,findingId,candidate}`。省略时继续使用原稿依据；若原依据过期，不另存、不自动改用途。带候选时服务端独立点核 Listing 当前的同房用途、挂牌版本和事实引用；不得换房，也不得把成交案例降回签约样板。依赖不可用要稍后重查，不能沿用缓存。

仅本人、原包确有此打回且仍是当前版本时，另存一个只含固定文案的新修订；不接受原图、价格、权限声明或正文。原包 `use-status` 的 `correction.draftPath` 可找回确切新修订，新稿标记 `correctionOrigin`，可重新选图送复核或仅提纯文案。原退回、旧版带标图与审核都保留，但新版本不继承任何审核或发布权限。相同请求号和输入只读回一次保存；已被别的改稿推进的旧版本返回冲突。

### 成交案例：渠道逐图授权记录（仅后端）

`POST /marketing/publication/channels/{accountId}/rights/trade-case-image`，提交 `{expectedBindingVersion,requestId,target:{draftId,packetId,revision,previewSha256},evidenceRef,expiresAtEpochSecond}`。由该部门渠道当前具有 `marketing.campaign.rights.review` 和 `RIGHTS_REVIEW` 人员核验原许可后填写不含原文的证据引用；审核员不能给自己授权，稿主须仍有同一账号的 `PUBLISH` 授权。该端不接受原图、过户原件、替代正文或旧审核号。

仅接受现行成交案例中已经人工确认、预览字节完好、素材版本一致的确切图文包。返回 `RIGHT_RECORDED` 和本次 `rightId`，不表示批准发布（`publishable=false`），同请求重试没有第二笔；用原撤回入口后，同请求不恢复权利。原通用 `use-status` 不带目标账号，且仍不允许该私有包外发，不能当作这个账号的用权结论。这里记录的是授权员核验的引用，不自动鉴真外部许可，也不接入真实渠道。签发时可提供独立到期时间；没有期限的旧逐图回执只可历史留存，不可用于终审，补期限必须新签。

### 成交案例：正文用权与独立图文终审（仅后端）

同一 `/marketing/publication/channels/{accountId}/rights` 下：

- `POST /trade-case-body`：提交 `{expectedBindingVersion,requestId,target,evidenceRef,expiresAtEpochSecond}`，后者为授权人核实的 UTC 到期秒数（最长未来 366 天）。`target` 同逐图入口，正文标的是版本内固定标题和正文的摘要，不使用图片 ID。返回 `RIGHT_RECORDED`、`RIGHT_REVOKED` 或 `RIGHT_EXPIRED` 及 `rightId`。
- `POST /trade-case-body/{rightId}/revoke`：仅可撤回同账号和现行绑定内的正文许可。
- `POST /trade-case-final`：提交 `{expectedBindingVersion,requestId,target,bodyRightId,imageRightId,confirmDeidentifiedCombination:true}`。同账号独立授权员看过当前确切组合后显式确认；草稿经办人不能自审。只在当前内部去识别确认、固定正文、精确预览和独立两项用权均有效时落唯一终审记录。合法同请求返回同一 `decisionId`；撤回、正文或图片过期、换版、错账号、编号冲突均不重新批准。不会查当前房价或普通下架状态。

`APPROVED_INTERNAL` 仍是 `publishable=false`。纯文字审批不继承，不允许导入原件或自带正文，证据引用不等于外部许可已由系统鉴真。真实发布入口与接收外部授权变更的渠道尚未接入；没有发布任务，也未调用任何渠道。

### 成交案例：发布准备复查（仅校验，不派发）

`POST /marketing/publication/channels/{accountId}/trade-cases/preparation` 提交 `{expectedBindingVersion,decisionId,target:{draftId,packetId,revision,previewSha256}}`。只允许持有当前渠道发布资格的原经办人；终审必须绑定同一账号、现行绑定和确切图文、同一成交事实。两份权利 ID 只从终审记录读取，申请方不能替换。

`PREPARATION_VERIFIED` 只是本次事务内复查回执，始终 `publishable=false`，不创建计划、发布任务或发帖请求。缺审批、旧版、错账号、权限撤回或正文/逐图许可到期均不放行；补新权利必须重新终审。首发、扫码恢复和重发仍未接入案例。

### 成交案例：首发前复查接口（真实渠道默认关闭）

`POST /marketing/publication/channels/{accountId}/trade-cases/first-send` 接收准备请求的三个字段，加 `requestId` 和 `confirmFirstSend:true`。仅接受原经办人明确确认，不把“发布准备通过”当成发送凭证。核验结果须对应确切账号、绑定、终审、稿件摘要及两份授权，在 30 秒内有效；核验后在事务内重查当前稿与用权。无法核实或核验期间撤回会阻断。

当前生产无启用的许可核验及案例渠道适配器，未开放首发；满足本地条件也返回关闭状态。隔离联验以记录探针代替外部调用，仅返回 `SIMULATED` 或 `SIMULATION_UNKNOWN`，始终 `published=false`，与真实发送台账隔离。相同请求不增加探针调用，不自动补发；扫码恢复、重发尚未接入。

### 成交案例：在隔离环境恢复待登录的首发

首发探针可返回 `LOGIN_REQUIRED`，仅留下两分钟有效的独立等待记录，不返回二维码或渠道凭证，也不调用发送。原经办人通过 `POST /marketing/publication/channels/{accountId}/trade-cases/first-send/resume` 提交 `{expectedBindingVersion,decisionId,target,originalRequestId,attemptId,confirmResume:true}`。服务端独立检查同一渠道的登录结果，不接收客户端成功标记，并重新核正文、图片和终审。恢复消费原尝试的等待记录，合法重放不新增发送。过期、失权、旧稿、错账号和未知投递均不恢复。生产没有接入真实扫码和渠道；每条返回仍为 `published=false`。

### 成交案例：核实未发后显式重发（隔离）

`POST /marketing/publication/channels/{accountId}/trade-cases/resend` 提交 `{expectedBindingVersion,decisionId,target,originalRequestId,originalAttemptId,requestId,confirmResend:true}`。只有同账号、原经办人和确切终审的原尝试，且可信探针独立确认其未发，才进入模拟重发。登录还没完成、明确已发送、结果未知、无法核实、用权失效均不发送。客户端不能提供未发标记；新请求号不等于新的权限。

原尝试保留，重发另记尝试和未发核验引用。每个原尝试最多一笔重发，同请求回读不再调用；生产没有可信核验和渠道适配器，`published=false`。

### 从原在售工作明确提交转换纯文案审核

`POST /agent/supervisor/marketing-draft-runs/{runId}/trade-conversions/submit-review` 接受 `{requestId,sourceRequestId?,draftId,revision,contentDigest,confirmSubmit:true}`。源在售稿由原工作现行记录或本人指定的已落账历史回执解析，调用方不能提供源稿、房源、审核结果或正文。仅同源、本人、当前准确修订的已保存转换稿可提交；同版已冻结图文包则不能另走纯文案送审。

返回 `REVIEW_SUBMITTED`、原工作 ID、选中稿和审核回执。不是批准，也不总表示回执当前仍待审；刷新可从原工作的转换清单核对现行待审状态。重试同一请求不多写一笔，改版、错摘要、跨原工作、越权均不放行。尚未接入转换稿带图送审、交接或 Studio 页面。

### 从原在售工作选中并送审单张图文转换稿

`POST /agent/supervisor/marketing-draft-runs/{runId}/trade-conversions/submit-image-review` 复用纯文案路径中的工作、稿件和明确确认字段，并要求 `image:{candidateId,imageUuid,imageVersion,imageHash,previewSha256}`。选中的候选必须属于本人同一份已保存草稿和当前修订；营销重算带标预览、复查权威来源和当前图版，在既有只读预览后的冻结账本写一次。不同预览、换图版、另一个同房稿及旧稿不放行。

返回 `IMAGE_REVIEW_SUBMITTED`、`packetId`、原工作和确切稿件；同请求只回原包，不隐含批准。拥有审核权限时以确切包回查当前待去识别状态。不开放真实发布，没有多图、交接或 Studio 页面承诺。

### 原在售任务同页回看纯文案和图文待审

在原 `POST /agent/supervisor/marketing-draft-runs/{runId}/trade-conversions` 请求加 `includePendingReviews:true`，额外要求原经办人具备审核权限。默认省略或传 `false` 保持原返回。开启后，每个已保存转换稿条目增加 `pendingReviews` 数组，仅包含当前有效的 `{kind:"TEXT_REVIEW",reviewId}` 或 `{kind:"IMAGE_DEIDENTIFICATION_REVIEW",packetId}`。已有的 `status` 和 `tradeReviewId` 仍是纯文案的兼容字段，不表示当前图文待审。退回、内部确认、换稿或当前图版变动后，从新读取的当前待审数组退出；图文包和历史回执不改。响应不含图片、历史退回原因、许可或可批准凭据。

需要同时展示本人双图案例待审时，在同一请求显式加 `includePendingReviews:true,includeImageGroupPending:true`。必须同时具备原工作所有权、草稿写权、房源读取和本人草稿审核权。旧请求不出现新待办类型。双图必须对原冻结组明确送审；仅保存、冻结或刷新不出现任务。同一现行转换稿的双图条目仅为 `{kind:"IMAGE_GROUP_DEIDENTIFICATION_REVIEW",submissionId,groupId,groupHash}`，与其外层的当前稿号和修订一起定位原稿；不返回图像、授权或批准，也不自动送审。任一图版失效、换稿、内部确认或退回会退出当前待办，旧记录仍是历史。正式接手权限与浏览器/SSE 另验。

原任务直接送审入口：`POST /agent/supervisor/marketing-draft-runs/{runId}/trade-conversions/submit-image-group-review`，接受 `{requestId,sourceRequestId?,draftId,revision,contentDigest,groupId,groupHash,confirmSubmit:true}`。服务端从本人原工作解析原在售稿和修订，不能自行指定来源或附图。Marketing 用同一原双图账本重核确切已冻结组和本次过户依据，成功只回原 `submissionId`、版本引用及 `SUBMITTED_AWAITING_REVIEW_ROUTING`、`publishable:false`。精确重放回原号，历史回执不恢复待办；另一工作、旧稿新请求或错组不产生待办。旧双图直连入口保留，不是第二份账本。

原任务内部办理入口：`POST /agent/supervisor/marketing-draft-runs/{runId}/trade-conversions/decide-image-group-review`。命令还需准确 `submissionId`、两项按原顺序的 `previewSha256`、`confirmDecision:true`。操作 `CONFIRM_INTERNAL` 要求 `humanReviewedDeidentification:true`，不收理由；`REQUEST_CHANGES` 要求领域枚举理由，不收已去识别声明。只允许具备本人审核、草稿写及房源读权的原经办人办理同源稿。精确重放回原决定；改理由、换组、反序及同时确认和退回均拒绝。办理后从待办退出，回执 `publishable:false`，不走终审或发布。


## Studio 在售营销发布：首版 MQ 响应

`POST /agent/supervisor/marketing-publication-runs/{runId}/commands` 确认、`GET /agent/supervisor/marketing-publication-runs/{runId}` 查询同一任务。外层 HTTP 200 / `success:true` 表示任务视图读取成功，不能直接当作入队。前端按 `data.status` 判定：

| 状态 | 含义与行为 |
| --- | --- |
| `WAITING_CONFIRMATION` | 尚未发送；显示人工确认，不展示发布成功。 |
| `ENQUEUED` | Broker 已确认；显示「发布请求已入队」，可保存 `data.receipt.receiptId` 和 `data.receipt.queueMessageKey`。没有外部帖子 ID。 |
| `QUEUE_OUTCOME_UNKNOWN` | 不能认定入队成功或未入队；显示「结果待核对」，按 `data.queueMessageKey` 查原尝试，不能换号或自动重发。 |
| `FAILED` | 未达到发布成功条件；按 `data.failureCode` 解释，不显示成功。 |

成交案例直接发布接口使用下节所列 HTTP 语义，不与 Studio 任务视图混用。

## 成交案例终审后的首版发布入队

`POST /marketing/publication/channels/{accountId}/trade-cases/enqueue` 接收当前经办人明确确认的 `{requestId,confirmFirstSend:true,expectedBindingVersion,decisionId,target:{draftId,packetId,revision,previewSha256}}`。不传正文、图片、房源、过户材料、许可或渠道结果。准备回执只验证资格，并不发送；在售旧稿批准也不适用。案例使用独立终审和站内独立审核员登记的两份现行许可。服务端按原决定在站内重查，不接受客户端指定许可或伪造证据，不依赖外部用权系统。MQ 未启用或权利台账不可用时不调用队列。

只有 Broker 确认后才返回 HTTP 200、业务 `success:true`、`status:ENQUEUED`、`receiptId`、`queueMessageKey`；`externalPublished` 始终为 `false`。不需要小红书登录或扫码。代理确认不明时返回 HTTP 409、`success:false`、`QUEUE_OUTCOME_UNKNOWN` 与原消息键，界面标「结果待核对」，不得换请求号或触发自动重发。本人原确认可读回同一回执；换请求号不能绕过同一案例/账号的投递占用。 客户端丢失响应或之后换稿、素材失权时，可用原确认前已知的 `GET /marketing/publication/channels/{accountId}/trade-cases/{draftId}/queue-receipt?expectedBindingVersion=...&decisionId=...` 单独查原回执。只限同一原经办人、同一现行部门账号及绑定、当前仍有发布分派；不查询稿件内容，不重新核发素材许可、补投或判断已外发。原稿、终审或绑定不符不给回执；`private/no-store`。目标环境的专项权限、页面和任何实际外部发布另验。

### 本人成交案例的同区替代候选

`POST /agent/supervisor/marketing-trade-drafts/{draftId}/case-alternatives`。请求仅含 `sessionId`、`requestId`、`revision`、`contentDigest`。要求当次用户拥有会话、本人成交稿和相应 Listing 权限。地区从当前可核实的已办结来源取得，不从页面或历史快照提供。

成功结果含 `draftId`、`revision`、`items`（最多十条 `listingRef`、`expectedRevision`），无匹配候选则 `items: []`。只返回引用，不复用案例作原房可售资格。查看新房或发起咨询/预约，仍须调用该房的正常入口实时核验。无页面实现或对外入口。
