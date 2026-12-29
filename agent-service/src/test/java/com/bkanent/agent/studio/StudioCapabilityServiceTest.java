package com.bkanent.agent.studio;

import com.bkanent.agent.registry.AgentRegistry;
import com.bkanent.agent.registry.AgentDescriptorSource;
import com.bkanent.agent.registry.AgentRuntimeType;
import com.bkanent.agent.registry.RegisteredAgentDescriptor;
import com.bkanent.common.agent.AgentCard;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StudioCapabilityServiceTest {
    @Test
    void discoveryAndExactCurrentGrantAreBothRequiredAndTwoCustomerReadsDoNotImplyEachOther() {
        var registry=mock(AgentRegistry.class);
        var card=new AgentCard("customer-agent","客户","测试","1",List.of(),List.of("customer","listing"),
                true,true,"http://localhost/a2a",List.of("text"),List.of("text"));
        when(registry.listDescriptors()).thenReturn(List.of(new RegisteredAgentDescriptor("customer-agent","http://localhost",
                "/.well-known/agent.json","/a2a",AgentRuntimeType.ALIBABA_A2A,AgentDescriptorSource.STATIC_CONFIG,card,Map.of())));
        var service=new StudioCapabilityService(registry);
        var onlyEntrust=service.list(false,null,List.of("customer.entrust.expiring.read","listing.read"));
        assertThat(capability(onlyEntrust,"customers").get("directOperations")).isEqualTo(List.of("READ_ENTRUST"));
        assertThat(capability(onlyEntrust,"listings").get("directOperations")).isEqualTo(List.of("READ"));
        var onlyProfile=service.list(false,null,List.of("customer.read.all","customer.entrust.read.all"));
        assertThat(capability(onlyProfile,"customers").get("directOperations")).isEqualTo(List.of("READ"));
        assertThat(capability(onlyProfile,"listings").get("directOperations")).isEqualTo(List.of());
        assertThat(capability(service.list(true,null,List.of()),"customers").get("directOperations")).isEqualTo(List.of());
        assertThat(capability(service.list(true,23L,List.of()),"listings").get("directOperations")).isEqualTo(List.of());
        assertThat(capability(service.list(false,23L,List.of("listing.commission.issue.review.store")),"listings").get("directOperations")).isEqualTo(List.of("COMMISSION_ISSUE_REVIEW"));
        assertThat(capability(service.list(false,null,List.of("listing.commission.issue.review.store")),"listings").get("directOperations")).isEqualTo(List.of());
        assertThat(capability(service.list(false,null,List.of("listing.commission.confirm.own")),"listings").get("directOperations")).isEqualTo(List.of());
        assertThat(capability(service.list(false,null,List.of("listing.commission.read.own","listing.commission.confirm.own","listing.commission.issue.own")),"listings").get("directOperations")).isEqualTo(List.of("COMMISSION_READ","COMMISSION_CONFIRM","COMMISSION_ISSUE"));
        when(registry.listDescriptors()).thenReturn(List.of());
        var undiscovered=capability(service.list(false,null,List.of("customer.read","customer.entrust.expiring.read")),"customers");
        assertThat(undiscovered.get("availability")).isEqualTo("UNKNOWN");
        assertThat(undiscovered.get("directOperations")).isEqualTo(List.of());
    }

    @Test void independentCommissionRateCapabilityRequiresActualIdentityAndExactGrant(){
        var registry=mock(AgentRegistry.class);
        var card=new AgentCard("listing-agent","房源","测试","1",List.of(),List.of("listing"),
                true,true,"http://localhost/a2a",List.of("text"),List.of("text"));
        when(registry.listDescriptors()).thenReturn(List.of(new RegisteredAgentDescriptor("listing-agent","http://localhost",
                "/.well-known/agent.json","/a2a",AgentRuntimeType.ALIBABA_A2A,AgentDescriptorSource.STATIC_CONFIG,card,Map.of())));
        var service=new StudioCapabilityService(registry);
        var read=com.bkanent.common.authz.ListingCommissionRateStoreReceipt.READ_OWN;
        var request=com.bkanent.common.authz.ListingCommissionRateStoreReceipt.REQUEST_OWN;
        var storeRead=com.bkanent.common.authz.ListingCommissionRateStoreReceipt.READ_STORE;
        var review=com.bkanent.common.authz.ListingCommissionRateStoreReceipt.REVIEW_STORE;
        var all=List.of(read,request,storeRead,review);
        assertThat(capability(service.list(true,501L,101L,null,100L,all),"listings").get("directOperations"))
                .isEqualTo(List.of("COMMISSION_RATE_STORE_READ","COMMISSION_RATE_STORE_REVIEW"));
        assertThat(capability(service.list(false,501L,101L,901L,100L,List.of(read,request)),"listings").get("directOperations"))
                .isEqualTo(List.of("COMMISSION_RATE_READ","COMMISSION_RATE_REQUEST"));
        assertThat(capability(service.list(false,501L,101L,901L,100L,List.of(request)),"listings").get("directOperations"))
                .isEqualTo(List.of("COMMISSION_RATE_REQUEST"));
        assertThat(capability(service.list(false,501L,101L,null,100L,List.of(review)),"listings").get("directOperations"))
                .isEqualTo(List.of("COMMISSION_RATE_STORE_REVIEW"));
        assertThat(capability(service.list(true,null,101L,901L,100L,all),"listings").get("directOperations")).isEqualTo(List.of());
        assertThat(capability(service.list(true,501L,null,901L,100L,all),"listings").get("directOperations")).isEqualTo(List.of());
        assertThat(capability(service.list(true,501L,101L,901L,null,all),"listings").get("directOperations")).isEqualTo(List.of());
        assertThat(capability(service.list(true,501L,101L,901L,100L,List.of()),"listings").get("directOperations")).isEqualTo(List.of());
        assertThat(capability(service.list(false,501L,101L,901L,100L,all),"listings").get("directOperations"))
                .isEqualTo(List.of("COMMISSION_RATE_READ","COMMISSION_RATE_REQUEST","COMMISSION_RATE_STORE_READ","COMMISSION_RATE_STORE_REVIEW"));
        var sr=com.bkanent.common.authz.ListingCommissionRateStoreReceipt.READ_SUPERVISOR;
        var sw=com.bkanent.common.authz.ListingCommissionRateStoreReceipt.REVIEW_SUPERVISOR;
        assertThat(capability(service.list(false,null,null,null,100L,301L,List.of(sr,sw)),"listings").get("directOperations"))
                .isEqualTo(List.of("COMMISSION_RATE_SUPERVISOR_READ","COMMISSION_RATE_SUPERVISOR_REVIEW"));
        assertThat(capability(service.list(false,501L,101L,null,100L,List.of(sr)),"listings").get("directOperations"))
                .isEqualTo(List.of("COMMISSION_RATE_SUPERVISOR_READ"));
        assertThat(capability(service.list(true,null,null,null,null,301L,List.of(sr,sw)),"listings").get("directOperations")).isEqualTo(List.of());
        assertThat(capability(service.list(true,null,null,null,100L,null,List.of(sr,sw)),"listings").get("directOperations")).isEqualTo(List.of());
        when(registry.listDescriptors()).thenReturn(List.of());
        assertThat(capability(service.list(true,501L,101L,901L,100L,all),"listings").get("directOperations")).isEqualTo(List.of());
    }

    @Test void separateRefundActionsRequireActualScopeAndExplicitPermission(){
        var registry=mock(AgentRegistry.class);
        var card=new AgentCard("listing-agent","房源","测试","1",List.of(),List.of("listing"),true,true,"http://localhost/a2a",List.of("text"),List.of("text"));
        when(registry.listDescriptors()).thenReturn(List.of(new RegisteredAgentDescriptor("listing-agent","http://localhost","/.well-known/agent.json",
                "/a2a",AgentRuntimeType.ALIBABA_A2A,AgentDescriptorSource.STATIC_CONFIG,card,Map.of())));
        var service=new StudioCapabilityService(registry);
        var ownRead=com.bkanent.common.authz.ListingCommissionRefundScopeReceipt.READ_OWN;
        var request=com.bkanent.common.authz.ListingCommissionRefundScopeReceipt.REQUEST_OWN;
        var register=com.bkanent.common.authz.ListingCommissionRefundScopeReceipt.REGISTER_OWN;
        var storeRead=com.bkanent.common.authz.ListingCommissionRefundScopeReceipt.READ_STORE;
        var review=com.bkanent.common.authz.ListingCommissionRefundScopeReceipt.REVIEW_STORE;
        var removedConfirm="listing.commission.refund.confirm.store";
        var all=List.of(ownRead,request,register,storeRead,review,removedConfirm);
        assertThat(capability(service.list(false,501L,101L,901L,100L,List.of(ownRead,request,register)),"listings").get("directOperations"))
                .isEqualTo(List.of("COMMISSION_REFUND_READ","COMMISSION_REFUND_REQUEST","COMMISSION_REFUND_REGISTER"));
        assertThat(capability(service.list(true,501L,101L,null,100L,all),"listings").get("directOperations"))
                .isEqualTo(List.of("COMMISSION_REFUND_STORE_READ","COMMISSION_REFUND_STORE_REVIEW"));
        assertThat(capability(service.list(false,501L,101L,null,100L,List.of(removedConfirm,"listing.commission.refund.review.supervisor","listing.commission.refund.confirm.supervisor")),"listings").get("directOperations"))
                .isEqualTo(List.of());
        assertThat(capability(service.list(true,501L,null,901L,100L,all),"listings").get("directOperations")).isEqualTo(List.of());
        assertThat(capability(service.list(true,501L,101L,901L,null,all),"listings").get("directOperations")).isEqualTo(List.of());
        assertThat(capability(service.list(true,501L,101L,901L,100L,List.of()),"listings").get("directOperations")).isEqualTo(List.of());
        assertThat(capability(service.list(false,501L,101L,901L,100L,List.of("listing.commission.issue.review.store","listing.commission.rate.review.store")),"listings").get("directOperations"))
                .isEqualTo(List.of("COMMISSION_ISSUE_REVIEW","COMMISSION_RATE_STORE_REVIEW"));
        when(registry.listDescriptors()).thenReturn(List.of());
        assertThat(capability(service.list(true,501L,101L,901L,100L,all),"listings").get("directOperations")).isEqualTo(List.of());
    }

    @Test
    void retiredDomainsAreAbsentAndDiscoveryDoesNotGrantDirectOperations() {
        AgentRegistry registry = mock(AgentRegistry.class);
        when(registry.listDescriptors()).thenReturn(List.of());
        List<Map<String, Object>> capabilities = new StudioCapabilityService(registry).list(true);

        assertThat(capabilities).extracting(item -> item.get("id"))
                .contains("reviews")
                .doesNotContain("contracts", "settlements");
        assertThat(capabilities).allSatisfy(item -> assertThat(item.get("directOperations")).isEqualTo(List.of()));
        assertThat(capability(capabilities, "business").get("availability")).isEqualTo("UNKNOWN");
        assertThat(capability(capabilities, "business").get("authorization"))
                .isEqualTo(Map.of("status", "NOT_EVALUATED", "checkMode", "PER_OPERATION",
                        "reason", "具体用户权限和资源范围由目标业务接口逐请求校验"));
        assertThat(capability(capabilities, "admin").get("authorization"))
                .isEqualTo(Map.of("status", "AUTHORIZED", "checkMode", "PERMISSION_CHECKED",
                        "permission", "auth.users.manage"));
    }

    @Test
    void platformOperationsDiscoveryIsSplitIntoAnalyticsReviewsAndKnowledge() {
        AgentRegistry registry = mock(AgentRegistry.class);
        AgentCard card = new AgentCard("platform-operations-agent", "平台经营", "平台经营能力", "1.0.0",
                List.of(), List.of("platform-operations"), true, true, "http://platform-operations-service/a2a",
                List.of("text"), List.of("text"));
        RegisteredAgentDescriptor descriptor = new RegisteredAgentDescriptor("platform-operations-agent",
                "http://platform-operations-service", "/.well-known/agent.json", "/a2a",
                AgentRuntimeType.ALIBABA_A2A, AgentDescriptorSource.STATIC_CONFIG, card, Map.of());
        when(registry.listDescriptors()).thenReturn(List.of(descriptor));

        List<Map<String, Object>> capabilities = new StudioCapabilityService(registry).list(false);

        assertThat(capability(capabilities, "business").get("availability")).isEqualTo("AVAILABLE");
        assertThat(capability(capabilities, "reviews").get("availability")).isEqualTo("AVAILABLE");
        assertThat(capability(capabilities, "knowledge").get("availability")).isEqualTo("AVAILABLE");
        assertThat(capability(capabilities, "interviews").get("availability")).isEqualTo("UNKNOWN");
        assertThat(capabilities).allSatisfy(item -> assertThat(item.get("directOperations")).isEqualTo(List.of()));
    }

    @Test
    void onlyExistingSignedReviewOperationsAreProjectedForCurrentStore() {
        AgentRegistry registry = mock(AgentRegistry.class);
        var card = new AgentCard("platform-operations-agent", "平台经营", "平台经营能力", "1.0.0",
                List.of(), List.of("platform-operations"), true, true, "http://platform-operations-service/a2a",
                List.of("text"), List.of("text"));
        when(registry.listDescriptors()).thenReturn(List.of(new RegisteredAgentDescriptor("platform-operations-agent",
                "http://platform-operations-service", "/.well-known/agent.json", "/a2a",
                AgentRuntimeType.ALIBABA_A2A, AgentDescriptorSource.STATIC_CONFIG, card, Map.of())));
        var service = new StudioCapabilityService(registry);
        String read = "business.review.read.store", write = "business.review.plan.write.store",
                confirm = "business.review.plan.confirm.store", report="business.sales.report.read.store";

        assertThat(capability(service.list(true, null, List.of(read, write, confirm)), "reviews").get("directOperations"))
                .isEqualTo(List.of());
        assertThat(capability(service.list(true, 23L, 101L, null, 100L, List.of(write, confirm)), "reviews").get("directOperations"))
                .isEqualTo(List.of());
        assertThat(capability(service.list(false, 23L, 101L, null, 100L, List.of(read,report)), "reviews").get("directOperations"))
                .isEqualTo(List.of("READ"));
        assertThat(capability(service.list(false, 23L, 101L, null, 100L, List.of(read, write,report)), "reviews").get("directOperations"))
                .isEqualTo(List.of("READ", write));
        var all = service.list(false, 23L, 101L, null, 100L, List.of(read, write, confirm, report,"business.review.action.feedback.store"));
        assertThat(capability(all, "reviews").get("directOperations")).isEqualTo(List.of("READ", write, confirm));
        String create="business.review.create.store", observation="business.review.observation.read.store";
        assertThat(capability(service.list(false,23L,101L,null,100L,List.of(read,create,observation,report)),"reviews").get("directOperations"))
                .isEqualTo(List.of("READ",create,observation));
        assertThat(capability(service.list(true,23L,null,null,100L,List.of(read,create,write,confirm,observation,report)),"reviews").get("directOperations"))
                .isEqualTo(List.of());
        assertThat(capability(service.list(true,23L,101L,null,null,List.of(read,create,write,confirm,observation,report)),"reviews").get("directOperations"))
                .isEqualTo(List.of());
        assertThat(capability(all, "business").get("directOperations")).isEqualTo(List.of("SALES_REPORT_STORE"));
        assertThat(capability(service.list(false,23L,101L,null,100L,List.of(read,write,confirm)),"reviews").get("directOperations")).isEqualTo(List.of());
        assertThat(capability(all, "knowledge").get("directOperations")).isEqualTo(List.of());
    }

    @Test
    void reviewOwnActionAndExperienceDoNotInheritStoreReadOrAdminGovernance(){
        AgentRegistry registry=mock(AgentRegistry.class);
        var card=new AgentCard("platform-operations-agent","经营","经营能力","1.0.0",List.of(),List.of("platform-operations"),true,true,"http://platform-operations-service/a2a",List.of("text"),List.of("text"));
        when(registry.listDescriptors()).thenReturn(List.of(new RegisteredAgentDescriptor("platform-operations-agent",
                "http://platform-operations-service","/.well-known/agent.json","/a2a",AgentRuntimeType.ALIBABA_A2A,AgentDescriptorSource.STATIC_CONFIG,card,Map.of())));
        var service=new StudioCapabilityService(registry);
        String own="business.review.action.read.own",feedback="business.review.action.feedback.own",
                oldFeedback="business.review.action.feedback.store",experience="business.review.experience.read",
                rating="business.review.experience.feedback.own",governance="business.review.experience.governance.review";
        assertThat(capability(service.list(false,501L,101L,null,100L,List.of(own,feedback,experience,rating,oldFeedback)),"reviews").get("directOperations"))
                .isEqualTo(List.of("ACTION_READ_OWN","ACTION_FEEDBACK_OWN","EXPERIENCE_READ","EXPERIENCE_FEEDBACK_OWN"));
        assertThat(capability(service.list(true,null,null,null,100L,List.of(own,feedback,experience,rating,oldFeedback)),"reviews").get("directOperations"))
                .isEqualTo(List.of("EXPERIENCE_READ","EXPERIENCE_FEEDBACK_OWN"));
        assertThat(capability(service.list(true,501L,101L,null,100L,List.of(feedback,rating,oldFeedback)),"reviews").get("directOperations")).isEqualTo(List.of());
        assertThat(capability(service.list(false,null,null,null,100L,List.of(governance)),"reviews").get("directOperations")).isEqualTo(List.of("EXPERIENCE_GOVERNANCE_REVIEW"));
        assertThat(capability(service.list(true,501L,101L,41L,null,List.of(own,feedback,experience,rating,governance)),"reviews").get("directOperations")).isEqualTo(List.of());
    }

    @Test
    void salesScopeRequiresRealSignedIdentitiesAndFourIndependentPermissionCodes() {
        AgentRegistry registry=mock(AgentRegistry.class);
        var card=new AgentCard("platform-operations-agent","经营","经营能力","1.0.0",List.of(),List.of("platform-operations"),true,true,
                "http://platform-operations-service/a2a",List.of("text"),List.of("text"));
        when(registry.listDescriptors()).thenReturn(List.of(new RegisteredAgentDescriptor("platform-operations-agent","http://platform-operations-service",
                "/.well-known/agent.json","/a2a",AgentRuntimeType.ALIBABA_A2A,AgentDescriptorSource.STATIC_CONFIG,card,Map.of())));
        var service=new StudioCapabilityService(registry);
        var all=List.of("business.sales.report.read.own","business.sales.report.read.store","business.sales.report.read.all","business.sales.ranking.read.store");
        assertThat(capability(service.list(true,501L,101L,41L,100L,List.of("business.kpi.read.all","business.ranking.read.all","business.review.read.store")),"business").get("directOperations")).isEqualTo(List.of());
        assertThat(capability(service.list(true,501L,101L,41L,100L,all),"business").get("directOperations"))
                .isEqualTo(List.of("SALES_REPORT_OWN","SALES_REPORT_STORE","SALES_REPORT_ALL","SALES_RANKING_STORE"));
        assertThat(capability(service.list(false,501L,101L,null,100L,all),"business").get("directOperations"))
                .isEqualTo(List.of("SALES_REPORT_STORE","SALES_REPORT_ALL","SALES_RANKING_STORE"));
        assertThat(capability(service.list(false,null,null,null,100L,all),"business").get("directOperations")).isEqualTo(List.of("SALES_REPORT_ALL"));
        assertThat(capability(service.list(true,501L,null,41L,100L,all),"business").get("directOperations")).isEqualTo(List.of("SALES_REPORT_ALL"));
        assertThat(capability(service.list(true,501L,101L,41L,null,all),"business").get("directOperations")).isEqualTo(List.of());
        assertThat(capability(service.list(false,501L,101L,41L,100L,List.of("business.sales.ranking.read.store")),"business").get("directOperations"))
                .isEqualTo(List.of("SALES_RANKING_STORE"));
    }

    @Test
    void viewingHistoryUsesDistinctSignedOwnReadWriteReportAndStoreReviewOperations() {
        AgentRegistry registry=mock(AgentRegistry.class);
        var card=new AgentCard("customer-agent","客户","客户能力","1.0.0",List.of(),List.of("customer"),true,true,
                "http://customer-service/a2a",List.of("text"),List.of("text"));
        when(registry.listDescriptors()).thenReturn(List.of(new RegisteredAgentDescriptor("customer-agent","http://customer-service",
                "/.well-known/agent.json","/a2a",AgentRuntimeType.ALIBABA_A2A,AgentDescriptorSource.STATIC_CONFIG,card,Map.of())));
        var service=new StudioCapabilityService(registry);
        String read="customer.viewing.read.own",write="customer.viewing.write.own",temp="customer.temporary-buyer.read.own",review="customer.viewing.history.review";
        assertThat(capability(service.list(true,23L,List.of()),"customers").get("directOperations")).isEqualTo(List.of());
        assertThat(capability(service.list(false,23L,List.of(review)),"customers").get("directOperations")).isEqualTo(List.of("HISTORY_REVIEW"));
        assertThat(capability(service.list(false,23L,List.of("customer.viewing.anomaly.read.exact")),"customers").get("directOperations")).isEqualTo(List.of("VIEWING_ANOMALY_READ"));
        assertThat(capability(service.list(false,null,List.of("customer.viewing.anomaly.read.exact")),"customers").get("directOperations")).isEqualTo(List.of());
        assertThat(capability(service.list(false,null,List.of(review)),"customers").get("directOperations")).isEqualTo(List.of());
        assertThat(capability(service.list(false,23L,List.of(read)),"customers").get("directOperations")).isEqualTo(List.of("VIEWING_HISTORY"));
        assertThat(capability(service.list(false,23L,List.of(read,temp,write)),"customers").get("directOperations"))
                .isEqualTo(List.of("VIEWING_HISTORY","VIEWING_HISTORY_REPORT","VIEWING_HISTORY_SUBMIT"));
    }

    private Map<String, Object> capability(List<Map<String, Object>> capabilities, String id) {
        return capabilities.stream().filter(item -> id.equals(item.get("id"))).findFirst().orElseThrow();
    }
}
