# T05-LIVE · r01 五服务联调与私有记忆许可

**2026-12-29 15:16 UTC+8　开发联调通过　R04 PARTIAL　T05-LIVE BLOCKED**

沿用[上一轮回查](rag-t05-live-keyword.md)的数据库、索引、工作台和候选 JAR。没有创建容器、网络或卷，没有重启 Auth、RAG，没有调用模型或写 ES、Milvus、RAG 账本。冻结 A 仍为 `b2b838bb7adfc2950cf6f6fca618a9c596b05bc8`。从 A 重新生成的候选源码 SHA-256 仍为 `8b33df642717ed262875615c191de2a4d93e6160926fca7283e2a50f2cb467a2`，状态为 `REVIEW_REQUIRED`。本次只增加开发工具、受管清单及测试。无业务包、旧 DTO、签名算法、检索排序或验收门槛变更。

## 进程和注册

候选分支 `codex/t05-live-listing-candidate` 的联调工具与清单提交为 `d75ecf282712347cb421d84f19d3b644e8eb08d4`。调用回执生成后补入了提供者及导出方法核对，最后一次只读预检结果见 exports.json。

在 r01 工作台的临时文件系统运行三个完整候选 Spring Boot 进程。三者均加载 distributed 和 t05-live-candidate，Agent 与 Memory 额外启用 t05-r01-readonly。原 JAR 单独验摘要，开发扩展通过 PropertiesLauncher 装载。Agent 入口只监听受限目录中的本机套接字，调用 Agent 进程已注入的权限、凭据和 RPC 组件。Memory 的开发扩展停用周期写任务。分发器、模型调用与异步写入不在本轮范围内。

| 服务 | HTTP / Dubbo | 本轮运行 JAR SHA-256 |
| --- | --- | --- |
| Agent | 9002 / 20882 | `b2d49a685424690a1b693cae4030ea1233cc04b79381a559bdddf402b7240231` |
| Listing | 9004 / 20884 | `1acbaf92b0972052bf9a47491e377c18364e07a384197ccd51e6325d2540afab` |
| Memory | 9011 / 20891 | `6a206c9426ecf0f572f92b78a68bb332e56b4a0385dadd2838bcccae2f3b84c1` |
| Auth | 9101 / 20881 | 既有 `dd1cb724`，逐字节对照[前轮回执](RAG-ENV-001-R04.md) |
| RAG | 9018 / 20898 | 既有 `dd1cb724`，同上 |

三个新增进程 readiness 均为 UP，五服务 HTTP、Dubbo 端口在 BK-AGENT / DEFAULT_GROUP 中健康。核对九个 Dubbo 提供者的实例、地址、端口和协商首选。四组 RAG 接口均由在用 RAG 导出，普通检索和记忆检索均为 search，索引为 getStatus / submit，管理为 inspect / provision / replay。只调用了普通检索。Nacos 订阅明细管理接口返回 HTTP 403，未获取完整订阅矩阵。空的 consumers 列表不证明没有订阅。

## 真实调用与判定边界

首次登录已读到房源，随后 Memory 解码列表失败。同一会话中修正提供者协议首选后，MySQL 拒绝了最终核验的加锁读。该会话结束后，经单独授权临时补齐加锁权限，私有许可通过且样本已清理才再登录一次。两次均走本机 Auth 正常登录，令牌只存于进程内。未修改 `.env`。

| 路径 | 真实结果 |
| --- | --- |
| Agent → Auth | 校验当前主体和三项操作权限。使用现有开发账号的旧授权路径 |
| Agent → Listing → Auth / MySQL | `ListingMasterRpcService.read` 按合成源首个编号读取，返回 1 条且 ID 一致。请求 `22f625e2-2df9-4ae2-be35-31e707c9f111` |
| Agent → Memory → Auth / RAG | `memory.preference` 纯关键词、严格策略，候选和终态均为 0，无降级或失败阶段。请求 `8b5d517c-b6ec-46a2-a175-a8a186b40dbf` |
| 独立签名调用端 → Memory → MySQL | 直连工作台的 `RagCandidateAuthorizationRpcService.authorize`，8 次调用均逐一核对。只放行当前版本、所有者和摘要一致的唯一文档。放行请求 `8773106f-0cd9-42eb-aa5c-6bc0578971aa` |

私有样本使用独立合成所有者和 `memory.v2.preference-history.listing.listing-agent`。调用端使用同版的消息摘要、偏好归约器、修订摘要和投影生成器，截取一个片段并禁止投递。受管事务写入会话、来源消息、偏好块、转移、修订、来源依赖和本地投影各一条。验证写入前无许可、有效放行、其他所有者不放行、版本不符、摘要不符、过期范围、过期调用凭证和清理后无许可。两种过期分别要求 AUTHENTICATION_FAILED 与 AUTHENTICATION_EXPIRED。超时、反序列化失败和依赖异常均不能算拒绝成功。

本轮没有向 RAG 提交私有样本。空池检索不会自动触发私有候选回调。独立调用保留请求签名和真实 Memory 核验，不能证明在用 RAG 已自动发起回调，也不覆盖营销私有空间的异常策略。房源按 ID 读取没有派发原题，不能替代 20 道排除题的无损入口和逐题 DOMAIN。

## 权限、恢复与留证

- 受管 2820 首次 `apply=1`，复跑 `apply=0`。两个专用账号限定现有工作台地址、TLS、各两条连接。Agent 只读一张治理表，Memory 只读十张必要表。启动和验收均检查实际权限。
- 2830 仅在授权窗口为 Memory 增加精确库名的 LOCK TABLES 权限，保留原有 FOR UPDATE。2840 不投递发件箱。清理逐项核对主键、版本和原文，任何一项不同则全事务回滚。异常退出后保留本机受限恢复文件，禁止新一轮覆盖。清理和撤权成功后删除文件。
- 现场七张表与 Memory 发件箱最后各 0 条，RAG 账本仍 120 条。临时库权已撤销，原表权复核通过。另停启本轮的 Memory 进程，确认旧 MySQL 连接降至 0 后以原 JAR 和原扩展重新注册。复启后只核对就绪、注册和数据，未再登录。后续执行需要加锁读的真实验证仍需获准的授权窗口。
- 联调前后 11 个受保护服务的运行指纹及业务快照一致。业务快照摘要为 `64135a1d09dcb7ca7e07506720b978f9c961739460f53774a39d0b76e9505d51`。临时投影内容摘要为 `6a6d3bb7ad5822eb8149f1c6bd8247d7ed0f94842a198545535138b937b86845`。
- 本机脱敏回执位于 `runtime-logs/diagnostics/2026-12-29/live-services/`。仅保留摘要、随机请求标识和运行状态。判定始终为 `authorized=false`、`BLOCKED`。

| 回执 | SHA-256 |
| --- | --- |
| rpc.json · 调用与清理 | `0209cb18e33ca6e3a01c5dc77d73ae5ca3fb5a43d53f3e778fb8a4d88f427039` |
| final.json · Memory 复启后 | `45f2adce3f594aa9ce472ea8061da8acc27b90f3e23a5540a0a0f7b6021d1be6` |
| exports.json · 四组导出复核 | `e9ed3ee68a9a02f01d20723e16b4292df315e36792263f5d30b79908f30bc5f7` |

## 复核与操作边界

从仓库根目录执行以下只读检查。依赖本机既有候选目录、前轮封存回执和 r01 工作台。最后一条只核对现场，不登录、不运行模型，输出成功标记后以 2 退出表示 LIVE 仍阻塞。

```powershell
$runner = 'scripts/deploy/run-init-manifest.sh'
& 'D:/tool/Git/Git/bin/bash.exe' $runner --mode r01-t05-permission --container bk-rag-dev-r01-mysql-1 --dry-run
$out = "runtime-logs/sessions/2026-12-29/live-services/check-$([guid]::NewGuid()).json"
python -I -B -X utf8 scripts/verification/r01_live_services.py verify --out $out
```

管理入口为 `r01_live_services.py start|status|stop <服务名>`。启动只允许未注册的候选进程，停止前核对制品、工作目录、PID、启动时刻。工作台重建会丢失临时进程。已有地址或受限账号发生变化时先复核，禁止扩大网段或重置账号。

真实验证仅经受管清单的 `r01-t05-permission` 执行。显式指定 `R01_T05_ACTION=private` 验证私有许可，另获一次登录授权时可选 `private-and-login`。用 `R01_T05_REPORT` 指定 runtime-logs 下未占用的 JSON 文件。中断后仅 `recover` 可使用原 `pending.json` 撤权和定向回收，遇到内容变化需人工复核。历史许可不自动延续。

离线回归共 59 项通过，另通过 279 项迁移清单校验、JDK 17 开发扩展编译及 OpenSpec 严格校验。

```powershell
python -I -B -X utf8 scripts/verification/test_r01_live_services.py
python -I -B -X utf8 -m unittest discover -s scripts/verification -p "test_t05_live*.py"
python -I -B -X utf8 scripts/deploy/test_r01_host_agent_runner.py
python -I -B -X utf8 scripts/deploy/test_retired_migration_runner.py
python -I -B -X utf8 scripts/deploy/test_r01_nacos_sync.py
python -I -B -X utf8 scripts/deploy/test_init_manifest.py
openspec validate upgrade-isolated-rag-retrieval --strict
```

## 正式放行还缺什么

按[执行单](rag-t05-001-handoff.md)继续复核候选和回退点、统一五个制品与运行配置、补齐四组订阅与 RAG 单独重启恢复、资源峰值及 R04 READY。模型和数据操作需另核费用、许可和恢复条件。目标空间投影、真实私有候选自动回调和异常路径、两种授权各两轮逐题 RECALL / RERANK / RETURN / DOMAIN、完整物理预算仍缺。召回与重排质量留待自部署模型阶段。T13 真实对比仍不放行。
