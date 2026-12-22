# 1.3 Studio 领域待办：完整隔离验收

2026-12-22，使用隔离合成数据；真实 Gateway/Auth、MySQL 8.4.11、Redis 和七个应用服务通过暖机、冷启和物理对账，283 项受管迁移，最终原生 R3 退出码为 0，两次 MySQL 正常停机，Redis 正常停机。不新增角色、领域路由、迁移或外部渠道；未部署目标环境。

| 原验收点 | 实际证据 |
| --- | --- |
| 按权限办理、撤权及过期 | 原申请属于后来真正交接生效的已发布 B 直接源。独立审核正式生效后，新现管理人以本人签名办理，原管理人的已知旧游标和迟到决定均拒绝，旁人不能读取，与原申请并存的合法许可不改。另复用此前真实 Gateway/Auth 原审核权撤销、本人待办原截止前 1 毫秒/恰到期、迟到决定和恢复零写证据，见 [既有撤权约束](listing-marketing-journey.md#本人待办恢复与单独撤销审核权限13) 和 [既有原期边界](listing-marketing-journey.md#本人审核待办到期边界13)，不算本轮重跑。按权限代办不是接管他人的账号或 Supervisor 会话。 |
| 拒绝、原件引用和新申请 | 拒绝空白理由被拒。仅申请人本人真实详情可读拒绝理由及原持久 B 父引用，管理人详情不回这两项；原出版件不是从 B UUID 或夹具推测。本人从该响应读取源、原父件、版、摘要、原拒绝号，用新键改用途，错误版本拒绝。旧决定原样重放不覆盖原记录、不关闭新待办；新待办独立办理。冷启仍匹配原件和新决定。 |
| Supervisor 查询、决定、恢复、SSE | 本人真实保存、送审，列表/详情读取原待办；原 SSE 从持久游标读到非终态等待。首个本人明确退回响应体不读，按同一原键恢复真实失败；旧决定重放只回原结果，没再送审或新增终态。冷启重连回放同一失败事件及稳定游标；只接受 `text/event-stream` 的旁人请求仍为 403，不建立流。物理对账确切原三条命令收据和原三条事件，不泄露正文与退回理由。 |
| Studio 页面与衍生提示 | 真 Gateway 原生验证衍生原 GET 在启用验证开关后支持单次有界提示、只发 `supervisor.derivative.refresh_required`、不透明游标与 `{"version":1}`；无变化 204，新连接重新鉴权。提示不是决定、实时长推送或读权限。前端提交 `de70ac148e150e0ac69512eb4f047d55133b310e` 已回读；独立最终构建和三个受控 Chromium 测试分别通过现管理人待办/SSE、本人历史和 B 原件刷新重提；受控浏览器不是连接上述真实 Gateway 的端到端网页验收。 |

签名与工作流回归：`DraftImageLibraryTest` 34 通过、1 个条件跳过；`SupervisedDraftHttpBoundaryTest` 14 全过；待办/协调器/恢复 48 通过、3 个条件跳过（共 96 项通过、4 个条件跳过）。R1 已通过真实衍生拒绝与重提，Studio 本人审批被隔离样本缺已有本人审核权限阻止，仅补合成账号的限定权限才继续。R2 验到本人原 SSE 等待；旁人已被所有权检查拒绝，但错误响应内容协商返回 500，修复为原 403 JSON 后 R3 完整通过。

[复验入口](../../scripts/verification/run-packaged-listing-source-rehearsal.sh)：原 3.8 正式交接单栈（`--source-only`）附加 `BK_HANDOFF_HR_STUDIO_DOMAIN_NATIVE=1`，对照 [3.8 隔离验收](marketing-derivative-creation-grants.md)。衍生刷新同一原 GET 默认关闭，只在该隔离验收启用；本轮无任意 B 来源发现入口、旧会话移交或部署承诺，目标复验归 5.2。

- 暖机：`STUDIO_DOMAIN_NATIVE_REAL_CURRENT_MANAGER_REJECT_RELINK_REPLAY_SCOPE_OK`、`STUDIO_DOMAIN_NATIVE_AGENT_WAIT_FAILURE_AND_SAME_KEY_RECOVERY_OK`。
- 冷启：`STUDIO_DOMAIN_NATIVE_COLD_EXACT_PRIVATE_HINTS_AND_ORIGINAL_DECISIONS_OK`、`STUDIO_DOMAIN_NATIVE_APPLICANT_ORIGINAL_B_REFERENCE_RELINK_ONLY_OK`、`STUDIO_DOMAIN_NATIVE_AGENT_COLD_AUTHORIZED_EXACT_SSE_REPLAY_OK`、`STUDIO_DOMAIN_NATIVE_COLD_ORIGINAL_SSE_LEDGER_NO_DUPLICATE_OK`；原交接 `HR_COMBINED_REAL_SUCCESSOR_NATIVE_COLD_ACTIONS_OK` 同时通过。
- result.log SHA-256：`ea3d976ef48cca6a02f7c9576b7df5871cd76a24ac8e4440b7348767ad253ea1`。
- launcher.log SHA-256：`fe1de23e9e2ecf918d2277cc230447b0c2db7fea0638b6da41802ba3235cd5c9`。
