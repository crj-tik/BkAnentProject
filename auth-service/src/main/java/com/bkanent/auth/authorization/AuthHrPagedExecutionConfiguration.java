package com.bkanent.auth.authorization;

import com.bkanent.auth.config.AuthAuthorizationProperties;
import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.security.PrivateKey;
import java.time.Clock;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;

/** 只在原隔离审批执行链启用；每个动作仍独立验证原案与现行权限。 */
@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,HrHandoffAuthorityRpc.SWITCH,HrHandoffReviewCommandRpc.SWITCH,
        HrHandoffCommandStateRpc.SWITCH,HrHandoffInventoryEvidenceRpc.SWITCH,HrHandoffBackgroundReviewRpc.SWITCH,HrHandoffBatchPrepareRpc.SWITCH,HrHandoffFinalPreparePageRpc.SWITCH,HrHandoffFinalActivateRpc.SWITCH,
        "auth.authorization.enabled"},havingValue="true")
class AuthHrPagedExecutionConfiguration {
    @Bean ServiceBean<HrHandoffBatchPrepareRpc> hrBatchPrepare(AuthHrInventoryEvidenceStore inventory,AuthAuthorizationProperties properties,
            Environment env,ApplicationContext context){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        String p="handoff.hr-rehearsal.case-authority.marketing.";
        var market=new Pin(env.getRequiredProperty(p+"key-id"),ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(p+"public-key")));
        var auth=new Pin(properties.getResponseKeyId(),ServiceIdentityCrypto.decodePublicKey(properties.getResponsePublicKey()));
        var service=new ServiceBean<HrHandoffBatchPrepareRpc>(context);
        service.setInterface(HrHandoffBatchPrepareRpc.class);service.setGroup(HrHandoffBatchPrepareRpc.GROUP);service.setVersion(HrHandoffBatchPrepareRpc.VERSION);
        service.setRegister(false);service.setSerialization("fastjson2ctor");service.setPreferSerialization("fastjson2ctor");
        service.setRef(new AuthHrBatchPrepareAuthority(inventory,market,auth,properties.signingKey(),Clock.systemUTC()));return service;
    }
    @Bean ServiceBean<HrHandoffFinalPreparePageRpc> hrFinalPreparePage(AuthHrInventoryEvidenceStore inventory,AuthAuthorizationProperties properties,
            Environment env,ApplicationContext context){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        String p="handoff.hr-rehearsal.case-authority.marketing.";
        var market=new Pin(env.getRequiredProperty(p+"key-id"),ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(p+"public-key")));
        var auth=new Pin(properties.getResponseKeyId(),ServiceIdentityCrypto.decodePublicKey(properties.getResponsePublicKey()));
        var service=new ServiceBean<HrHandoffFinalPreparePageRpc>(context);
        service.setInterface(HrHandoffFinalPreparePageRpc.class);service.setGroup(HrHandoffFinalPreparePageRpc.GROUP);service.setVersion(HrHandoffFinalPreparePageRpc.VERSION);
        service.setRegister(false);service.setSerialization("fastjson2ctor");service.setPreferSerialization("fastjson2ctor");
        service.setRef(new AuthHrFinalPreparePageAuthority(inventory,market,auth,properties.signingKey(),Clock.systemUTC()));return service;
    }
    @Bean ServiceBean<HrHandoffFinalActivateRpc> hrFinalActivate(AuthHrInventoryEvidenceStore inventory,AuthAuthorizationProperties properties,
            Environment env,ApplicationContext context){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        String p="handoff.hr-rehearsal.case-authority.marketing.";
        var market=new Pin(env.getRequiredProperty(p+"key-id"),ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(p+"public-key")));
        var auth=new Pin(properties.getResponseKeyId(),ServiceIdentityCrypto.decodePublicKey(properties.getResponsePublicKey()));
        var service=new ServiceBean<HrHandoffFinalActivateRpc>(context);
        service.setInterface(HrHandoffFinalActivateRpc.class);service.setGroup(HrHandoffFinalActivateRpc.GROUP);service.setVersion(HrHandoffFinalActivateRpc.VERSION);
        service.setRegister(false);service.setSerialization("fastjson2ctor");service.setPreferSerialization("fastjson2ctor");
        service.setRef(new AuthHrFinalActivateAuthority(inventory,market,auth,properties.signingKey(),Clock.systemUTC()));return service;
    }
}
