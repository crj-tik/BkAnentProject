package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.security.PrivateKey;
import java.time.Clock;
import java.nio.file.Path;
import java.util.*;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

/** 转交真实客户端原签名会话与四域确切办件证据；无真实已登记写端时不建正式 Binding。 */
final class MarketingHrCaseAuthAdapter implements MarketingHrCaseWorkflow.AuthLive {
    private final MarketingHrCustomerOriginLookup customer;
    private final MarketingHrNativeLibraryCoverage ownedLibrary;
    private final HrHandoffAuthorityRpc authority;
    private final Map<Domain,MarketingHrCaseWorkflow.DomainBinding> domains;
    private final Pin authPin;
    private final String id;
    private final PrivateKey signer;
    private final Clock clock;
    MarketingHrCaseAuthAdapter(MarketingHrCustomerOriginLookup customer,MarketingHrNativeLibraryCoverage ownedLibrary,HrHandoffAuthorityRpc authority,
            Map<Domain,MarketingHrCaseWorkflow.DomainBinding> domains,Pin authPin,String id,PrivateKey signer,Clock clock) {
        this.customer=customer;this.ownedLibrary=ownedLibrary;this.authority=authority;this.domains=Map.copyOf(domains);
        this.authPin=authPin;this.id=id;this.signer=signer;this.clock=clock;
    }
    @Override public long originalStore(CaseSource exact) {
        var origin=customer.observeAssets(exact.caseRef());
        Long fromCustomer=origin.status()==HrHandoffCustomerOriginRpc.AssetStatus.OBSERVED_PROFILE_AND_OPEN_INQUIRY?origin.observedStore():null;
        Long fromLibrary=ownedLibrary==null?null:ownedLibrary.verifiedOriginalStore(exact);
        // 私图也是原店历史锚，但它只定查询原店，不能把任一域的未知改成成功。两份真锚冲突应阻断。
        if(fromCustomer!=null&&fromLibrary!=null&&!fromCustomer.equals(fromLibrary))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        if(fromCustomer!=null)return fromCustomer;
        if(fromLibrary!=null)return fromLibrary;
        var q=HrHandoffAuthorityRpc.HistoryProbe.sign(exact,clock.instant(),id,signer);
        var p=authority.historicalOriginalStore(q);
        if (p==null) throw unavailable(); p.verify(q,authPin,clock.instant()); return p.store();
    }
    @Override public UserSeal authorize(Action action,Target t,MarketingHrCaseWorkflow.Ingress matches,UUID request,String prior) {
        var evidence=new ArrayList<HrHandoffAuthorityRpc.DomainInput>();
        if(HrHandoffAuthorityRpc.requiresLiveDomains(action)) for(var d:Domain.values()) {
            var exact=HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore());
            var bound=domains.get(d); var nonce=UUID.randomUUID();
            if (bound==null) throw unavailable();
            // 人工确认/独审/提交的实时证据必须再核当前冻结版，不能重新用首版草图盘点。
            var source=bound.port().readCurrent(t,nonce);
            if (source==null) throw unavailable();
            source.verify(d,exact,nonce,bound.pin(),clock.instant());
            var rights=bound.port().verifyRecipient(t,source);
            if (rights==null) throw unavailable();
            rights.verify(t,source,bound.pin(),clock.instant());
            evidence.add(new HrHandoffAuthorityRpc.DomainInput(source,rights));
        }
        if (!evidence.isEmpty() && !t.manifestDigest().equals(HrHandoffCompletionEvidence.digest(HrHandoffAuthorityRpc.manifest(t.source(),t.originalStore(),
                evidence.stream().map(HrHandoffAuthorityRpc.DomainInput::source).toList())))) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        return authority.authorize(HrHandoffAuthorityRpc.Request.sign(action,t,matches.original().binding(),matches.original().credentialDigest(),
                matches.signed(),matches.userCommand(),request,prior,evidence,clock.instant(),id,signer));
    }
    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
}

/** 只由真实域执行集成声明；尚未提供或任何域缺少原生 CAS 时保持待核。 */
interface MarketingHrCaseDomainRegistry {
    Map<Domain,MarketingHrCaseWorkflow.DomainBinding> authoritativeDomains();
}
@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,HrHandoffCustomerOriginRpc.SWITCH,MarketingHrCaseWorkflow.SWITCH,HrHandoffAuthorityRpc.SWITCH,"handoff.hr-rehearsal.activate-four-domain-registry"},havingValue="true")
class MarketingHrCaseAuthAdapterConfiguration {
    private static final String P="handoff.hr-rehearsal.case-authority.";
    @DubboReference(group=HrHandoffAuthorityRpc.GROUP,version=HrHandoffAuthorityRpc.VERSION,retries=0,timeout=1100,check=false)
    private HrHandoffAuthorityRpc authority;
    @Bean
    MarketingHrCaseWorkflow.Bindings hrCaseBindings(Environment env,MarketingHrCaseDomainRegistry registry,MarketingHrCustomerOriginLookup customer,
            org.springframework.beans.factory.ObjectProvider<MarketingHrNativeLibraryCoverage> library) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var domains=Map.copyOf(registry.authoritativeDomains());
        var id=env.getRequiredProperty(P+"marketing.key-id");
        var signer=ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty(P+"marketing.private-key-file")));
        var pin=new Pin(env.getRequiredProperty(P+"auth.key-id"),ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(P+"auth.public-key")));
        return new MarketingHrCaseWorkflow.Bindings(pin,new MarketingHrCaseAuthAdapter(customer,library.getIfAvailable(),authority,domains,pin,id,signer,Clock.systemUTC()),id,signer,domains);
    }
}
