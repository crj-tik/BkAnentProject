# Business UCID Identity Specification

## Purpose

统一平台用户在业务记录、调用链和历史数据中的身份语义，使系统以可信身份准确表达同一个人及不同参与人的业务关系。

## Requirements

### Requirement: UCID 是平台用户编号
系统 SHALL 以 Auth `user_account.id` 作为本系统 UCID，用户语义字段 SHALL 存储对应用户 UCID；业务主体 ID SHALL 通过明确映射关联，不能按数字相等推断。

#### Scenario: 经纪人创建客户
- **WHEN** 已认证经纪人自行创建并负责客户，且其经纪人映射有效
- **THEN** 客户负责人写该用户 UCID，broker 字段写映射后的经纪人业务 ID，两者指向同一人

#### Scenario: 映射缺失或冲突
- **WHEN** 业务操作要求匹配负责人和 broker 身份，但映射缺失或冲突
- **THEN** 系统拒绝该操作并给出可识别的错误，不推测用户身份

### Requirement: 用户字段反映真实业务参与者
系统 SHALL 按字段含义保存负责人、实际操作人或业务目标用户的 UCID；同一人承担多项职责时使用相同 UCID，不同人的历史操作记录 SHALL 保留各自 UCID。

#### Scenario: 同一经纪人负责并跟进
- **WHEN** 客户负责人本人新增跟进
- **THEN** 客户负责人和该条跟进操作人的 UCID 相同

#### Scenario: 操作人不同于负责人
- **WHEN** 根据既有业务授权允许其他用户执行一项操作
- **THEN** 操作记录保存实际操作人的 UCID，已有负责人不因该操作被覆盖

#### Scenario: 目标用户与操作人不同
- **WHEN** 已授权用户邀请另一名用户参加面试或业务规则确定通知收件人
- **THEN** 参与人或收件人保存目标用户 UCID，邀请人或操作人保存实际发起人 UCID

### Requirement: 执行链继承可信 UCID
系统 SHALL 将已认证用户 UCID 与其 run、session 和下游请求绑定；模型生成内容 SHALL NOT 改变执行者。已绑定上下文 SHALL 在受限期限内沿既有本地验签与刷新协议使用。

#### Scenario: 模型伪造身份
- **WHEN** 模型生成的工具参数或消息包含另一用户 UCID
- **THEN** 系统继续使用已认证的原始 UCID，且不因伪造值授予访问

#### Scenario: Graph 多次调用 subAgent
- **WHEN** 同一执行链调用多个 subAgent
- **THEN** 下游验证已绑定身份与请求证明，无需为每个节点重新向 Auth 查询身份

### Requirement: 开发环境历史数据按证据直接修正
系统 SHALL 先按表、记录、业务关系和可信证据对账，再仅对能够确认身份且原值满足预期的开发数据直接修正；缺失证据、冲突或无法验证的记录 SHALL 保持待确认，并提供可追溯结果。

#### Scenario: 已确认的一致关系
- **WHEN** 某条旧记录的负责人经业务确认且有有效的 Auth 身份映射
- **THEN** 只在核对旧值和并发状态后写入已确认 UCID，并记录修正证据及结果

#### Scenario: 无法确定旧记录负责人
- **WHEN** 记录缺少可信映射或存在多个候选用户
- **THEN** 不根据同号、姓名、角色或近期操作人猜测，不覆盖原值，并列出待确认原因

### Requirement: 对象归属与执行人独立校验
系统 SHALL 保留原有身份、归属、状态和受限操作权限校验，UCID 一致性 SHALL NOT 产生新的管理员直通权限或绕过资源范围。

#### Scenario: 无权修改其他人的资源
- **WHEN** 用户持有效 UCID 但不满足资源范围或操作权限
- **THEN** 系统拒绝访问或修改该资源
