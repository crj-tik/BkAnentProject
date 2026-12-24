# Studio 5.3：现行文件与媒体入口的隔离证据

本记录限用户已确认的首版：复用现行业务文件和媒体入口，不新增 Studio 通用附件。5.3 的文件登记、上传及读取为现行各域真实受保护操作，媒体任务为本人已绑定批次的状态和证据投影；两者不构成通用工作文件系统。未开放通用上传/下载、裸媒体任务查询、公开库或供应商 URL，未改变文件或成果归属。未使用生产数据或部署。

## 真实入口与当前限制

| 入口 | 已实现的保护 |
| --- | --- |
| Marketing 私有 PNG | `POST /marketing/draft-images/library/imports?requestId=…` 是当前本人 PNG 导入，不是通用附件；成功登记上传者本人的原件，站外上传不推定站内图源、共享或发布权。本人读取必须匹配确切素材、版和内容摘要；他人不因知道编号或同门店而可取，同原请求改字节不能复用。二进制 `no-store`、`nosniff`。 |
| Listing 比较报告与 PDF | `POST /listings/comparisons` 使用真实允许的房源来源与版本；报告 JSON 和 `GET /listings/comparisons/{reportId}/pdf` 检查当前本人和每套来源、设 `no-store`。原本服务仍负责 PDF，不复活匿名分享或把 Studio 工件号当作 Listing 报告号。 |
| Interview 私有资料 | 已有 `POST /interviews/assets` 是当前发起人对原访谈提交结构化逐字稿 JSON，成功只返回安全元数据。不是通用文件上传，没有 `GET /interviews/assets/{assetId}` 原文下载。具备专项动作但不属于该原访谈的人仍被拒。原资料与可能的发布审查，是域内既有业务。 |
| Media 原批次 | Gateway 仅保留 `/media/tasks/batches/**`。批次生成需现有精确提交资格、后台动作证与可信 Listing 素材动作；本人进度/证据还要匹配原批次受理人，不以业务宽读或裸 ID 替代。进度只显示原项目状态、视角、尝试次数及该项编号；证据签名用于由 Marketing 对原批次、原人及房源再次核实，不返回私有对象地址，不授予选用/发布。两查询均为 `no-store`。原生对象存储制品未取得；本次仅签名 HTTP 与数据库回归，不称已测试真 MinIO 或真媒体供应商。 |
| Studio 媒体历史 | 已知旧 `video_task` 和 `media_task_detail` 仅向本人响应 `media.task` 的历史状态白名单。未知值显示未知，不把历史状态当实时队列或可执行结果。旧持久原件保持原样；不暴露供应商 URL、裸域媒体号、提示词或任意工作下载。原授权业务页不受此投影影响。 |

## 已观测结果（2026-12-23）

- 5 个入口相关模块定向 Maven **37/37**，零失败/错误/跳过；分别为 Gateway 2、Agent 2、Listing 8、Media 23、Interview 2。Media 的 11 项绑定批次测试走真实签名入口与 H2、受控的下游替身，涵盖本人与不同人、无授权不返回内容、精确批次与成功证据；不将 H2 或替身当作生产存储/实时生成。
- R3 和 R4 均使用真 Gateway/Auth、MySQL 296 项受管迁移与 6 套实际 JVM 服务。暖态真实本人比较 JSON/PDF 和私有 PNG、同店不同人和匿名拒绝，私有 PNG 原请求/确切哈希/版本，访谈原发起人 JSON 提交只见元数据且他人拒绝，均达到原生标记。Studio 用真 Gateway 创建的本人工作配一条本轮合成的已入库旧格式记录；本人只见原状态，他人无权，没有通用下载，未伪称生成新媒体。MySQL 与四个业务服务重启后，冷态取得原 PDF 同字节、精确原 PNG、旧历史同响应，MySQL 保持原件摘要及无营销发布申请、队列或图版发布；记录没有真实资料。
- R1 是隔离 Bash 断言语法，R2 是把 Auth 签名基础动作误作可分配角色的测试夹具，两次均未进入业务 API。R3 **退出 1**：在上述暖冷与物理检查通过后，末尾夹具只改原比较房源的存储行版本，未改对比投影视图，期望 409 实际返回 200。当前比较以投影内容摘要作来源版，单改存储行版本不应使报告失效。原断言与执行结果保留。R3 隔离清理中有一 JVM 强制停止。
- **R4 退出 0**，使用相同制品，只修末尾夹具。真实签名来源查询证明：仅变存储行版时两套均为 CURRENT，原 JSON/PDF 与已读内容相同；随后只改变一套合成房源的实际比较面积，原版仅该套变 STALE，原 JSON 和 PDF 均返回 `409 SOURCE_VERSION_CONFLICT`。冷态旧历史和私有资产物理摘要再核保持一致，营销零发布。MySQL 两次正常停库，Redis 正常停止；清理时一台自有 JVM 强制停止，不表述为全 JVM 优雅退出。
- 前端 `312f304718b708641acc3a899a109f74ae688d01` 的确切四文件范围，实际生产构建和 4 个受控 Chromium 测试成功（5.3 历史状态且无虚构下载，以及现有营销、访谈三项回归）。浏览器使用受控回执，不当作真实 Gateway 页面联测。真正文件/域后端授权见上面的原生入口。

标记：`STUDIO53_NATIVE_OWNER_REAL_LISTING_REPORT_AND_PDF_NO_STORE_OK`、`STUDIO53_NATIVE_PRIVATE_PNG_REGISTRATION_UPLOAD_EXACT_READ_OTHER_DENIED_OK`、`STUDIO53_NATIVE_INTERVIEW_PRIVATE_STRUCTURED_SUBMISSION_NO_TRANSCRIPT_DOWNLOAD_OK`、`STUDIO53_NATIVE_ORIGINAL_MEDIA_HISTORY_STATUS_ONLY_OWNER_AND_NO_GENERIC_DOWNLOAD_OK`、`STUDIO53_NATIVE_COLD_IDENTICAL_PDF_AND_EXACT_PNG_NO_INTERVIEW_CONTENT_ROUTE_OK`、`STUDIO53_NATIVE_STORAGE_VERSION_ONLY_DOES_NOT_STALE_EXACT_REPORT_OR_PDF_OK`、`STUDIO53_NATIVE_CACHED_OWNER_REPORT_AND_PDF_BLOCKED_AFTER_ACTUAL_SOURCE_DRIFT_OK`、`STUDIO53_NATIVE_COLD_EXACT_DOMAIN_AND_HISTORY_FACTS_WITHOUT_PUBLICATION_OK`；另有受控浏览器 `STUDIO_V2_53_PRODUCT_WORK_HISTORICAL_MEDIA_NO_GENERIC_DOWNLOAD_OR_PROVIDER_LOCATOR_OK`。

SHA-256：定向 Maven `1d602cbc8a9c194cc8fdac47df1f37e676244d1764a8890db50e7163b93634b9`；R3 runner `03985f57e3de59cb41ceb050b28207b9c7650364b885053af45d79e78c937d66`、迁移 `9b34510b3cf33015a1f4eb7a1b246d3348c5c7a57faee037ae213793501dcb33`、暖态 `e44319a0cd75c393edfd7070e550ed750cb22f96b71fd33f53e35dc8a02e6c2c`、冷态 `c5e2afdac7d5b41a4103b92985ad78093c4b0b3570f13e7171d47aaff739b762`（R3/R4 迁移、暖态、冷态各日志字节相同）；R4 runner `014f5cf5d7ba829f4d6a64aaf33dcb10e0f1d186b8d0090a529d40c0a06a7d07`、同事实复验 `f6a23d362b8749afa1d554e199c57e59b484a8b457c3b22fe169b1296794dff0`、实际漂移复验 `c9c32610efeb30718550320909bfd2ff75fcf6d0a46a1da17677859cf798e5e0`；前端构建 `96330885a6fcf1ea173a24685accf35220357d51fc87319a302d8155c78c792a`、5.3 受控浏览器 `e353fd11db7457ef062e23d8ce111058f2762abd93dd7d64653b3ab32b7c9453`。

## 现行范围验收与独立部署门禁

文件登记/上传/字节读取的真实代表链由 Marketing 私有 PNG R4 验证；Listing 的本人 PDF、来源漂移和 Interview 的结构化资料分别保留自己的域合同。Media 的 11 项 `MediaBoundBatchHttpTest` 使用实际签名过滤器和控制器、JDBC 实现的隔离 H2 台账以及受控下游，验证本人和精确批次、不同主体/宽读拒绝、成功证据与状态的不泄露、no-store；Gateway 的现行配置测试核唯一批次路由及对应受信 audience。老 Studio 媒体历史 R4 和浏览器证据不冒充真实生成。以上对应首版入口保护与任务投影义务。

真实 Media 的对象交付和运行配置尚未原生联验：当前没有封签可用的独立 MinIO 制品；不能用现有实际业务桶，也不能把下游替身当真实私有对象存储。见 [KI-239](../../../../docs/known-issues.md)，保持开放。启用目标 Media 服务前，须独立准备经复核的对象存储制品、私有测试桶、确切 DB 台账及受管表/JDBC 模式、隔离 RocketMQ 和现行证据签名配置；用纯合成输入通过原本人批次和证据接口验实实际写入/摘要及非本人拒绝，并冷重启复核。未执行上述目标部署验证，不声称生产 Media 已可用、对象公网不可达已实测或真实外部模型生成已完成；这不要求新增通用附件或改变原业务权限。

复验：[原生运行器](../../../../scripts/verification/run-store-review73-native.sh) 的 `--studio-protected-assets` 仅显式隔离运行，提供本次封签 JAR 和本地 MySQL、Redis、JDK，不需外部凭据、供应商或对象库。不以这个子模式证明完整 Media 对象存储或新工作附件能力。
