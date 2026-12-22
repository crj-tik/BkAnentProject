# r01 Windows 宿主业务 Redis ACL

**用途**　只面向 `bk-rag-dev-r01-redis-1`、原卷 `bk-rag-auth-r01_redis-data`、`127.0.0.1:6380` 和现有 r01 CA。不同于 Auth 快照写入和 Agent 授权读取身份。2026-12-21 在服务端查得原有六个身份，没有符合这两项用途的身份，新增以下两个。此后严格复用匹配的规则及凭据，遇到同名不同权、未知密码、磁盘和运行用户不一致，不接管也不轮换。

| 业务与代码 | 实际键 | Redis 7.4.11 命令 |
|---|---|---|
| `agent-rate-limit`；`SupervisorGovernanceService` → `RedisSupervisorRateLimiter`；DB 0 | `supervisor.tasks`、`supervisor.tasks.async`、`supervisor.workflows`、`supervisor.workflows.async` 分别拼接 `:user:*`、`:session:*` 或字面量 `:anonymous` | `INCR`；首次计数用 `PEXPIRE`。不授权 `INCRBY`、`EXPIRE`、`DEL` 或查询计数。 |
| `platform-ranking`；`BusinessAnalyticsServiceImpl`；模板 `REDIS_DB_BUSINESS` 默认 1 | `platform-operations:ranking:<month>:PERSONAL/STORE/REGION`，只授权这三个后缀 | `DEL`、`ZADD`、`PEXPIRE`、`ZREVRANGE … WITHSCORES`；允许 `SELECT 1`，不允许任意 `SELECT`。 |

两者仅另授 `HELLO`、`CLIENT SETINFO` 用于连接，不授 Pub/Sub、管理命令、脚本、普通 `SET/GET` 或全库遍历。Spring Data Redis **3.5.0**、Lettuce **6.5.5.RELEASE** 实测：小时 TTL 也是 `PEXPIRE`，倒序取分不是 `ZRANGE … REV`。当前 Agent 不共用 Gateway 限流键；排行榜不使用独立的 `ranking.keyPrefix` 字段，实际读取 `analytics.redis.ranking-key-prefix`。

## 开通与复验

在本工作树 Windows 宿主使用 Docker Desktop、JDK 17、Python 3；无需安装 redis-py。已有受保护的管理员和撤销凭据、r01 Redis 与 Auth 应在线，TLS 保持验链和主机名校验。如果没有最新本机构建产物，先在仓库根目录运行 `mvn -gs .mvn-settings.xml -s .mvn-settings.xml -pl agent-service,platform-operations-service,auth-service -am -DskipTests package`。

```text
python -I -B scripts/verification/host-redis/r01_acl.py --apply
python -I -B scripts/verification/host-redis/verify.py
```

- 第一条仅用于已获批的开通；不要和别的 Redis 管理变更并发执行。保留原 ACL 文件字节，仅追加缺失记录；针对在线缺失用户执行 `ACL SETUSER`，不对原用户发重置或更新。中断后用同一条命令复跑；若凭据和现场不符，应先人工核对，不要删凭据重跑。
- 不带 `--apply` 的 `r01_acl.py` 仅验证线上授权、受限交付与挂载文件冷加载，不创建账号。`verify.py` 包含这一步，再做 Windows JVM 正反例和 Auth HTTP 验证。两个身份的再次 `--apply` 也不会改密码或重写 ACL 文件。
- 四项交付在 Git 忽略的 `.secrets/host-jvm-redis/updates.env`：`AGENT_REDIS_USERNAME/PASSWORD` 和 `PLATFORM_OPERATIONS_REDIS_USERNAME/PASSWORD`。Windows DACL 仅当前账户、SYSTEM 和本地 Administrators；不要打印、提交或整文件导出给所有 JVM。由各服务启动方只取本用途的一对。脚本不填写根 `.env`，不改开关或证书。

## 验收证据与限制

- 用真实 r01 运维身份执行 `ACL WHOAMI/USERS/DRYRUN`，覆盖 12 种限流键、3 种排行键、两个用途相互越界、token/授权 head/普通域、命令和 DB 拒绝。运维身份无 `ACL LIST/GETUSER`；精确规则由实际启动文件、逐项线上断言和正确密码的实际 TLS 连接交叉确认。
- Windows JVM 直连：限流首次成功、第二次拒绝、过窗重开；排行对 UUID 测试月份重建三类榜并读回名次与分数，禁止伪装成成功的 MySQL 回退；客户端监听器只记录成功命令名。八项实际越域/越命令操作必须收到服务端 `NOPERM`，不是超时、认证失败或 `PING` 成功。
- 原 `auth-revocation` 身份未扩大。宿主 `AuthTokenService` + `RedisTokenRevocationStore` 使用临时签名密钥、真实 Redis：有效 token → 撤销后无效，`SET` 带 TTL，`EXISTS` 证实撤销键出现和自然消失。运行中的 Auth 另以原测试账号验证 `/auth/login` 和 `/auth/me`，拒绝无效及错类型 token；不注销或轮换共享账号会话。限流和排行 fixture 也逐键清除并确认消失。
- **持久性：**检查运行容器 `--aclfile`、实际绑定源和容器内文件摘要。相同镜像 ID 临时 Redis 用该目录的只读挂载冷启动，认证后验证两项授权；不发布端口、不挂共享 `/data` 或 TLS 私钥，退出即移除。共享 Redis 未重启，未执行全局 `ACL SAVE/LOAD`；这是同文件冷加载证据，不是共享实例灾备或整栈重启演练。
- Redis ACL 是**命令和键**边界，不是逻辑 DB 隔离。平台连接仍从 DB 0 握手，获权选择 DB 1；在默认 DB 上相同命名模式也受同一套规则。Redis 7.4 支持此处的 `+select|1` 首参数规则，但不保证后续大版本继续支持。ACL 也不能限定 `PEXPIRE` 的时长或强制 `WITHSCORES`。修改入口、前缀、数据库、驱动或 Redis 版本后应重新验收。未启动 Agent/平台整服务，未验证业务 HTTP/RPC、真实 SQL 数据、健康探针所需额外权限、模型或 Dubbo。
