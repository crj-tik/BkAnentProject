# V3 普通访谈隔离验收

普通访谈并不等于正式卖方成交邀请。这里复用原 interview.initiate、interview.read/read.all、创建人确认关系、InterviewTools 和原工作台题目确认/开始方法。新 RPC 仅为 V3 冻结目标提供同请求恢复和受权的原始回执；禁止代人确认题目、发票、邀请或发布资产。

## 目标/回执

- 准备：「请准备访谈：门店经营｜店长｜复盘本月带看」仅准备原 DRAFT 和未确认候选题。多个场景可用分号分隔，每项均需独立且明确的场景、角色、目标；可选状态、参考时长。
- 发起：「请发起访谈：门店经营｜店长｜复盘本月带看；社区专家｜社区专家｜核对供需」。同一 Work 每场先是 PENDING；只有实际本人通过原 MANAGE 短票确认题目并正式启动，才成为 SUCCEEDED。
- 原已选场次启动：「请启动这场访谈」+ INTERVIEW_SESSION/实际原版本。旧列表缺版本时由原 RPC 读取当前版本后冻结；已有明确版本必须原样匹配。未确认题不能跳到启动状态。
- INTERVIEW_TARGET 为新场目标的稳定服务端代号，进入具体场次必须用原 receiptRef.type=INTERVIEW_SESSION 与从真实原域获得的十进制字符串 ID。准备版本 0、启动版本 2 为旧原状态机实际事实，不是其他业务审批。

## 复跑

用同一 checkout 的 Java 17 / Maven 预热，不可混用其他分支产物：

    mvn -pl agent-service,interview-service -am -Dtest=StudioInterviewExecutionTest,StudioInterviewDomainContractTest -Dsurefire.failIfNoSpecifiedTests=false test
    scripts/acceptance/studio-v3-ordinary-interview/run.sh

组合脚本从两份确切成功报告取同树编译类路径，并新建私有临时目录。实际 Agent 会话与 Work/Run 入账、真实受权执行绑定/源签名、两个业务数据库、原本人 MANAGE/HTTP 题目确认及开台、原 Work 逐场通知；受控平台签发身份与模型/调度（本脚本经 V3 受理登记真实目标，再调用已绑定的原工具回调）；跨服务 JVM 直调，不宣称真实 Dubbo TCP 或实际生产运行。调度器全栈和目标环境部署仍另验。临时 Agent 私钥 0600，退出删除；不输出任何票据。

上线开关双侧默认关：Agent 的 agent.studio.v3.interview-enabled=true 与 Interview 的 interview.studio-v3.enabled=true。配置双方既有专用服务身份公开钥（Agent agent.studio.v3.interview-provider-key-id / interview-provider-public-key，Interview interview.studio-v3.agent-key-id / agent-public-key；原 service.identity 私钥路径仍属各自服务）与原平台权限签发公钥。本能力不添加任何业务权限/角色。正式目标 MySQL、服务注册以及网络证明另行验。
## 原生浏览器 / HTTP 装配

在已经通过上述两个准确测试报告、且已经合入真正 V3 Ingress 挂点的统一候选 checkout 下，运行同壳专用 launcher：

    out="$(mktemp -d)"
    BK_V3_REPO=/path/to/candidate BK_V3_HTTP_FIXTURE_DIR="$out" scripts/acceptance/studio-v3-ordinary-interview/native-run.sh &
    # 同一执行壳可运行真实前端 Chromium 或以下 API smoke。
    python3 scripts/acceptance/studio-v3-ordinary-interview/native-smoke.py "$out"
    wait

launcher 冻结同树实际编译类 + SQL 到全新私有临时目录，采用原 Spring Boot JSON 配置与真实 Tomcat、真实 V3 controller/Agent 鉴权过滤器、真实 InterviewController/原 Gateway 签名过滤器、原 MyBatis/H2 和原短票。真实受理事务提交后受控异步工作者调用产品原工具；模型分类/候选题、平台 Auth 账号签发及调度为明确测试控制。接口经过项目实际 fastjson2ctor 编解码，跨域仍是 JVM 直调而非 Dubbo TCP，不表示生产部署。原候选确认和开始均由真实 HTTP 请求驱动，无模拟业务回执。只绑定 127.0.0.1，拒绝代理、重定向及无关入口。

ready.json（0600）只在本轮目录内短暂存在；不打印任何票据。删除 ready 后服务正常退出并写 evidence.json，原临时私钥删除。证据仅含原 case/session/question/已确认/已启动/原回执计数、原状态和版本及执行失败计数。撤权用例最后使用，受控平台签发新权限版本，原 READ 保留而 INITIATE 撤除。实际 Chromium 页面结果另行验。
