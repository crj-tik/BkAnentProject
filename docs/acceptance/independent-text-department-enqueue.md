# 6.1：独立文字原稿的部门站内入队（隔离验收）

`marketing.independent-text-department-enqueue-v1.enabled` 默认关闭。只有原作者另一次显式签名确认，且可证明当前公司、唯一业务部门、目标和本人权限仍然有效，才能发送。受理时冻结的原稿版、审核通过事实与目标独立复核，不把后来素材许可变动当作当前操作授权。不能换目标、另键补发、借旧小红书账号或模板计划。

先提交同一原申请的唯一认领。发送前再次核对原绑定与当前权限、释放全部数据库事务后才调用独立 Broker；之后单独写入确切物理回执。只有真实 `SEND_OK` 且提交确切 topic、Broker、消息 ID、队列编号和位点才返回 HTTP 200 / `ENQUEUED`。尚未证实送达、超时或回执写回失败均返回 HTTP 409 / `QUEUE_OUTCOME_UNKNOWN`、`success=false`，保留原 attempt；只可由现时有权的同一主体用同键复查，不自动重发。

运行已有五服、MySQL、RocketMQ 5.3.1 回环布置，在没有其它服务栈且只有平台自带的回环网卡时执行：
```bash
BK_INDEPENDENT_TEXT_DRAFT_PROBE=1 BK_INDEPENDENT_TEXT_DEPARTMENT_PROBE=1 \
BK_INDEPENDENT_TEXT_DEPARTMENT_ENQUEUE_PROBE=1 \
bash scripts/verification/run-packaged-listing-source-rehearsal.sh --source-only
```

专用演习端口、Broker、主题和授权均为本轮合成。管理侧按物理位点和稳定消息键查询消息与主题计数，**不创建消费者、不订阅、不提交消费进度**。原申请确认并发不得多于一条，MySQL 冷后读取同一 ACK，撤回独立执行权后原确认不得作为操作凭证。消息只含内部申请与文字工作引用、冻结内容摘要和精确部门/目标，不含原正文或外部账号。

完成判据：受管迁移 2710、`INTERNAL_TEXT_BROKER_EXCLUSIVE_EMPTY_OK`、`INTERNAL_TEXT_BROKER_ONE_EXACT_PHYSICAL_MESSAGE_OK`，以及完整进程退出 0。UNKNOWN 与模拟落库失败的 HTTP/重放行为由签名 H2 覆盖，不将其替身结果称为物理 Broker 成功。本项没有部署、外部发布或消费证明。
