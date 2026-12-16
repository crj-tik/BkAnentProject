# 3.9：原作者待审图文显式跟版（仅隔离复跑）

该补丁仅用于另建的合成回环工作树，不应用到当前开发分支或生产，不开启 RocketMQ、渠道登录、扫码或投递。保留工作树原有仅单回环网卡的检查；普通用户启动。HTTP、MySQL、Redis 与浏览器只用 `127.0.0.1`；只有 Dubbo 明确绑定、注册 `::1`，读取内核监听表通过后才发第一条接口请求。启动进程不得带真实账号、配置或密钥。

1. 另建后端精确 `7977cf3f3f31a1d5446c6b916cd91de739a4305c` 工作树，按照《房源营销发布验收》中的打包演习准备七服务、MySQL 8.4.11（223 条受管迁移）、Redis 以及合成图片端口依赖。仅替换其中 Marketing JAR 为从 `5fd43033adec26d2ffc7924a4412480395d4796a` 独立构建的制品；这不是 `781592d` 的整包验收。保留可核对的本次制品 SHA。补丁从该独立后端工作树根目录执行 `git apply --check <绝对补丁路径>` 后 `git apply <绝对补丁路径>`；不得把补丁应用到真实环境。
2. 提供您有权读取的前端静态构建目录 `STUDIO_DIST` 与作者待审跟版浏览器探针 `FRONTEND_BROWSER_HOOK`。探针的两个参数是回环 Gateway 端口与本轮合成密码文件路径；stdin JSON 提供 `runId`、`oldRef`、`old`、`new`、`approvalId`、合成作者/旁人身份、真实合成房源及同一合成文案。浏览器仅桥接本轮 Gateway，必须中止所有非本地来源请求。密码由 runner 临时合成，只供探针私下读取，不写入仓库或输出日志。
3. 在执行器已隔离且无其它栈时启动，下面各变量须为该次独立合成演习的本地路径。不要将这段改成对共享或生产地址调用：

```bash
test "$(id -u)" != 0
test "$(awk -F: 'NR>2 {gsub(/ /,"",$1);print $1}' /proc/net/dev)" = lo
env -i HOME="$HOME" PATH="$PATH" JAVA_HOME="$JAVA_HOME" LANG=C.UTF-8 \
  BK_CUTOVER_MYSQL_BASEDIR="$BK_CUTOVER_MYSQL_BASEDIR" \
  BK_CUTOVER_LIBAIO_DIR="$BK_CUTOVER_LIBAIO_DIR" \
  BK_SALE_REDIS_SERVER="$BK_SALE_REDIS_SERVER" \
  BK_SALE_REDIS_LIBRARY_PATH="$BK_SALE_REDIS_LIBRARY_PATH" \
  BK_LISTING_SOURCE_LOGDIR="$BK_LISTING_SOURCE_LOGDIR" BK_REHEARSAL_HEALTH_SECONDS=175 \
  BK_FRONT_AUTHOR_PENDING_BROWSER="$FRONTEND_BROWSER_HOOK" \
  STUDIO_DIST="$STUDIO_DIST" PLAYWRIGHT_MODULE="$PLAYWRIGHT_MODULE" CHROMIUM_BIN="$CHROMIUM_BIN" \
  bash scripts/verification/run-packaged-listing-source-rehearsal.sh --actual-sale-mq-mysql-full
```

该 runner 旧模式名包含 `mq`，但此专用探针明确阻止该模式启动 Broker，并验证消息地址、主题均为空；渠道登录、自动投递和失权外联保持关闭。跑完需要 **退出码 0**，并看到：

- `REAL_AUTHOR_ISOLATED_EXACT_LOOPBACK_LISTENERS_OK`
- `REAL_IMAGE_AUTHOR_PENDING_OWN_DRAFT_EXPLICIT_SINGLE_REVISION_OK`
- `REAL_AUTHOR_PENDING_DRAFT_EXPLICIT_SAVE_NO_DECISION_OK`
- `REAL_AUTHOR_PENDING_COLD_ORIGINAL_RECEIPT_AND_ONE_UNSUBMITTED_REVISION_ZERO_DELIVERY_OK`

验证的是：合成原作者本人真实创建房源、独立审批后生成待审图文；同一作者把图库同 UUID 从 v1 显式发布到 v2，普通待审返回精确的本人另存资格，经真实 Chromium 另存且只新增一稿版。异人拒读，旧批准操作被拒，旧送审原键仍对应原版。暖/冷原生只读核：原回执摘要相同、后继只有一版且尚未送审，审核决定、批准、发布计划、投递均为零。不是自动跟版、Broker 入队、站外实发或预发部署的证明，不改变 OpenSpec 勾选。

补丁 SHA-256：`14f3d1391b665ef06e23f19df18ebef66af30611e3a5083c46c15180213a510c`。已从封存公开基线应用并逐字节比对七个脚本与实际通过版本一致。
