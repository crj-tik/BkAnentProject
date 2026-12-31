# V3 房源登记、核对、提审与独立审核：仅测试回环

需要 Java 17、Python 3、Bash，及同一候选版本四域成功编译后的 test/classes 和 Surefire XML。真实 Auth/Agent/Listing/Customer 分别使用隔离 H2；本机 Tomcat 接收 V3 与原 Listing 管理 HTTP。受控前端会话菜单、业主选择、模型和异步调度不代表生产。原 Agent 普通入口需要签发并持久绑定 Run；原目标事务提交后才在单独工作线程使用该 Run 的短租约，调用产品的无参数 capability callback。完整 Supervisor 图的 Guard/ApprovalGate/ExecuteTool 由另项图级回归验证，本组合不表示该图的每一节点在浏览器轮次均运行。RPC 使用同 JVM 真实服务实现与正式签名/验签方式，不声称发出了 Dubbo 网络包，无生产账号、外部模型或 MySQL 部署。

## 前置

在同一候选的独立 checkout 从仓库根运行。四个报告均须实际通过，补齐所有模块的测试类（不选跨服务 IT，跨域在随后原生组合中运行）。需要不能自附加的 JVM 时，先确定本地 Maven 使用的 Byte Buddy Agent 路径，再设 `-DargLine="-javaagent:/.../byte-buddy-agent-....jar"`。

    mvn -pl agent-service,listing-master-service,customer-service,auth-service -am \
      -Dtest=StudioListingSubmissionExecutionTest,StudioListingApplicationSubmitTest,StudioListingOwnerProofTest,StudioListingSubmissionBindingTest \
      -Dsurefire.failIfNoSpecifiedTests=false test

## 复跑

    export JAVA_HOME=/path/to/jdk17
    scripts/acceptance/studio-v3-listing-chain/smoke.sh

默认以脚本所在 Git 工作树顶层为根；也可显式传仓库根路径或 `BK_V3_REPO`。每轮只读同树中四个**指定且通过**的报告、指定主类/测试类及已解析依赖；构建与受管迁移均冻结到本轮新建的 0700 临时目录，不复用旧类，不改源码或 Maven 缓存。结束后仅回收本轮临时构建。prepare.sh 可独立打印新冻结目录供检查；独立运行时其目录应由调用者自行回收。

若需与前端同轮联验，将本目录的服务与前端 Chromium 在**同一网络命名空间**启动。先创建 0700 私有目录，通过 BK_V3_HTTP_FIXTURE_DIR 指定；等待其 0600 ready.json 出现后，把这一路径交给前端的 V3_LOOPBACK_FIXTURE。另需设置前端静态服务地址 STUDIO_TEST_ORIGIN，并按前端仓库说明启动 tests/studio-conversation-v3-listing.loopback.mjs。ready.json 有两个不同角色的临时凭据及模拟撤权触发票据，不应打印或复制。测试结束后删除 ready.json；服务清理临时私钥，写出仅包含真实行数与状态的 evidence.json，然后自行停止。完整浏览器正向+负例期望：两套受控登记（其中一套仅用于撤权负例）、1 个申请、1 个审核记录、撤权目标 0 申请；同一编号申请人 123，独立审核员 456，结果 APPROVED/ON_SALE。纯 HTTP smoke 只用一套登记，不是浏览器验收。

## 实证边界

- 房源由原登记 Controller/Service/MyBatis 分配编号、管理版本。首次登记的业主选择和初验为受控；提交申请的正式 OWNER 核对与批准复核均落到真实 Customer Provider 的 H2 角色事实。
- 两个角色均从真实 Auth 测试库读取；工作/执行与独立单操作签发走真实权限仓库和签名。仅调用本轮测试数据，撤权通过原角色变更落账，不增加业务端点。UI 选择令牌仅用于隔离网关选择对应的既有实际测试身份。
- read-only Work 与申请 Work 不合并；真实受理不代表已在售，只有原审核员单据成功才允许出现 ON_SALE。
- ready 文件、密钥、日志、classes/、freeze/、classpath、Maven 缓存和测试数据**不入库**。保留复验源码、环境要求以及必要时的去密断言摘要即可。

## 独立真实 Supervisor 图验收（不是上方受控 callback 的浏览器替代）

默认 `gate` 保留候选产品自身的 requireApproval；脚本不修改产品上下文及权限，不绕开 Gate。模型只提议一次确切已授权工具；测试异步调度器在原 Work/Run 事务提交后，携带原 Auth 已持久签发的作用域调用真实 Runner。真实 Graph 执行 PrepareContext/Model/Dispatch/GuardCall/ApprovalGate，数据库保存原 checkpoint、工具调用、独立审批 claim 和事件审计。真实原 AgentController 的状态/审批接口接入相同网关和纯角色校验。若 Gate 等待，原申请/审核必须仍为零；他人/旧版本拒绝不得推进，原本人拒绝应由原恢复链终止，重放只读原决定。

    scripts/acceptance/studio-v3-listing-chain/graph-smoke.sh

当候选产品自身已明确采用确切目的直联时，可用 `BK_V3_LISTING_GRAPH_MODE=direct` 跑同一真实图直到 ExecuteTool、实际受理、原独立审核及 ON_SALE；未采用直联的候选应失败而非更改测试产品逻辑。显式治理审批测试用 `BK_V3_LISTING_GRAPH_MODE=governance` 安装原治理配置中的 a2a:listing-agent，仅等门禁并走真实拒绝，不解除治理。显式治理同意的正例使用 `BK_V3_LISTING_GRAPH_MODE=governance-approve`：保持原真实批准门，错主体及错版拒绝，实际原 callback 同键重放不产生重复申请，仍由原独立审核员核实上架。各模式都由真实原状态/域行数与停机证据双重判定。仅模型、记忆、测试调度、隔离票据以及外部能力/Redis 不在本轮环境内；签名、绑定、图状态机、原审批、Listing/Customer 提供者及原表是真实代码。独立 H2/同 JVM 不代替目标 MySQL、网关、Redis 或 Dubbo 网络部署。

### V3 冻范围与原 V1 普通工作对照（不执行任何通用域能力）

`scope-smoke.sh` 在同一真实 Auth/Agent/Listing/Customer 隔离服务内，登记一个真实测试房源但不申请上架，逐一验证：

1. 无明确已验目标的 V3 工作走原 Graph 的 request_input、WAITING_USER_INPUT；同工作补问仍用原 Run，再次形成实际澄清节点。
2. 确切房源管理状态来自原真源，初次工作实际完成；同 Work 的新 Run 没有本轮领域目标时单独澄清，不能继承旧 Run 的范围。
3. 原 V1 新工作仍在真实通用模型工具目录中看到当前业务角色原有的 listing.read A2A 定义。模型仅提议原 request_input，不试调用任何通用域能力；实际 generic A2A mock 无调用，独立真实 Listing 表无申请、审核。

证据同时核对每个实际 V3 新 Run 的内部范围行（不公开其摘要）、Run/Work 原关联、Graph 原 checkpoints 与原工具账、原 Auth 绑定、零域调用与原 V1 能力实际可见。运行模式不增加用户权限，不向生产或外部网络发业务请求。
