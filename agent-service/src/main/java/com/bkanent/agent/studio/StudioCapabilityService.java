package com.bkanent.agent.studio;

import com.bkanent.agent.registry.AgentRegistry;
import org.springframework.stereotype.Service;
import java.util.*;

@Service
public class StudioCapabilityService {
    private final AgentRegistry registry;
    public StudioCapabilityService(AgentRegistry registry) { this.registry = registry; }
    private boolean independentTextEnabled;
    @org.springframework.beans.factory.annotation.Value("#{${agent.studio.v3.enabled:false} and ${agent.studio.v3.independent-text-enabled:false}}")
    void setStudioIndependentTextEnabled(boolean enabled){this.independentTextEnabled=enabled;}
    public List<Map<String, Object>> list(boolean administrator) {
        return list(administrator, null, List.of());
    }

    List<Map<String, Object>> list(boolean administrator, Long signedStore, List<String> signedPermissions) {
        return list(administrator,signedStore,null,null,null,signedPermissions);
    }
    List<Map<String,Object>> list(boolean administrator,Long signedStore,Long signedOrgStore,Long signedBroker,Long signedCompany,List<String> signedPermissions) {
        return list(administrator,signedStore,signedOrgStore,signedBroker,signedCompany,null,signedPermissions);
    }
    List<Map<String,Object>> list(boolean administrator,Long signedStore,Long signedOrgStore,Long signedBroker,Long signedCompany,Long signedDepartment,List<String> signedPermissions) {
        Set<String> domains = new HashSet<>();
        registry.listDescriptors().forEach(descriptor -> {
            if (descriptor.agentCard() != null && descriptor.agentCard().supportedDomains() != null)
                descriptor.agentCard().supportedDomains().forEach(domain -> domains.add(domain.toLowerCase(Locale.ROOT)));
        });
        List<Map<String, Object>> result = new ArrayList<>();
        boolean listingDiscovered = domains.contains("listing"), customerDiscovered = domains.contains("customer");
        var listings = capability("listings", "房源与客户匹配", "查找房源、比较差异，围绕真实需求做选择。", "找房与客户", "/tools/listings", listingDiscovered, "客户需求、区域与预算");
        if (listingDiscovered) {
            // 佣金本人能力与经理核查分离；发现服务或管理员身份均不产生业务权限。
            List<String> operations=new ArrayList<>();
            if(signedPermissions.contains("listing.read")||signedPermissions.contains("listing.read.all"))operations.add("READ");
            if(signedPermissions.contains("listing.commission.read.own"))operations.add("COMMISSION_READ");
            if(signedPermissions.containsAll(List.of("listing.commission.read.own","listing.commission.confirm.own")))operations.add("COMMISSION_CONFIRM");
            if(signedPermissions.containsAll(List.of("listing.commission.read.own","listing.commission.issue.own")))operations.add("COMMISSION_ISSUE");
            if(signedStore!=null&&signedStore>0&&signedPermissions.contains("listing.commission.issue.review.store"))operations.add("COMMISSION_ISSUE_REVIEW");
            // 费率审批与到账/异议权限独立。本人须真经纪身份，店级须真实签名公司及当前店。
            boolean actualRateStore=signedCompany!=null&&signedCompany>0&&signedOrgStore!=null&&signedOrgStore>0&&signedStore!=null&&signedStore>0;
            boolean actualRateBroker=actualRateStore&&signedBroker!=null&&signedBroker>0;
            if(actualRateBroker&&signedPermissions.contains(com.bkanent.common.authz.ListingCommissionRateStoreReceipt.READ_OWN))operations.add("COMMISSION_RATE_READ");
            if(actualRateBroker&&signedPermissions.contains(com.bkanent.common.authz.ListingCommissionRateStoreReceipt.REQUEST_OWN))operations.add("COMMISSION_RATE_REQUEST");
            if(actualRateStore&&signedPermissions.contains(com.bkanent.common.authz.ListingCommissionRateStoreReceipt.READ_STORE))operations.add("COMMISSION_RATE_STORE_READ");
            if(actualRateStore&&signedPermissions.contains(com.bkanent.common.authz.ListingCommissionRateStoreReceipt.REVIEW_STORE))operations.add("COMMISSION_RATE_STORE_REVIEW");
            boolean actualRateSupervisor=signedCompany!=null&&signedCompany>0&&
                    (actualRateStore||signedDepartment!=null&&signedDepartment>0);
            if(actualRateSupervisor&&signedPermissions.contains(com.bkanent.common.authz.ListingCommissionRateStoreReceipt.READ_SUPERVISOR))operations.add("COMMISSION_RATE_SUPERVISOR_READ");
            if(actualRateSupervisor&&signedPermissions.contains(com.bkanent.common.authz.ListingCommissionRateStoreReceipt.REVIEW_SUPERVISOR))operations.add("COMMISSION_RATE_SUPERVISOR_REVIEW");
            // 退款申请、实退登记、店级批准分别按当前签名业务身份和独立权限展示。
            boolean refundStore=signedCompany!=null&&signedCompany>0&&signedOrgStore!=null&&signedOrgStore>0&&signedStore!=null&&signedStore>0;
            boolean refundBroker=refundStore&&signedBroker!=null&&signedBroker>0;
            if(refundBroker&&signedPermissions.contains(com.bkanent.common.authz.ListingCommissionRefundScopeReceipt.READ_OWN))operations.add("COMMISSION_REFUND_READ");
            if(refundBroker&&signedPermissions.contains(com.bkanent.common.authz.ListingCommissionRefundScopeReceipt.REQUEST_OWN))operations.add("COMMISSION_REFUND_REQUEST");
            if(refundBroker&&signedPermissions.contains(com.bkanent.common.authz.ListingCommissionRefundScopeReceipt.REGISTER_OWN))operations.add("COMMISSION_REFUND_REGISTER");
            if(refundStore&&signedPermissions.contains(com.bkanent.common.authz.ListingCommissionRefundScopeReceipt.READ_STORE))operations.add("COMMISSION_REFUND_STORE_READ");
            if(refundStore&&signedPermissions.contains(com.bkanent.common.authz.ListingCommissionRefundScopeReceipt.REVIEW_STORE))operations.add("COMMISSION_REFUND_STORE_REVIEW");
            listings.put("directOperations",List.copyOf(operations));
        }
        result.add(listings);
        var customers = capability("customers", "客户与跟进", "核对需求、跟进、收藏和业主委托。", "找房与客户", "/tools/customers", customerDiscovered, "客户档案与业务经纪人");
        if (customerDiscovered) {
            // 档案查询和到期委托列表分别校验，不从发现状态推导授权。
            List<String> operations = new ArrayList<>();
            if (signedPermissions.contains("customer.read") || signedPermissions.contains("customer.read.all")) operations.add("READ");
            if (signedPermissions.contains("customer.entrust.expiring.read")) operations.add("READ_ENTRUST");
            if (signedPermissions.contains("customer.viewing.read.own")) operations.add("VIEWING_HISTORY");
            if(signedPermissions.containsAll(List.of("customer.viewing.read.own","customer.temporary-buyer.read.own"))) operations.add("VIEWING_HISTORY_REPORT");
            if (signedPermissions.contains("customer.viewing.write.own")) operations.add("VIEWING_HISTORY_SUBMIT");
            if (signedStore!=null && signedStore>0 && signedPermissions.contains("customer.viewing.history.review")) operations.add("HISTORY_REVIEW");
            if (signedStore!=null && signedStore>0 && signedPermissions.contains("customer.viewing.anomaly.read.exact")) operations.add("VIEWING_ANOMALY_READ");
            customers.put("directOperations", List.copyOf(operations));
        }
        result.add(customers);
        var marketing=capability("marketing", "营销内容", "基于真实房源创作、编辑和保存内容。", "内容与推广", "/tools/marketing", domains.contains("marketing"), "房源、平台与内容要求");
        if(independentTextEnabled && domains.contains("marketing") && signedCompany!=null && signedCompany>0){
            // 只提示专业入口；本人原稿、决定、部门目标和授权仍由原域逐单核对。
            var ops=new ArrayList<String>();
            if(signedPermissions.contains("marketing.draft.write.own"))ops.add("INDEPENDENT_TEXT_SAVE_SUBMIT");
            if(signedDepartment!=null && signedDepartment>0 && signedPermissions.contains("marketing.campaign.publish"))ops.add("INDEPENDENT_TEXT_DEPARTMENT_APPLY");
            marketing.put("directOperations",List.copyOf(ops));
        }
        result.add(marketing);
        result.add(capability("media", "媒体与素材", "提交生成要求，跟踪真实任务和输出。", "内容与推广", "/tools/media", domains.contains("media"), "素材、生成类型与要求"));
        boolean platformOperationsDiscovered = domains.contains("platform-operations");
        var business=capability("business", "经营分析", "查看经营周期、门店指标和实际明细。", "经营与知识", "/platform-operations/analytics", platformOperationsDiscovered, "周期、组织与指标口径");
        if(platformOperationsDiscovered){
            var operations=new ArrayList<String>();
            boolean company=signedCompany!=null&&signedCompany>0;
            boolean store=company&&signedStore!=null&&signedStore>0&&signedOrgStore!=null&&signedOrgStore>0;
            if(store&&signedBroker!=null&&signedBroker>0&&signedPermissions.contains("business.sales.report.read.own"))operations.add("SALES_REPORT_OWN");
            if(store&&signedPermissions.contains("business.sales.report.read.store"))operations.add("SALES_REPORT_STORE");
            if(company&&signedPermissions.contains("business.sales.report.read.all"))operations.add("SALES_REPORT_ALL");
            if(store&&signedPermissions.contains("business.sales.ranking.read.store"))operations.add("SALES_RANKING_STORE");
            business.put("directOperations",List.copyOf(operations));
        }
        result.add(business);
        var reviews = capability("reviews", "门店复盘", "整理经营事项、诊断与计划，核对行动反馈和观察。", "经营与知识", "/platform-operations/reviews", platformOperationsDiscovered, "门店、事项与计划");
        // 只投影实际签名授权。本人行动不需全店明细；脱密经验不需店身份；治理也不从管理员标记推断。
        if(platformOperationsDiscovered&&signedCompany!=null&&signedCompany>0){
            var ops=new ArrayList<String>();
            boolean actualStore=signedStore!=null&&signedStore>0&&signedOrgStore!=null&&signedOrgStore>0;
            if(actualStore&&signedPermissions.containsAll(List.of("business.review.read.store","business.sales.report.read.store"))){
                ops.add("READ");
                for(String operation:List.of("business.review.create.store","business.review.plan.write.store",
                        "business.review.plan.confirm.store","business.review.observation.read.store")){
                    if(signedPermissions.contains(operation))ops.add(operation);
                }
            }
            if(actualStore&&signedPermissions.contains("business.review.action.read.own")){
                ops.add("ACTION_READ_OWN");
                if(signedPermissions.contains("business.review.action.feedback.own"))ops.add("ACTION_FEEDBACK_OWN");
            }
            if(signedPermissions.contains("business.review.experience.read")){
                ops.add("EXPERIENCE_READ");
                if(signedPermissions.contains("business.review.experience.feedback.own"))ops.add("EXPERIENCE_FEEDBACK_OWN");
            }
            if(signedPermissions.contains("business.review.experience.governance.review"))ops.add("EXPERIENCE_GOVERNANCE_REVIEW");
            reviews.put("directOperations",List.copyOf(ops));
        }
        result.add(reviews);
        result.add(capability("interviews", "访谈", "准备访谈提纲、确认问题并整理访谈资产。", "经营与知识", "/interviews", domains.contains("interview"), "场景、角色与目标"));
        result.add(capability("knowledge", "知识与工作上下文", "在授权资料中检索并核对引用。", "经营与知识", "/platform-operations/knowledge", platformOperationsDiscovered, "问题与资料范围"));
        result.add(capability("notifications", "消息与提醒", "核对站内消息、收件人与真实渠道状态。", "协作与管理", "/tools/notifications", false, "收件人与内容"));
        var promotions = capability("promotions", "发布与推广", "准备精确版本的内容计划，核对渠道与效果来源。", "内容与推广", "/tools/promotions", false, "正文版本、账号与素材");
        promotions.put("availability", "NOT_CONFIGURED"); promotions.put("reason", "尚未配置真实外部发布渠道；模拟效果不代表真实采集"); result.add(promotions);
        if (administrator) {
            var admin = capability("admin", "账号与运行管理", "管理账号，查看已接入能力和运行状态。", "协作与管理", "/users", true, "管理权限");
            admin.put("authorization", Map.of("status", "AUTHORIZED", "checkMode", "PERMISSION_CHECKED", "permission", "auth.users.manage"));
            result.add(admin);
        }
        return result;
    }
    private Map<String, Object> capability(String id, String name, String description, String category, String path, boolean discovered, String inputs) {
        Map<String, Object> value = new LinkedHashMap<>(); value.put("id", id); value.put("name", name); value.put("description", description); value.put("category", category); value.put("professionalPath", path);
        value.put("availability", discovered ? "AVAILABLE" : "UNKNOWN"); value.put("reason", discovered ? "已在Agent目录发现对应能力；此状态不代表依赖实时健康或用户获准执行" : "尚未在Agent目录确认对应能力；实际状态以目标接口响应为准");
        value.put("authorization", Map.of("status", "NOT_EVALUATED", "checkMode", "PER_OPERATION", "reason", "具体用户权限和资源范围由目标业务接口逐请求校验"));
        value.put("inputRequirements", List.of(inputs)); value.put("outputTypes", List.of()); value.put("directOperations", List.of());
        value.put("goalExample", "请帮我完成" + name + "相关工作，先核对" + inputs + "。"); return value;
    }
}
