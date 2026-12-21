# 在 Docker 私网开发 RAG

r01 上日常 RAG 开发和 ES 联调使用 `rag-workbench`。它与已运行的 `rag-service` 是两个容器：工作台编译当前源码并连接开发依赖，业务容器继续运行原制品。**构建工作台不会部署新业务容器**，也不需要启动 IDEA、宿主 JVM 或 Windows 网络转发。

## 进入工作台

仓库根目录执行，PowerShell、Git Bash 都可用。前置条件是 r01 基础栈及其 `bk-rag-dev-r01_bk` 网络已存在；不要随手创建另一张同名网络来代替。

```sh
docker compose --env-file docker/dev-infra/rag-workbench.env -p bk-rag-workbench-r01 -f docker/dev-infra/rag-workbench.yml up -d rag-workbench
docker exec -it bk-rag-workbench-r01-rag-workbench-1 sh
```

现在位于容器的 `/workspace`：

```sh
# 首次或修改 common 后：先安装父 POM 和 common，再测试并打包 rag-service。
sh build-rag.sh
# 用刚构建的 JAR 运行生产 HC4/schema/关键词检索检查（无需模型 Key）。
sh scripts/verification/rag-workbench-es.sh
# 单独迭代 RAG 模块，例如执行指定单测：
mvn -f rag-service/pom.xml -Dtest=RrfFusionTest test
```

开发 AI 可从宿主**直接执行容器命令**，不必进入交互式 shell：

```sh
docker exec bk-rag-workbench-r01-rag-workbench-1 sh build-rag.sh
docker exec bk-rag-workbench-r01-rag-workbench-1 sh scripts/verification/rag-workbench-es.sh
```

工作台使用仓库固定的 Maven 3.9.9 / JDK 17 镜像；`common/src`、`rag-service/src` 双向映射，容器中修改即修改当前工作树，注意不要覆盖并行会话的代码。POM、Maven settings、RAG Nacos 模板和 ES 验证入口只读。两个模块的 `target/` 和 Maven 缓存位于本工作台独有的 Docker 卷，不覆盖宿主 `target/` 或现有服务。首次构建需要从配置的 Maven 仓库取得依赖；此工作台只挂了两个模块，不用于跑全仓 reactor。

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

验证脚本只访问固定的 `elasticsearch:9200` 和受管模板中的 `listing.knowledge`，使用实际 RAG ES HC4 客户端、映射校验和 `ElasticsearchProjectionStore.search`。产品头、索引和 mapping 应匹配；以合成标识做关键词查询，不读取或展示实际业务正文。记录 `artifact=workspace-target` 表示运行的是容器当前源码构建的制品；零命中是查询成功，不是召回质量、混合检索或 T05 验收。此路径不启动第二个 RAG provider，不触发 embedding/rerank、建索引或回填。

这是**开发容器内**的联通，不是 KI-420 的 Windows 原生连接修复。ES 保持原宿主发布 `127.0.0.1:9200`，无需对局域网开放。Docker 私网中的 ES 本身未启用用户鉴权；只让可信开发容器加入，不能把这个只读检查误当成对整个 ES 的写权限隔离。

## 停止

```sh
docker compose --env-file docker/dev-infra/rag-workbench.env -p bk-rag-workbench-r01 -f docker/dev-infra/rag-workbench.yml stop
```

需要释放 workbench 容器时，用同一命令的 `down`，不要加 `-v`；保留开发缓存与制品。要撤掉 r01 核心网络，先停并移除使用该外部网络的工作台；日常开发不用停止 ES、MySQL 或其他服务。
