# Studio 5.4：现行工作、待办及专业查询验收（2026-12-23）

后台基线 `3a61924219658f46cb21dcf7d4a83074c6a43d55`。前端六路径已读回提交 `4412db715108909d40d59ecd4658845364b23e0b`：复盘链接、工作摘要、本人待办分页/原审批对象、现有专业读取元数据与对应受控测试。不增加权限、业务接口、跨服务委托或其他步骤。按用户确认保留独立工作和待决策数据源及端点，不新增统一列表筛选；5.4 按已验证的现行入口验收。

| 实际入口 | 验证的合同 |
| --- | --- |
| `GET /agent/studio/v1/works` | 本人标题/目标关键字、稳定排序、窗口上限和服务端 `nextCursor`；真实两份本人工作逐页读取，同关键词的另一身份不混入，已知对方 ID 仍拒绝；无效游标返回错误。不把未返回的 `needsDecision` 当作 false，也不向该端点发送未支持筛选。 |
| `GET /agent/supervisor/approvals/pending` | 独立页码、页长、本人总数和分页终点；同店他人读不到本人待办，冒认 userId 被拒。暖冷都读取同一原审批，真正拒绝一笔后只移除该待办，第二笔及已决原回执保留。摘要不表示批准；实际处理先读同任务持久状态并确认原会话、原审批及 `subjectVersion`。 |
| `GET /agent/studio/v1/marketing-draft-approvals`、`GET /listings/application-review/queue` | 已存在的营销本人页码与 Listing 真实性专项队列 `after/nextAfter`，各以两份真实送审合成原件核对实际页边界与原键。无相应权限的经办被真实拒绝。它们不是工作摘要筛选，也不新增待办域。 |
| `GET /agent/studio/v1/capabilities`、`GET /platform-operations/reviews` | 未配置的推广仍 `NOT_CONFIGURED`，未知能力不推断为禁止或授权，发现不等于目标服务健康。已签原门店和具体操作才投影复盘直接入口；页面链接回既有经营工作台。两份真实经复盘入口生成的**隔离模拟**事项使用 `nextCursor`，同店有读权本人可读、不能借用别人的游标；跨店及无门店管理员拒绝。物理两笔 SIMULATED，无计划确认、行动或回执，不声称接通真实 Listing 或 RAG 数据。 |
| 保留的其他专业只读模式 | `/listings/search`、`/customers`、`/customers/entrusts/expiring`、`/marketing/contents/search`、`/notifications`、已存在的推广素材/效果/ROI 返回数组。界面按实际结果范围呈现，不臆造下一页；推广效果/ROI 按受权响应标来源模式、不把未知/缺失数值写成零，不把模拟当实际观测。未因目录提示开放资料、动作或退役合同/结算。 |

原生 A、B 均**实际退出 0**，受管迁移各 295 项。A 经隔离真实 Gateway/Auth 和相关原服务暖冷对账；既有 V2 专用 Broker 前后均为原三条、无重发，ACK 仅表示内部入队。B 使用同类隔离 Gateway/Auth/Agent/Listing/Platform、复用 1.3 身份边界，再实证复盘；其清理阶段一个本轮自有 JVM 由清理器强制停止，不宣称所有 JVM 优雅退出。前端全源码严格类型检查及 Vite 构建退出 0，受控 Chromium 核对现有复盘链接、独立待办页/原决定和来源显示，不能代替真实 Gateway 后端验收或宣称生产联机。

| 独立证据 | SHA-256 |
| --- | --- |
| A 完整运行 / 结构化结果 | `6986076618f498e58be08f4ac95f3458d3f4aa0dcda6b36f981c0581c74f106e` / `152e063ca8e8c5bbe7210f7983380047e0633bda9f1b3f33f2831729869dca1e` |
| B 完整运行 / 复盘签名结果 | `4e57b0828e90f0ec2584a9f60b721f99b7bfbb78c610bd9e6371412b049a5484` / `80cbcd3513db6f8b8d286e135173e40f764eba27313c6fe3d592fd14b17018a3` |
| 两轮受管迁移日志 | `480bbd9d9887ce0922e3481cc037f62a3abdbfdef6f2f24ec34f30816583092d` |
| 前端严格构建 / 受控 Chromium | `f1cc7cfb3fcdf4af4a5809ee4f08d340a8e046f1eed5c4ecf98feb2fbf42b7a0` / `d269c51124d136968988b2a3bf45b9ee118f18c977f1709f17c0ad96c3f3bd86` |

关键标记：A `STUDIO54_NATIVE_REAL_OWNER_WORK_AND_THREE_INDEPENDENT_APPROVAL_PAGINATION_OK`（warm/cold）及 `PUBLICATION_V2_QUEUE_NATIVE_COLD_MYSQL_EXACT_AND_BROKER_NO_DUPLICATE_OK`；B `STUDIO54_NATIVE_REAL_REVIEW_CURSOR_STORE_AUTH_AND_SIMULATED_PROVENANCE_OK`、`STUDIO54_NATIVE_PHYSICAL_SIMULATED_REVIEW_ROWS_ZERO_ACTIONS_OK`；前端 `STUDIO_V2_54_EXISTING_REVIEW_SURFACE_APPROVAL_PAGINATION_OWNER_EXACT_CALLBACK_AND_PROVENANCE_OK`。没有部署、外部投递或 V3 更改。

## 用户确认后的会话、工作与待决策边界

- 当前首版：工作历史按本人标题/目标关键字与游标读取；待决策保持独立分页，从所属原工作任务/运行状态读取原会话、approvalId 和 subjectVersion，再显式办理，不能从摘要缺字段推断为没有待办。不新增 `status`/`needsDecision` 合并筛选。已实证的各专业接口保留真实契约。
- 已实现与目标方向必须区分：当前 Studio 支持 Work 内关联多个 Run；其 `studio_work.session_id` 仍唯一，创建独立 Work 时分配新 Session。这里不称同一个 Session 已能自动拆分或关联多个 Work。
- 用户确认的后续方向：一个真实 Session 可承载多个 Work；同一目标延续已有 Work 并追加 Run，独立目标新建 Work；待决策关联实际运行节点及其审批。跨 Work 对话自动拆分、关联及相应归属/流程契约为后续设计，不在首版实现，不删除现行唯一约束、不新增本轮路由或权限。此方向不承诺现有自动识别或自动办理。
