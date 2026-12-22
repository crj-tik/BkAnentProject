# 4.5 按实际使用反查授权失权：隔离验收

2026-12-22，验证现有营销站内接口。反查范围是原有效目标、申请人、作品 UUID 和原确认渠道，结果固定实际使用的稿版、作品版和原证据。仅用本人已有写稿本人权读取自己真实站内展示；原目标具名并仍有权的营销部门人员才能在同一范围核对原 MQ 回执。凭编号、同公司或同角色不产生额外权限。接口只读，默认关闭，不做通知、重新投递或外部操作。

| 验收点 | 实际验证 |
| --- | --- |
| 作品、版本与独立授权 | 原作者在 V1 授予作品许可，真实审核和申请使用同 UUID 的 V2。用途文字不同不改变原确认渠道内的权利。第一张原许可撤回后仍有另一份独立有效许可：真实站内 PNG 按审核后的字节摘要仍可取，反查不误列；第二张许可到期，只隐藏第二张确切 PNG。独立许可后来也撤回，第一张才出现对应断点，仍保留正文、原作品/版本和最初申请的许可。 |
| 真实展示与原 ACK | 用真实站内确认及 Gateway 读取两张 V2 图片；面向部门的反查分别返回实际展示项和原入队历史，面向本人只返回实际展示。第二张的实际失权先于真正 Broker ACK，晚到 ACK 仍绑定确切原键、原回执、原稿和图版，不把入队当成已展示或已外发。另一具名部门在真实对照目标下对同一作品无受影响记录；交换身份读取对方目标被拒，其他用户或无使用的作品不串入。 |
| 原受理和失权独立 | 已受理的原申请按已有规则继续合法入队；新的申请不借用旧快照，两个实际失权项使整单回可编辑草稿。旧申请、已审版本、原 ACK、未知或确定未发的状态不被这次反查写回或重开。 |
| 暖冷及物理对账 | 两张图片的两个真实站内处置终态和原 ACK 来源，按既有本人/部门签名读取并在 MySQL、Redis、七服务冷启后一致。MySQL 对账一笔实际展示、三项实际使用（正文、两张图）、两笔确切失权；RocketMQ 实际只有三条原消息，冷启后逐条位置与原键不变、不重复投递。 |

[原生受管单栈](../../scripts/verification/run-packaged-listing-source-rehearsal.sh)开启 BK_PUBLICATION_APPLICATION_V2_LOSS_NATIVE=1，串行沿用 6.4 的专用回环 Gateway/Auth、MySQL 8.4.11、Redis 和 RocketMQ 5.3.1 空主题；未使用真实外部账号或外部平台。默认关闭真实入口返回 404；定向 Maven 14 项通过、无跳过。282 个受管迁移均通过，R3 最终退出码 0；两次 MySQL 与 Redis 正常关闭。R1 的对照夹具触发原一部门一目标唯一约束，尚未开始业务。R2 已验证真实 V2 PNG 与独立授权保护，未完成连续读取及冷验；R3 保留全部原证据比较，区分暖机异步状态前进和冷态的严格终态对账。

- R3 原生启动日志 SHA-256：17a5844244f9e2f727232021ca6959336de4eb54ddd14f9b1d808f9e2f7612e8。
- R3 原生结果日志 SHA-256：fca0b5ec1ede2749f1a2aa96ba5b8861c06704b62cf6d4c825856fa1e74575f7。
- 本次新增标记：PUBLICATION_V2_LOSS_NATIVE_DEFAULT_OFF_OK、PUBLICATION_V2_LOSS_NATIVE_REAL_INDEPENDENT_RIGHT_AND_EXACT_V2_PNG_OK、PUBLICATION_V2_LOSS_NATIVE_ACTUAL_USE_AND_LATE_ACK_SEPARATE_ORIGINAL_KEYS_OK、PUBLICATION_V2_LOSS_NATIVE_REAL_REVERSE_COLD_EXACT_NO_MQ_AS_SITE_OK、PUBLICATION_V2_LOSS_NATIVE_COLD_MYSQL_EXACT_REAL_SITE_AND_ORIGINAL_ACK_OK。原 6.4 原消息冷启无重复回归亦通过。

本次验收实际签名 HTTP 后端入口，未新加工作台页面，未部署目标环境。只处理站内实际使用和 MQ 原入队证据，不新增角色、不补造外部发布事实。
