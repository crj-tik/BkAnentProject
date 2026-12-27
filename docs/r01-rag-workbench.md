# 在 Docker 私网开发 RAG

r01 上日常 RAG 开发和 ES 联调使用 `rag-workbench`。它与已运行的 `rag-service` 是两个容器：工作台编译当前源码并连接开发依赖，业务容器继续运行原制品。**构建工作台不会部署新业务容器**，也不需要启动 IDEA、宿主 JVM 或 Windows 网络转发。

## 进入工作台

仓库根目录执行，PowerShell、Git Bash 都可用。前置条件是[统一项目](r01-dev-infrastructure.md)的本机文件、原网络与原卷均在。工作台由 `bk-rag-dev-r01` 直接管理，不再单独启动旧工作台项目。

```sh
docker compose up -d --wait
docker compose ps -a
docker compose exec rag-workbench sh
```

现在位于容器的 `/workspace`：

```sh
# 使用已有缓存离线安装父 POM、common，再跑五类契约测试并打包 rag-service。
sh build-rag.sh
# 用刚构建的 JAR 运行生产 HC4/schema/关键词检索检查（无需模型 Key）。
sh scripts/verification/rag-workbench-es.sh
# 单独迭代 RAG 模块，例如执行指定单测：
mvn -f rag-service/pom.xml -Dtest=RrfFusionTest test
```

也可以从宿主直接复测。第二条在宿主调度工作台内的一次性进程，需要 Python 3。

```sh
docker compose exec -T rag-workbench sh build-rag.sh
python -I -B scripts/verification/r01-workbench.py
docker compose exec -T rag-workbench sh scripts/verification/rag-workbench-es.sh
```

工作台使用固定的 Maven 3.9.9 / JDK 17 镜像。`common/src`、`rag-service/src` 双向映射，容器中修改即修改当前工作树。POM、Maven settings、RAG Nacos 模板和验证入口只读。两个模块的 `target/` 和 Maven 缓存使用原 Docker 卷，不覆盖宿主产物。依赖变化时可显式传 Maven 参数，例如 `sh build-rag.sh -Dtest=RrfFusionTest package`，这只复测融合单测。不要用工作台跑全仓 reactor。

仓库原件 `sql/migrations/20261012_rag_control.sql` 只读挂在 `/workspace/sql/migrations/20261012_rag_control.sql`。缺失会阻止创建工作台。回放夹具用该文件在测试进程的 H2 建表，不对开发 MySQL 执行迁移。

### 默认契约测试

2026-12-22 在统一项目执行无参数 `sh build-rag.sh`，选择器为 `-Dtest=RagBusinessContractTest,RagLocalReplayTest,RagMemoryReplayTest,RagOfflineScoreTest,RrfFusionTest`，目标为 `package`。Surefire 依次为 18、23、11、13、3 项，合计 **68 项，失败 0，错误 0，跳过 0**，Spring Boot 打包成功。复测以当次控制台汇总和对应的 `rag-service/target/surefire-reports` 为准。单独跑 `RrfFusionTest` 仅 3 项。未执行 T05-DEV 真双路或两轮回放。

## 容器中的地址

| 依赖 | 工作台访问地址 |
|---|---|
| Elasticsearch | `http://elasticsearch:9200` |
| Milvus | `milvus:19530` |
| Nacos | `nacos:8848`，命名空间 `BK-AGENT`、分组 `DEFAULT_GROUP` |
| 已部署的 RAG / Auth | `http://rag-service:9018` / `http://auth-service:9101` |
| MySQL / Redis | `mysql:3306` / `redis:6380`（Redis 需本环境的 TLS 和对应身份） |

必须用服务名而非启动时看到的容器 IP。工作台的 `127.0.0.1` 指工作台自身，不是 ES，也不是 Windows。为了能连接网络，**不需要**把根 `.env`、`.secrets`、整个仓库或 Docker socket 挂进去。工作台默认不注入模型 Key、数据库密码、签名材料或 `BK_HOST_DUBBO_*` 宿主适配开关。能解析服务名不等于已获得业务权限；需要真实签名调用时走对应服务已有的授权入口。

## ES 检查到底验证什么

`r01-workbench.py` 先检查工作台和 MySQL 的服务别名、项目、网络、工作目录与卷。在工作台用 HTTP 回读 Nacos 模板，按模板比对 33 个 ES 索引与 33 个 Milvus 集合，并检查 etcd、两个 MinIO、Auth/RAG 就绪与 MCP 匿名拒绝。仅 JDBC 进程从标准输入取得 `rag_runtime` 口令，要求 TLS、两张控制表可读、授权集合准确，且拒绝读取迁移账本。管理员核对账本另在 MySQL 内执行。

验证脚本只访问固定的 `elasticsearch:9200` 和受管模板中的 `listing.knowledge`，使用实际 RAG ES HC4 客户端、映射校验和 `ElasticsearchProjectionStore.search`。产品头、索引和 mapping 应匹配；以合成标识做关键词查询，不读取或展示实际业务正文。记录 `artifact=workspace-target` 表示运行的是容器当前源码构建的制品；零命中是查询成功，不是召回质量、混合检索或 T05 验收。此路径不启动第二个 RAG provider，不触发 embedding/rerank、建索引或回填。

这是**开发容器内**的联通，不是 KI-420 的 Windows 原生连接修复。ES 保持原宿主发布 `127.0.0.1:9200`，无需对局域网开放。Docker 私网中的 ES 本身未启用用户鉴权；只让可信开发容器加入，不能把这个只读检查误当成对整个 ES 的写权限隔离。

## 停止

```sh
docker compose stop rag-workbench
docker compose up -d --wait rag-workbench
```

以上只操作工作台。整组停止用 `docker compose stop`。保留网络、缓存与制品，不执行项目级清理。

## T05-DEV 原版独立回放

已有开发组数据时使用 `python -I -B scripts/verification/r01-t05.py --verify-loaded`，逐个核验账本、ES 和 Milvus。此模式与写入授权互斥，数据库连接只读，模型限额为零。离线差异复算及当前停止条件见[本次诊断](rag-t05-dev-r01-report.md)。

从仓库根目录运行 `python -I -B scripts/verification/r01-t05.py`。默认只做原版离线测试与**空库预检**，要求 r01 房源索引、向量集合和两张控制表为空。它校验工作台和三端卷归属、编译冻结版 A、核实 dev 摘要、模板、原版 ES 和 Milvus schema，逐个签名查状态。模型限额为零。预检目录用完删除。已装载的窗口不要再执行空库预检。完整模块回归入口见 KI-424。

真实执行需要[执行单](rag-t05-001-handoff.md)的逐项授权。先记录空库、原索引 UUID、集合 ID、结构、迁移清单和镜像，确认专用、无其他写入者且没有自动补偿。空库恢复以同版受管清单在独立空卷初始化、经授权建同版空间并重验空水位为准。保留原卷与失败现场，不手改账本或清理他人资源。

实际调用为 `python -I -B scripts/verification/r01-t05.py --approval <本机许可记录路径>`。记录只放在本次忽略目录，字段如下。该文件记录已收到的许可，本身不能替代许可。

- `task` 固定为 `RAG-T05-001`，`base` 是 A 的完整 SHA，`tools` 是本次干净工具提交，`window` 是不可复用的编号。
- `r01Exclusive`、`restoreVerified`、`index`、`lag`、`stale`、`devExport`、`embedding`、`rerank`、`freeQuota`、`twoModes` 必须逐项核实。实际步骤仅适用于这组完整许可。
- `maxAttempts` 为不超过 1300 的正整数，`expiresEpoch` 为两小时内的截止 Unix 秒。探针与 Spring 客户端重试共计，不得通过重启重置。同号重入、额度或时间不足、拒绝外发、水位异常、回放差异均停止。只在一次性 Java 进程通过标准输入传入受限数据库口令与模型 Key。

实跑目录由控制台打印。`rag-service/target/` 下的 `models.log` 记录每次出站尝试的时间、用途和正文载荷字节数，`reports/` 内按授权模式分轮记录轨迹、计分、重复比较及健康模式组合。RECALL 是融合后重排输入，路内名次与原分在各次调用的有序 ranks。可见性校验计数不能代替完整 SQL 统计。只导出脱敏汇总。进程内签名调用、业务契约及离线 Memory 许可检查不能代替 T05-LIVE。未完成两轮或出现硬违例不解锁增强开发。

### 逐题模型证据

从[第二次实测](rag-t05-dev-r01-replay02.md)起，`conditions.json` 用 `modelEvidence=sha256-f32be-milvus-v2` 声明格式。每题轨迹的 `observed.modelEvidence` 保存三组按调用次序排列的 SHA-256 摘要，关联本题的请求号及 RPC 编号。只在评测代码采集，不额外发请求。摘要留在本机。

| 字段 | 取值位置 | 比较含义 |
|---|---|---|
| `embeddingRequests` | 通过模型、用途和题目校验的 HTTP 请求体字节 | 区分输入变化与同一输入返回不同向量 |
| `queryVectors` | Spring AI 实际返回的 1024 个有限 float，按原顺序以大端 Float32 编码 | 不受响应 JSON 排版及额外元数据影响。相同向量仍有路内分数或次序差异时，继续查向量检索路径和索引状态 |
| `rerankRequests` | 核对本题查询和完整候选正文顺序后的 HTTP 请求体字节，空池无调用 | 同时核对版本及证据，只在输入一致的组内统计独立的重排波动 |

模型总尝试数仍含探针和索引，逐题摘要排除这两类调用。手工复核用 `python -I -B scripts/verification/r01-t05-audit.py <reports目录> legacy`，版本化授权使用 `versioned`。仅对无重试的正常双路样本做归因统计，遇到证据缺失、次数不符或无法识别的格式会中止。历史轨迹未声明且未采集时，结果为 `modelEvidence: null`。旧版 `sha256-f32be-v1` 只有逐题摘要，不补写逐调用或 SDK 状态。

复算报告中，`embedding` 分列请求变化、相同请求向量变化、相同请求向量相同三组的路内分数和排序变化。`rerank` 区分请求变化、空池状态变化、请求相同但证据不同以及二者均相同。两轮都为空池的题不进入重排统计。摘要仅辅助定位观察到差异的环节，不能证明供应商内部原因，也不替代 `RagOfflineScore --repeat` 的逐题全池核对。KI-425 的[首次实测](rag-t05-dev-r01-report.md)早于摘要采集功能，查看[第二次实测](rag-t05-dev-r01-replay02.md)可按调用编号核对向量、Milvus 结果及重排原分。

### 每次请求、响应和 Milvus 查询的关联

归档时将 `models.log`、`models.log.jsonl` 放在 `reports/` 的同级目录。新日志从首个探针起逐行追加，每行含时间、阶段、窗口内的 `callId` 和当前 `rpcRequestId`。用题号在各轮 `traces.json` 中找到 RPC 编号，再按 RPC 编号找出该题全部调用。独立探针和装载无检索 RPC，用 `callId` 关联预算日志中从 1 起算的行号。每次客户端重试单独计数。调用中断时保留已写入行，不续写或补造。

| 阶段 | 落盘证据 |
|---|---|
| `REQUEST` | 发送前登记用途、模型名、请求体字节数及摘要。包括探针、房源建索引、质量轮和兼容矩阵 |
| `HTTP` | 响应状态码、取得响应头的耗时及可用的平台追踪号。只接受 `x-siliconcloud-trace-id` 中的 32 位十六进制串或标准 UUID，其他非空值只留摘要。不新增外发头 |
| `OUTPUT` | 原客户端实际解析的数值摘要及数量。所有成功向量调用按 1024 维 Float32 记录。重排原分恢复到请求候选顺序后按大端 Float64 记录。只取业务数值，排除追踪号等元数据对比较的影响 |
| `MILVUS_REQUEST` | 对同一检索线程收到的查询向量只关联一次。核实 SDK 的实际向量摘要、库、集合、字段、相似度、K、一致性、时间戳、舍入设置、过滤及搜索参数摘要 |
| `MILVUS_RESULT` | SDK 状态、可用的服务端返回码、耗时、查询数、命中数、有序 ID 和分数摘要。缺少服务端状态时保留 null。这里记录的是 SDK 的一次 search，未观测其内部 gRPC 重试、分段或副本调度 |

网络异常、解析失败、向量不符和 SDK 异常分别留 `TRANSPORT_ERROR`、`OUTPUT_ERROR`、`MILVUS_MISMATCH` 和 `MILVUS_ERROR`。非成功 HTTP 状态或 SDK 错误保留实际返回码。失败无有效向量时不写占位向量。不中途读取第二次响应，不保存原始向量、提示正文、认证头、查询表达式或异常消息。原日志只在本机留存。同步写入会增加评测耗时，应使用同一工具版本复跑两轮。

### 怎样判断下一步

复算先核对预算、请求、响应、模型输出、SDK 及题目是否相互对应。窗口汇总 `modelEvidence.window` 按用途统计同一请求出现多次的组数和其中数值输出变化的组数，包含探针。两轮逐题的 `modelEvidence.milvus` 另外统计 SDK 参数变化、参数相同但向量变化，以及输入均相同时的有序 ID、分数和数量变化。

1. 请求摘要不同，先检查正文顺序、序列化及模型配置。重排上游池已变时，先追查向量路。
2. 请求摘要相同而查询向量或重排原分变化，用时间和平台追踪号核查执行版本、数值精度、批处理和节点条件。硅基流动的[向量接口](https://docs.siliconflow.cn/docs/api/embeddings-post)和[重排接口](https://docs.siliconflow.cn/docs/api/rerank-post)提供追踪号，未列出固定随机种子或固定推理节点的请求参数。能否约束执行条件需由服务方确认。
3. 向量及 SDK 参数相同而原始返回有变化，先核对集合、索引及加载状态、并发写入和分段变化。SDK 有序分数变化可能来自候选换序，须结合原始 ID 顺序和按候选配对的分数差异判断。
4. 取得可复现条件和新授权后按冻结配置重做完整两轮。更换模型、部署或配置应单独登记新条件。禁止缓存旧响应、对分数取整、挑选轮次或削减比较池。单独的诊断记录不能代替 T05-DEV 验收。

### 千问 2560 维回放

[本轮条件与只读复核](rag-t05-dev-r01-qwen03.md)使用 `RagQwenParameterProbe` 对同一开发题做三组各 20 次真实对照，随后在独立模型组合下完成 4 次确认。执行单的 `previousAttempts` 计入这 64 次，后续预算最多 1236 次。只有独立获准的窗口可以重新实测。

`r01-t05-qwen.py` 的创建、执行和只读复核须同选 `--base64-2560`，分别核对专用确认值、映射和目标。审计器按 `sha256-f32be-milvus-qwen-b64-v4` 验证原始小端字节与客户端向量变化是否一致。只读复核不调用模型。省略开关仍对应原 1024 维流程，不能跨配置复用凭据确认值或验收报告。
