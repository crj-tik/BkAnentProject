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

/** 原独审实际命令核完本次完整原根后的唯一窄动作；不具备PREPARE、ACTIVATE、通用业务或用户会话签发。 */
@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,HrHandoffAuthorityRpc.SWITCH,HrHandoffReviewCommandRpc.SWITCH,
        HrHandoffCommandStateRpc.SWITCH,HrHandoffInventoryEvidenceRpc.SWITCH,HrHandoffBackgroundReviewRpc.SWITCH,
        "auth.authorization.enabled"},havingValue="true")
class AuthHrBackgroundReviewConfiguration {
    @Bean ServiceBean<HrHandoffBackgroundReviewRpc> hrOriginalReview(AuthHrInventoryEvidenceStore inventory,AuthAuthorizationProperties properties,
            Environment env,ApplicationContext context){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        String p="handoff.hr-rehearsal.case-authority.marketing.";
        var market=new Pin(env.getRequiredProperty(p+"key-id"),ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(p+"public-key")));
        var auth=new Pin(properties.getResponseKeyId(),ServiceIdentityCrypto.decodePublicKey(properties.getResponsePublicKey()));
        var service=new ServiceBean<HrHandoffBackgroundReviewRpc>(context);
        service.setInterface(HrHandoffBackgroundReviewRpc.class);service.setGroup(HrHandoffBackgroundReviewRpc.GROUP);
        service.setVersion(HrHandoffBackgroundReviewRpc.VERSION);service.setRegister(false);service.setSerialization("fastjson2ctor");service.setPreferSerialization("fastjson2ctor");
        service.setRef(provider(inventory,market,auth,properties.signingKey(),Clock.systemUTC()));return service;
    }
    static HrHandoffBackgroundReviewRpc provider(AuthHrInventoryEvidenceStore inventory,Pin marketing,Pin auth,PrivateKey signer,Clock clock){
        if(marketing.key().equals(auth.key()))throw denied();
        return request->{
            if(request==null)throw denied();
            request.verify(marketing,clock.instant());
            var fresh=inventory.freshReview(request.target(),request.sourceAttempt(),request.userRequest(),request.command());
            var actual=fresh.command();var now=clock.instant();request.verify(marketing,now);
            long expires=Math.min(request.expires(),fresh.proofDeadline());
            if(expires<=now.getEpochSecond())throw new AuthzException(AuthzErrorCode.EXPIRED);
            // actor、原请求摘要、原接手和原accept都只来自Auth持久真实原命令；绝不从后台入参或旧用户票猜出。
            var u=new UserSeal(Action.INDEPENDENT_REVIEW,request.target().binding(),actual.request(),actual.reviewer(),actual.recipientBroker(),actual.original(),
                    actual.accept(),now.getEpochSecond(),expires,auth.id(),null);
            var oldContract=new UserSeal(u.action(),u.target(),u.request(),u.actor(),u.recipientBroker(),u.originalRequestDigest(),u.previousStep(),u.issued(),u.expires(),u.keyId(),
                    ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign("bkanent:hr-handoff:completion:v1:auth:"+purposeToken(u.action()),
                            AuthzContract.ALGORITHM,u.bytes(),signer)));
            oldContract.verify(Action.INDEPENDENT_REVIEW,request.target(),actual.request(),actual.reviewer(),actual.original(),actual.accept(),auth,now);
            return HrHandoffBackgroundReviewRpc.Reply.sign(request,oldContract,now,auth.id(),signer);
        };
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
