# P0 已有业务主链清单
清单表示待接通和验收的边界，不是已通过声明。每行均要求：同一用户的两种入口交替，原领域的权限/业务身份/资源范围/版本/幂等/回执保持一致；拒绝、歧义及过期版本不写。更细的管理、配置和异常维护入口不对模型普遍开放。
| 业务目标 | 基线中定位的实际源/入口 | 双向验收及边界 |
|---|---|---|
| 客户建档、读取及需求修订 | CustomerPersonRegistrationController、CustomerPersonRoleController、CustomerDemandRuntimeController | 读取指定买/卖方视图并补需求；无权字段不传，不猜楼盘关系 |
| 房源登记、提交上架与审核结果 | ListingController、ListingApplicationController→ListingApplicationService.submit/get/review | 手工草稿→对话提交申请→原真实性审核→双入口同回执；复用既有审核员权限、不以 ON_SALE 查询找草稿 |
| 匹配、推荐和对比 | StudioCustomerDemandClosureService、StudioRecommendationPairService、ListingComparisonController、ListingMcpTools | 同一工作引用已选房源、报告版本；未选择的候选不作已确认对象；当前资料变化重新核权 |
| 预约、实看与反馈 | ListingViewingAppointmentController 及现行带看服务 | 两个入口取得同一预约/实看事实；不把待确认当完成 |
| 签约与过户 | ListingSigningRegistrationController、ListingSigningApprovalController、ListingTransferCompletionController | 使用同一交易及办理事实；原审批和双边确认不变 |
| 营销正文和部门发布 | IndependentTextDepartmentApplicationController、IndependentTextDepartmentEnqueueController | 真实正文、批准的部门入队回执，不管理外部渠道 |
| 访谈 | InterviewController、InterviewTools、InterviewMcpTools | 多场访谈属单目标时逐对象返回；发起成功不等于访谈完成 |
| 经营复盘 | StudioReviewDelegationController、StudioReviewDelegationService 与平台经营域 | 复盘工作台与对话授权一致，不恢复旧 RPC 或扩张跨域源 |
真实领域方法缺失的 Agent 写入口不得通过拼 token/伪造工作来源绕过；仅“列在清单”不能成为权限授予依据。工作台通用管理员配置、RAG、外部支付、真实外部渠道、五层组织均排除。

**已验分界：** 原工作台登记产生的待审核房源可以在与原会话无关的管理态读取链中按 ID、行版本复核。登记原 HTTP（Spring MVC/MyBatis/H2）与返回的已签入领域事实有同数据行证据。核对当前状态有逐对象读回执；这一结果不是“已提交上架”。原 Listing→Customer 写链仍拒绝持 Run/session 的直接核业主请求；2026-12-30 已确认本 Work/Run 对指定单套、指定版本一次申请的独立受限委托；待写链单独实施与验收，旧接口限制不变。
