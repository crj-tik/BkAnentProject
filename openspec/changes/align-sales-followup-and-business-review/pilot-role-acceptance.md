# 首版试点：账号与审批权限验收

> 2026-12-12 规划修订提示：本文保留原试点建议/实际验收记录；当时的实看时刻围栏、逐笔实收来源及独立参与认证描述不代表本轮新口径。当前目标以 [design.md](design.md)、[tasks.md](tasks.md) 和 LR-451/452/453/454 为准：带看按自然日及月结/历史补录；完成生成佣金由经纪人确认；客户以档案绑定邀请参与；所有报告带统计时间可刷新。新规则未因本文历史通过而验收。


只用于隔离测试环境。仓库能核对路由、权限来源和受限业务入口，但这不是目标环境的账户或配置清单。没有真实测试用户名单和授权环境前，不创建账号、不启用开关。账号名单只收用户名、显示名、租户、门店、经纪业务 ID（适用时）、预期权限及有效期，不收密码。

## 准备顺序

1. 用已有获准的平台管理员进入 `POST /auth/users`。按批准名单填写 `username`、`displayName`、`roleCode`、`tenantCode`，由执行者在环境中安全生成接口要求的初始 `password`，不进仓库、聊天或日志。保存返回的 `userId`，通过 `GET /auth/users` 按用户名核对状态和租户，不把业务 ID 与登录 ID 混用。
2. 核对 `GET /auth/authorization/catalog`、`GET /auth/authorization/roles`。用 `GET/PUT /auth/authorization/users/{userId}/roles` 核对或设定有期限的角色，PUT 整组替换，不能当成加一条。经纪人用 `PUT /auth/authorization/users/{userId}/broker-identity` 绑定实际获准的 `brokerId`，不要以用户 ID 代填。
3. 门店优先用已有组织：`GET /auth/authorization/organizations` 找门店，确认组织 `orgId` 与业务 `storeBusinessId`；若确需配置门店映射，核准后使用 `PUT /auth/authorization/organizations/{orgId}/store-business-id`。经批准以 `POST /auth/authorization/organizations/{orgId}/members` 增加有效主归属。已由有效主组织决定门店时不另设冲突的 `store-identity`。更改后各账号重新登录，核对 Auth 产生的当前身份与业务读写，不能信任页面自己填的店号。
4. 目标网关要启用版本化签名，确认与 Customer/Listing 的验签配置匹配。仓库中的 Listing 路由已覆盖 `/listings/**`，签名受众是 `listing-master-service`。过户回执 GET 不要另加公开白名单或新路由；由 Listing 检查资源及权限，不能用 API 网关 200 代替审批验收。

## 测试账号与必须拒绝项

| 层级 | 合成角色 | 必须允许 | 必须拒绝 |
| --- | --- | --- | --- |
| Customer/Listing | 一店经纪 A | 本人正式/临时买方实看、签约申报、同笔材料提交 | 自批、他人实看/回执、写别人材料 |
| Customer/Listing | 一店经纪 B | 本人同类型动作 | 同店不代表身份相同，仍不得读写 A 的记录 |
| Customer/Listing | 二店经纪 C | 自店本人业务 | 跨店读取 A、变更 A 归属或拿到业务回执 |
| 经营复盘 | 一店经理 | 已接入且获准的一店复盘；目标销售结论另验 | 过户原件、其他店业务、审批、账号管理 |
| Listing | 房源真实性审核员 | 在同一启用公司队列审首次上架和重新上架（`listing.application.review`） | 仅靠本专项不得审核签约或过户 |
| Listing | 签约审核员 | 同公司队列内按独立权限读取、批准、退回和取消未批准登记 | 用一个动作权限代替其他动作，或代审过户 |
| Listing | 过户审核员 | 按启用公司读取待审队列和当前材料，按独立权限确认、退回、办理中终止与回查办结 | 用另一笔批准、旧版材料或过期授权操作；无办结不得返回成功 |

真实性、签约和过户使用独立的测试身份验证权限边界；营销草稿内审、发布确认与这些审核分开。试点经纪人等操作方使用登录账号；买方及业主是客户域档案、无须账号。正式档案必要字段为类型、姓名、手机号，归属从建档经纪人的已签名身份确定。临时买方另核实姓名与电话；正式签约核实双方证件原件。测试只用合成数据，不在聊天或仓库收集证件、手机号或密码。

### 审批联验的真实前置条件

- 新房源真实性队列：两店共用公司审核部，Auth 签名 `COMPANY` 作为组织范围，公司在 `listing.application-review.queue-company-ids` 启用，审核员最少只要真实性动作。提交缺公司时不纳入队列，旧记录不补猜；逐房委派仅是兼容路径。不授签约或过户权限。
- 新签约登记的队列冻结 Auth 签名公司，须配置 `listing.signing-review.queue-company-ids`，当前主位进入 `GET /listings/signing-review/queue`。签约审核权限与范围独立。读取需 `listing.signing.review.read`，批准还需 `listing.signing.review.approve` 与隔离环境的 `listing.signing-review.approval-enabled`。队列路径按同一启用公司与当前负责人绑定；兼容路径仍是 reviewerUserId、listingId 加确切当前归属。退回另需 `listing.signing.return`，只接受当前待审版本，保留主位；补正后新版本重新入队。取消另需 `listing.signing.cancel`，只处理未批准的待审或补正登记，只释放本笔主位。撤权后不返回旧回执，已批准签约不走此取消入口。
- 新过户待审列表：配置 `listing.transfer-review.queue-company-ids`，访问 `GET /listings/transfer-review/queue`。范围使用正式签约冻结的签名公司和当前负责人、业主，必须是同笔签约已批准、主位未失效且有最新待审材料；自审、跨公司、旧版、退回件和已办结件不可见。列表不返回材料正文；专项审核员可点读当前待审材料，但不能凭读权限进行确认、退回或终止。旧记录不回填公司。
- 过户读取需 `listing.transfer.evidence.review.read`；确认、退回、终止分别需要 `listing.transfer.complete`、`listing.transfer.evidence.return`、`listing.transfer.terminate`，且各自开关启用。按公司确认只接受同笔签约当前主位的待审材料，旧材料与摘要不同均拒绝；授权的重试拿原回执，重复请求不新增记录。退回保留签约批准和主位，原经办人补件后新版本入队；重试不作用于新版本。终止只释放未办结原签约的主位，保留材料、批准和终止回执。终止回放必须按当前权限和原终止历史校验，绝不触及新主位。配置前缀为 `listing.transfer-review`；兼容逐单范围比签约多一个确切 `signingId`。兼容范围以 `expectedOwnerUserId` 或旧记录适用的 `expectedLegacyBrokerId` 二选一；批准旧材料或归属改变必须拒绝。回执 GET 不要求确认开关保持开启；未办结为 404，无权为 403。
- **验收边界**：上述新队列不要求 `businessAdmin`。没有可信冻结公司的旧数据仍只能按既有逐笔管理员范围办理；不给专项账号临时授予平台管理员。真实目标环境、原测试交易和前端另验（KI-354）。

撤场时按名单收回临时角色、签约/过户试点范围与开关，复测旧登录与新登录都无法操作已收回权限；保留合成业务回执和验收证据，不删历史记录。

## 可复验的仓库检查

```bash
mvn -pl gateway,auth-service,listing-master-service -am test \
  -Dtest=GatewayAuthorizationFilterTest,PlatformOperationsRoutingConfigurationTest,EffectivePermissionServiceTest,ListingSigningRegistrationTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

这组验证覆盖仓库配置、合成签名、角色权限计算和 Listing 正反例，并不创建真实用户或替代目标网关、Nacos、数据库和 Studio 的验收。
