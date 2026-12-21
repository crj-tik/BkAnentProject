# 免费托管检索验证单 RAG-FREE-001

**2026-12-21 已结案。本轮仅验收离线结果，无待执行项。**

| 验收项 | 结论 |
| --- | --- |
| 离线测试 `FreeSearchProbeTest` | 12/12 通过，0 失败，0 错误，0 跳过 |
| 真实只读检查 `check` | 不在本轮范围内，未执行 |
| 临时写入 `smoke` | 不在本轮范围内，未执行 |
| 云端连接与资源 | 未连接 Aiven 或 Zilliz，未创建资源，无需清理 |

离线用例使用模拟响应，结果仅覆盖本地协议和过滤逻辑，不能据此判定云端可用。现有开发、RAG-ENV-001 修订 4 和 T05 保持原计划。本单不作为主线的前置条件或基线验收证据。

<details>
<summary>原验证方案与复现说明（归档，以下步骤不再派发）</summary>


## 1. 确认边界

- 本单只验证房源开发组的检索协议、价格边界、上下架过滤和资源回收。保留现有 Milvus、Elasticsearch、33 个空间、索引方式、模型配置和对外契约。不要把测试地址填进 Nacos、Docker 或其他服务。
- 一次只测一家。先在服务商控制台人工确认专用实例属于免费计划，未启用自动升级、超额付费或收费附加项。无法确认、需要开通付费、需要操作其他任务的资源或网络受限时，记录 BLOCKED。禁止擅自注册、付费或迁移数据。测试程序无法核实账单。
- [Zilliz 集合限制](https://docs.zilliz.com.cn/docs/faq-collection)及[快速建集合](https://docs.zilliz.com.cn/reference/restful/create-collection-v2)适用于本次单集合验证，不能据此推断原有多集合布置可以直接迁移。[Aiven 免费计划](https://aiven.io/docs/products/opensearch/concepts/opensearch-free-tier)仅使用一个临时索引，按 [OpenSearch 建索引接口](https://docs.opensearch.org/latest/api-reference/index-apis/create-index/)指定一个主分片、零副本。通过该 REST 测试不能证明现有 Elasticsearch Java 客户端兼容。
- 从 `origin/codex/upgrade-isolated-rag-retrieval` 取得提测单标注的完整提交，在**独立工作树**运行。用 `git rev-parse HEAD` 和 `git status --short` 核对提交与工作树。禁止切换、清理其他任务目录，禁止在修订 4 的原版 A 工作树执行。没有独立资源就排队。

## 2. 先造数据，离线核对

在仓库根目录使用 Java 17 和项目 Maven 设置。下列命令使用已有依赖缓存。缺依赖时按项目常规方式预热缓存后重试。无需启动 Spring、Docker 或本地模型。

```powershell
mvn -o -gs .mvn-settings.xml -s .mvn-settings.xml -pl rag-service -am "-Dtest=FreeSearchProbeTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
```

必须看到 `FreeSearchProbeTest` 运行 12 项且全部通过。离线测试和每次真实验证都会先在全新测试临时目录生成 `listing-53901-v1/dev`，执行数据审计，再提取同小区的三套合成房源。审计或样本校验失败即停止。不得访问封存组、真实房源、聊天记录或模型 API。

| 临时 ID | 在售 | 总价（元） | 用途 |
| --- | --- | --- | --- |
| 1 | 是 | 3,510,000 | 预算上限，必须保留 |
| 2 | 是 | 3,510,001 | 超预算一元，必须排除 |
| 3 | 否 | 3,514,000 | 检验下架过滤 |

Zilliz 使用固定的 1024 维合成向量和 COSINE。Aiven 使用合成小区名查询。三次查询依次要求返回 ID 集合 `{1,2,3}`、`{1,2}`、`{1}`，分别检验完整写入、仅在售、在售且不超过 351 万元。任一漏项、越界、重复、无效分数或 OpenSearch 部分失败都判失败。结果不用于判断中文分词、语义召回、排序质量、业务授权或性能。

## 3. 可选的真实验证

仅在专用临时终端通过安全方式注入本次测试变量，不在命令行、仓库或回执放入密钥。不得使用生产凭据。关闭调试及 HTTP 报文日志，保留 TLS 校验。证书不受信任时中止并核对供应商 CA。

| 变量 | 填写条件 |
| --- | --- |
| `RAG_FREE_PLAN_CONFIRMED` | 人工确认上述免费条件、专用空实例和测试权限后才设置为 `true` |
| `RAG_FREE_ZILLIZ_URL`、`RAG_FREE_ZILLIZ_TOKEN` | 仅 Zilliz。填控制台 Serverless HTTPS 端点与独立测试令牌，使用默认数据库。写入前程序会检查集合列表为空 |
| `RAG_FREE_AIVEN_URL`、`RAG_FREE_AIVEN_USER`、`RAG_FREE_AIVEN_PASSWORD` | 仅 Aiven。填独立 HTTPS 服务地址和端口、用户名、密码。人工确认专用空实例，不扫描其他索引 |
| `RAG_FREE_TEMP_WRITES` | 只读阶段保持未设置。另获临时写入和清理许可后，才在本次终端设为 `true` |

地址不可包含账号、密码、子路径、查询参数或片段。仅允许公开 HTTPS 服务域名，禁止改用内部代理地址、跳过证书或关闭出口校验。保留服务端原始权限设置。

**第一步只读。** 以下以 Zilliz 为例。改测 Aiven 时将两条命令的 `zilliz` 改为 `aiven` 并单独执行。Zilliz 仅列出集合，Aiven 仅读取根路径确认 OpenSearch 标识。只读成功不证明具备写入权限。

```powershell
mvn -o -gs .mvn-settings.xml -s .mvn-settings.xml -pl rag-service -am "-Dtest=FreeSearchCloudIT" "-Dsurefire.failIfNoSpecifiedTests=false" "-Drag.free.provider=zilliz" "-Drag.free.mode=check" test
```

**第二步临时写入。** 只读通过、获得写入许可且设置临时写入开关后执行。每次只创建一个随机命名的 `rag_probe_<32位随机十六进制串>` 资源。写入三条记录，执行三轮检索。仅对本次已确认创建的资源发出删除请求，检索失败也会尝试清理。不要并发运行。结束后关闭临时终端。

```powershell
mvn -o -gs .mvn-settings.xml -s .mvn-settings.xml -pl rag-service -am "-Dtest=FreeSearchCloudIT" "-Dsurefire.failIfNoSpecifiedTests=false" "-Drag.free.provider=zilliz" "-Drag.free.mode=smoke" test
```

## 4. 判定和交接

每条真实命令必须看到 `FreeSearchCloudIT` 运行一项、无跳过、对应供应商和模式的 `result=PASS`。只读要求 `stage=check cleanup=none`，写入要求 `stage=complete cleanup=done` 并在控制台核实临时资源消失。仅 Maven 构建成功或离线测试通过不能填写真实通过。

若 `cleanup=inspect`、`cleanup=failed` 或进程异常退出，暂停重试。结合本次资源名、实例、创建时间与审计记录核实归属，无法核实则报告阻塞。禁止按前缀批量删除。只回传以下脱敏内容，不附带完整日志、地址、请求头或响应正文。

```text
RAG-FREE-001 | 工作树提交 SHA | 时间及时区 | 供应商
免费条件已人工核对 | 数据版本 | 离线测试通过数
check PASS/FAIL/BLOCKED | 阶段 | 错误类型或状态码
smoke PASS/FAIL/BLOCKED/未授权 | 阶段 | cleanup | 临时资源名及控制台复核结果
剩余阻塞 | 是否影响其他任务
```

本地收到回执后按提交、数据、模式、清理证据分别核对。结果只用于判断是否值得进一步适配，不改变 T05 准入条件，不触发上线、切换或合并。

</details>
