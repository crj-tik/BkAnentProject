package com.bkanent.auth.authorization;

import com.bkanent.auth.config.AuthAuthorizationProperties;
import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.time.Clock;
import java.util.EnumMap;
import java.util.Locale;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.context.ApplicationContext;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.core.env.Environment;

/** 新后台盘点只从现有隔离正式交接入口启用；默认老制品及普通授权路径不变。 */
@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,HrHandoffAuthorityRpc.SWITCH,HrHandoffReviewCommandRpc.SWITCH,
        HrHandoffCommandStateRpc.SWITCH,"auth.authorization.enabled"},havingValue="true")
class AuthHrInventoryConfiguration {
    private static final String P="handoff.hr-rehearsal.case-authority.";
    @DubboReference(group=HrHandoffCommandStateRpc.GROUP,version=HrHandoffCommandStateRpc.VERSION,retries=0,timeout=1100,check=false,url="${handoff.hr-rehearsal.paged-rpc.central}",
            parameters={"serialization=fastjson2ctor"})
    private HrHandoffCommandStateRpc central;

    @Bean
    AuthHrInventoryEvidenceStore hrInventoryEvidence(AuthorizationRepository repository,AuthAuthorizationProperties props,Environment env){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var auth=new Pin(props.getResponseKeyId(),ServiceIdentityCrypto.decodePublicKey(props.getResponsePublicKey()));
        var marketing=pin(env,"marketing");
        var clock=Clock.systemUTC();
        var domains=new EnumMap<Domain,Pin>(Domain.class);
        for(var d:Domain.values())domains.put(d,pin(env,"source-"+d.name().toLowerCase(Locale.ROOT)));
        var commands=new AuthHrReviewCommandStore(repository,auth,clock,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class));
        return new AuthHrInventoryEvidenceStore(repository,commands,clock,domains,
                new AuthHrCentralObservation(central,auth,marketing,props.signingKey(),clock));
    }
    @Bean
    @ConditionalOnProperty(name=HrHandoffInventoryEvidenceRpc.SWITCH,havingValue="true")
    ServiceBean<HrHandoffInventoryEvidenceRpc> hrInventoryEvidenceEndpoint(AuthHrInventoryEvidenceStore inventory,
            AuthAuthorizationProperties props,Environment env,ApplicationContext context){
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var auth=new Pin(props.getResponseKeyId(),ServiceIdentityCrypto.decodePublicKey(props.getResponsePublicKey()));
        var service=new ServiceBean<HrHandoffInventoryEvidenceRpc>(context);
        service.setInterface(HrHandoffInventoryEvidenceRpc.class);service.setGroup(HrHandoffInventoryEvidenceRpc.GROUP);
        service.setVersion(HrHandoffInventoryEvidenceRpc.VERSION);service.setRegister(false);
        service.setSerialization("fastjson2ctor");service.setPreferSerialization("fastjson2ctor");
        var sources=new EnumMap<Domain,Pin>(Domain.class);
        for(var d:Domain.values())sources.put(d,pin(env,"source-"+d.name().toLowerCase(Locale.ROOT)));
        service.setRef(provider(inventory,pin(env,"marketing"),auth,sources,props.signingKey(),Clock.systemUTC()));
        return service;
    }
    static HrHandoffInventoryEvidenceRpc provider(AuthHrInventoryEvidenceStore inventory,Pin marketing,Pin auth,java.util.Map<Domain,Pin> actualDomains,
                                                   java.security.PrivateKey signer,Clock clock){
        if(marketing.key().equals(auth.key()))throw new IllegalStateException("来源核验两端使用同一密钥");
        var domains=java.util.Map.copyOf(actualDomains);
        if(!domains.keySet().equals(java.util.EnumSet.allOf(Domain.class)))throw new IllegalStateException("缺原四域签名源");
        var keys=new java.util.HashSet<java.security.PublicKey>();keys.add(marketing.key());keys.add(auth.key());
        for(var pin:domains.values())if(!keys.add(pin.key()))throw new IllegalStateException("原各域签名身份不得混用");
        return new HrHandoffInventoryEvidenceRpc(){
        @Override public CurrentView inspectCurrent(Request q){
            if(q==null||q.step()!=Step.BEGIN)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            q.verify(marketing,clock.instant());
            var observed=inventory.inspectCurrent(q.target(),q.userRequest(),q.command(),AuthHrInventoryEvidenceStore.Purpose.valueOf(q.mode().name()));
            var now=clock.instant();q.verify(marketing,now);
            return CurrentView.sign(q,observed.state(),observed.withdrawnPermission(),now,auth.id(),signer);
        }
        @Override public Reply evidence(Request request){
            if(request==null)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            request.verify(marketing,clock.instant());
            var target=request.target();var user=request.userRequest();var command=request.command();var attempt=request.attempt();
            var purpose=AuthHrInventoryEvidenceStore.Purpose.valueOf(request.mode().name());
            // 调用方只有登记/读取证据资格；每一步原案、当前角色、域签名及原根均独立由Auth核验。
            var actual=switch(request.step()){
                case BEGIN -> inventory.begin(target,user,command,purpose);
                case ANCHOR -> inventory.recordAnchor(target,attempt,user,command,request.anchor(),purpose);
                case PAGE -> inventory.record(target,attempt,user,command,request.page(),purpose);
                case STATUS -> inventory.status(target,attempt,user,command,purpose);
                case ABANDON -> inventory.abandonIncomplete(target,attempt,user,command,purpose);
            };
            var now=clock.instant();request.verify(marketing,now);
            return HrHandoffInventoryEvidenceRpc.Reply.sign(request,actual.id(),HrHandoffInventoryEvidenceRpc.State.valueOf(actual.state().name()),
                    actual.captures(),actual.started(),actual.nextFamily(),actual.nextOffset(),actual.root(),actual.failure(),now,auth.id(),signer);
        }
        @Override public Observation observe(DomainQuery request){
            if(request==null)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            var domainPin=domains.get(request.domain());request.verify(domainPin,clock.instant());
            var actual=inventory.status(request.target(),request.attempt(),request.userRequest(),request.command(),
                    AuthHrInventoryEvidenceStore.Purpose.valueOf(request.mode().name()));
            if(actual.state()!=AuthHrInventoryEvidenceStore.State.COLLECTING||!request.capture().equals(actual.captures().get(request.domain())))
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            var now=clock.instant();request.verify(domainPin,now);
            return Observation.sign(request,now,auth.id(),signer);
        }
        @Override public Recorded record(DomainRecord request){
            if(request==null)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            var q=request.query();var domainPin=domains.get(q.domain());request.verify(domainPin,clock.instant());
            var purpose=AuthHrInventoryEvidenceStore.Purpose.valueOf(q.mode().name());
            // 签名者/原capture/业务族相同；Auth本库在真正持久化时独立核当前原案、权限和本次域原签页。
            var actual=request.anchor()!=null
                    ?inventory.recordAnchor(q.target(),q.attempt(),q.userRequest(),q.command(),request.anchor(),purpose)
                    :inventory.record(q.target(),q.attempt(),q.userRequest(),q.command(),request.page(),purpose);
            var now=clock.instant();request.verify(domainPin,now);
            return Recorded.sign(request,actual.nextFamily(),actual.nextOffset(),HrHandoffInventoryEvidenceRpc.State.valueOf(actual.state().name()),now,auth.id(),signer);
        }
        };
    }
    @Bean(initMethod="start",destroyMethod="close")
    @ConditionalOnProperty(name="handoff.hr-rehearsal.inventory-evidence-worker-enabled",havingValue="true")
    AuthHrInventoryWorker hrInventoryWorker(AuthHrInventoryEvidenceStore evidence){
        return new AuthHrInventoryWorker(evidence);
    }
    private static Pin pin(Environment e,String key){
        return new Pin(e.getRequiredProperty(P+key+".key-id"),ServiceIdentityCrypto.decodePublicKey(e.getRequiredProperty(P+key+".public-key")));
    }
}
