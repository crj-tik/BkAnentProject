# 在售房源营销最小链路（OpenSpec 5.1）

## 本轮验收边界

同一个由数据库分配的房源 ID，从签名管理 HTTP 首次登记、上架申请及批准，走到营销草稿的确认。不是先用 SQL 造在售房源或把价格直接写入表。

| 业务步骤 | 核对依据 |
| --- | --- |
| 首次登记、同请求重试、上架 | 同一房源及登记回执；提交申请仍不可推荐，批准后进入在售；历史从 PENDING_REVIEW 到 ON_SALE |
| 保存、送审、房源负责人调价 | Supervisor 调正式 Listing A2A 读同一房源；原稿 3,202,500 元，管理 HTTP 调整为 3,302,500.23 元，保持在售 |
| 调价提醒与明确保留旧文案 | 旧稿及金额不被静默覆盖；Marketing 审核记录保存新的权威价格和原草稿 ID |
| 刷新及原请求重放 | 从新建的 Supervisor 协调器读取同一个已审草稿；重复决定保留一条批准、一份修订，房源只有一次调价及对应索引事件 |
| 本房源的图文稿与模拟发布 | 同一房源按最新真实报价另开图文稿，显式提交、实际渲染 AI 标识并审核；不预置审核记录或发布计划。发布二次确认前零投递；确认后实际小红书 MCP 适配器将冻结文件发给进程内工具替身 |
| 首次投递结果未知 | 模拟 MCP 在收到已审图文后超时，留存原尝试及未知回执；刷新、精确重放和另用请求键点旧确认均不会再次调用渠道 |
| 人工核对与关联重发 | 原发布人按原尝试版本记录已核实未发布；原回执不改。重发须使用新确认，旧确认无效；模拟渠道成功后，新尝试关联原回执和核对记录 |
| 图文、历史与去重 | 两次工具调用使用同一审核冻结的正文、图字节、内容 ID 和修订；重新创建 Supervisor 协调器后可读回三段原结果，重复确认不产生第三次调用 |

仅用本机 H2、合成身份和客户业主核验替身；Listing 与 Marketing 使用独立测试进程，Supervisor 通过回环签名 HTTPS/A2A 交互。图片输入、选图账本及测试渠道用权由夹具提供，审核、发布计划、确认及回执走实际后端。纯文案试验不直接发布；另开图文稿仍用同一条房源的最新事实。没有对接生产 Auth/Gateway、Studio 页面或真实发布账号。同链覆盖模拟超时、人工核对和关联重发；扫码恢复由独立 Publication 演练覆盖。重新创建协调器并非重启服务或数据库，后端刷新并非浏览器页面验收。5.1 仍待补 Studio 页面与目标环境证据；5.2 另验。

## 复现

在支持 POSIX 文件权限的环境（如 Linux / WSL 文件系统）从仓库根运行两条命令。并行运行时换用不同 ID；执行第二条命令后本次 classpath 清单会被领取清理。

```bash
mvn -gs .mvn-settings.xml -s .mvn-settings.xml \
  -pl listing-master-service,marketing-content-service -am test \
  -Dtest=LocalDraftProviderClasspathTest -Dsurefire.failIfNoSpecifiedTests=false \
  -DlocalDraftRehearsalId=local-listing-journey
mvn -gs .mvn-settings.xml -s .mvn-settings.xml -pl agent-service -am test \
  -Dtest=SupervisedDraftLocalRehearsalTest -Dsurefire.failIfNoSpecifiedTests=false \
  -DlocalDraftRehearsalId=local-listing-journey -DlocalListingJourney=true
```
