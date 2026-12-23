package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;

class MarketingHrCompletedVisibilityReadTest {
    @Test void authenticCompletedVisibilityUsesOneSnapshotWithoutTrustingCachedOrForeignEvidence() throws Exception {
        var connections=new AtomicInteger();
        var raw=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var dataSource=new DelegatingDataSource(raw){
            @Override public Connection getConnection() throws SQLException {
                connections.incrementAndGet();
                return super.getConnection();
            }
        };
        var jdbc=new JdbcTemplate(dataSource);
        var fixtures=Path.of("../scripts/verification/fixtures");
        if(!Files.isDirectory(fixtures))fixtures=Path.of("scripts/verification/fixtures");
        for(var file:List.of("marketing-hr-handoff-ingress.sql","marketing-hr-handoff-case-workflow.sql")){
            var sql=Files.readString(fixtures.resolve(file)).replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                    .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","").replace(" ENGINE=InnoDB","");
            for(var statement:sql.split(";\\s*\\n"))if(!statement.isBlank())jdbc.execute(statement);
        }
        var keys=KeyPairGenerator.getInstance("Ed25519");var auth=keys.generateKeyPair();var market=keys.generateKeyPair();
        var marketPin=new Pin("test-marketing",market.getPublic());var authPin=new Pin("test-auth",auth.getPublic());
        var domains=new EnumMap<Domain,MarketingHrCaseWorkflow.DomainBinding>(Domain.class);
        var domainKeys=new EnumMap<Domain,KeyPair>(Domain.class);
        var domainPort=new MarketingHrCaseWorkflow.DomainPort(){
            @Override public SourceSeal read(CaseSource exact,long store,UUID nonce){throw new AssertionError("只读不能重盘四域");}
            @Override public DomainReceipt execute(MarketingHrCaseWorkflow.WorkOrder order){throw new AssertionError("只读不能执行写入");}
        };
        for(var d:Domain.values()){
            var key=keys.generateKeyPair();domainKeys.put(d,key);
            domains.put(d,new MarketingHrCaseWorkflow.DomainBinding(new Pin("test-"+d.name(),key.getPublic()),domainPort));
        }
        var live=new MarketingHrCaseWorkflow.AuthLive(){
            @Override public long originalStore(CaseSource source){throw new AssertionError("只读不能回推原店");}
            @Override public UserSeal authorize(Action action,Target target,MarketingHrCaseWorkflow.Ingress ingress,UUID request,String previous){
                throw new AssertionError("只读不能重新审批");
            }
        };
        var bindings=new MarketingHrCaseWorkflow.Bindings(authPin,live,marketPin.id(),market.getPrivate(),domains);
        var clock=Clock.fixed(Instant.now(),ZoneOffset.UTC);
        var ledger=new MarketingHrCaseLedger(jdbc,11);
        var workflow=new MarketingHrCaseWorkflow(ledger,null,bindings,clock);
        var provider=MarketingHrCaseVisibilityConfiguration.provider(ledger,bindings,workflow,clock);
        var source=MarketingHrNativeLibraryFixture.caseFixture(jdbc,101,102).source();
        var cuts=new EnumMap<Domain,String>(Domain.class);
        for(var d:Domain.values())cuts.put(d,digest("synthetic-scope:"+d));
        var t=ledger.archive(source,111,new MarketingHrCaseLedger.Cut("test-exact"+source.caseRef(),cuts)).target();
        var accept=action(ledger,t,Action.RECIPIENT_ACCEPT,102,t.manifestDigest(),auth,authPin,clock);
        var review=action(ledger,t,Action.INDEPENDENT_REVIEW,103,accept.digest(),auth,authPin,clock);
        var prepared=new EnumMap<Domain,String>(Domain.class);
        var effective=new EnumMap<Domain,String>(Domain.class);
        for(var d:Domain.values()){
            var prepare=digest("test-prepare:"+t.binding()+":"+d);prepared.put(d,prepare);
            effective.put(d,digest("test-effect:"+t.binding()+":"+d));
            ledger.recordVerifiedReceipt(t,d,Effect.PREPARED_NO_EFFECT,prepare);
        }
        var prior=digest(review.digest()+"\n"+String.join("\n",Arrays.stream(Domain.values()).map(prepared::get).toList()));
        action(ledger,t,Action.ACTIVATE,103,prior,auth,authPin,clock);
        var key=domainKeys.get(Domain.CUSTOMER);var pin=domains.get(Domain.CUSTOMER).pin();
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.CUSTOMER,source.caseRef(),t.version(),t.binding(),
                effective.get(Domain.CUSTOMER),clock.instant(),pin.id(),key.getPrivate());
        assertEquals(AuthzErrorCode.CONTEXT_CONFLICT,assertThrows(AuthzException.class,()->provider.check(q)).code());
        for(var d:Domain.values())ledger.recordVerifiedReceipt(t,d,Effect.EFFECTIVE,effective.get(d));
        connections.set(0);
        provider.check(q).verify(q,marketPin,clock.instant());
        assertEquals(1,connections.get(),"整次读可见性只借一笔库连接/事务");
        var wrongReceipt=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.CUSTOMER,source.caseRef(),t.version(),t.binding(),
                effective.get(Domain.AGENT),clock.instant(),pin.id(),key.getPrivate());
        assertEquals(AuthzErrorCode.CONTEXT_CONFLICT,assertThrows(AuthzException.class,()->provider.check(wrongReceipt)).code());
        var wrongVersion=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.CUSTOMER,source.caseRef(),t.version()+1,t.binding(),
                effective.get(Domain.CUSTOMER),clock.instant(),pin.id(),key.getPrivate());
        assertEquals(AuthzErrorCode.CONTEXT_CONFLICT,assertThrows(AuthzException.class,()->provider.check(wrongVersion)).code());
        var wrongCase=MarketingHrNativeLibraryFixture.caseFixture(jdbc,102,104).source();
        var other=ledger.archive(wrongCase,111,new MarketingHrCaseLedger.Cut("other-exact"+wrongCase.caseRef(),cuts)).target();
        var foreign=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.CUSTOMER,wrongCase.caseRef(),other.version(),other.binding(),
                effective.get(Domain.CUSTOMER),clock.instant(),pin.id(),key.getPrivate());
        assertEquals(AuthzErrorCode.CONTEXT_CONFLICT,assertThrows(AuthzException.class,()->provider.check(foreign)).code());
        var forged=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.CUSTOMER,source.caseRef(),t.version(),t.binding(),
                effective.get(Domain.CUSTOMER),clock.instant(),pin.id(),domainKeys.get(Domain.AGENT).getPrivate());
        connections.set(0);
        assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,()->provider.check(forged)).code());
        assertEquals(0,connections.get(),"错误签者不能触碰中央账");
        jdbc.update("DELETE FROM marketing_hr_case_domain_receipt WHERE case_ref=? AND domain_name='AGENT' AND effect_name='EFFECTIVE'",
                source.caseRef().toString());
        assertEquals(AuthzErrorCode.CONTEXT_CONFLICT,assertThrows(AuthzException.class,()->provider.check(q)).code());
        jdbc.update("""
            INSERT INTO marketing_hr_case_domain_receipt(case_ref,version_no,domain_name,effect_name,receipt_id)
            VALUES(?,?,'AGENT','EFFECTIVE',?)
            """,source.caseRef().toString(),t.version(),effective.get(Domain.AGENT));
        var saved=ledger.storedAuthority(t,Action.INDEPENDENT_REVIEW);
        jdbc.update("UPDATE marketing_hr_case_user_action SET auth_wire=? WHERE case_ref=? AND action_name='INDEPENDENT_REVIEW'",
                "not-an-authority",source.caseRef().toString());
        assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,()->provider.check(q)).code());
        jdbc.update("UPDATE marketing_hr_case_user_action SET auth_wire=? WHERE case_ref=? AND action_name='INDEPENDENT_REVIEW'",
                saved,source.caseRef().toString());
        provider.check(q).verify(q,marketPin,clock.instant());
    }
    private static MarketingHrCaseLedger.ActorAction action(MarketingHrCaseLedger ledger,Target t,Action action,long actor,
                                                              String prior,KeyPair key,Pin pin,Clock clock){
        var request=UUID.randomUUID();long sec=clock.instant().getEpochSecond();
        var body=digest("test-original:"+action);
        var unsigned=new UserSeal(action,t.binding(),request,actor,208,body,prior,sec,sec+8,pin.id(),null);
        var signature=ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(
                "bkanent:hr-handoff:completion:v1:auth:"+purposeToken(action),AuthzContract.ALGORITHM,unsigned.bytes(),key.getPrivate()));
        var signed=String.join("\n",body,Long.toString(sec),Long.toString(sec+8),prior,pin.id(),signature,"208");
        return ledger.recordUser(t,action,actor,request,digest(action.name()+"\n"+t.binding()+"\n"+actor+"\n"+request+"\n"+prior),signed);
    }
}
