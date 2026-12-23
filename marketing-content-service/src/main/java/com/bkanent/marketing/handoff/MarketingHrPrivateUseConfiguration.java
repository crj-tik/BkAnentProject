package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Domain;
import com.bkanent.marketing.draft.MarketingHrPrivateImportManager;
import com.bkanent.marketing.draft.MarketingHrTradeContinuation;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,MarketingHrCaseWorkflow.SWITCH,"handoff.hr-rehearsal.marketing-private-use-enabled","handoff.hr-rehearsal.activate-four-domain-registry"},havingValue="true")
class MarketingHrPrivateUseConfiguration {
    @Bean
    MarketingHrPrivateImportManager.CompletedEffect hrMarketingCompletedEffect(JdbcTemplate jdbc,Environment env,MarketingHrCaseWorkflow workflow) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var ledger=new MarketingHrCaseLedger(jdbc,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class));
        var suspended=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        suspended.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        return (ref,version,hash,receipt)->suspended.executeWithoutResult(status->{
            var exact=ledger.visibleTargetIfComplete(ref,version,hash);
            if (exact==null || !ledger.effectiveFor(exact,Domain.MARKETING,receipt)) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            workflow.requireCommittedAuthority(exact);
        });
    }
    @Bean MarketingHrPrivateImportManager hrPrivateImportManager(JdbcTemplate jdbc,MarketingHrPrivateImportManager.CompletedEffect effect,Environment env) {
        var manager=new MarketingHrPrivateImportManager(jdbc,effect,
            env.getProperty("handoff.hr-rehearsal.marketing-private-only-domain-enabled",Boolean.class,false),
            env.getProperty(MarketingHrWorkflowSaveResponsibility.SWITCH,Boolean.class,false));
        manager.bindSuccessor(new MarketingHrSuccessorResponsibility(jdbc));
        return manager;
    }
    @Bean
    @ConditionalOnProperty(name="handoff.hr-rehearsal.marketing-direct-source-enabled",havingValue="true")
    com.bkanent.marketing.draft.MarketingHrDirectSourceManagement hrDirectSourceManagement(
            JdbcTemplate jdbc,MarketingHrPrivateImportManager.CompletedEffect committed,Environment env){
        var management=new com.bkanent.marketing.draft.MarketingHrDirectSourceManagement(jdbc,committed,
                env.getProperty("handoff.hr-rehearsal.marketing-linked-direct-case-enabled",Boolean.class,false));
        management.bindSuccessor(new MarketingHrSuccessorMember(jdbc));return management;
    }
    @Bean MarketingHrTradeContinuation hrTradeContinuation(JdbcTemplate jdbc,MarketingHrPrivateImportManager.CompletedEffect effect,
            org.springframework.beans.factory.ObjectProvider<MarketingHrTradeContinuation.CompletedSource> source,Environment env) {
        var actual=source.getIfAvailable();
        if(env.getProperty("handoff.hr-rehearsal.marketing-completed-trade-case-enabled",Boolean.class,false)&&actual==null)
            throw new IllegalStateException("原成交稿功能没有真实 Listing 来源");
        var continuation=new MarketingHrTradeContinuation(jdbc,effect,actual);
        continuation.bindSuccessor(new MarketingHrSuccessorMember(jdbc));return continuation;
    }
}
