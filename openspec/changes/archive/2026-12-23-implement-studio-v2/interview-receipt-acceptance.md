# Studio 5.2：现行访谈入口与原话轮回执的隔离证据

本记录保留 2026-12-23 的原始 R2 隔离证据及当时兼容边界，另记 2026-12-24 用户确认统一新标准后的最终原生验收。本版 5.2 采用现行本人授权场次选择、按用途短期内存凭据和统一原回执；不新增 Work 专用访谈绑定。无生产部署、外部模型、正式用户数据或新权限。

## 2026-12-23 原始实现与当时的历史过渡（保留追溯）

- 已登录用户在既有 `/interviews` 的授权范围查找场次。每次按原场次、当前签名人、实际用途领取短期凭据。会话监控/回复查询用 READ，提交用 RESPOND，两个凭据都只驻留页面内存；不能放入 URL、模型参数或前端持久化。仅知道场次号、工号或工作号不产生授权。没有发现可验证的 Studio Work 至访谈场次真绑定，也没有新增或假造这一关联。
- 一次话轮按场次及原请求号留一条 DB 回执。相同键的提交比较原签名人及脱敏输入摘要；同键不进入模型第二次，改输入不冒充原回执。已受理工作和终态在同一业务事务内落库，失败只有在能证明业务回滚后才报告已知失败。等待、处理中、完成/结束和失败都可通过有权本人对原请求号作只读查询；无法证明的结果保持待核，不自动换号重提。超过处理中判定窗口的 UNKNOWN 用受控时钟的共享数据库测试验证，未模拟真实进程被杀或承诺自动接管未知操作。
- 沿用现有 SSE `message`、空 WAIT、`[CLOSED]`、`error`，不增加会被旧客户端误显示为正文的事件。正文发出前复核同一 RESPOND 凭据；已受理事务如实保留，撤销后不给原流发送私人回复。重新取得现行 READ 凭据后可在实际授权范围查同一原回执。
- 原二进制形成的旧历史有真实的授权 GET 证据，3040 不回填原写入人、原输入绑定或不存在的终态。旧条目已完成且当前本场 RESPOND 有权时，仍保留既有 POST 只读回显的兼容逻辑，不重新运行；没有原完成事实的旧输入不按成功、不重新执行。当时没有证实旧记录的不可知绑定，也未决定未来是否只保留历史 GET；该过渡由下文的 3050 统一新标准替代，不是当前协议。

## R2 实测（2026-12-23）

- Interview reactor 完整测试进程退出 **0**：609 通过、1 项既有 common-a2a 条件跳过，零失败或错误；Interview 132/132。Maven 日志 SHA-256 `c80b8cb0ac78072f15e35404b905bffe3b45b07a552f1727ef885095a93ab9ef`。新 Interview JAR `52926991c1758d5a7f589984f4f96bf5bd5a36a5a3faf1a837b06de761e47119`；旧基线 `3802f551` 的 Interview JAR `bd6cd3b6126d2a3dc8d0c0fa42ff7e19dc3f44047de5ee63ce45efad81f3555a`。
- 隔离原生进程退出 **0**。原生 MySQL 共 296 项受管迁移，3040 再执行不补造旧回执，旧话轮物理摘要不变；真实 Auth、Redis、两个 Gateway 和两个访问同库的 Interview 实例，模型仅用回环确定性测试替身，不用真实外部模型。以原包建立并读取旧结束话轮，新包继承只读；当前登录的场次范围、非本人、错场次、错用途和撤销凭据拒绝按真实 API 验证。
- 真跨实例并发中，仅一次模型调用；另一个实例只见原键 PROCESSING，并拒绝同键不同输入。另一真实实例撤销仍在生成的 RESPOND，原流没有返回私人正文；新有效 READ 查到真实原回复。独立验证 WAIT、PINNED 回复、失败回滚、结束原回执。MySQL 重启和服务冷启后使用新领取的凭据，从两实例获取同一新旧原件；旧物理摘要不变、新表五笔（完成三笔、等待一笔、失败一笔），无重复模型或话轮。执行退出 0；结束独立测试时有一个自有 JVM 由清理过程强制终止，不作全部服务优雅退出的证明。
- 前端 `11b4f9ab55a1132ee210247ffb43ae4c08b93cda` 六文件实际构建退出 0，受控 Chromium 从现行访谈页验证当前主体/用途、内存票据、原编号查回执和身份切换清理；不是浏览器对真实 Gateway 联机测试。真实服务入口由上述原生 API 验证，二类证据分别记录。

可复核标记：

- `STUDIO52_NATIVE_GENUINE_LEGACY_BINARY_ORIGINAL_SIGNED_READ_OK`
- `STUDIO52_NATIVE_MANAGED_3040_REPEAT_NO_LEGACY_BACKFILL_OK`
- `STUDIO52_NATIVE_REVOKED_ACTIVE_STREAM_NO_PRIVATE_BODY_OR_RESEND_ORIGINAL_READ_OK`
- `STUDIO52_NATIVE_TWO_LIVE_INSTANCES_PROCESSING_EXACT_WAIT_PINNED_FAILED_AND_CLOSED_OK`
- `STUDIO52_NATIVE_COLD_FRESH_AUTH_TICKETS_AND_EXACT_NEW_OLD_READ_ONLY_OK`
- `STUDIO52_NATIVE_COLD_ORIGINAL_AND_LEGACY_RECEIPTS_ONE_MODEL_ZERO_REPLAY_OK`
- `STUDIO_V2_52_AUTHENTICATED_INTERVIEW_PURPOSE_MEMORY_ORIGINAL_RECEIPT_AND_OWNER_FENCE_OK`

运行摘要（SHA-256）：原生 runner `47c18cf6ae699e8f4149be5fe2ec02b7b9b86b28e1ec3c06bffaa976781196a7`，迁移 `9b34510b3cf33015a1f4eb7a1b246d3348c5c7a57faee037ae213793501dcb33`，旧包阶段 `7be0f2a320566b9d76b193bda315c88fb0991586d5a1833d2ec2d8d5514fd8af`，暖实例 `d488a9949b7845d50362b3b2bd79c079551aa349780b7700500ac9672815bcb5`，冷实例 `d63aabc062098fdf7aacf0dd5e0e1b91570a4c3bc572449a6e53f596caad53b3`，前端构建 `09ba512e35e676343972f1b45c7822937ef33803cce3838d52e9f29ce3aca761`、受控 Chromium `fd0be245dc846af496e1856a5a8010ac85461f031fd77b02fcab914990e885f8`。

复验：使用本仓库 [访谈原生入口](../../../../scripts/verification/run-store-review73-native.sh) 的 `--studio-interview-turns` 子模式，按其隔离参数提供旧 JAR 与 SHA、当前 JAR 以及 MySQL/Redis/JDK；禁止借用生产数据库、登录凭据、模型地址或历史导出。依实际判定检查跨进程原编号、旧件摘要和冷启物理计数，不以 401/403、断流或未查到来代替正向原回复。


## 统一历史 R1 实测（2026-12-24）

用户明确旧系统未上线，统一新数据标准：历史数据按真实来源迁移，不保留旧三字段协议与 POST 兼容回显。现有本人授权场次列表及主动选择足够完成本版；Session 多 Work、Work 多类型化业务对象（含一/多场访谈）、运行节点决策和显式当前工作为后续统一设计，不在本版造专用绑定。

- 3050 是独立受管增量，未改 3040 SQL/check。真正的前一版（精确源码 `3802f551`，本轮重新构建）先用真实签名入口形成旧结束和仅有输入的历史。296 项基线受管迁移和原 3040 重复不造历史；真实 upgrade 增加 3050 后复核实际迁移来源，直接重复 SQL 后原会话/话轮原件摘要及新回执不变。仅从稳定原编号、确切原角色、原来源行与脱敏回复摘要重建统一视图。无法核实历史原签名人、请求输入摘要、受理时间一律保留 NULL；只有确有可核终态才 COMPLETED，其余 OUTCOME_UNKNOWN、closed:null，不造旧 WAIT/FAILED/完成事实。未能可信归入新原编号的旧事实仍保留受保护原资料，禁止当新请求使用。
- 真实暖阶段以有权 READ 查询已迁移结束与未知；返回新标准（包括 `reply:""` 或真实来源回复、显式 `closed:null` 未知），旧号 POST 明确拒绝，不回显或重执行。跨实例原请求处理中同键/变参、等待、PINNED、失败及结束、撤销实际在途凭据后不发送私有正文，均获真实原生验证。MySQL 和真实服务冷启后重新领当前凭据，查询确切历史和新原件；物理原资料及新旧回执总账一致，实际确定性回环模型一笔目标调用、零原请求重放。受控时钟未知过期的既有 H2 证据不声称真实进程死亡或自动接管已验。
- 原生 runner 退出 **0**，实际 297 项（基线 296 后仅增加 3050）；真实 Auth、Redis、MySQL、双 Gateway 和双 Interview 实例；全部八个业务标记实测。新旧实际制品均以测试环境合成数据、回环模型替身验收。最终 Maven 完整包验证退出 **0**：945 用例，943 通过、2 项既有条件跳过、0 失败/错误；旧基线独立包成功。前端确切三路径候选 `3a9e7ea6b101a076d805610f511cc98adb520167`（tree `88399da359363a1a24f77d145beb96d1c7f44b29`，base `312f304`）已构建与两项受控 Chromium 验证；统一状态读取与旧形状失败关闭，只保留原号查询，不自动重发。此为前端确切候选验证，不声称浏览器与真实 Gateway 联机、分支已推进或部署；实际 Gateway 保护和迁移由本轮原生证据证明。

实际标记：

- `STUDIO52_NATIVE_GENUINE_LEGACY_BINARY_ORIGINAL_SIGNED_READ_OK`
- `STUDIO52_NATIVE_MANAGED_3040_REPEAT_NO_LEGACY_BACKFILL_OK`
- `STUDIO52_NATIVE_MANAGED_3050_MIGRATES_ONLY_PROVEN_HISTORY_AND_REPEATS_WITHOUT_WRITING_ORIGINALS_OK`
- `STUDIO52_NATIVE_MIGRATED_HISTORY_CANONICAL_GET_ONLY_EXACT_REPLY_UNKNOWN_AND_NO_EXECUTION_OK`
- `STUDIO52_NATIVE_REVOKED_ACTIVE_STREAM_NO_PRIVATE_BODY_OR_RESEND_ORIGINAL_READ_OK`
- `STUDIO52_NATIVE_TWO_LIVE_INSTANCES_PROCESSING_EXACT_WAIT_PINNED_FAILED_AND_CLOSED_OK`
- `STUDIO52_NATIVE_COLD_FRESH_AUTH_TICKETS_AND_EXACT_NEW_OLD_READ_ONLY_OK`
- `STUDIO52_NATIVE_COLD_ORIGINAL_AND_LEGACY_RECEIPTS_ONE_MODEL_ZERO_REPLAY_OK`

本轮日志 SHA-256：原生 `95797e955a906c9644b60f880413e2dc5151a029c269bc9f15f93fc612a5521b`；最终 Maven `d85725721490358d2e6250e4ce6eb2e71566d4e8b2e08defcb0eadf6f8e5a265`；旧包构建 `5585802c2fbf2477a5dccb8278e741f4ba20b9f3aa4541a4682fd856cddf112d`；基线迁移 `9b34510b3cf33015a1f4eb7a1b246d3348c5c7a57faee037ae213793501dcb33`；3050 upgrade `f46bc89b5457437daec1e8e970b54b7423bc3b5bdd5685398bb3082c65de04e1`；repeat `2d6e88d3af4a82014031851e48f8a1da86859780b58b576e28c65c8916945777`；旧原件 `7be0f2a320566b9d76b193bda315c88fb0991586d5a1833d2ec2d8d5514fd8af`；暖阶段 `261074047d3a5b1257cf6fbe0c4fc1921c8371767e26da283ec4494acfdf0bc9`；冷阶段 `d63aabc062098fdf7aacf0dd5e0e1b91570a4c3bc572449a6e53f596caad53b3`。旧基线实际重新构建 Interview JAR SHA-256 `427c4f09159576232648fcaed0e309b46887c22ed9207c391e3abc754cef2bda`。

结论：按新标准和现有本人场次入口，5.2 通过隔离验收；旧历史的唯一读模型、短期凭据和耐久原回执均已实际验证。正式目标环境的迁移、运行和部署仍另行核实；不宣称该旧系统已上线或此旧制品可在 3050 后继续写入，亦不宣称后续通用 Work/业务对象关联已经实现。
