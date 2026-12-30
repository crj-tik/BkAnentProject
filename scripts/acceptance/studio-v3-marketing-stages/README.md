# 原营销送审/申请原生回环（仅测试）

复用已验证 `StudioMarketingDraftDomainIT` 与 `ListingSnapshotWorkflowHttpTest.PairProbe` / `MarketingDraftWorkflowTest.StudioProbe`。各模式须独立启动，只有 `127.0.0.1`，合成帐号和授权签发受控，Listing/Marketing 原域真实服务、签名、原数据库命令账及原审核仍走现有正式方法。模型产物沿原 SAVE 四域测试固定输入，不声称在线模型、独立 Dubbo 网络或部署通过。

沿先前真实 SAVE 四域组合测试提供的**已冻结** `classpath` 文件运行（不得混用新的 Maven 活动 class dirs）：

```bash
export JAVA_HOME=/path/to/jdk17
export BK_V3_MARKETING_FROZEN_CP=/private/verified-marketing-frozen/classpath
fixture=$(mktemp -d); chmod 700 "$fixture"
scripts/acceptance/studio-v3-marketing-stages/native-run.sh "$fixture/ready.json" SUBMIT > "$fixture/service.log" 2>&1 &
pid=$!
# 在同 shell、同 localhost 环境运行前端 tests/studio-conversation-v3-marketing-work.loopback.mjs，
# 使用已启动的实际前端静态产物 STUDIO_TEST_ORIGIN、V3_LOOPBACK_FIXTURE="$fixture/ready.json"。
# 启动一般在60秒内，等待 ready 的私有文件，不打印票据。
# 验收成功后正常收束：
rm "$fixture/ready.json"; wait "$pid"
# 仅查看 evidence.json 的四项原库计数；异常时只回收此 PID。
```

`APPLY` 替换为第二次独立 `mktemp`。`SAVE` 保留原模式。原 SAVE 生成物固定预置，SUBMIT 模式还通过原 SAVE 本人命令真实保存一份；APPLY 再走原 SUBMIT 和独立原本人 DECIDE 实际审稿，只把未办申请的选中真实已批稿交给浏览器。浏览器须发送该模式的唯一保留请求号和原 draft session，不允许代做其他动作；仅目标动作及原 RECOVER。`selectedDraft` 是真实原 draft ref；APPLY `publicationTargetRef`/`publicationChannel` 是已通过原目标核准的合成内部目标，不提供外部送达地址。原 scoped view/receipt、原状态、事件读回保持正式 Controller。

- SUBMIT: 初始/最终原库 `revisions=1, approvals=0, applications=0, deliveries=0`，真实原命令 `WAITING_HUMAN` 才完成送审目标；不代表审核批准。
- APPLY: 初始 `1,1,0,0`；申请成功 `1,1,1,0`，仅真实原发布申请 `ACCEPTED`，不含 MQ 或外部送达。
- 旧 SAVE 模式前置 `0,0,0,0`，原浏览器本人保存后 `1,0,0,0`。

`ready.json` 私有 0600，删除它即正常关闭，最多15分钟。`evidence.json` 私有0600只含 mode 与四项原库前后计数。不要提交临时票据、缓存、日志或冻结类目录。
