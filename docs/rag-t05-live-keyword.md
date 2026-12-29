# T05-LIVE · r01 关键词和房源回查联调

**2026-12-29 09:59 UTC+8　开发只读联调通过　R04 PARTIAL　T05-LIVE BLOCKED**

沿用[前轮 R04](RAG-ENV-001-R04.md)的工作台、数据库、索引、网络及候选 JAR。无新增 Docker 资源，未重启既有服务。冻结 A 为 `b2b838bb7adfc2950cf6f6fca618a9c596b05bc8`，重新生成候选工作区所得源码摘要仍为 `8b33df642717ed262875615c191de2a4d93e6160926fca7283e2a50f2cb467a2`。制品逐个核对前轮摘要，仍需业务基线复核。未更改旧接口、业务算法、模型及验收阈值。

## 本轮实际路径

| 环节 | 现场结果 |
| --- | --- |
| Nacos | 核对 `74830b93` 及现有 12 项配置。经授权只对 `rag-service.yaml` 留存前像、条件更新并回读，再查 12 项均匹配。新增允许的主机为 `cn-beijing.maas.qianwenaiapi.com` |
| 账户 | 受管清单 2810 首次 `apply=1`，重跑 `apply=0`。专用只读账号限定当前工作台私网地址、TLS 及两条连接，只有房源、修订和签约排除所需的三张表共五张表的 SELECT 权限 |
| 真实业务库 | 用候选 `ListingMapper.selectProspectReadback` 及 `ListingRagOutbox.revisions` 访问 MySQL，核对 120 条修订。90 条符合在售、未删除及签约排除条件，80 条同时已完成双路更新。按合成源复算投影摘要 |
| 真实身份 | 本轮使用授权的本机开发账号正常登录一次。匿名访问被拒，登录身份、操作权限及 Auth 回签验证通过。未修改 `.env`，未留存令牌 |
| 跨进程 | 在已有工作台启动三个临时 JVM，加载经核对的 Agent、Listing、Memory 业务类，进程间经匿名管道传递签名请求。Auth、RAG 经真实 Dubbo 调用。Memory 确认调用方和用户身份，未读取私有正文 |
| 20 个过滤请求 | 仅用独立的请求文件，保留原始条件和检索策略，重新生成请求流水号，20 条逐条跨进程验签并核对授权范围。派发 0 条，不把排除答案传给业务代码 |
| 真实关键词检索 | 另发 1 条固定的“两室一厅”请求，`listing.knowledge`、KEYWORD、100 个候选上限、严格策略，关闭语义重排。RAG 实际返回 KEYWORD，无降级，80 条。关键词阶段 329 毫秒，融合 2 毫秒，仅为本次阶段统计 |
| 真实回查段 | 再查 Auth 确认当前身份，使用真实 RAG 候选调用候选 Listing 的 `ListingRagFacade.latest`，回读 80 条，编号、版本及次序一致。重复、范围外、墓碑、待重试、历史修订和未通过业务筛选的候选均不得进入已核验结果 |
| 联调后复核 | 11 个容器身份及启动信息不变。另一次未登录的签名状态核对成功 120 次，ES、Milvus 各 110 条，10 个墓碑，140 个历史事件，前后数据库摘要一致。模型请求 0，私有记忆正文许可回调 0 |

公开房源入口固定使用向量及重排。探针将单独的关键词请求与原题分开，只对完整匹配的固定请求派发。测试代码通过反射调用候选制品原有的回查方法，未修改制品或替换响应。未覆盖公开 HTTP、Agent 到 Listing 的正式 Dubbo 派发、补检及最终业务响应。三个临时 JVM 不注册，不计五服务同时部署。80 条一致不代表召回率、重排质量或正式 DOMAIN 通过。

## 证据与恢复

验证工具、受管迁移和本轮回执对应提交 `c8f7af29b851b0ecb809bd9921072b21acb556e2`，分支 `codex/t05-live-listing-candidate`。该提交用于追溯本机联调，未部署或替换 A。

- 关联请求 ID 为 `dcb611d9-034f-43c1-a067-cdea01ae163e`，规范请求摘要为 `c2603f0352083b5baa09648f17e253fd7677c455c074ce0be497f0abb29daea2`。本地脱敏回执按返回、回查分别保存合成编号和修订，未记录正文或凭据。
- 配置备份在受限目录 `.secrets/t05-r01-reader-01/before/`，前像原始字节 SHA-256 为 `bf03e9a4f78857ec1c9550b298032be9fee8d044387583c51679f66e6054707c`。按 LF 归一的旧版为 `05685fa7613d5834e347c7ab4a1b2c9748950f20992568c83848f17adda4308b`，新版为 `48dc8b74f44e8da02152ededc0b4fd96879d712b65f9db6c78f14482e08d94d3`。恢复时先对照当前版本与前像，只对该 Data ID 做条件更新并回读。如有并发变化先停。未演练回退，未确认运行中的进程已加载千问配置。
- 2810 执行前同名账号及登记数均为 0。仅通过 [run-init-manifest.sh](../scripts/deploy/run-init-manifest.sh) 的 `r01-t05-reader` 模式创建。受限目录下的 `reader` 只保存本机随机生成的数据库凭据，不能入库或输出。账号 DDL 独立提交，锁定状态先核权，核对通过后解锁登记。地址变化、部分建号或权限变化均停止。若需撤销，先确认账号归属与无在途连接，另走受管变更锁定和撤权，不改其他用户或业务表。
- 联调前后数据库快照 SHA-256 均为 `64135a1d09dcb7ca7e07506720b978f9c961739460f53774a39d0b76e9505d51`。本机归档 `runtime-logs/diagnostics/2026-12-29/live-business/` 如下。

| 文件 | SHA-256 |
| --- | --- |
| database.json | `7708144359ada702cc52a751ba9751ff3b8efc71705cb50654853e5d9dee392f` |
| business.json | `5345751b464dd9a7d40b698fef05c3afa19fdcff264ffbb91e2feddc4dd2b636` |
| postflight.json | `ebf9fcb47b19c9e9a3f4e62c548f93e856aacc902b5b8cd586325dcf5d1dab1b` |

## 安全复验

下面的命令不登录开发用户、不派发检索、不写数据库。预检生成只读回执并以 2 退出，对应 LIVE 仍阻塞。正式检索不能复用这次登录许可。

```powershell
python -I -B -X utf8 scripts/deploy/r01-nacos-sync.py check --base-ref 74830b93 --only rag-service.yaml
& 'D:/tool/Git/Git/bin/bash.exe' scripts/deploy/run-init-manifest.sh --mode r01-t05-reader --container bk-rag-dev-r01-mysql-1 --dry-run
$old = '.work/2026-12-28/live-reuse'
$out = "runtime-logs/sessions/2026-12-29/live-business/check-$([guid]::NewGuid()).json"
python -I -B -X utf8 scripts/verification/t05_live_keyword.py --candidate "$old/review" --data "$old/verified" --evidence runtime-logs/diagnostics/2026-12-29/live-reuse/business.json --out $out
```

离线逐项执行 `python -I -B -X utf8` 与下列脚本，49 项通过。另以 `scripts/deploy/test_init_manifest.py` 校验全部 276 项。实际工作台使用 JDK 17 编译运行新探针。

| 脚本目录 | 脚本与通过数 |
| --- | --- |
| scripts/verification | test_t05_live_keyword.py 6、test_t05_live_reuse.py 5、test_t05_live_plan.py 5、test_t05_live_preflight.py 3 |
| scripts/deploy | test_r01_host_agent_runner.py 7、test_retired_migration_runner.py 4、test_r01_nacos_sync.py 19 |

## 正式放行缺口

KI-443 的配置中心差异已解决。Auth、RAG 的实际修订仍是 `dd1cb724`，Agent、Listing 和 Memory 缺正式部署与注册。仍需独立复核业务候选、五服务和四组 RPC 同窗验证、RAG 单独重启与恢复证据。现有集合仍为旧 BGE，须在模型及数据操作许可、配额和恢复条件就绪后再验证目标投影。仍缺真实私有记忆许可、两种授权各两轮的 RECALL、RERANK、RETURN、DOMAIN 及完整物理预算。维持原严格通过条件。
