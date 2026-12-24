# 版本化权限 8.3：现行访谈真实浏览器隔离验收（2026-12-24）

## 原范围与验收基线

本项只验现行受认证访谈入口和短票/流生命周期，不改角色、实际资源授权、不扩大可见范围、不启用外部模型或生产环境。后端基线 `e42158991432bd57d5847098558e0b4198e5cca9`，前端实际源码 `3a9e7ea6b101a076d805610f511cc98adb520167`（tree `88399da359363a1a24f77d145beb96d1c7f44b29`），只使用本次独占回环服务、合成账号和真实已授权场次。

此前 [Studio 5.2 统一历史验收](../archive/2026-12-23-implement-studio-v2/interview-receipt-acceptance.md#统一历史r1实测2026-12-24) 已通过真实 Gateway/Auth/Interview 双实例、现行用途/参与关系/原回执/撤销及冷启；原管理人真实 MANAGE 凭据和原协助权限完成 PINNED_QUESTION 原协助和受访原回执。此证据保留，不重复开拓协助业务。8.3 剩余是真实当前前端浏览器与合法签名目标服务完整联验，不把原受控浏览器当作已联机。

## 真实问题、最小修复与本轮实证

- R1 原生已完成 fresh 297 项及真实纯角色、本人参与确认和外人拒绝；在实际浏览器获 200 领票后不能进入 monitor。源码的 expiresAt 原为服务端 LocalDateTime 裸字符串，非 UTC 服务端与 UTC 浏览器实际跨时区导致前端正确的有效期门误拒可用票。仅改变返回现行字段为 UTC ISO instant，转换使用原 stream 截止相同服务时区；原存储时间、真实 TTL（默认15分钟且上限不变）、角色、参与关系、认证、失效和撤销核验均不变。非 UTC 控制器用例明确校验同一时间点。未通过 R1 实际 exit1，不改客户端时间掩盖。
- R2 真实浏览器已越过前次问题，实际 UI 领票和 monitor、旧 query 400、真实提交及主动撤票成功；原浏览器消费后再由 CDP 读取 SSE 已释放的 body 失败（exit1）。仅修验收的观察顺序：真实页面 fetch 返回原响应时被动读取 response clone，只保留状态和内容出现/未出现的布尔验证，不替换网络响应、不模拟接口、不重复请求。
- R3 原生实际 **exit 0**：真实 MySQL fresh 297 受管项、Redis、Auth、Gateway、Interview、真实前端/Vite、Chromium，服务端非 UTC、浏览器 UTC；使用真实登录、本人列表/场次、当前 READ/RESPOND 签发和 monitor；被授权的租约通过现行专用头，MANAGE 及错误用途拒绝，旧 query 入口用无凭据意义的测试文本明确拒绝。实际页面使用 fetch 流提交话轮，合成回环模型执行原请求时本人撤销 RESPOND；原 HTTP SSE 明确拒绝且没有私有回复内容，实际页面通过有权 READ 得到原持久回执；不因撤票重发。浏览器仅内存持有短票，原编号恢复不保存原答案/票，不把真实票放 URL。
- 真实浏览器另按现有 monitor READ stream 合同使用 fetch/ReadableStream 和专用头（这是现有合法 API 的浏览器直连验收，不声称新增监播 UI）。先观察实际心跳，本人与原 READ 主动撤销后真实结束并拒后续读取；另领真实一分钟测试 TTL（只在此独占测试按原支持配置，实际走自然时间，不改 DB 过期值或系统钟），原短票剩余有效期内仍先观察心跳，自然到期后流结束、旧票拒，页面刷新重新领当前 READ 得到同一原回执。其他实际登录主体无该场次、无法领票；未读他人私有资料。
- 最终物理账单新 NATIVE 回执一笔、两原始话轮（受访/访谈助手各一）、确切回环模型一次、零重复执行；票表只保有 SHA-256 摘要格式。真实回环确定性模型替身并非实际外部供应商，不声称真实生成质量。所有负例使用本次合成数据/合法认证或无真实凭据意义的 query 检查，不扩大授权，不连接目标环境。

最终五项实际标记：
- `UVPC83_NATIVE_AUTHORIZED_REAL_PARTICIPANT_AND_OUTSIDER_DENIAL_OK`
- `UVPC83_NATIVE_REAL_UI_LOGIN_OWN_SCENE_PURPOSE_AND_REVOKED_TURN_RECOVERY_OK`
- `UVPC83_NATIVE_REAL_BROWSER_FETCH_READ_STREAM_REVOKED_EXPIRED_RECLAIM_OK`
- `UVPC83_NATIVE_REAL_BROWSER_OUTSIDER_NO_SCENE_OR_PRIVATE_CREDENTIAL_OK`
- `UVPC83_NATIVE_REAL_BROWSER_ORIGINAL_ONE_RECEIPT_ONE_MODEL_ZERO_REPLAY_OK`

完整 Interview 相关 Maven reactor package 退出 0：612 用例，611 通过，1 项既有条件跳过，零失败/错误。日志 SHA-256：package `90184443c4e6bb0ccf80ea6f7a89e7c63b1a8b9456d0f48b358c348be51438fd`；R1 `f14522c2de6debb21dfa9a786e02eff1dfd0840bc33f19b48e5ad731280da357`；R2 `106aaa96c95a78f3bf1b92f632a22046f035ec209ea603289de56da197547a6e`；R3 `e5775bf246eead56a670d152664c91624f35cee60772aafa514432525037e5aa`；fresh migration `f4e8b7b3363d7c91c99e8eb23d0236402245e114eb7e0aefafd0969e8ac5a11b`；R3 浏览器 `8f93a308e99711746e2864b74dc99567e639a4634fb7397b058af8db293939f2`。

复验：本仓 [隔离 runner](../../../scripts/verification/run-store-review73-native.sh) 使用 `--interview-browser-auth`，显式 `BK_REVIEW73_ISOLATED_NATIVE=1` 与 `BK_UVPC83_INTERVIEW_BROWSER_NATIVE=1`，提供已验证当前制品、前端源码及本地 Chromium/Playwright/JDK/MySQL/Redis，其他条件使用既有独占回环设置。无需旧制品，不连接生产数据、模型或服务，不改已有用户。实际失败保持失败记录，不接受非零退出作为完成。

## 结论和剩余门禁

8.3 原范围已通过隔离验收，进度 61/65。此项仅为实际浏览器领票/流/原回执和既有授权入口；8.4 真正 ReactAgent 工具后模型消息、Memory、progress、终态 artifact 凭据排除及日志仍单独待验，不能把当前回环话轮 API 验收当作该链；11.1、11.4、11.6 保持未勾选。正式配置、真实目标迁移和部署由其独立门禁判断。不更改其他已批准权限、RAG 规范或相关业务。

后续状态：8.4 已完成独立[真实对话、凭据隔离及归档 R7 验收](interview-agent-privacy-acceptance.md)，11.1 按用户确认的分层口径另行完成；上述 R3 结论保留当时事实，不替代 11.4/11.6 或正式目标验证。
