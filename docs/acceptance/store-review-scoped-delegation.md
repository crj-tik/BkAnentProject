# 门店复盘对话受限委托：隔离验收（2026-12-29）

## 真正验收的链路

基线：后端 dev-fix df8e6e2e25149cfb2cad076e15b752519986be77。仅针对 implement-store-review-scoped-delegation。原工作台签入、同域当前正式月报、原计划及行动账继续复用。所有测试数据为隔离合成、H2；月报是原平台经营数据库真实版本对象但其内容为测试合成事实，不代表已接通 Listing 外部数据。原工作创建由 Studio 持久层实际完成，合成 Run 和原编排请求在真实 OrchestrationStore 持久保存；实际 HTTP 使用 Gateway 绑定真实测试凭据、Auth 真实角色/组织/执行签发、Agent 原工作关系、目标真实签名短票、Platform 原业务方法和原存储。RPC 采用生产 fastjson2ctor 的真实类型序列化往返、进程内同步传输；未启动外部网络、真正目标注册中心或 MySQL。

- 1.1：真实原签名、当前单一现有写/确认操作、原 Work/Run/Session、确切目标/请求正文、登录人和唯一主店/角色、现负责人名单。拒绝错人、错原 Work、同公司跨店、非名单负责人、额外客户端自报身份、依赖不可核和未开放；原直接 HTTP 短票仍拒绝 Agent 原路径。目标返回也签本次实际 admission，旧完整签名不得替代本次当前授权。以前已提交结果只可按原业务号在新的真实验权下恢复。
- 2.1：真实原月报版本、精确计划负责人/期限/来源及参数摘要；准备只落待确认计划，没有行动。提交成功应答丢失，同一原键明确恢复原计划，一条记录；同号异体拒绝。
- 2.2：本人明确批准同一原计划、版本及参数摘要；未批准、错人、错源 Work、错摘要、计划已更新、真实月报发布后原计划过时、角色撤回失败关闭。确认提交成功应答丢失，同一原键回原唯一确认回执及行动；不同新号不重复确认。原工作台读到完全相同的计划、行动及原记录。
- 3.1：真实业务样例 R2 的 32 JSON 唯一一批，Vue/Chromium 四个真实回放场景、十二次 typed 原 HTTP 请求 JSON 字节一致；确实保存/明确批准、prepare/confirm 503 丢失同原号恢复、依赖不可核待核并恢复、撤权403禁止再确认；无自动直写回落。Auth/me 与外围权限呈现的测试壳由真实合成角色契约受控构造，不冒称该壳生产接口；原 Work、原业务、原命令、响应均实际。

## 验收计数与最终签名补证

- 受影响 Auth 完整 WorkStoreMembershipHistoryTest 29/29；Agent 61/61（包含原 SupervisorToolLoopGraphTest 44/44，原阈值不改）；Platform 11/11；共101项均零失败、错误、跳过。初次云 JVM Mockito 自附加失败，以已缓存 ByteBuddy javaagent 显式加载原测试后通过，没有弱化业务门槛。
- 最终内部平台应答绑定新 admission 的安全补证：Common AuthzRefreshTest 4/4、AuthzSignatureTest 9/9，实际 Auth 同一秒/同原业务命令/新执行 nonce 的专项复验 1/1（已计入原 29 个测试方法，不重复计独立用例）；R3 同一真实组合五条 marker（含旧完整签名拒绝、原键新准入恢复），32 原同类 UI JSON 与 R2 字段、类型、数量、真实人/Work/计划/来源/摘要/内外原请求号/行动关联一致，额外一条旧证明拒绝 JSON。前端四真实回放使用 R2 实产物，R3 仅内部签名字段变动、业务 DTO 完全不改，不冒称浏览器重放了 R3。
- 前端 vue-tsc、Vite 1950 modules；复盘 18/18 与旧推荐/比较/Studio 102/102，合计120/120。R2 实际 Chromium 日志 SHA256 7f323fccd1b0ad1ec7ae2429bc7d7f63973b4712373e850ebe1e568e0d4c5692。数据集与测试均合成且严格不进入生产。

复现：scripts/verification/run-review-scoped-delegation-composed.sh；已有真实 Surefire classpath 时可设 REVIEW_SCOPED_SKIP_BUILD=1，最终实际产物写入独立 auth-service/target/review-scoped-composed 输出目录（可用 REVIEW_SCOPED_OUTPUT 单独指定）。

## 门禁

三个开关默认关闭；不改变生产 Nacos、无新增业务权限或自动授予，不配置真实目标签名根、不恢复退役独立复盘服务/旧 RPC，不接 Listing 真实来源、不读取外部原始月报、不接真实访谈。目标 MySQL、三域部署配置及真实服务网络仍为上线验证条件；KI-273 外部房源源授权、KI-309 访谈来源继续独立，不因本专项已通过而关闭。
