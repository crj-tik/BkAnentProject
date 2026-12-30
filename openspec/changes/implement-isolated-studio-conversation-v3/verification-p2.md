# 隔离开发证据：会话入口与原执行
基线 dev-fix@11ef970；目标部署未执行，现行 V2 没有切换。

- HTTP：创建/读会话和 work/messages，提交消息、恢复原回执及读通知共八条。每条都需要真实 Gateway 版本化入口及本人实时角色；请求体没有 actor、意图、权限或 approval 字段。
- 首次明确独立目标发起原 Work/Run，在原 Memory 事项中开启一次目标；其他目标使用独立的执行 session。原 Memory 只装配同一用户的适用偏好，并保留版本/撤回检查。前置意图节点只拿本次指令与当前会话的有限标签；只有明确目标引用才查询本会话已选对象，再走领域适配核权。不向领域提供整个会话。
- 单 Work 保留原 RUN_ACTIVE 及原 WAIT_INPUT/审批。运行状态未知不等于可开新轮次；返回503。不同 Work 的模型等待互不占用对方事务。请求在模型调用前保留受限租约，重试读取同一回执；原工作写入和产品会话关联同事务。
- 时间线/通知：已经迁移的原 ID 不变；通知只存本人原工作事实指针，按当前权限和原业务版本重取安全内容。仅原 ApprovalGate 待办开放动作；收到业务异步受理、普通模型完成或 SSE 结束一概不算业务完成。部分成功保留逐对象回执，缺项/重复/同版异事实拒认。实际领域 GoalSource 未安装的链不能宣称接通，3.3 待第一条真实领域事实测试。
- 回归：隔离 Java17、8模块，56项通过零失败零跳过（31 原 Supervisor/Memory、6 原指代、19 V3/Studio及原生 HTTP）。包含慢请求并发、同键恢复、跨会话拒读、状态缺失拒新 run、原 wait 恢复、撤权中止与已处理待办不再返回。受管 SQL 390 条 manifest 及摘要校验通过；不是实际 MySQL。
- 前后端合测：真实 Chromium→隔离 Tomcat→生产 REST/Work 服务→H2，两个目标两个 Work/Run、问答不造 Work、刷新取回原消息/回执、无登录401。测试使用受控身份、模型与异步受理，未冒称目标 Gateway、正式模型、MQ 或业务部署。
- 可复用原生测试：Java17 Maven 指定 `-pl agent-service -am -Dtest=StudioConversationLoopbackIT -Dsurefire.failIfNoSpecifiedTests=false test`；默认自检结束即关闭。可选由测试执行者预先提供私有目录 `BK_V3_HTTP_FIXTURE_DIR` 做同网络命名空间的实际浏览器联调。短期凭证只写 0600 随机文件，不打印/提交，删文件或十分钟即关闭。对外网不监听。

## 3.3 开发层验收
- 真实工作台登记 HTTP（MVC＋MyBatis/H2）→同一管理行 v0/待审核→受限管理读取，直接读取时不要求房源源于对话；Agent 消费签名与逐对象通知投影分层测试。房源状态工作通知明确回传结构化 `receiptRef:{type:"LISTING_READ_RECEIPT",id:<摘要>}`；不是提交上架的原单。
- 同一工作下每个目标都有原回执才可报完成，保留部分/待处理；撤权或来源版本变化后不再展示旧内容。原 InMemoryGraphCheckpointStore＋生产 SupervisorWorkflowQueryService 验证真正的原 ApprovalGate、原任务/会话、仅本人可见、已处理不恢复；没有新审批。
- 17 个测试类，Agent 92、Listing 44，共 136 项，135 通过、1 个条件性真实 MySQL 并发用例跳过、0 失败。391 条受管清单及 OpenSpec 严格校验。前端隔离 Chromium/Tomcat/H2 已核验原请求丢回包恢复、WAIT_INPUT 同 Work/Run，历史 `legacy:` 原 ID 和越权拒读。不是线上模型、目标 MySQL/MQ、真实 Gateway/Dubbo 部署。
- 写入、独立真实性审核及其双入口联验属于 4.1/4.2，不由本项代签。
