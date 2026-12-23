# Studio 1.3 运行时核验补充

本候选增加独立隔离模式，不修改产品、角色权限、受管迁移、默认配置、业务路由、原复盘验收断言或任务表。与 [现行范围审计](current-entry-audit.md)的 1.3 一并阅读。以下区分验证模式与实际 R2 结果，不将其他业务域或未部署目标一并标为完成。

- 复用 `run-store-review73-native.sh` 的真实 Gateway/Auth/Agent/Platform、鉴权签名和合成角色，在同一回环另启现有 Listing；仅在本轮新空库落两个有准确 owner 的合成在售房源，通过实际 Listing 来源服务读取，不是生产房源。不开工作流模型、真实外部、MQ 投递、RAG 检索或实际部署。
- 实际 Studio Gateway 一次覆盖工作读、上下文/偏好/运行/命令的跨主体拒绝，候选+比较实际签名来源、确切所有者校验、错摘要拒绝、成果历史权限、原编号重读、退出登录后旧身份失效，以及旧 `publish-plan` 只拒绝无写。实际已有 Marketing/复盘/正式交接的正反授权各沿其既有入口复用，不通过本脚本扩大权限。
- 在 MySQL 核两个本人工件/回执、其他入口零新增、无运行/消息与原挂牌完全不变。仅新模式运行：`BK_REVIEW73_ISOLATED_NATIVE=1 BK_REVIEW73_ARTIFACT_ROOT=<本轮制品目录> bash scripts/verification/run-store-review73-native.sh --studio-entry-identity`。沿用脚本原生 MySQL/Redis 独立二进制环境变量和 JDK17；无需前端、真实模型或 Broker。最后两条 `STUDIO13_NATIVE_*` 与退出码 0 都必须真实观察后再写验收。
- 本验证不代替 4.4 的保留直写一致性、其它域开放、长期目标运行、Studio 模型完成或 5.4 新筛选。若真实来源授权或路由没有通过，不用 503、假响应或临时产品增权认定闭环。


## 2026-12-23 R2 实际结果

精确基线后端 `0b3fff1f21bcd4ac422e383aa4ec47ebd3b51fb2`。复用已有 [营销待办](../../../docs/acceptance/marketing-studio-domain-approvals.md)、[营销 7.6 当前入口](../archive/2026-12-23-consolidate-marketing-promotion-domain/evidence/7.6-current-authorized-entries.md)和[复盘本人确认](../archive/2026-12-23-implement-store-business-review/evidence/7.3-owner-confirmation.md)对各领域的验收；此次不重跑这些业务。

| 当前入口或边界 | 已核结果 |
| --- | --- |
| Studio 身份、可见动作和工作边界 | 真实 Gateway、Auth、Agent、Listing、Platform 五服务和 Redis；294 项 MySQL 8.4.11 受管初始化。纯角色合成账号，真实登录。本人可找回工作，同店非本人、跨店和无门店角色管理员不能以已知编号读或写原私有工作、上下文、偏好、执行、成果和回执；匿名和原登录吊销后的请求失败。复盘只投影已签门店及精确操作，合同/结算入口不在目录。 |
| Studio 所选来源、比较和原回执 | 本人按真实内部 Listing 签名读取两条合成在售来源的确切版本，真实比较、保存成果并读回同键原回执；他人用自己的工作引用同一原房源得 403，错摘要得 409，不能读/修改他人的成果或回执。旧通用发布命令只返回 503，不写计划。 |
| MySQL 实际对账 | 两份私有工作、两笔本人读类命令回执、两份准确工件及版本，未授权写入、运行和消息均为零；实际两条合成挂牌原行全量摘要不变。不为旧动作补写、不创建营销队列。 |

5 类定向测试实际 14/14 无失败/跳过：Studio 事务代理 HTTP 1、能力目录 3、异常映射 1、Listing 签名授权 3、Supervisor 发布 HTTP 边界 6。基线日志 SHA-256：`421546d84c0e075d83623059fc2d5fd9ae0b4332132371becf9864d72a10bbb5`。R1 在测试把 `uiState.uiRevision` 错当顶层字段处失败；R2 仅修正测试断言的字段位置后完整退出 0，未改产品。

- 指标：`STUDIO13_NATIVE_OWNER_SCOPE_SOURCE_EXACTNESS_RETIRED_COMMAND_AND_LOGOUT_OK`、`STUDIO13_NATIVE_TWO_OWNER_READ_RECEIPTS_ZERO_UNAUTHORIZED_WRITES_AND_ORIGINAL_LISTINGS_UNCHANGED_OK`。
- R2 执行 SHA-256：`bcbfd8916d4e23941555a23306baaea73459ad707b414205779fcf3cb866e21e`；签名探针：`d6acc750457ee2fc86c3352b1418dd9037358441778ad51fc146b38c3acb4118`；受管迁移日志：`f69087d498ef4ad48bd9bb32ec4b3df9c65555d37e24235236ac697eb13b9a0d`。MySQL、Redis 正常停止；退出清理对本轮一个 JVM 使用了强制停止，不是业务失败，也不称全部进程优雅停止。
- 不包含正式部署、外部业务、Studio 的模型完成、通用访谈/文件、旧路由复活或 4.4 的全量直写；这里只记录当前 Studio 新公开操作的授权与现有边界。
