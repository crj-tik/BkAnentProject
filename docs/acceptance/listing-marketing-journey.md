# 在售房源营销最小链路（OpenSpec 5.1）

## 本轮验收边界

同一个由数据库分配的房源 ID，从签名管理 HTTP 首次登记、上架申请及批准，走到营销草稿的确认。不是先用 SQL 造在售房源或把价格直接写入表。

| 业务步骤 | 核对依据 |
| --- | --- |
| 首次登记、同请求重试、上架 | 同一房源及登记回执；提交申请仍不可推荐，批准后进入在售；历史从 PENDING_REVIEW 到 ON_SALE |
| 保存、送审、房源负责人调价 | Supervisor 调正式 Listing A2A 读同一房源；原稿 3,202,500 元，管理 HTTP 调整为 3,302,500.23 元，保持在售 |
| 调价提醒与明确保留旧文案 | 旧稿及金额不被静默覆盖；Marketing 审核记录保存新的权威价格和原草稿 ID |
| 刷新及原请求重放 | 从新建的 Supervisor 协调器读取同一个已审草稿；重复决定保留一条批准、一份修订，房源只有一次调价及对应索引事件 |

仅用本机 H2、合成身份和客户业主核验替身；Listing 与 Marketing 使用独立测试进程，Supervisor 通过回环签名 HTTPS/A2A 交互。没有对接生产 Auth/Gateway、Studio 页面或真实发布账号。该草稿是纯文案，**不冒充已能发布的图文稿**：模拟发布、扫码恢复、人工核对与关联重发仍由独立的 Publication 演练覆盖，并未证明与这份业务草稿相连。5.1 不勾选，5.2 不在本轮范围。

## 复现

在仓库根运行两条命令。并行运行时换用不同 ID；执行第二条命令后本次 classpath 清单会被领取清理。

```bash
mvn -gs .mvn-settings.xml -s .mvn-settings.xml \
  -pl listing-master-service,marketing-content-service -am test \
  -Dtest=LocalDraftProviderClasspathTest -Dsurefire.failIfNoSpecifiedTests=false \
  -DlocalDraftRehearsalId=local-listing-journey
mvn -gs .mvn-settings.xml -s .mvn-settings.xml -pl agent-service -am test \
  -Dtest=SupervisedDraftLocalRehearsalTest -Dsurefire.failIfNoSpecifiedTests=false \
  -DlocalDraftRehearsalId=local-listing-journey -DlocalListingJourney=true
```
