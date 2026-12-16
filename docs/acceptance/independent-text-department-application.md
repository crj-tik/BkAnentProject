# 6.1：独立文字原稿按部门受理（隔离）

`marketing.independent-text-department-application-v1.enabled` 默认关闭，受管迁移 2700 不创建任何目标或授权，也没有配置、对外账号或自动授予入口。新申请必须由原作者显式确认，核对原稿 UUID、确切版号和摘要、同一已通过审核包及原人工决定。目标由真实签入的当前公司和唯一业务部门确定，不使用门店、客户端目标或默认为管理员开放。现有发布点不够：另需已登记的该用户/该部门目标授权，目标版、权限版和凭据代次必须相符。

对同一原键、请求、权限版只恢复原受理回执；同稿版改键、改体、原稿异常或撤权均不新增申请。回执返回 `ACCEPTED`，不创建发布计划、不入队、不表示发布成功。后续须单独明确确认并拿到真实 Broker ACK 后才可显示「已入队」。

在已隔离的普通用户回环演习按已有 Gateway/Auth/Marketing 五服和原生 MySQL 的测试运行准备制品：
```bash
BK_INDEPENDENT_TEXT_DRAFT_PROBE=1 BK_INDEPENDENT_TEXT_DEPARTMENT_PROBE=1 \
  bash scripts/verification/run-packaged-listing-source-rehearsal.sh --source-only
```
只用合成身份与请求。演习先验默认关闭、无部门目标授权、旁人和退回稿被拒；再在本轮合成数据库放入一条显式测试授权，四请求并发只受理一次，冷启原库读回同一回执，撤权后旧键和新申请均不通过。SQL 对照原申请与 0 条旧渠道申请、发布计划、投递。判据：
`MARKETING_INDEPENDENT_TEXT_DEPARTMENT_APPLICATION_REAL_GATEWAY_ACCEPTED_ONLY_OK`、
`MARKETING_INDEPENDENT_TEXT_DEPARTMENT_APPLICATION_COLD_NO_DELIVERY_OK`。
范围是此候选 Marketing 与既有封存 Gateway/Auth/Listing/Customer 制品的运行态，不代表目标测试环境已部署、整个最新基线联验或独立原创已入队。
