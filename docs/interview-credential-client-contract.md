# Interview 浏览器凭据领取与请求契约

**统一契约入口**：[前后端接口契约 v1](contracts/README.md)。本文补充访谈凭据和 REST/SSE 请求规则。

本文是 Interview REST/SSE 客户端集成约定。请求经 Gateway 到达 `interview-service`；Gateway 负责验证用户登录并为实际请求签署授权上下文，Interview 在本地验签。前端不得发送自称的 `userId`、角色、管理员标记或权限列表来声明身份。

## 领取场次凭据

```http
POST /interviews/{sessionId}/credentials
Authorization: Bearer <当前登录用户访问令牌>
Content-Type: application/json
```

请求体中的 `purpose` 必须是 `MANAGE`、`RESPOND` 或 `READ`。服务按已签名 actor 和当前访谈关系/操作授权确认领取资格。成功响应为 `ApiResponse` 包装，数据字段包括 `credentialId`、`credential`、`purpose`、`expiresAt` 和 `headerName`（值为 `X-Ticket`）；响应带 `Cache-Control: no-store` 与 `Pragma: no-cache`。服务只保存 256 位随机凭据的 SHA-256 摘要，默认有效期 15 分钟且配置不能延长超过 15 分钟。

路径参数 `sessionId` 为 int64，JSON body 为 `{"purpose":"MANAGE"}` 等合法用途。撤销入口为 `DELETE /interviews/{sessionId}/credentials/{credentialId}`，两个路径参数均为 int64、无请求体；调用者可撤销自己的凭据，会话发起人可撤销本场凭据。响应使用 `ApiResponse`，成功数据为 `{credentialId,revoked:true}`；业务失败需检查响应体的 `success/code`。

开台和 A2A 工具只提供场次导航及领取路径，不返回凭据原文。页面刷新时，仍登录的用户重新调用领取接口获取新凭据。浏览器应只把凭据保存在当前页面内存中，不写入 URL、localStorage、日志、埋点或持久化状态。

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

话轮 POST 使用客户端原请求号，既有请求头/请求体优先级不变。对新话轮，使用有效 READ 凭据 GET `/interviews/{sessionId}/replies/{reqId}` 可读取 `reqId`、`reply`、`closed`、`status` 与可选 `errorCode`。状态为 `PROCESSING`、`WAIT`、`COMPLETED`、`FAILED` 或 `OUTCOME_UNKNOWN`。旧已知正文仍可按旧回执形状读取；没有完成证据的旧记录不补造新状态。GET 不执行模型或推进访谈。断线、未找到或结果未知时保留原请求号，只读查询，不自动重提原文字，也不换号发送；拟开展有意的新话轮前仍检查当前会话状态与操作权限。

SSE 保留旧消息、WAIT、结束与错误形状。话轮已受理后仍复核原 RESPOND 再发送私人回复；若凭据在生成中失效，原流不交付正文，原事务和回执不因此重放。仍获授权的人可重新领取 READ 来检查原结果。当前已完成旧记录的授权内 POST 回显只读，不再次执行业务（兼容范围尚未调整）。

本仓库没有 Interview 浏览器 UI。[Studio 5.2 隔离验收](../openspec/changes/implement-studio-v2/interview-receipt-acceptance.md)分别记录受控浏览器和真实 Gateway 后端证据；不宣称浏览器已经与目标 Gateway 联机或已部署。
