package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Domain;
import java.util.Map;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

/** 仅由明确相互独立的真实四域读取、权限、执行通道组成；不把项目中的观察端或局部执行端自动加入。 */
@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,MarketingHrCaseWorkflow.SWITCH,HrHandoffAuthorityRpc.SWITCH,
        "handoff.hr-rehearsal.activate-four-domain-registry"},havingValue="true")
class MarketingHrCaseDomainRegistryConfiguration {
    @Bean MarketingHrCaseDomainRegistry hrCaseDomainRegistry(Environment e,
            @Qualifier("hrCustomerDomainBinding") MarketingHrCaseWorkflow.DomainBinding customer,
            @Qualifier("hrListingDomainBinding") MarketingHrCaseWorkflow.DomainBinding listing,
            @Qualifier("hrMarketingDomainBinding") MarketingHrCaseWorkflow.DomainBinding marketing,
            @Qualifier("hrAgentDomainBinding") MarketingHrCaseWorkflow.DomainBinding agent){
        HandoffIsolatedAdminSupport.requireLoopback(e);
        var all=Map.of(Domain.CUSTOMER,customer,Domain.LISTING,listing,Domain.MARKETING,marketing,Domain.AGENT,agent);
        return ()->all;
    }
}

@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,MarketingHrCaseWorkflow.SWITCH,"handoff.hr-rehearsal.media-origin-enabled",
        "handoff.hr-rehearsal.private-import-origin-enabled"},havingValue="true")
class MarketingHrLibraryOriginalStoreConfiguration {
    @Bean MarketingHrNativeLibraryCoverage hrNativeLibraryCoverage(JdbcTemplate jdbc,Environment e){
        HandoffIsolatedAdminSupport.requireLoopback(e);
        return new MarketingHrNativeLibraryCoverage(jdbc,e.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class));
    }
}
