package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.config.CustomerReminderProperties;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.List;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,HrHandoffCustomerDomainRpc.SWITCH,HrHandoffEffectiveVisibilityRpc.SWITCH,
        CustomerHrLifecycleCoverage.SWITCH,"handoff.hr-rehearsal.customer-creation-coverage-enabled"},havingValue="true")
class CustomerHrDomainConfiguration {
    private static final String P="handoff.hr-rehearsal.case-authority.";
    record NativeSource(long company,Pin market,Pin auth,Pin customer,PrivateKey key,HrHandoffCustomerOriginReader source,
                        CustomerHrResponsibilityCas writer,Clock clock){}
    @Bean
    NativeSource customerHrNativeSource(JdbcTemplate jdbc,Environment env,
            CustomerInquiryCommandReceiptStore receipts,CustomerHrCaseBusinessFence actualFence,CustomerReminderProperties reminder) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        HrHandoffManagedStorage.require(jdbc.getDataSource(),HrHandoffManagedStorage.Domain.CUSTOMER);
        if (actualFence==null || actualFence.nativeAdmission()==null || reminder.isEnabled()) throw new IllegalStateException("客户交接隔离执行必须具备同案可见性围栏，且不可启用委托提醒");
        long company=env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class);
        var market=pin(env,"marketing");var auth=pin(env,"auth");var customer=pin(env,"source-customer");
        var key=ServiceIdentityCrypto.loadPrivateKey(Path.of(env.getRequiredProperty(P+"source-customer.private-key-file")));
        var clock=Clock.systemUTC();
        var source=new HrHandoffCustomerOriginReader(jdbc,clock,company,market.id(),market.key(),customer.id(),key,receipts)
                .completedResponsibility(actualFence);
        var writer=new CustomerHrResponsibilityCas(jdbc,company,market,auth,source.nativeOwnerCasAuthority(),clock,actualFence);
        return new NativeSource(company,market,auth,customer,key,source,writer,clock);
    }
    @Bean
    ServiceBean<HrHandoffCustomerDomainRpc> customerHrCaseDomain(NativeSource nativeSource,ApplicationContext ctx){
        var service=new ServiceBean<HrHandoffCustomerDomainRpc>(ctx);
        service.setInterface(HrHandoffCustomerDomainRpc.class);service.setRef(provider(nativeSource.company(),nativeSource.market(),nativeSource.auth(),
                nativeSource.customer(),nativeSource.key(),nativeSource.source(),nativeSource.writer(),nativeSource.clock()));
        service.setGroup(HrHandoffCustomerDomainRpc.GROUP);service.setVersion(HrHandoffCustomerDomainRpc.VERSION);service.setRegister(false);
        service.setSerialization("fastjson2ctor");service.setPreferSerialization("fastjson2ctor");return service;
    }
    static HrHandoffCustomerDomainRpc provider(long company,Pin market,Pin auth,Pin customer,PrivateKey key,HrHandoffCustomerOriginReader source,
            CustomerHrResponsibilityCas writer,Clock clock) {
        if(company<1 || market.key().equals(customer.key()) || auth.key().equals(customer.key())) throw denied();
        String check="bkanent:customer:hr-case-domain-key-check:v1";
        if(!ServiceIdentityCrypto.verify(check,AuthzContract.ALGORITHM,new byte[0],ServiceIdentityCrypto.sign(check,AuthzContract.ALGORITHM,new byte[0],key),customer.key()))
            throw new IllegalStateException("客户域签名私钥不配对");
        return new HrHandoffCustomerDomainRpc() {
            @Override public SourceSeal source(Cut req) {
                if(req==null || req.target().source().company()!=company) throw denied();req.verify(Read.SOURCE,market,clock.instant());
                var snapshot=source.issueNativeScope(req.target(),req.nonce());req.verify(Read.SOURCE,market,clock.instant());return snapshot;
            }
            @Override public HrHandoffAuthorityRpc.RightsSeal rights(Cut req) {
                if(req==null || req.target().source().company()!=company) throw denied();req.verify(Read.RIGHTS,market,clock.instant());
                var exact=req.target();var before=req.source();var caseKey=HrHandoffCompletionEvidence.caseKey(exact.source(),exact.originalStore());
                before.verify(Domain.CUSTOMER,caseKey,before.nonce(),customer,clock.instant());
                var again=source.issueNativeScope(exact,before.nonce());
                if(!again.stableDigest().equals(before.stableDigest())) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                var now=clock.instant(); req.verify(Read.RIGHTS,market,now); before.verify(Domain.CUSTOMER,caseKey,before.nonce(),customer,now);
                long issued=now.getEpochSecond(),end=Math.min(before.expires(),req.expires());
                if(end<=issued) throw new AuthzException(AuthzErrorCode.EXPIRED);
                // 此票只锁本域逐项可交付的范围；Auth 独立实时验指定者原店和每类普通办理权限。
                var u=new HrHandoffAuthorityRpc.RightsSeal(Domain.CUSTOMER,exact.binding(),exact.source().receiver(),again.stableDigest(),
                        List.of(),before.nonce(),issued,end,customer.id(),null);
                return new HrHandoffAuthorityRpc.RightsSeal(u.domain(),u.target(),u.recipient(),u.sourceDigest(),u.departments(),u.nonce(),issued,end,customer.id(),
                        sign("bkanent:domain-to-auth:hr-case-rights:v1:customer",u.bytes(),key));
            }
            @Override public DomainReceipt apply(Write req) {
                if(req==null || req.target().source().company()!=company) throw denied(); req.verify(market,clock.instant());
                String received=req.effect()==Effect.PREPARED_NO_EFFECT
                        ?writer.prepare(new CustomerHrResponsibilityCas.PrepareOrder(req.target(),req.approved(),req.source(),req.auth(),req.nonce(),req.issued(),req.expires(),req.keyId(),req.signature()))
                        :writer.apply(new CustomerHrResponsibilityCas.CommitOrder(req.target(),req.approved(),req.source(),req.prepared(),req.auth(),req.nonce(),req.issued(),req.expires(),req.keyId(),req.signature()));
                var at=clock.instant();long now=at.getEpochSecond();req.verify(market,at);
                // 物理已提交但短票过期则不给成功签回；中枢在同案同原批准下查原回执，不重做归属。
                var u=new DomainReceipt(Domain.CUSTOMER,req.effect(),req.target().binding(),req.approved(),req.source(),req.nonce(),received,now,req.expires(),customer.id(),null);
                return new DomainReceipt(u.domain(),u.effect(),u.target(),u.approvedDecision(),u.sourceDigest(),u.nonce(),u.receiptId(),u.issued(),u.expires(),u.keyId(),
                        sign("bkanent:hr-handoff:completion:v1:domain:customer:"+HrHandoffCompletionEvidence.purposeToken(u.effect()),u.bytes(),key));
            }
        };
    }
    private static Pin pin(Environment e,String name) { return new Pin(e.getRequiredProperty(P+name+".key-id"),ServiceIdentityCrypto.decodePublicKey(e.getRequiredProperty(P+name+".public-key"))); }
    private static String sign(String id,byte[] bytes,PrivateKey key) {return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(id,AuthzContract.ALGORITHM,bytes,key));}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
