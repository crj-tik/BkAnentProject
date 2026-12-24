# Interview 浏览器凭据领取与请求契约

**统一契约入口**：[前后端接口契约 v1](contracts/README.md)。本文补充访谈凭据和 REST/SSE 请求规则。

本文是 Interview REST/SSE 客户端集成约定。请求经 Gateway 到达 `interview-service`；Gateway 负责验证用户登录并为实际请求签署授权上下文，Interview 在本地验签。前端不得发送自称的 `userId`、角色、管理员标记或权限列表来声明身份。

## 领取场次凭据

```http
POST /interviews/{sessionId}/credentials
Authorization: Bearer <当前登录用户访问令牌>
Content-Type: application/json
```

请求体中的 `purpose` 必须是 `MANAGE`、`RESPOND` 或 `READ`。服务按已签名 actor 和当前访谈关系/操作授权确认领取资格。成功响应为 `ApiResponse` 包装，数据字段包括 `credentialId`、`credential`、`purpose`、`expiresAt`（带 UTC `Z` 的 ISO 8601 绝对截止时间，非无时区本地时间）和 `headerName`（值为 `X-Ticket`）；响应带 `Cache-Control: no-store` 与 `Pragma: no-cache`。服务只保存 256 位随机凭据的 SHA-256 摘要，默认有效期 15 分钟且配置不能延长超过 15 分钟。

路径参数 `sessionId` 为 int64，JSON body 为 `{"purpose":"MANAGE"}` 等合法用途。撤销入口为 `DELETE /interviews/{sessionId}/credentials/{credentialId}`，两个路径参数均为 int64、无请求体；本场已确认 CREATE 发起人仍按现行 `interview.initiate` 操作管理本场指定凭据；跨场次管理仅接受实际当前角色明确获授有效 `interview.credential.revoke.all` 的真实 Gateway 签名用户，并要求现行单公司真实场次及尚有效的指定单票。管理员身份、全读权、持票或受访关系本身不授予此权；新增目录权限不默认授予任何角色或账号。该操作不授予领票或其他业务读取/写权，不改变原到期规则。新成功撤销在原票原子更新内记录实际操作者、权限版本和操作，旧审计未知保持空，不回填推断。响应使用 `ApiResponse`，成功数据为 `{credentialId,revoked:true}`；业务失败需检查响应体的 `success/code`。

开台和 A2A 工具只提供场次导航及领取路径，不返回凭据原文。用户正常离开页面仅中止本地请求并清除内存中的票据，不调用撤票、不改变会话或参与关系；仍有权的用户再次进入或刷新页面时，重新按原用途调用领取接口获取短期凭据。浏览器应只把凭据保存在当前页面内存中，不写入 URL、localStorage、日志、埋点或持久化状态。

## 访问会话资源

每个受保护会话请求都继续携带登录访问令牌，并把场次凭据放在 `X-Ticket` 请求头。服务按可信 actor、session 和精确用途检查凭据；数据库中的所有者、参与关系、操作码及业务状态仍是最终资源授权依据。

| 用途 | 典型入口 |
|---|---|
| `MANAGE` | 创建/确认题单、启动会话、协助指令 |
| `RESPOND` | `POST /interviews/{sessionId}/turns` |
| `READ` | 会话监控、回复领取和会话 SSE |

`X-Ticket` 不接受在 query string、path、prompt 或普通业务参数中传递。包含 `ticket`、`session_ticket`、`participant_ticket`、`access_token`、`refresh_token`、`authorization`、`authz`、`proof`、`request_proof` 或 `credential` 等凭据键的 query 请求会被拒绝。凭据无效、身份/用途/场次不匹配或授权关闭时，访问失败；调用方应在仍有登录态时重新领取，不要重试旧凭据。

## SSE 客户端

浏览器原生 `EventSource` 无法设置 `Authorization` 和 `X-Ticket` 自定义请求头，因此应使用 `fetch` 与 `ReadableStream` 读取流，并在请求头中同时传入登录访问令牌和 `X-Ticket`。`POST /interviews/{sessionId}/turns` 的事件流和 `GET /interviews/{sessionId}/stream` 都遵守同一凭据规则。长连接会在凭据撤销或到期后停止；客户端应关闭 reader 并要求用户重新领取。

话轮 POST 使用客户端原请求号，既有请求头/请求体优先级不变。使用有效 READ 凭据 GET `/interviews/{sessionId}/replies/{reqId}` 可读取 `reqId`、`reply`、`closed`、`status` 与可选 `errorCode`。状态为 `PROCESSING`、`WAIT`、`COMPLETED`、`FAILED` 或 `OUTCOME_UNKNOWN`。3050 将有真实可核来源且可准确映射原编号的旧历史归入同一标准。仅可确证的原结束/回复状态为 `COMPLETED`；无法确认终态为 `OUTCOME_UNKNOWN`，其中 `closed:null` 明确表示不可核，`reply` 仍是字符串（无已核回复时为 `""`）。可能存在已核历史回复但结束状态未知，不把有回复等同完成。新原请求的 `closed` 为布尔；不存在的原编号是 `INTERVIEW_REPLY_NOT_FOUND` 失败包络，不造成功。未能可信关联到新编号格式的旧事实保留在原受保护访谈资料，不能当作新请求执行。GET 不执行模型或推进访谈。断线、未找到或结果未知时保留原请求号，只读查询，不自动重提原文字，也不换号发送；拟开展有意的新话轮前仍检查当前会话状态与操作权限。

SSE 保留旧消息、WAIT、结束与错误形状。话轮已受理后仍复核原 RESPOND 再发送私人回复；若凭据在生成中失效，原流不交付正文，原事务和回执不因此重放。仍获授权的人可重新领取 READ 来检查原结果。原历史编号 POST 一律拒绝旧重放/回显，以 SSE `error`、`INTERVIEW_TURN_LEGACY_READ_ONLY` 表示（缺合法编号等仍按原输入校验）；只允许实际有权 READ 后通过新标准 GET 查询。不得根据旧三字段响应、未知、缺字段或失败包络认定话轮完成。

本仓库没有 Interview 浏览器 UI。[Studio 5.2 隔离验收](../openspec/changes/archive/2026-12-23-implement-studio-v2/interview-receipt-acceptance.md)记录当时分项证据；[版本化授权 8.3](../openspec/changes/archive/2026-12-24-unify-versioned-permission-context/interview-browser-authorization-acceptance.md)进一步完成当前真实前端通过隔离 Gateway/Interview 的本地浏览器验收，包括非 UTC 服务端绝对过期时间、实际领票、fetch 流、撤销/自然到期及原回执恢复。不是正式目标环境联机或部署证明；完整 ReactAgent/归档的凭据排除由 8.4 单独验证。[此前本场发起人限定撤票、离开可返回与原凭据/回执的实际补证](../openspec/changes/archive/2026-12-24-unify-versioned-permission-context/original-authorization-stop-rollback-acceptance.md)真实当前前端与后端连通，受访者/非创建管理员撤票拒绝，真正发起人只撤两条指定凭据、其余未撤，不改变业务状态或前端产品。

2026-12-24 用户随后纠正跨场次撤票职责：管理员可经正常角色配置明确获授专属操作，不以管理员身份自动赋权；非管理员同样仅因明确有效角色权限可管理，不因受访关系获得能力。[当前专属撤票隔离实证](../openspec/changes/archive/2026-12-24-unify-versioned-permission-context/original-authorization-stop-rollback-acceptance.md#2026-12-24-用户明确纠正跨场次撤票按专属角色权限)验证两真实场次、角色配置和撤回、三次实际指定票撤销及审计、自然到期不伪造撤票、原回执和零重放。前端产品、退出/返回、领取及原用途边界不变；没有正式目标上线或真实目标角色配置。
