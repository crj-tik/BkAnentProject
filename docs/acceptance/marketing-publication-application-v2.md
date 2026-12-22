# 6.3 发布申请原子核验首版隔离验收

2026-12-22，独立候选功能验收通过。由本人从现有 Supervisor 稿件命令 `APPLY_PUBLICATION` 提交已审稿的确切版本和站内目标；有权原部门人员以自己的签名确认这个目标，不代作者、不取得稿件权限，也不要求外部账号。`XIAOHONGSHU` 在此只用于按已确认渠道比对许可；**受理不等于已入队、已展示或已外发**。

| 验收点 | 实测与边界 |
| --- | --- |
| 正文来源与授权独立 | Agent 的签名回归验证本人、同会话及确切生成产物后才随明确保存记录来源；拒绝客户端直接提交内部凭据，不附加会话正文。原生同链分别用实际本人原稿和另一位实际作者的已审正文，验证原作者本人按确切作品及正文签发许可；改字、已知他人原件冒充本人手写、缺可信原证均不受理。房源资料与正文权属分开，复核原批准和当前确切挂牌来源。 |
| 全量原子受理 | 真网关的两个合成经纪人先由真实 Auth 调为同一原店。两张确切 v2 编辑图经实际 Media 签名证据、真实选图及完整审核进入一份稿。锁定全部许可后取服务端时间，原子保存同一申请的申请人、原稿/素材版本与摘要、业务来源、确认渠道和站内目标、核验时间及授权证据；没有部分受理。临期且仍有效只提示，测试精确覆盖 72 小时边界；原生按真实时钟验证已到期和撤回均拦截新申请。 |
| 可编辑退回与冷启 | 到期、撤回或来源/确切正文不足，整单回可编辑新稿；原审核与原素材引用不改，不静默删项。同一稿经实际重新获权、重新审核、新请求可受理；本人也可明确清空全部图片后重审再申请。12 个原键暖冷回读结果一致，MySQL 实核 **6 受理、6 退回、0 未决**，对比完整回执、正文来源和历史审核；无新发布计划、无投递记录。 |

使用[受管单栈](../../scripts/verification/run-packaged-listing-source-rehearsal.sh)的 `BK_PUBLICATION_APPLICATION_V2_NATIVE=1`，通过真实 Gateway/Auth/Agent/Marketing/Listing/Customer/Memory（七进程）、MySQL 8.4.11 与 Redis 验证。280 个受管迁移通过，默认关闭实测，正式暖／冷回读通过；退出码 0，两次 MySQL 正常关闭。定向合批 111 项通过，2 项原生条件测试跳过（独立原生步骤另实跑）。

- 已验证独立业务树：`74f74abcb384386fbe0df9256c7672ae25db5bb3`。
- 原生启动日志 SHA-256：`d9a16338bef1ea76e3a38cc3b9633db528b7d36dfa6d2641cc528f945fefb1d7`。
- 原生结果日志 SHA-256：`b16ceaa3f6075115d7e7b95737c53ba94701e86973f9d81bd1baa205a7a1f8ed`。
- 关键标记：`PUBLICATION_APPLICATION_V2_NATIVE_TWO_REAL_IMAGES_EXPIRY_REGRANT_AND_EXPLICIT_CLEAR_OK`、`PUBLICATION_APPLICATION_V2_NATIVE_DISTINCT_BODY_GRANT_AND_KNOWN_OTHER_BODY_NOT_OWN_OK`、`PUBLICATION_APPLICATION_V2_NATIVE_COLD_EXACT_RECEIPTS_AND_ZERO_DELIVERY_OK`。

新能力默认关闭。当前验收基于已验证、尚待远端按顺序发布的独立 4.7／6.2 候选；未推送、未部署，未借用旧图版许可或为旧记录补造权属。6.4 后续投递、6.5 真实站内展示撤回、外部渠道及目标环境启用另行处理。
