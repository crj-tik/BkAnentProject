package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.Path;
import java.time.Clock;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,MarketingHrCaseWorkflow.SWITCH,HrHandoffAuthorityRpc.SWITCH,
        HrHandoffReviewCommandRpc.SWITCH,HrHandoffInventoryEvidenceRpc.SWITCH,HrHandoffDomainSnapshotTaskRpc.SWITCH,
        HrHandoffBackgroundReviewRpc.SWITCH,"handoff.hr-rehearsal.activate-four-domain-registry"},havingValue="true")
class MarketingHrBackgroundReviewConfiguration {
    private static final String P="handoff.hr-rehearsal.case-authority.";
    @DubboReference(group=HrHandoffBackgroundReviewRpc.GROUP,version=HrHandoffBackgroundReviewRpc.VERSION,retries=0,timeout=1100,check=false,url="${handoff.hr-rehearsal.paged-rpc.background-review}",
            parameters={"serialization=fastjson2ctor"})
    private HrHandoffBackgroundReviewRpc review;
    @DubboReference(group=HrHandoffReviewCommandRpc.GROUP,version=HrHandoffReviewCommandRpc.VERSION,retries=0,timeout=1100,check=false,url="${handoff.hr-rehearsal.paged-rpc.review-command}",
            parameters={"serialization=fastjson2ctor"})
    private HrHandoffReviewCommandRpc intents;
    @Bean MarketingHrReviewIntentClient hrReviewIntentClient(JdbcTemplate jdbc,Environment env){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        return new MarketingHrReviewIntentClient(new MarketingHrCaseLedger(jdbc,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class)),
                intents,pin(env,"marketing"),pin(env,"auth"),ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty(P+"marketing.private-key-file"))),Clock.systemUTC());
    }
    @Bean MarketingHrBackgroundReviewClient hrBackgroundReviewClient(JdbcTemplate jdbc,Environment env){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        return new MarketingHrBackgroundReviewClient(new MarketingHrCaseLedger(jdbc,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class)),
                review,pin(env,"marketing"),pin(env,"auth"),ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty(P+"marketing.private-key-file"))),Clock.systemUTC());
    }
    private static Pin pin(Environment e,String name){return new Pin(e.getRequiredProperty(P+name+".key-id"),ServiceIdentityCrypto.decodePublicKey(e.getRequiredProperty(P+name+".public-key")));}
}
