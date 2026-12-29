# 最小实施边界与上线门禁（2026-12-29）

## 1.1 核对结论

- 原正式复盘只认本域已独立授权发布的 STORE 月报，其事实来源字段为 platform-sales-report。现行 `FormalReviewSource` 及 `ReviewApplicationService.create/refresh` 不改；新的来源核验不是原建案的强制依赖，也不引入第二种可写业务真源。
- 原销售 `SalesReportScopeReceipt.requireOriginal` 只允许已经登记的报表/排名 HTTP；`ListingSalesFactsRpcService.read` 在现行发布开关开启时会登记刷新投影；`refreshRegistered` 用后台专用版本引用，不代表现登录人。二者原入口均保留、不借用。利用 Listing 现有同一个只读事务 snapshot/query，绑定真实原冻结公司/组织门店/业务门店及北京自然月。共享的本期贡献摘要算法从原 SalesReportCalculator 原样提取，仍只依当前规则2；不调整销售指标、归期、事件、取消/作废或历史。
- 受限事实类型为签约、过户完成、已确认佣金及已确认退款；不是交易、客户/访谈明细。旧房源维护价格/状态记录缺事件当时可信原店，不猜当前门店、不回填；真正逐套实看归 Customer，Listing 预约不得代替。真实带看、房源维护、访谈及外部服务另按确认范围处理，本专项不接。

## 2.1 与2.2：只读原源核验及复查

新增明确 GET /platform-operations/reviews/listing-source/v1：month, reportId, reportVersion, reportDigest 必须精确匹配当前已授权本店月报；完整提供 sourceRef/sourceVersion/sourceDigest 才是复查，不能夹带其他参数/店/事实类型或正文。相同原请求和用户必须同时拥有现行业务 business.sales.report.read.store 和独立 business.review.read.store；仅前者为本次目标操作，后者是原复盘读前置。Auth 真实纯角色、当前唯一主门店与权限版本核对签入、目标、查询、一次性证明和短有效期。禁止旧报表签名、后台投影或任意 Agent 代签。Listing 本地核独立 Auth 及专用 Platform 公钥，投影只回签真实来源摘要/确切月界、固定事实类型、范围、版本、覆盖；回包签本次实际入场及目标 proof。Platform 独立验证 Listing 公钥及新签，并在真实回源之后重新经 Auth 核当前权限/归属。

sourceRef 是原公司+原组织/业务门店+北京月+用途的稳定标识；sourceVersion 是原 Listing raw sourceWatermark，sourceDigest 是原规则2本期贡献摘要，不能互相替代。sourceContractVersion 与 salesFactsVersion/reportRuleVersion 分别表达实际协议和原报表规则，不伪造原事实递增编号。实际复查时前次源三项或当前已发布报告版本变化均409；CURRENT 为完整且事实非空，EMPTY 为成功且无匹配、覆盖无缺口，UNKNOWN 明确覆盖缺口且 matchedFactCount/reportMatches 为 null，不将未知或失败作零。403 / 401 / 409 / 503 不返回正文，不回退夹具、不登记/刷新/创建事项；原正式月报和复盘历史保留。新入口没有任何写操作，不能由核验结果代替原建案授权。实际目标传输只含摘要和覆盖，逐笔交易/客户/地址/金额/经纪人/材料/用户凭据均不返回。

## 3.1：门禁与复现

隔离 H2 真实签入、真实 Auth 授权、实际 Listing 事实与原 Platform 业务账及 HTTP；真实 fastjson2ctor 构造器序列化，进程内传输。非实际生产数据/目标 MySQL/目标 Dubbo 注册；不尝试已取消的 native MySQL EPERM。合成退款核实沿前次用户授权的隔离外部接口模拟，不表示真实资金流。脚本 scripts/verification/run-review-listing-source-composed.sh，实际验收见 ../../../../docs/acceptance/store-review-listing-source.md（归档后相对路径）。

三个独立开关默认 false：auth.authorization.review-listing-source-enabled、listing.review-source.enabled、platform-operations.review.listing-source.enabled。Auth 配可信新专用 Platform key（技术操作 CHECK_REVIEW_LISTING_SOURCE_SCOPE、用途权限仅现有 business.sales.report.read.store、受众 platform-operations-service），不新增业务权限/角色。Listing 配 listing.review-source.platform-key-id/platform-public-key 及现行 service.identity 自有签名；Platform 配 platform-operations.review.listing-source.platform-key-id/platform-private-key-file、listing-key-id/listing-public-key；均依原 Auth 验签根；Auth、Platform、Listing 三方服务签名独立，配置重用任一对端签名私钥即拒绝，且不继承旧销售/工作委托权限旁路。无真实配置、目标原生数据库与独立实际网络端验前保持关闭；不改变原生产 Nacos、无受管迁移、不勾旧7.4、不宣称真实数据已接通。
