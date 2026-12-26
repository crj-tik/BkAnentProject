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
        HrHandoffReviewCommandRpc.SWITCH,HrHandoffCommandStateRpc.SWITCH,HrHandoffInventoryEvidenceRpc.SWITCH,
        "handoff.hr-rehearsal.activate-four-domain-registry"},havingValue="true")
class MarketingHrInventoryEvidenceConfiguration {
    private static final String P="handoff.hr-rehearsal.case-authority.";
    @DubboReference(group=HrHandoffInventoryEvidenceRpc.GROUP,version=HrHandoffInventoryEvidenceRpc.VERSION,retries=0,timeout=1100,check=false,url="${handoff.hr-rehearsal.paged-rpc.inventory}",
            parameters={"serialization=fastjson2ctor"})
    private HrHandoffInventoryEvidenceRpc evidence;
    @Bean MarketingHrInventoryEvidenceClient hrInventoryEvidenceClient(JdbcTemplate jdbc,Environment env){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        return new MarketingHrInventoryEvidenceClient(new MarketingHrCaseLedger(jdbc,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class)),
                evidence,pin(env,"marketing"),pin(env,"auth"),
                ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty(P+"marketing.private-key-file"))),Clock.systemUTC());
    }
    private static Pin pin(Environment e,String key){
        return new Pin(e.getRequiredProperty(P+key+".key-id"),ServiceIdentityCrypto.decodePublicKey(e.getRequiredProperty(P+key+".public-key")));
    }
}
