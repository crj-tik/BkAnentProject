# Notification API 鉴权契约

**统一契约入口**：[前后端接口契约 v1](contracts/README.md)。本文是 Notification 鉴权边界补充，尚未覆盖完整 REST 请求/响应 schema。

## 身份来源与启动边界

- 受保护的 REST 请求必须由 `notification.authorization.enabled=true` 的 ingress filter 建立并验证 Auth 请求上下文。该开关默认关闭；没有已验证上下文时，业务服务返回 `AUTHENTICATION_REQUIRED`。
- Notification MCP 使用逐请求已验证的 Auth context、Agent proof、精确 tool operation 与实际 JSON-RPC body。`mcp.authorization.server.enabled` 默认关闭，启用前必须配置每个工具的精确 operation 映射；MCP 管理连接本身不授予用户消息权限。
- 用户 actor 只从已验证上下文取得。REST 的旧 `userId` 输入仅作可选一致性断言；工具读取不再暴露 `userId` 参数。

## REST 路由

| 路由 | 操作权限 | 资源与目标规则 |
| --- | --- | --- |
| `GET /notifications` | `notification.message.read.own` | 查询始终按 Auth actor 过滤。可选 `userId` 若提供必须等于 actor。 |
| `GET /notifications/unread-count` | `notification.message.read.own` | 统计始终按 Auth actor 过滤。可选 `userId` 若提供必须等于 actor。 |
| `POST /notifications/{id}/read` | `notification.message.mark-read.own` | JSON body 必须提供，可为 `{}`；body 中的 `userId` 可省略，仅作 actor 一致性断言。消息必须是站内消息且 SQL recipient 必须等于 actor。 |
| `POST /notifications/station` | `notification.message.send.own` 或 `notification.message.send.all` | 自己收件时允许 `.send.own`；发给其他用户要求 `.send.all`。目标 `userId` 不是当前 actor。 |
| `POST /notifications/email` | `notification.email.send.all` | 邮件地址与目标用户是发送目标；当前服务只允许显式 local simulation 模式。 |
| `POST /notifications/robot` | `notification.robot.send.all` | webhook 与渠道是发送目标；当前服务只允许显式 local simulation 模式。 |
| `GET /notifications/workflow-events` | `notification.workflow.events.read.all` | 管理查询全局消费记录，按权限过滤而非使用请求声明的管理员身份。 |

没有通过用户 REST API 暴露工作流事件写入。内部 RocketMQ 工作流事件只接受登记的事件类型、有效任务/会话和服务端注入的正整数 actor；若事件带 `runId`，它必须与 `taskId` 相同。模型 tool 参数不构成此内部事件来源。

## REST 请求参数

- `GET /notifications` 的 query `userId:int64`、`channel:string`、`readStatus:string` 均可省略；非空的 `readStatus` 为 `UNREAD` 或 `READ`，大小写不敏感。`GET /notifications/unread-count` 仅接受可选 `userId:int64`。
- `POST /notifications/{id}/read` 的路径 `id:int64` 必填，JSON body 为 `{userId:int64|null}`；字段可省略，整个 body 仍为必填。
- `POST /notifications/station` 和 `/email` 的 JSON body 均使用 `{userId:int64,receiverAddress:string,sceneCode:string,title:string,content:string,operator:string}`。站内消息要求正数 `userId` 及非空白 `title`、`content`；邮件要求正数 `userId` 和非空白 `receiverAddress`。`operator` 不用于建立调用者身份。
- `POST /notifications/robot` 的 JSON body 为 `{channel:string,webhookUrl:string,title:string,content:string,operator:string}`；`channel` 接受 `WECOM` 或 `DINGTALK`（大小写不敏感），`webhookUrl` 须非空白。
- `GET /notifications/workflow-events` 的 `consumeStatus:string`、`eventType:string`、`taskId:string`、`recipientUserId:int64`、`limit:int32` 均为可选 query；`limit` 缺省或不大于 0 时为 20，超过 100 时取 100。列表接口当前没有分页游标参数。

## Agent 与 MCP 工具

| 工具 | 操作权限 | 规则 |
| --- | --- | --- |
| `sendMyStationMessage(title, content)` | `notification.message.send.own` | 接收人由 Auth actor 注入。 |
| `sendStationMessage(userId, title, content)` | `notification.message.send.all` | 目标收件人是独立的业务对象。 |
| `sendEmailMessage(userId, title, content, receiverAddress)` | `notification.email.send.all` | 需要精确邮件发送操作。 |
| `sendRobotMessage(channel, webhookUrl, title, content)` | `notification.robot.send.all` | 需要精确机器人发送操作。 |
| `listUserMessages(channel, readStatus)` | `notification.message.read.own` | 方法没有 `userId` 参数，始终查询当前 actor。 |
| `countUnreadMessages()` | `notification.message.read.own` | 方法没有 `userId` 参数，始终统计当前 actor。 |

每个工具调用只在已绑定执行上下文上本地验证短期请求证明、body、nonce、操作与硬截止；内部 Graph 调度和流事件不逐次调用 Auth。权限版本或 freshness 到刷新边界时由 Supervisor/Auth 刷新。

## 站内通知分级（目标契约，未实现）

| 业务情况 | 展示 |
| --- | --- |
| 本人须处理的待办、退回补正、预约取消、同一房源其他签约进入待审、签约候补递补成功、系统大版本更新 | 站内弹窗并保留消息 |
| 普通任务完成、常规审批通过回执、经验库更新、系统小版本更新 | 只留站内消息；审批通过若又产生新待办或预约取消，该独立事件仍按其规则弹窗 |

一期仅站内消息、弹窗与待办，不自动升级至短信、微信或其他外部渠道。系统更新级别来自可信发布事件的明确标记，不根据版本号字符串、标题或模型推断。拟议展示字段 `presentation=POPUP|INBOX_ONLY` 由服务端按事件规则产生；`release_ref`、适用受众为可信发布来源字段。签约提醒使用稳定房源、占用及版本、获准带看关联和收件人，客户端或模型不得指定受众或把普通消息提升为系统公告。

投递、弹窗展示、消息已读和业务处理分别记录。相同业务事件与收件人复用一条通知，保证重试不重复弹；是否弹出、已读、关闭或投递失败均不决定签约能否发起，也不作为责任依据。离线消息继续留存。签约入口必须独立执行权威占用检查；审核中提示不等于成交后预约取消。全平台更新面向所有内部员工；定向更新（如针对特定角色的缺陷修复）只面向受影响人员。公告按可信发布标识及收件人去重，同一版本对同一员工只提醒一次，跨设备、重登及受众重叠不重复；大版本弹窗、小版本仅留消息的规则不变。

候补通知只在系统实际完成递补并提交新占用后发给获选方，例如“原签约已取消，候补签约成功”。未递补或仍在处理不得发成功提示；对无权收件人不展示原买方、取消操作者或原因细节。这里“成功”仅指服务端完成递补落位，不等于已签合同、审核通过或交易完成。管理员确认取消主位或终止未完成交易后，第一合格候补直接取得唯一递补位，不再审批。提醒本人负责经纪人“候补签约成功，请在〔截止时间〕前确认进入签约流程”。从系统实际递补落位起连续三天（72 小时，含周末）；经纪人确认即进入正常签约，不要求三天内审完。未确认才按放弃递给下一位。发送、弹出、已读或处理草稿均不启动或重置计时，也不需要经纪人再次发起候补申请。审核通过时不向候补队列发送结束通知；仅在交易完成、候补队列封存后通知仍在候补的各自负责经纪人，不回显他人信息。逾期提示按实际原因表达，不冒充管理员取消。实际字段、公告发布权限和前端同步方式待后续定稿。

**经验建议反馈。** 反馈写入成功仅在该次交互提示“反馈成功”。后台观察收满、凌晨分析、后续更正或维持原结论均不向反馈人另发处理结果消息。普通经验修订也不针对曾引用旧版的未结事项主动推送或在续办时补弹更新提醒；新版供后续业务使用。疑似泄露隐私或与业务规则冲突时，Agent 可立即暂停受影响版本并向有复核权的经营或知识运营人员发内部待办，不能自行解禁；这不是给反馈人的结果通知，也不在消息中扩散受限提问或反馈原文。

**素材更新、撤库共享与撤发布权分开发事件。** 图片编辑稿不通知已发渠道；作者确认发布图片新版后，已对外发布且使用旧图版的方案只向对应受权办理人发更新提醒，不回写旧图或自动重发。只撤库内共享时，新方案选材停止；撤共享前已选但未发的方案按实际图版及本次渠道核验独立发布权，有权可继续送审发布，无权则提示换图。对已有帖子发提醒，独立有效发布授权仍覆盖的可继续展示，不启动三天处置。普通更新提醒不是撤权待办，重放也不产生下架动作。

**多级衍生许可撤回。** 例如甲 → 乙 → 丙，若乙、丙均依赖被撤回的源授权，则须覆盖两级，不能只处理乙。领域内部定位全部受影响作品版本和实际使用：未发布的停止加工与使用，草稿及历史保留；已发布的向对应有权办理人发站内提醒。按撤回事件、受影响使用及收件人去重，不向源作者暴露草稿名、数量或进度。此项提醒不等于外部下架，也不自动创建三天处置倒计时。只有实际用于某渠道、目标的发布权也失效时才转入以下流程。

**已发布案例素材的实际发布授权撤回。** 撤权生效后，沿具体授权及版本依赖找齐受影响的发布尝试。每条站内通知列明营销方案及修订、渠道、受影响图片 UUID/版本清单、截止时间；不附受限原件。若同一方案十张图里仅两张依赖该授权，明确是哪两张，不撤其他八张，也不通知没有依赖的方案。按同一事件、受众及受影响修订去重，不能因合并通知漏掉图片。

通知实际发布人；经 HR 发起的离职或调店业务交接办结前，全部未结束的关联业务及待办须已交给同一名指定且获准的在岗经纪人。此后可办理通知送达该接任人，而非失效账号、未指定的多人或默认接管的管理员。交接失败只表示业务交接尚未办结，不改变 HR 人员流程、现有办理权限或原处置截止。保留历史创建人/发布人、当前负责人和具体操作回执。三天自原撤权生效起算，重试、迟读、认领、交接不重计。失权项立即阻止新发及重发；逾期未处理按受影响范围下架平台可控部分，不能单图处理时只处置最小涉事发布版本。外部渠道通知当前办理人核实，不能强制下架。是否送达、是否真的下架分别记录。

## 兼容与错误

- 未提供有效 Auth 请求上下文：`AUTHENTICATION_REQUIRED`。
- 已认证但没有精确操作权限、声明的 `userId` 与 actor 不同、或目标消息归属不符：`PERMISSION_DENIED`。
- 旧 Dubbo `NotificationRpcService` 三个发送方法没有请求级用户/收件人证明，目前统一返回 `AUTHENTICATION_REQUIRED`。调用方必须迁移到受保护入口；合同/客户定时提醒在可信 recipient 绑定建立前跳过发送，见 KI-206。
- Auth migration 登记操作码但不自动授予角色。管理员可获得已登记操作，普通用户需经受管角色/用户授权流程授予。
- `memory-service` 源配置已登记 `notification-service` caller 与 `notification-agent` 域，但配置登记不代表公钥运行值有效，也不授予 Notification 他人消息权限；真实运行链仍须单独验收。
