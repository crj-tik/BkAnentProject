# V3 客户原角色及买方楼盘关系只读回环

只供隔离开发验收，合成登录身份、角色撤销和模型决策。真实 Customer H2 原档/角色/Person 链接/关系及两域实际 Controller、Auth 入口验签和 Customer typed RPC 均走产品实现；Work/Run/回执落 Agent 的另一个真实 H2。RPC 同 JVM 真实 Provider 调用，不声称 Dubbo 网络或 MySQL 目标验收；不认证真实人员、不提交需求。默认只读回环不执行正式匹配；独立项目匹配回环见下节。

## 前置与原生 HTTP 自验

Java 17、Python 3、同一候选后端 checkout 中 Agent/Customer 的已成功定向 Surefire 报告和已编译类。

    mvn -pl agent-service,customer-service -am -Dtest=StudioCustomerConversationTest,StudioCustomerReferenceRpcTest -Dsurefire.failIfNoSpecifiedTests=false test

需要本机 Mockito 附加被限制时，使用真实 Maven 依赖的 Byte Buddy Agent -DargLine=-javaagent:/.../byte-buddy-agent-...jar。执行：

    export JAVA_HOME=/your/jdk17
    scripts/acceptance/studio-v3-customer-reference/smoke.sh

静态前端与 Tomcat 都必须位于同一个网络命名空间。若前端需要控制本轮驱动，设置 BK_V3_HTTP_FIXTURE_DIR 为新建的 0700 私有目录，运行 run.sh；待 ready.json 出现后将路径作为前端 V3_LOOPBACK_FIXTURE。该文件仅包含本轮临时票据，不可输出或入库。第一个用户 21/broker41/company51：BUYER=1（角色版3，需求原头9）、OWNER=3（角色版1），关系100（关系版1）；另一个用户22/broker42同一 Person 可见 OWNER2 但不可查询买方1、业主3、关系100和主会话。revokedToken 触发合成权限修订、移除主账号 customer.read，保留其 agent.workflow.read/chat.use，旧读证据需立即重新核权。

选择从真实原 /customers/persons?roleCode=CUSTOMER|OWNER、/customers/persons/{personId}?roleCode=...、/customers/{sourceProfileId}?profileType=...、/customers/buyer-project-relations 及精确详情读取。工作台原详情可见本 synthetic 角色资料，Agent 最小证据回执不含 PII、Person UUID、关系内部绑定或需求正文。

结束时删除本轮 ready 文件，服务停机，输出仅计数/源版本 evidence.json。任何 readiness 文件、临时凭据、原始测试响应、构建缓存均不入库。独立 smoke 使用唯一请求键并验证版本冲突、不越权、撤权后旧结果消失和新请求拒绝。若要复用无跨账号状态的工作台菜单，auth/me 和 navigation capabilities 可以由浏览器受控替换；真实源和 V3 仍必须走本机接口。

## 独立首次项目匹配浏览器联验

另需中央同候选 CustomerMatchingA2aTest 成功报告。准备私有目录并启动 run-match.sh；原 SDK 初始化（包含完整原长链前置场景）可能耗时数分钟，勿提前报告匹配成功。浏览器依旧只访问原关系、V3 与精确原 Work/匹配记录 GET。固定本合成经办人 123/broker41/company50，原关系100、版本1，本轮明确输入：匹配房源，地区编码 440106，预算上限 100 万元。

这轮使用 CustomerMatchingA2aTest 的实际 CustomerMatchingWorkflowHandler、SDK 签名机制、现存项目关系与 H2 持久化记录；候选 Listing 是原测试的受控签名真源替身，不声称目标 Listing 网络或线上检索。原 Agent ingress/work 真实，调度、模型和测试 Auth 为受控；原固定匹配投影调用真实 SDK，只有原真实 recordId 可以生成结果。浏览器完成后删除 ready，脚本需要原 SDK 回读同 run/session 实际记录与真实响应一致，且唯一持久化记录，才算本轮通过。所有原历史测试数据不开放给浏览器。

### 同工作原明确结束：正式需求是客户源档级（不是楼盘级独立正式需求）

`JAVA_HOME=/path/to/jdk17 scripts/acceptance/studio-v3-customer-reference/closure-smoke.sh` 在原首次匹配真实 SDK fixture 上增加现有 Work GET、Customer matching-runtime/closure-preview、`customer.demand.finalize` 原明确结束命令（六个原输入字段）。仍以现实的客户源档正式需求版本/行数为准，不引入新接口或第二次审批；同一指定楼盘的原匹配事实留存，其他楼盘历史不改，源档全档正式需求新版本可能使其他工作旧基线失效。V3 旧全档修订/重开/历史回退及换锚被拒，原暂未提供项目同一运行态修订；需要新项目条件时应明确重新选择。原只读/普通匹配模式保持不变。受控 Agent 调度、测试网关与签发，不是部署的真实 Auth/Redis/MQ；原 Customer SDK 的角色、关系、签名验证、数据提交及真实转交后同回执拒绝均使用原实际方法/H2。同壳浏览器可以使用 `BK_V3_CUSTOMER_CLOSURE=1` 启动原 run-match.sh，按相同 ready 格式完成真实原界面；不得复制试验凭据。
