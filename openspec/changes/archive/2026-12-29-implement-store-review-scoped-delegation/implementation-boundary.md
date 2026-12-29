# 隔离实施边界与恢复

本专项仅接通现行 Studio 中两个真人明确动作。平台经营已有直接 HTTP 接口、原 ReviewApplicationService.writePlan/confirm、正式月报版本和计划/行动账均保留。现行原 HTTP 的 Gateway 凭据与负责人短票要求未放松；新的目标只接受本专项两条受限 RPC 方法，不兼容任意业务代理或模型工具。

- GET /agent/studio/v1/works/{workId}/review-plans/{reviewId}/delegation 只给原本人工作当前可用性与已核原准备编号/版本/参数摘要；不返回敏感业务正文。
- POST .../prepare 只接受本次真人明确的原 Work 修订、事项/诊断修订、原请求号、逐项说明/负责人/期限；返回原领域待确认计划及真实来源修订。
- POST .../confirm 只接受当前原 Work 修订、原准备编号、确切计划版本/参数摘要和显式 approved=true；拒绝其它字段、未批准、错人、跨工作、错店、权限或来源无法核实。
- 两次均独立核真实登录、原 Gateway HTTP/body、原 Work/Run/Session、当前单一操作 business.review.plan.write.store 或 business.review.plan.confirm.store、真实门店、角色版本、当前授权和负责人名册。现有 agent.workflow.read、business.review.read.store、business.sales.report.read.store 仍是独立既有前置，不纳入本次可调用的写操作范围。模型身份、服务名称和旧管理员标记不赋权。
- 原请求号、主体、Work、事项及操作确定稳定域请求号。依赖失效或提交后应答丢失时，不宣称成功，不用新号重做；用户明确同号恢复时重新核当前授权并调用原原子幂等方法。原 Work 仅私有保存回执关联元数据，不把授权短票、令牌或完整业务正文写入通用 Memory/工件或原普通工作回执入口。
- 原直接工作台和未开放时的本人直接入口保持。受限调用一旦尝试失败不降级到原直写。前端显式确认与部署门禁分别处理。

## 配置与上线门禁（默认不开放）

本轮不改生产 Nacos、不授权新业务角色、不启动目标服务。三处必须分别明确配置后才能试点：

1. Auth：auth.authorization.scoped-review-delegation-enabled=false（默认）; 已可信登记的 Agent 和独立 Platform 公钥分别限定技术 RPC CHECK_SCOPED_REVIEW_DELEGATION，精确于本专项两个现有业务操作；保留 Agent 原 BIND_EXECUTION 能力。不得复用 Auth 响应签名根。
2. Platform：platform-operations.review.scoped-delegation.enabled=false（默认），明确 agent-key-id、agent-public-key、auth-key-id（本服务独立签名标识）、auth-private-key-file（本服务私钥文件），复用现行 Auth 验签根。无该 Executor 时 RPC 返回不可用。
3. Agent：agent.studio.review-delegation.enabled=false（默认），已有版本化 Agent 授权开关和独立 Agent 签名配置，并明确 platform-key-id、platform-public-key。密钥不入仓库、不在前端，浏览器只获已验证的业务结果。

数据库采用现有授权、工作命令、原计划/确认原子账，无新受管迁移或破坏性数据改动。真实目标 Auth/三服务、配置密钥互信与目标 MySQL 冷暖验证仍是上线门禁；本次离线脚本只用独立合成 H2 和实际序列化。Listing 真实取数、外部业务数据、直接访谈来源及独立来源授权专项不纳入；现行正式月报合成验收数据明确标注隔离，不表示生产事实。
