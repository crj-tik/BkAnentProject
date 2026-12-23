# Studio 4.1：真实审批、原版参数与原回执隔离验收

基线 `5d8f265ecd28b7f40e429c8bd866e0178e72a22e`。仅覆盖用户已确认保留的内部业务入口，不新增角色、委托、路由、泛执行或外部平台，不部署。

1. **工作台实际入口**：经真实 Gateway/Auth，以本人从 `/agent/studio/v1/works/{workId}/runs` 进入原 Supervisor 工作流，等待现有 tool gate；同一 NEW 请求只回原运行。真实 Auth 执行绑定使用同一入站 actor/会话和原命令，经现行治理、归属与限流。浏览器既有审批 API 不换；不宣称本轮实跑浏览器。
2. **审批版本与实际写**：先审批原有权真实营销收据读取，再审批同一 Studio 工作里的现有 MCP 独立纯文案保存。模型只用专用回环合成选择；两种工具均是真实注册实现和现行权限。首笔可省版本但由服务端原待办解析；显式错版、错误会话、变更确认参数、旧审批冒充新待办均被拒。两笔原回执不能互借，冷后仍读原值。另一个本来具备授权的待办在 Auth 真撤权后实际工具未运行。无自动批准，保存纯文案仍只是 DRAFT，不是发布或送审。
3. **物理证据**：MySQL 比对三份实际 claim 的原版、subject/decision摘要及原收据；检查实际工具参数存储和 SHA、两完成/一拒绝，业务只新增一份合成纯文案，无素材、无撤权稿。另验证旧表形状→3030→原 SQL 重复无改历史；受管 full fresh 登记。以已封签 **5d8f265** 原 Agent JAR 获取本人原流程和工作列表，关闭旧 Agent 异步启动且只读，不调用旧回调，核同一 MySQL 原摘要不变。尚未完成的旧真实待办如果从没有决定/claim，仍可本人按真正 pending 原版提交；已有无绑定的旧行依旧可查询历史，不在新制品下自动恢复副作用。
4. **已有真实域合同**：复用[营销 V2 原稿审批和原申请](../../../docs/acceptance/marketing-publication-application-v2.md)、[原部门入队](../../../docs/acceptance/marketing-accepted-publication-queue-v2.md)、[复盘原版本/参数](../archive/2026-12-23-implement-store-business-review/evidence/7.3-owner-confirmation.md)与[保留直达写保护](direct-write-acceptance.md)，不拿它们替本轮通用工作任务绑定，也不把真实内部 MQ 当作外发。V2 旧回执和物理 Broker 子路径同轮原验收逻辑保持。

复验以既有 Promotion 7.6 原生旗组和其同一合成角色为基，增加 `BK_STUDIO41_APPROVAL_BINDING_NATIVE=1`、`BK_STUDIO41_OLD_AGENT_JAR=<exact 5d8f265 JAR>`、`BK_STUDIO41_OLD_AGENT_SHA=<SHA-256>`，使用 `--source-only`。当前 Agent 使用新包，原栈其余应用制品不变（Promotion 原栈实际七个应用服务加 MySQL、Redis、RocketMQ）。新增 `STUDIO41_NATIVE_*` 与既有 V2 warm/cold 对账都真实成功且退出码 0 后才记录结果。不能用返回假成功、缺原回执或旧无绑定行补写替代验证。

## R2 实际结果（2026-12-23）

R1 在 Studio 工作创建处返回 `503 STUDIO_DEPENDENCY_UNAVAILABLE`：隔离 Auth 没有声明既有 principal RPC 使用的序列化格式，请求在解码处停止。只在本验收开关下复用 1.3 已验证的同一编解码配置，不绕鉴权、不改产品默认。R2 **实际退出 0**：七个应用服务经真实 Gateway/Auth、MySQL、Redis 和专用 RocketMQ 验证；本地合成模型只选择已注册的真实工具，不代表外部模型或完整浏览器验收。

| 测量点 | 实际结果 |
| --- | --- |
| 受管迁移 | fresh 清单全部 **295** 项通过。3030 只增两个可空摘要字段；同一隔离 MySQL 中另用旧建表形状与合成旧行验证首次升级及原 SQL 重复应用，历史字段摘要不变，既有行的新栏位仍为空；没有推断或回填旧决定。 |
| 审批与权限 | 本人通过现行 Studio 工作入口提交、同键命中原运行。真实第一次审核后执行原收据读取，第二次审核后实际保存一份无图纯文案。省略版本只接受服务端原待办版本；改版本、改决定反馈、错误会话拒绝，第一笔回放在第二笔待决时仍返回第一笔结果。对另一个原本有权的待办撤去当前许可，工具真实未执行；冷启动后同键返回原结果，不恢复写权限。 |
| 数据库对账 | 暖/冷均有三笔不同原审批的版本和 subject/decision 摘要，真实工具调用均满足 `SHA2(arguments_json, 256) = arguments_hash`，两执行完成、一拒绝。唯一新增纯文案是 DRAFT，撤权文案为零；没有送审或发布。 |
| 旧包兼容 | 同一隔离已迁库替换为封签的 `5d8f265` Agent，只经原身份 GET 查看本人工作和原流程，测试原 claim / invocation 摘要逐项相等。未回调、未写业务、未验证旧制品继续审批或新旧版本并跑的生产滚动部署。 |
| 已独立保留的业务合同 | 同轮既有 V2 审签、原部门、原键和冷回执仍通过：真实 Broker 前后均为原三条，无 NOT_SENT 物理消息、无重复；ACK 只代表已入队。只读成果、外部发布及退役旧通用发布命令不属于此项动作验收。 |

定向 Maven **73 通过 / 1 条件跳过**，无失败或错误；全 Agent reactor **950 通过 / 16 条件跳过**，无失败或错误。两批测试有重叠，不累加。

| 证据或制品 | SHA-256 |
| --- | --- |
| R2 完整运行日志 | `a8bc5121de7ddf0708370ebb272db5832e360ea6543ed179da2b8f5e4cd1c532` |
| R2 结构化结果 | `e6f9b0230612b91bca7003d89d72b80bd4a86db4d309978b01083715f1b001a1` |
| 295 项迁移日志 | `480bbd9d9887ce0922e3481cc037f62a3abdbfdef6f2f24ec34f30816583092d` |
| 定向 Maven 日志 | `1040c6690cf3aa228a0c7583d90c951dafc74ba631bcfb5a2412782e32eec817` |
| 全 Agent reactor 日志 | `05a01173d38401c222d0c781641da786ce354cf0dad66ddc1aa744e30657359a` |
| 本轮 Agent JAR | `18dd4b38c6ab47a2b881a04418d5b2f624a70dc77e03c39ef25332de972175a6` |
| 老版本只读 Agent JAR | `042a0ab835e4e94d6c40ea61857106af5439b42169baadac0807351920a9c11d` |

主要标记：`STUDIO41_NATIVE_FRESH_MANAGED_AND_LEGACY_TABLE_UPGRADE_REPEAT_WITHOUT_BACKFILL_OK`、`STUDIO41_NATIVE_STUDIO_REAL_WORK_ORIGINAL_APPROVAL_VERSION_AND_EXACT_RECEIPTS_OK`、暖冷分别的撤权未执行与物理摘要标记、`STUDIO41_NATIVE_OLD_AGENT_BINARY_REAL_AUTHORIZED_GET_AND_ALL_APPROVAL_FACTS_UNCHANGED_OK`，以及现行 `PUBLICATION_V2_QUEUE_NATIVE_COLD_MYSQL_EXACT_AND_BROKER_NO_DUPLICATE_OK`。本证据只关闭 4.1；不改变 4.3 历史退役状态或 5.x 未验项。
