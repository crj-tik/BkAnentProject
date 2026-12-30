# 纯生成组合的真实 Memory 工件读写（仅测试）

`StudioMarketingMemoryArtifactFixture.open(ds, json)` 使用同一隔离 MySQL 模式 H2 数据源；从原 `sql/migrations/20261013_mysql_init_bootstrap.sql` 提取 `task_artifact_memory` 原表定义，使用原 `MemoryMetaObjectHandler`、MyBatis Mapper 及 `TaskArtifactMemoryService`。不新增或改写正式表、不启 Memory 服务及其网络。用原 `RemoteTaskArtifactStore` 时仅 mock transport 路由到这些真实服务方法，不 mock 工件内容/编号/版本。

从同一已验证候选的营销组合 CP（类已冻结，非活动 Maven target）快速复验，无需新建 Maven 缓存。在仓库根目录：

```bash
export JAVA_HOME=/path/to/jdk17
export BK_V3_MARKETING_FROZEN_CP=/private/verified-marketing-frozen/classpath
cp="$(cat "$BK_V3_MARKETING_FROZEN_CP")"
out="$(mktemp -d)"; chmod 700 "$out"
"$JAVA_HOME/bin/javac" -J-XX:ActiveProcessorCount=2 -encoding UTF-8 -parameters -proc:none \
  -cp "$cp" -d "$out" \
  memory-service/src/main/java/com/bkanent/memory/{config/MemoryMetaObjectHandler,entity/TaskArtifactMemoryEntity,mapper/TaskArtifactMemoryMapper,service/TaskArtifactMemoryService}.java \
  scripts/verification/fixtures/marketing/StudioMarketingMemoryArtifactFixture.java
"$JAVA_HOME/bin/java" -Xmx256m -XX:ActiveProcessorCount=2 \
  -Dmaven.multiModuleProjectDirectory="$PWD" -cp "$out:$cp" com.bkanent.agent.studio.StudioMarketingMemoryArtifactFixture
```

应得到 `PASS original Memory task_artifact_memory Mapper exact run/session, real UUID and persisted version`；真实库中只创建一条指定产物，回读实际内容、UUID、trace、version、createdAt，错 Run/Session 不返回该产物。以上 `$out` 是本次实际生产类及测试 helper 的独立编译 overlay，可前置于营销纯生成组合 javac/java CP；结束后只回收本次目录。

组合使用：`MemoryStoreClient.createArtifact(request)` 转到 `service.create(request)`；`listArtifactsByTask(task,session)` 转到 `service.listByTaskId(task,session)`；`findTaskArtifact(task,session,id)` 转到 `Optional.ofNullable(service.getByArtifactId(id,task,session))`。由原 `PersistArtifactsNode` 产出，实际 `SupervisorWorkflowQueryService.savedMarketingCopy` 核本人、已完成 Work/Run、同 Session 和 exact Artifact/Version 后读回；另外断言他人、错误版本、错误 Run/Session 不可读取。实际 `MemoryController` 与其鉴权 Filter 未启动，不能将受控 transport 等同真实部署网络或 Controller 跨用户鉴权联验。
