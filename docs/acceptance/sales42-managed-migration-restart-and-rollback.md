# 销售专项 4.2：受管迁移、冷重启、同等语义回退与审批围栏

## 基线与范围

- 后端远端父提交 `0324a9df3050cee382f06663d251ee051af76c08`，精确树 `5ef76283fa04f2ac021bf33b782584d95fe2c860`；前端 `14cd246c36b93bb8f31483f45ff6e592eb2222c0`，精确树 `4cd907c50dd69383ce99ba4b9ebda6400eecedb8`。只使用合成数据和已授权的独立开发验证，不修改其他任务工作树、实例、数据，不真实部署。
- 按用户既定分层验收，Dot 原生 MySQL 测试已经取消（原 netlink 权限限制，无需重复尝试）；真实目标 MySQL、RocketMQ、Gateway、组织及独立密钥仍是上线门禁。外部接口用显式隔离模拟，不开发财务、短信等外部业务。不得恢复旧授权路径、删除历史数据、反向执行 DDL 或将撤销/作废事实当作删除。
- 本轮仅验证迁移控制、应用恢复及实际授权边界；4.3 的 LR-451/452/453/454 全契约矩阵和完整正式迁移验证另行执行。

## 一、受管迁移证据

本轮精确基线本地：
- `python3 scripts/deploy/test_init_manifest.py`：386/386 迁移目标、原文件及检查 SHA-256 逐项核验；`run-init-manifest.sh --mode fresh --dry-run` 与 `--mode upgrade --dry-run` 均成功，后者 383 条适用记录（不代表实际执行）。
- `test_retired_migration_runner.py` 原受管控制流 4/4：prepared 后中断可继续、校验变化拒绝、退役库复建拒绝。新增明确模拟的 `scripts/deploy/test_sales42_managed_runner.py` 使用实际 runner、原 3760 迁移和 postcheck，在独立临时目录由合成 Docker/MySQL 响应观察检查失败不写台账、同一迁移重试成功、同 SHA 重跑跳过、不一致拒绝；没有连接任何数据库，标志 `SALES42_MANAGED_RUNNER_FAILED_CHECK_NO_RECEIPT_RETRY_SKIP_CHANGED_HASH_FAIL_CLOSED_OK`。
- 合成 H2 实际 Auth SQL 迁移及管理入口 11/11：显式业务角色、历史带看、佣金、费率、退款、经营复盘行动、销售月报及直属上级治理；Maven 日志 SHA-256 `f76b8b17ea64e8da5950d5c847ef20c41900a76098b3660a6c4631c9b7915e7a`。费率、退款、经营域配置、120 权限以及正式卖方访谈默认关闭等 5 个静态配置验证均通过。

本轮**单独读取真实远端已授权正常分支 CI**，不启动额外候选或连接业务库：
- [Isolated MySQL Initialization #52437344814](https://github.com/crj-tik/BkAnentProject/actions/runs/52437344814) 是上一生产提交 `ac25573b2859e0125aed2410d7bcccdff1f4fa05` 实际完成的历史运行。Git 差异为空证实该提交至本轮父的 SQL、MySQL 初始化文件、受管 runner/check 脚本、CI 文件、Marketing 包化切回脚本/生产输入均未改；本轮不冒称在 Dot 再跑了该 CI。
- `mysql-init` [162211604605](https://github.com/crj-tik/BkAnentProject/actions/runs/52437344814/job/162211604605)：日志明确核实 386 条 MySQL 迁移和同卷重启台账，并验证原临客实看/归档、反馈版本、实看生命周期及历史计数、原材料与作废事实和预约回执。
- `mysql-upgrade` [162211604240](https://github.com/crj-tik/BkAnentProject/actions/runs/52437344814/job/162211604240)：从 `21c57086e1ad7dca02f6a3786604b886fbbc5274` 实际增量升级 295 条，准确历史读回、MySQL 重启后 386 台账完整；原主位/历史签约退回补正/过户审批退回终止的独立事实、受限原件/历史带看及原回执验证成功。实际 Marketing 包化候选→基线→候选健康、读范围以及精确历史台账保留；不据此推断所有旧制品都能安全读写新业务。
- `mq-packaged-cutover` [162211604479](https://github.com/crj-tik/BkAnentProject/actions/runs/52437344814/job/162211604479)：`PACKAGED_MQ_RECEIPTS_ROLLBACK_OK`。包化受控回执互操作，不代表真实 RocketMQ Broker 冷重启或生产部署。

所有 CI 证据均按精确输入及运行层分列；不是对目标环境真实迁移、所有旧 SQL 数据兼容、实际 Broker 冷启的替代证明。

## 二、应用冷重启与历史恢复

`scripts/verification/run-sales42-cold-restart-acceptance.sh` 本轮首次实际执行退出 0。9 reactor BUILD SUCCESS，真实基础 Auth 18/18、Listing 1/1、Platform 5/5（24/24，非新增组合数量）。终版冷启动测试实际日志 SHA-256 `ed42e608c4af490ffe53f114d175d9c2f79c7c9961f79ef4e5846ec019c4aca1`。真实两个独立 Java 进程 PID 195→345，原三份 Auth/Listing/Platform H2 .mv.db 文件非空，第二进程 `IFEXISTS=TRUE` 只重打开原库，不重新创建/补种。在真实业务组件及签名 HTTP/原生 Dubbo 调用边界上验证，不等于整套目标 Spring 集群滚动重启。

1. 第一进程走实际签约、独立过户办结、两侧确认，原月贡献6000；正式作废后原月已确认金额保留6000。真实未获批退款登记被拒，外部核实调用0，正常经理批准后原经纪合法登记使用明确模拟外部核实自动实际退款1000。实际 Listing 生产 Outbox 发送消息时模拟 ACK 丢失，源保持 RETRY_PENDING；真实 Platform 已收件但故意停调度，持久 PENDING；原报表尚未错误刷新。实际撤回卖方本人报告权，用户访问被拒。第一进程退出并保持文件。
2. 第二进程重新认证并读取原签约、完成、正式作废、原双方佣金、实际退款 ID 原值及历史报告，撤回权限仍然有效；原退款同键重放获得原确认回执、没有再次调用外部核实且没有第二条退款。原侧佣金原月 gross 3000、退款1000、net 2000；原完结事实未被删除。
3. 后台真实收件处理恢复，不通过新的用户 GET 才计算；原 November 公司毛佣金6000、退款1000、净5000，卖方2000；买方和 December 退款月不变。实际 Outbox 原失败消息重试与原消息 ID、签名字节完全一致、SENT 获证，已处理事件和报告版本均未再次增加。原作废及原已发布 report 历史保持；实际授权恢复后可依法回读原卖方版本，不修改历史。
4. 五个实际标志：`SALES42_COLD_PREPARE_COMMITTED_ACTUAL_REFUND_ACK_LOST_PLATFORM_PENDING_OK`、`SALES42_COLD_FIRST_PROCESS_EXIT_READY`、`SALES42_COLD_REOPEN_REAL_DB_HISTORY_AUTH_REVOKED_RECEIPT_NO_REPEAT_OK`、`SALES42_COLD_PENDING_WORKER_OUTBOX_RETRY_EXACT_BYTES_ORIGINAL_MONTH_NO_DUPLICATE_OK`、`SALES42_COLD_SECOND_PROCESS_RECOVERY_OK`。受控运输真实调用生产 dispatcher/consumer，本轮没有实际 RocketMQ Broker，也没有接外部实际付款系统。


## 三、安全的同等语义应用回退

- 原真实 CI 的实际两制品切回证据见第一节。为避免把旧的未验证制品重新放进业务写流量，本轮对同一当前精确 Marketing 制品做单独安全模式冷切换，不降级权限模型、不删表、不改已发生事实。
- `PackagedMarketingRollbackTest#exactCurrentArtifactRestartsUnderSelectOnlyPrincipalWithoutRevertingAuthorization`：当前包 SHA-256 `8483b7c9c02c20b98c5cfe031dcc2adcb807fe4b5011879cf9f97b9aa0ef137a`，三个真实独立 Boot 子进程依次以最小试验写入账号、数据库实际仅 SELECT 账号、原最小写入账号启动。各阶段实际健康、原签名授权启用、缺角色或缺签名拒绝；零行 UPDATE 的数据库权限依次允许/拒绝/允许（不改变业务事实）；全部外发和 MQ 投递适配器关闭；原稿版本以及原三类历史/入队/未知回执快照逐项一致。真实段日志 SHA-256 `33e29f66bd7295e609cc1926d90cef5c1af5025f5dbcbbf860ec86ae30e965b2`，7 reactor 成功，新专项 1/1 通过、旧制品用例本地因未提供包而条件跳过 1（原 CI 另有真实证据），0 失败/错误。标志 `PACKAGED_CURRENT_SEMANTIC_READONLY_RESTART_OK`。原包化历史验证行为保留；本轮没有真实目标集群切流、真实 Broker 或旧 Listing/Agent 制品写入兼容性结论。
- 线上遇到故障：首先停写并排空相关入口/内部调用/消费者；逐实例验证拒新写，获权历史仍可读；未经证实保持同语义的旧制品绝不加入流量。再用确切当前兼容制品恢复，经当前真实授权和精确原业务版本逐项开放，不回滚数据库、迁移台账或业务事实。若目标不能证明同等语义，保留安全只读并向前修复。该规则不授权实施真实部署。


## 四、当前批准围栏及一次确认正例

本轮实际 Java 签名 HTTP/H2 原业务入口及 Agent 回调定向 **31/31**，0 失败、错误、跳过。原 Agent 4/4 首轮结束；首轮 Listing 新测试局部变量重名在 testCompile 停止，修正测试变量（不改生产）后仅未执行的 Listing/Customer/Interview 27/27 终轮通过，9 reactor BUILD SUCCESS。原 Agent 与其他已验源码不变，因此不重复运行或混计旧记录。逐类 XML 核对清单 SHA-256 `fc52036c361c7922afc2602a649266f5c0c3e554089ba6e3097f8729ce238458`；Agent 首轮日志 `55cc82f1f09ed3bbe2bbf523b75b844eb05fbdb5d31a9d7d91cfb3bcc6f58a61`，终轮 `a8fd23c1de2179242c9a82e4fa10e9b9c896834ec620a5a9be3aad84c373810c`。

| 实际入口（类及本轮用例） | 不得绕过 | 只需现行真实确认 |
| --- | --- | --- |
| Agent 回调/执行 `AgentControllerQueryTest` 1、`SupervisorToolLoopGraphTest` 3 | 未获权、非本人工作、取消、拒绝、改变原参数及反复回调不能执行原工具 | 同一获权用户确认实际工具参数后仅执行一次，拒绝不继续；不把对话生成文字当业务审批 |
| 正式签约/过户 `ListingSigningRegistrationTest` 9、直接状态 `ListingStatusApprovalGuardHttpTest` 1、`ListingInternalBusinessTest` 3 | 直接 SOLD、错角色/公司、参与经纪自审、旧材料版、仅提交材料、默认关闭开关和迟到请求均不得替代独立审核；保留主位和当前批准/退回/终止历史 | 一个当前版本的独立获权签约审核员可精确批准签约（不是过户完成）；新过户材料由一名独立获权过户审核员确认一次即真实办结、同键历史回读，不再另加审批 |
| 候补 `ListingSigningWaitlistStateTest` 1 | 未递补、非本人、无权、资格失联、第二新键拒绝 | 真实 Listing 签名 HTTP 和生产双源短证验签客户端（外部 Auth/Customer 合成、签名与主体受控）读取持久原队，队首本人一次确认、同键返回原回执，不新建正式合同或代替签约审核，72 小时未延展；标志 `SALES42_WAITLIST_SIGNED_CURRENT_OWNER_SINGLE_CONFIRMATION_NOT_CONTRACT_APPROVAL_OK` |
| 同月实看 `CustomerActualViewingTest` 3、历史 `ViewingHistoryReviewSignedHttpTest` 1 | 无咨询/错误来源、他人档案、无专权、重复反馈、旧材料或异常历史计数拒绝；历史待审不计 | 实际普通当月实看由当前获权经纪人一次确切登记即可计数，不需要管理员审批；历史补录须经理审批 |
| 佣金/费用/退款 `ListingCommissionRatePlanHttpTest` 3、`ListingCommissionHttpTest` 1、`ListingCommissionRefundHttpTest` 2、`ListingMcpToolsTest` 1 | 旧版/漂移审批、未获批费率、他侧和错误来源、未正式作废、未获批或不可用核实、旧 MCP 冒充正式登记均拒绝 | 从未调整的150基点默认免额外费用批准；当前对应侧一次佣金确认，已获批退款由独立合法模拟核实自动确认、不造第二人工确认 |
| 正式卖方访谈 `OwnerTradeInterviewHttpTest` 2 | 无可信完成/档案、错范围或源已变不能新开场 | 实际有权发起确切卖方场次；同键只回原场而非新增案件 |

销售完成后的正式作废仍须获权发起人和**另一名有独立权限的审核员**确认；这不是一次授权即可作废的正例，不改变既有两人机制及历史。历史资料与恢复后的交易/佣金/报告继续按当前权限精确查回。


## 五、前端和目标环境门禁

前端精确源码未改，本轮本地真实 Vue/Chromium 受控 API 17/17（15 个定向脚本、2 个实际静态预览服务先停止并验证 HTTP 不可达、同一端口新 PID 恢复的冷恢复脚本），52 页、7 次页面重载，0 失败。原精确 1943 模块产物 89 文件冷恢复前后 SHA 一致；本次包括：签约/过户首次点击、重复点击不再批准；原首次响应丢失、冷恢复、原键与原 body 读回，正文/版本变化拒绝，旧回执不得当作当前状态；历史、失权、封存、原交易双人作废、费率精确版本、退款模拟接口自动确认和原月报告、访谈受限及授权过期等。该浏览器验证是真实页面和受控 API，不是目标 Gateway，不代替后端持久化、真实目标数据库或整个集群重启。

上线前另需以实际获准目标组织、角色、独立签名密钥和原数据库克隆，执行完整受管迁移及回执对账、真实目标 MQ 失联重发、实际 Gateway 专项账号、逐应用实例停写/重启/同语义切换和原历史回读。未通过不开放相关写入和外部投递；未核实的旧事实不充作新事实，不把合成测试或旧版本证据当作现场部署。KI-273/403/404/405/416 等目标与独立跨域门禁保留。此轮只完成 4.2 开发层，不勾 4.3、不归档或宣称上线完成。

## 六、最终合并校验

三个独立专项的 12 个测试文件逐字节与各自已验证候选一致；没有生产文件修改。合并后执行 Auth/Listing/Platform/Marketing 及依赖的离线 `test-compile`，10 reactor BUILD SUCCESS，日志 SHA-256 `7454020c1fbda893b02087ffdc8dffef1e8ef999a37850f6b24e398b74d98bc6`；冷重启脚本 bash 语法及增量空白检查通过。各专题用例和前端受控场景按不同层分列，不把基础回归相加当作全仓新的测试总量。当前真实目标环境尚未部署。
