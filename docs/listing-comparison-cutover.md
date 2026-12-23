# 房源比较收敛与旧模块退役

状态：仓库已收敛到 `listing-master-service`，实际目标部署未在本次核验。旧方案按 23/29 原记录[替代归档](../openspec/changes/archive/2026-12-23-consolidate-listing-comparison-domain/archive-disposition.md)，保留目标配置、旧任务排空、报告卷核对与回退门禁，不等于这些工作已执行。

## 当前功能归属

- 房源搜索、比较、报告历史与 PDF 都由 `listing-master-service` 处理。Supervisor 通过 `a2a:listing-agent` 使用房源及 `listing-comparison` 技能。
- 房源比较以稳定来源引用、revision、content hash 和数据模式为输入；创建、历史读取及 PDF 下载均按当前来源版本和 owner 授权复核。
- 当前 HTTP 入口为 `POST /listings/comparisons`、`GET /listings/comparisons/{reportId}` 和 `GET /listings/comparisons/{reportId}/pdf`。旧 `/compare/**` 控制器及旧响应兼容已移除，旧客户端须改用带来源引用和预期 revision 的新契约；不再提供匿名分享。
- 网关的 `/compare/**` 配置与部署状态须另行核对；仓库网关模板已移除旧路由。即使某环境仍转发旧路径，也不代表服务仍有旧控制器映射；源码不代表已部署环境同步。
- 报告文件保存在 `listing.comparison.report.storage-dir`，开发 Compose 卷名为 `listing-comparison-data`。
- `compare.report.create` 与 `compare.report.read.own` 仍是 Auth 签名上下文中的基线动作标识，不是角色授予；匿名分享不提供。

## 已退役内容

- 独立 `compare-engine-service` Maven 模块、源码、维护测试、`CompareEngineRpcService` 公共 RPC 契约和 Compare 专用报告缓存/目录实现已删除。
- Compare Compose 服务、独立 Nacos data ID、旧 MCP/RPC/A2A caller 信任和 Memory `compare/compare-agent` 空间已移除。
- Auth 目录中的 `compare.report.share.public` 由受管退役迁移停用并清除角色关联。
- 按未上线且无历史资产的既有决定，不导入旧报告、不恢复旧身份。退役 SQL 对旧 Promotion 数据库设空表守卫；该 SQL 不检查 Compare 报告数据卷，卷状态和目标环境是否已退役须另行核验。

## 数据库迁移

`sql/migrations/20261029_legacy_compare_promotion_retirement.sql` 以 manifest 顺序 540 执行。迁移逐表统计 `bk_promotion` 行数，只有确认所有表为空才删除该库；发现任何数据会中止并保留数据库。随后在 Auth writer lock 下停用公开分享权限、移除角色关联、递增授权版本并写入 outbox 与幂等账本。

`docker/mysql/checks/legacy-compare-promotion-retirement.sql` 验证旧 schema 不存在、分享权限已停用且没有角色关联、迁移账本恰好登记一次。初始 bootstrap 仍创建 `bk_promotion`，后续 540 迁移在空表守卫通过后退役该库；既有历史 SQL 文件保持摘要不变。

## 配置边界

- `nacos/` 只保留当前服务的 data ID。Compare/Promotion 独立模板已退役；Listing 继续保留 `listing.rag.trusted-callers.media-listing-current`，Media 使用同一 `MEDIA_LISTING_AUTH_SECRET` 签名。
- 本机 Compose 只从忽略的 `.env` 向 Listing 与 Media 注入签名密钥；`.env.example` 只列出空占位符。不要将密钥写入受版本管理的 YAML。
- Memory 的 caller/domain/agent 映射只保留当前受信服务；RAG 模板不再声明 Compare 的五类 Memory 空间。

Listing 来源与存储模板使用 `LISTING_SOURCE_PROVIDER`、`LISTING_SOURCE_DATASET_ID`、`LISTING_SOURCE_FIXTURE_BROKER_ID`、`LISTING_AUTHORIZATION_ENABLED`、`LISTING_COMPARISON_STORAGE_DIR`。当前默认 `legacy-local` 指内部房源来源，保留原引用、版本和 UNKNOWN 模式；fixture 仅用于显式隔离的测试/演示，标记 SIMULATED，不作为故障回退。`LISTING_SOURCE_HTTP_*` 已从正式配置模板移除；HTTP 适配器源码仍存在，不应将其误述为已删除。可选 Memory v2 授权上下文开关为 `MEMORY_V2_AUTHORIZATION_CONTEXT_ENABLED`，默认关闭。配置模板与源码不证明实际部署已更新。

## 实际目标放行

仅在已授权的目标环境复核到真实配置与消费者，证明旧接收已排空、报告卷和原身份证据有可恢复备份，且签名和业务边界通过后，才允许共享 Nacos/路由或正式切流。检查需记录配置键名、当前引用及结果，不导出秘密。外部房源、旧 Compare 服务和匿名分享不恢复；新推荐历史/重生成按其独立任务验收。未验证项及责任映射见[替代归档说明](../openspec/changes/archive/2026-12-23-consolidate-listing-comparison-domain/archive-disposition.md)。

## 回归重点

- Listing 来源快照的版本复核、比较创建、owner-only 报告历史、PDF 读取和服务重启后的文件恢复。
- 旧 `/compare/**` 不再存在控制器映射；新入口保留签名操作校验、owner 隔离及来源版本复核。
- Compose 与 Nacos 模板的同密钥签发/验签配置；空密钥或错误密钥必须失败关闭。
- 迁移 manifest 的校验和、空库守卫、权限停用、幂等重跑，以及非空旧库时不执行删除。
