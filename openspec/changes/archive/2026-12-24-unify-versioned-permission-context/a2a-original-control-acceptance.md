# 版本化权限 11.4：本人原 A2A 任务控制、访谈报告与撤权真实验收（2026-12-24）

## 用户确认范围

基线 `b14863f5a6f0120ac2d1a4392b9d110e63b462e0`。用户明确选择现在补齐本人原任务绑定，复用现有 /runs/cancel、/runs/reconcile 与官方传输。仅当前真实认证的原工作 owner/当前已有合法权限和领域关系，经原持久 actor/run/session、原请求及已接受子调用的完整绑定校验后控制同一原任务，不新授默认角色权限、不恢复旧弱入口或新建替代运行。原已完成事实不撤销；活动恢复只观察原远端，不抢原 worker 或重发业务。创建替代运行的旧异步 retry 保持拒绝；现有异步取消只有与原通用运行/会话精确匹配才进入相同守卫（该外层为受控回归，真实运行证明为原运行控制入口）。本地会话 SSE 重连不是官方远端 resubscribe。

## 实际失败与收敛（不以部分通过替代整项）

- R1：真实本人同案私有资料、报告及同源复用通过；原物理 send/get 审计未核实。现有实际子调用 ID 长度 69，旧审计 async_task_id 64 不足。受管 3070 仅将该字段扩到至少 128（已更宽保持）、保存旧值/列属性/索引，不改3060；真实旧298项→299项及重复执行检查通过。R2 正常报告及两轮真实 send/get、原owner准确物理对账完整 exit 0，尚未是本项所有控制验收。
- R3：原任务正在活动且实际流已到；父旧检查点不一定反映原调用状态，错误地强制 RUNNING 的观察器失败，不能据此声称恢复成功。R4/R5 真实原 owner 控制失败，保留实际拒绝与未进入恢复订阅的事实。只读重建同一原 SDK 关联不应再通知原发送观察器、重复尝试原持久写入；已有连接必须与原持久完整 DTO 一致，真实差异仍拒绝。
- R6：真实 SDK 原连接订阅、同一原调用仍 EXECUTING 后才释放受控模型，实际原 resubscribe 事件、原终态及不撤销原完成事实均通过；真实原远端取消已确认但父回复断言失败，原父状态未采集，不能虚称已取消。修复原已停止时本地Future中断和真实原回执的竞态；使用原批截止内同一原关联的确定回执，不追加远端请求、不延长截止，未确认仍未知。R7 真实取消及原访谈未启动通过，但真实撤权前观察器误把旧角色管理原始 DTO 当统一封套，未实际变更角色。
- R8：全部正常操作通过，真实合成角色管理 PUT、原 owner 修订递增及自然31秒新鲜度通过；Provider 现有逐事件授权核验真实 AUTHENTICATION_EXPIRED，消费者无终态回调仍等待至HTTP超时，未验成正确退出。修复版本化流静默等待时核本地原授权（不发Auth RPC、续签、重发或延长原期限），失效停止本次本地消费及相应传输句柄并抛原类型错误；由原持久调用账本保留未知，不代失效身份发远端取消或声称远端终结。正常有效流、非版本化等待、其他域业务权限不改。R9 完整重验。

## 最终 R9 实际 exit 0

真实隔离 Auth、Gateway、Agent、Interview、Memory、MySQL/Redis，使用原纯角色机制、现行显式合成主体和已有资料提交/报告生成许可；不增加权限码、生产角色或默认启用。模型只使用本次本地确定性合成替身（不实际调用供应商或评价生成质量），官方 A2A SDK、真实域方法、审批、持久数据及接口正常运行。

| 验收 | 实际事实 |
| --- | --- |
| 正常 send/get 与报告 | 本人确认原场次、同案真实私有资料；原审批与正式工具生成真实报告，本人实际读取、外人拒绝。两次显式审批同源请求的正式 send/get 各有原 accepted/completed/terminal（1:1:1、69字符）、同一真实原 owner/caller/run/session/context 与实际 poll；物理一资料、一任务、一报告、一报告生成模型；真实原报告源、版本/hash 匹配，无重复报告。 |
| stream/resubscribe | 独立本人原工作经真实审批及原 SSE 固定阶段，实际 SDK 已订阅原队列且该原调用确在 EXECUTING 后才放行本地正常模型，随后实际原 resubscribe 事件与权威原 GET；同一父任务、会话、原子调用、真实原owner。恢复时原检查点仍 WAITING_USER_APPROVAL、原同一调用事实匹配，不能只按旧检查点推断实际运行；最终原真实业务 IN_PROGRESS，父 COMPLETED、终态原控制只读且无远端取消或历史改写。 |
| cancel | 独立实际活动原任务，本人控制返回 CANCEL_REQUESTED（同原 run/session），实际 SDK 原取消并确认相同原远端状态，随后父 CANCELED/CANCELLED；对应原场次仍 QUESTIONS_CONFIRMED，原访谈未启动，不以本地Future中断作为业务取消证据。外人两种控制均实际拒绝。 |
| 实际撤权失败关闭 | 第三个原工作真实审批后原远端开始；通过既有合法角色管理写入口仅撤本轮合成角色原报告生成权限，保留资料提交，真实原 owner 版本+1，原签名自然31秒过去。原审批HTTP实际 PERMISSION_DENIED；当前本人查询旧历史 checkpoint 仍 WAITING_USER_APPROVAL（不是原消费者仍实际执行、也不是终态）。物理原已接受调用 OUTCOME_UNKNOWN、无result，同一精确原关联与owner，provider无成功事件、无新报告；本人仍可读原已完成报告完全相等。未知下游结果不当成已取消、已失败或成功，不重发。现有查询旧 checkpoint 尚不能逐项展示最新原调用账本，必须与实际控制回复及原事实区分。 |
| 物理不增副作用 | 仅五原run及五原远端owner；真实恢复/取消对应原控制事件与持久当前授权绑定，恢复4/取消3个独立原绑定摘要；两真实控制各自场次状态，一启动、两未启动。撤权后资料2、原任务1、原报告1、撤权资料报告任务0、原报告原成功记录1。 |
| 浏览器与凭据 | 复用 [8.3 实际浏览器领票、答题回执、撤销/自然到期与重领](interview-browser-authorization-acceptance.md) 和 [8.4 实际 ReactAgent/Memory/本人 SSE](interview-agent-privacy-acceptance.md)；本轮真实后端五操作及报告，不虚称另一次Studio界面实际浏览器或所有历史凭据均已清理。 |

关键实际标记：`UVPC114_NATIVE_MANAGED_3070_OLD_AUDIT_INDEXES_3060_LEDGER_REPEAT_OK`、`UVPC114_NATIVE_ACTUAL_OFFICIAL_SEND_GET_TWO_ORIGINAL_REMOTE_TASKS_OK`、`UVPC114_NATIVE_REAL_CURRENT_OWNER_REMOTE_RESUBSCRIBE_ORIGINAL_OK`、`UVPC114_NATIVE_REAL_RECONNECTED_ORIGINAL_COMPLETED_RECEIPT_IMMUTABLE_OK`、`UVPC114_NATIVE_REAL_CURRENT_OWNER_REMOTE_CANCEL_ORIGINAL_OK`、`UVPC114_NATIVE_REAL_CANCEL_DID_NOT_START_INTERVIEW_OK`、`UVPC114_NATIVE_REAL_ROLE_REVOKED_AND_ORIGINAL_FRESHNESS_ELAPSED_OK`、`UVPC114_PHYSICAL_REVOKED_ORIGINAL_ACCEPTED_UNKNOWN_AND_NO_SUCCESS_OK`、`UVPC114_PHYSICAL_REVOKED_INFLIGHT_NO_REPORT_ORIGINAL_REPORT_IMMUTABLE_OK`、`UVPC114_NATIVE_FULL_NORMAL_CURRENT_SCOPE_SEND_STREAM_GET_CANCEL_RESUBSCRIBE_REPORT_AND_REVOCATION_OK`。

196/196 相关五服务 Maven 最终定向回归（零失败、错误、跳过），五服务真实运行；受控 SDK 静默、当前原授权失效、旧/错范围拒绝、恢复关联不可变、原取消竞态及未确认不重发均分别纳入回归。非真实外部故障组合仍不能以此推定全量现场通过。此前 R2 的完整正常报告/迁移 evidence 不代替最终 R9。

实际 SHA-256（仅日志摘要，不附原私有正文、凭据或环境路径）：
- R9 `bc4c3a245b70feec0c419d6ed2d221a626fbd5ce0bc621e80a290e63261832b1`；报告观察 `7eb52ec2173057e4bfae5f44666a3bc5b47f22dc61d6083d1a0fcbfbf32ac6cb`；原控制观察 `4834b9bd7e02dddabab99802fa8a2b885719b6d1f10bd2eac15894796d0fd6b3`；最终定向 `d79d6177697142514be0c39e687b123ca57df13a750b9cc0cbcea14d3ef86c9e`。
- 299项受管迁移 `8fe385a20074c8ebd5ee1303fa43003f5420eef6fbc769f25e345a66371b0898`；3070 upgrade `255d99c01650cb5170b69ad03d21353fc98734fa7bff3f7c3432d2a0e546c1bb`；repeat `4906255240887a1b2a12ba9a897cc1cb20095126854ff273782d1fe1d8714fa5`。
- 历次结果保留：R2 exit0（正常报告），`90837a2883cb1d6ac05bdee00704ea095c887c069221dc02319602c8ab628a59`；R3–R8非零：`a9d2a3833278ced27c1a94b2942ec206c56e86a66197bbf57df6939511c9dbcd`、`b816a994245d5a4dee055e49fba7ac96184f5171af4e64b134192e4a5ea5963b`、R5固定拒绝未通过、`7360212cd190716e18987b0372f105dceb351223490c06496fb51a97df03059f`、`e60f6f13d69711776b782d2a3b2947381fdc53a0321583d48c90b83995051150`、`7da4435657e73a5aac142dd930356f19085ca3eefcaafbd9b74dcd88a2e0e8f0`。

复验入口：[隔离 runner](../../../../scripts/verification/run-store-review73-native.sh) 的 `--interview-agent-privacy` 模式，当前封存五服务制品、独占本地依赖及清晰标记的新合成数据；显式 `BK_REVIEW73_ISOLATED_NATIVE=1`、`BK_UVPC84_INTERVIEW_AGENT_NATIVE=1`、`BK_UVPC114_NATIVE=1`、`BK_UVPC114_CONTROL_NATIVE=1`。不开外部渠道、第三方业务或真实模型。

## 完成与保留门禁

11.4 按用户明确收敛的现行范围验收通过，64/65；11.6真实同等安全制品成组回滚仍未勾。官方SDK TaskStore/Queue仍为进程内存；服务重启后原远端不可用按既有拒绝/未找到处理，不从持久 owner 原事实重建 lease 或任务。未运行业务域、其他Studio实际浏览器入口、真实目标密钥与消费者配置、11.1真实异常组合独立部署门禁、KI-202历史凭据处置均不在本轮实际通过结论内。未正式部署，不把旧工作 checkpoint 当实际活跃运行或已办结真源。

后续 [11.6 R4](original-authorization-stop-rollback-acceptance.md) 已独立完成实际成组回滚、原数据保留和用户确认的当前本人授权停止状态投影；旧组历史查询表现仍按本R9记录保留作为兼容事实，不将当前新错误诊断反写历史。
