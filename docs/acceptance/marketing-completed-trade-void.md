# 6.6 成交案例、原交易作废及历史保留：完整隔离验收

2026-12-23（北京时间），R3 实跑 Gateway/Auth、Listing、Customer、Marketing、Notification、Agent、Memory 八个应用服务，MySQL 8.4.11、Redis 和从空主题开始的独立 RocketMQ。286 项受管迁移通过；运行命令实际退出 0，暖冷两次 MySQL、Redis 均干净停机。只用隔离合成数据和真实业务入口，未部署，无真实外部平台访问、发帖、通知或下架。

| 原验收点 | 真实结果 |
| --- | --- |
| 完结出处、去识别与素材权限 | 真实签约和独立过户办结后形成原成交；营销原作者对确切稿版、双图顺序和冻结带标 PNG 做去识别确认。真实独立终审核正文及两图逐项许可，具名原部门本人完成真实站内展示；旁人、原作者代替部门办理及独审代办均拒。原始买卖身份核验仍在成交域，营销没有新增双方同意或获取原件。 |
| 管理员发起、异人独审 | 仅已明确获作废发起权限的管理员可发起，发起不改变原业务；独立有权审核员按同一原公司、原成交、原提案、确切摘要确认。错案、错摘要、无权人或本人代独审不生效；原发起与确认请求只回各自的原回执。原成交、签约主位、审批、原经办及原完成时点不被改写。 |
| 阻新而不追改已发生 | 实际确认作废后，原来源的新案例保存、已有未送审稿的新送审、已终审但未送出的首次 MQ、首次站内展示均拒。原双图真实站内展现在独立许可仍有效时保持可读，给原部门仍具名有权的原发布人独立送达一条去敏站内通知，原作者与旁人都没有这条通知。旧展示和真实原入队凭证分别保存；MQ ACK 仅是入队。 |
| 与独立失权分开 | 原独立审核员随后实际撤回第一图的确切许可：只有第一 PNG 无法读取，正文和第二图保留；作废消息仍是原一条，原审批、展示及入队历史不变。不是通过作废伪造失权或自动撤下展示。 |
| 冷启与物理对账 | 真实 Gateway 冷查原作废回执、旧站内图及通知；暖冷物理证据一致：一条原成交、一发起一确认、一笔真实展示、一条原发布人站内通知、一个原 Broker ACK，未展示的第二份确切终审没有投递或展示行，不重复发消息、无外部发布/账号。 |
| 工作台 | 既有工作台按标准终审 UUID 精确输入，从原站内展示接口读状态/确认/取 PNG，复用原通知列表，不自动发现或导入成交编号。前端只提交一个测试文件，已回读 `31a7e2a9fa47b55acaa10cef101b1307a1ff001e`、树 `0d9554324fe7aca6727912ea96e36dbff70d998b`，零产品代码变动；完整构建和三个受控 Chromium 回归通过；受控浏览器不是连接真实 Gateway 的网页实跑，后端真实 Gateway 的同一协议由 R3 验证。 |

新增的 2930 只登记受签发起/确认权限，不向生产角色默认授予；2940 关联确切原终审、真实站内展示和站内通知回执，不补写旧记录，不从历史 MQ 推定已经展示。新增作废写口及成交站内展示默认关闭。首次 MQ 占用及发送前均独立核确切 Listing 原成交状态；缺证或服务不可用不放行。源端检查与 Broker 发送**不是同一事务**，不声称跨域原子或线性一致；作废前已开始的原请求可能带来迟到的原回执，按原键保留、不得补发，也不是外发。

离线共 250 项通过、5 项原有条件跳过（Common 34、Listing 84、Notification 10、Marketing 122）。R1 因隔离启动分支漏传 Customer 到 Auth 的既有直连，在业务前退出 1；R2 真实展示、作废及阻新已发生，但隔离 Auth 权限 RPC 编码与已导出服务不匹配，通知验收退出 1；R3 按真实相同合同修正原生检查配置后，整链退出 0。

从 [原原生单栈入口](../../scripts/verification/run-packaged-listing-source-rehearsal.sh) 运行 `--source-only`，在既有具名原部门/内部双图合成单栈开关上附加 `BK_COMPLETED_TRADE_VOID_NATIVE=1`，使用隔离空主题和 [6.6 专用验收](../../scripts/verification/packaged-completed-trade-void-probe.py)。完整标记：

- `TRADE_VOID_NATIVE_REAL_DEIDENTIFIED_GROUP_DISPLAY_AND_EXISTING_RIGHTS_OK`
- `TRADE_VOID_NATIVE_REAL_ADMIN_REQUEST_ONLY_AND_DISTINCT_REVIEWER_ACTUAL_CONFIRM_OK`
- `TRADE_VOID_NATIVE_BLOCKS_FRESH_SOURCE_AND_QUEUE_BUT_EXACT_PNG_AND_ONLY_PUBLISHER_NOTICE_OK`
- `TRADE_VOID_NATIVE_INDEPENDENT_RIGHT_REVOKE_ONLY_REMOVES_EXACT_FIRST_PNG_OK`
- `TRADE_VOID_NATIVE_EXACT_ONE_ORIGINAL_BROKER_ACK_NO_RESEND_OK`（暖冷各观察一次同一条物理消息）
- `TRADE_VOID_NATIVE_COLD_ORIGINAL_CONFIRMATION_RECEIPTS_NOTICE_AND_AUTHORIZED_PNG_OK`
- `TRADE_VOID_NATIVE_COLD_PHYSICAL_PARITY_ONE_SITE_NOTICE_ONE_BROKER_ACK_NO_EXTERNAL_OK`

原组序重放/反序拒绝标记 `HR_MQ_ORIGINAL_ORDER_GROUP_REAL_HTTP_REPLAY_AND_REORDER_DENIED_OK` 同轮通过。R3 `result.log` SHA-256 为 `26c85c36e72e4491463e29596bb0f8362c43a475112478e37eda77e45d66c3f0`，`launcher.log` SHA-256 为 `c3fb6ad3df34313dc92a3f95f3887382310dfbf8e5168cc3f1863e2951e2dc1f`。目标环境及新契约正式切换/回退仍分别归 5.2、6.9。
