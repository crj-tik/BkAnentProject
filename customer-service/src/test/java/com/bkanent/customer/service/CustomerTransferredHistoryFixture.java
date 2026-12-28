package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.*;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

/** 在原真实SDK H2业务记录上执行正式责任CAS和独立中央可见确认，不伪造已生效交接。 */
public final class CustomerTransferredHistoryFixture {
    private final JdbcTemplate jdbc;
    private final KeyPair market,auth,customer;
    private final Clock clock=Clock.systemUTC();
    private final Set<UUID> completed=new HashSet<>();
    private UUID latest;
    public final CustomerTransferredHistoryAccess access;
    public final CustomerHrCaseBusinessFence fence;
    public CustomerTransferredHistoryFixture(JdbcTemplate jdbc) throws Exception {
        this.jdbc=jdbc;var keys=KeyPairGenerator.getInstance("Ed25519");
        market=keys.generateKeyPair();auth=keys.generateKeyPair();customer=keys.generateKeyPair();
        jdbc.execute("ALTER TABLE customer_profile ADD identity_revision BIGINT DEFAULT 3");
        for(String col:List.of("profile_type VARCHAR(24)","store_org_id BIGINT","initial_owner_user_id BIGINT","initial_broker_id BIGINT","initial_identity_revision BIGINT"))
            jdbc.execute("ALTER TABLE customer_profile_original_store ADD "+col);
        for(String col:List.of("actor_user_id BIGINT","responsible_broker_id BIGINT"))
            jdbc.execute("ALTER TABLE customer_profile_creation_origin ADD "+col);
        jdbc.update("UPDATE customer_profile_creation_origin SET actor_user_id=123,responsible_broker_id=41 WHERE profile_id=1");
        jdbc.update("INSERT INTO customer_profile_original_store VALUES(1,50,'CUSTOMER',881,123,41,3)");
        var sql=Files.readString(Path.of("../scripts/verification/fixtures/customer-hr-case-effective-cas.sql"))
                .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB","")
                .replace(" KEY ix_chr_case_resource(resource_kind,resource_id),","")
                .replace("resource_kind IN ('PROFILE','INQUIRY')","resource_kind IN ('PROFILE','INQUIRY','PROJECT')");
        for(var q:sql.split(";\\s*\n"))if(!q.isBlank())jdbc.execute(q);
        // H2 对实际 MySQL 兼容角色触发器的隔离适配：本案CAS与角色版本同一事务变更，不在回执后手工赋权。
        jdbc.execute("CREATE TRIGGER role_compatibility AFTER UPDATE ON customer_profile FOR EACH ROW CALL '"
                +RoleCompatibility.class.getName()+"'");
        var marketPin=new Pin("case-marketing",market.getPublic());
        var customerPin=new Pin("case-customer",customer.getPublic());
        HrHandoffEffectiveVisibilityRpc status=q->{
            q.verify(customerPin,clock.instant());
            if(!completed.contains(q.caseRef()))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            return HrHandoffEffectiveVisibilityRpc.Proof.sign(q,clock.instant(),marketPin.id(),market.getPrivate());
        };
        fence=new CustomerHrCaseBusinessFence(jdbc,status,marketPin,customerPin.id(),customer.getPrivate(),clock);
        access=new CustomerTransferredHistoryAccess(jdbc);access.bindFence(fence);
    }
    /** 两个楼盘关系共用真实 SDK 买方原档；只用合成资格回执，实际执行原独立转交流程。 */
    public CustomerBuyerProjectRelationService projects() throws Exception {
        jdbc.execute("""
            CREATE TABLE customer_person_source(profile_id BIGINT PRIMARY KEY,person_id VARCHAR(36),role_code VARCHAR(20));
            CREATE TABLE customer_listing_inquiry(id BIGINT PRIMARY KEY,customer_id BIGINT,listing_id BIGINT,owner_user_id BIGINT,broker_id BIGINT,deleted INT);
            CREATE TABLE customer_buyer_project_relationship(first_inquiry_id BIGINT PRIMARY KEY,person_id VARCHAR(36),project_key VARCHAR(64),
                address_guard_key VARCHAR(64),first_source_profile_id BIGINT,first_source_revision BIGINT,first_attestation_id VARCHAR(36),
                first_actor BIGINT,first_broker BIGINT,first_company BIGINT,first_store BIGINT,first_listing_id BIGINT,
                first_listing_version VARCHAR(255),first_project_proof VARCHAR(64),first_effective_ms BIGINT);
            CREATE TABLE customer_buyer_project_inquiry(inquiry_id BIGINT PRIMARY KEY,person_id VARCHAR(36),project_key VARCHAR(64),
                address_guard_key VARCHAR(64),source_profile_id BIGINT,source_revision BIGINT,attestation_id VARCHAR(36),
                actor_user_id BIGINT,broker_id BIGINT,company_id BIGINT,attributed_store BIGINT,listing_id BIGINT,
                final_listing_version VARCHAR(255),final_project_proof VARCHAR(64),effective_ms BIGINT,attribution_state VARCHAR(32));
            CREATE TABLE customer_buyer_project_current(first_inquiry_id BIGINT PRIMARY KEY,current_actor BIGINT,current_broker BIGINT,
                relation_version BIGINT,updated_ms BIGINT);
            CREATE TABLE customer_buyer_project_transfer(operator_user_id BIGINT,request_id VARCHAR(96),first_inquiry_id BIGINT,
                command_digest VARCHAR(64),binding_ref VARCHAR(64),prior_version BIGINT,resulting_version BIGINT,
                prior_actor BIGINT,prior_broker BIGINT,next_actor BIGINT,next_broker BIGINT,company_id BIGINT,original_store BIGINT,
                operator_permission_revision BIGINT,target_permission_revision BIGINT,recorded_ms BIGINT,
                PRIMARY KEY(operator_user_id,request_id),UNIQUE(first_inquiry_id,resulting_version));
            """);
        String person="fixture-project-person", attestation="fixture-project-verification";
        jdbc.update("INSERT INTO customer_person_source VALUES(1,?,'CUSTOMER')",person);
        for(int n=0;n<2;n++){
            long relation=100+n,listing=500+n;String key=(n==0?"a":"b").repeat(64),guard=(n==0?"c":"d").repeat(64);
            jdbc.update("INSERT INTO customer_listing_inquiry VALUES(?,1,?,123,41,0)",relation,listing);
            jdbc.update("INSERT INTO customer_buyer_project_relationship VALUES(?,?,?,?,1,1,?,123,41,50,881,?,'2',?,10)",
                    relation,person,key,guard,attestation,listing,"e".repeat(64));
            jdbc.update("INSERT INTO customer_buyer_project_inquiry VALUES(?,?,?,?,1,1,?,123,41,50,881,?,'2',?,10,'FIRST_CONFIRMED')",
                    relation,person,key,guard,attestation,listing,"e".repeat(64));
        }
        var relations=new CustomerBuyerProjectRelationService(jdbc,new org.springframework.jdbc.support.JdbcTransactionManager(jdbc.getDataSource()));
        relations.bindCaseFence(fence);
        var authority=org.mockito.Mockito.mock(CustomerBuyerProjectTransferAuthority.class);
        org.mockito.Mockito.when(authority.prepare(org.mockito.Mockito.any())).thenAnswer(inv->{
            CustomerBuyerProjectTransferTarget t=inv.getArgument(0);long now=Instant.now().getEpochSecond();
            return new CustomerBuyerProjectTransferAuthority.Prepared(new CustomerBuyerProjectTransferTarget.Receipt(t.targetUserId(),
                t.targetUserId()==124?42:43,50,881,1,now,now+4,"fixture",null),null);
        });
        org.mockito.Mockito.when(authority.verify(org.mockito.Mockito.any(),org.mockito.Mockito.any())).thenAnswer(inv->
                ((CustomerBuyerProjectTransferAuthority.Prepared)inv.getArgument(1)).receipt());
        relations.bindTransferAuthority(authority);return relations;
    }
    public void transfer(long from,long fromBroker,long to,long toBroker){ transferItems(from,fromBroker,to,toBroker,false); }
    public void handoffReceivedProject(){ transferItems(124,42,125,43,true); }
    private void transferItems(long from,long fromBroker,long to,long toBroker,boolean project){
        var source=new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),50,from,to,"1".repeat(64));
        var target=new Target(source,881,1,"2".repeat(64));latest=source.caseRef();
        var digest="3".repeat(64);
        var item=project?new CustomerHrResponsibilityCas.LocalItem(CustomerHrResponsibilityCas.Kind.PROJECT,100,1,fromBroker,2,"7".repeat(64)):
            new CustomerHrResponsibilityCas.LocalItem(CustomerHrResponsibilityCas.Kind.PROFILE,1,1,fromBroker,3,"6".repeat(64));
        var cut=new CustomerHrResponsibilityCas.LocalCut(digest,List.of(item));
        var writer=new CustomerHrResponsibilityCas(jdbc,50,new Pin("case-marketing",market.getPublic()),
                new Pin("case-auth",auth.getPublic()),(exact,expected)->{assertEquals(target,exact);return cut;},clock,fence);
        long now=clock.instant().getEpochSecond();
        var review=seal(target,Action.INDEPENDENT_REVIEW,"4".repeat(64),toBroker,now);
        String decision=HrHandoffCompletionEvidence.digest(review.action().name()+"\n"+target.binding()+"\n"+review.actor()+"\n"+review.request()+"\n"+review.previousStep());
        var prep=new CustomerHrResponsibilityCas.PrepareOrder(target,decision,digest,review,UUID.randomUUID(),now,now+7,"case-marketing",null);
        String receipt=writer.prepare(new CustomerHrResponsibilityCas.PrepareOrder(target,decision,digest,review,prep.nonce(),now,now+7,prep.keyId(),
                sign("bkanent:marketing-to-customer:hr-case-prepare-cas:v1",prep.bytes(),market.getPrivate())));
        var activation=seal(target,Action.ACTIVATE,"5".repeat(64),toBroker,now);
        var u=new CustomerHrResponsibilityCas.CommitOrder(target,decision,digest,receipt,activation,UUID.randomUUID(),now,now+7,"case-marketing",null);
        var actual=new CustomerHrResponsibilityCas.CommitOrder(target,decision,digest,receipt,activation,u.nonce(),now,now+7,u.keyId(),
                sign(CustomerHrResponsibilityCas.PURPOSE,u.bytes(),market.getPrivate()));
        assertEquals(writer.apply(actual),writer.apply(actual));
        if(project){
            assertEquals(to,jdbc.queryForObject("SELECT current_actor FROM customer_buyer_project_current WHERE first_inquiry_id=100",Long.class));
            assertThrows(AuthzException.class,()->fence.completedResponsibility("PROJECT",100,new HashMap<>()));
            return;
        }
        assertEquals(to,jdbc.queryForObject("SELECT owner_user_id FROM customer_profile WHERE id=1",Long.class));
        assertEquals(to,jdbc.queryForObject("SELECT owner_user_id FROM customer_profile_role WHERE profile_id=1",Long.class));
        assertFalse(fence.visibleProfile(1,to,toBroker));
    }
    public void centrallyComplete(){completed.add(latest);}
    public void withholdLatest(){completed.remove(latest);}
    private UserSeal seal(Target t,Action a,String prior,long broker,long now){
        var u=new UserSeal(a,t.binding(),UUID.randomUUID(),107,broker,"8".repeat(64),prior,now,now+8,"case-auth",null);
        return new UserSeal(a,t.binding(),u.request(),107,broker,u.originalRequestDigest(),prior,now,now+8,u.keyId(),
            sign("bkanent:hr-handoff:completion:v1:auth:"+HrHandoffCompletionEvidence.purposeToken(a),u.bytes(),auth.getPrivate()));
    }
    private static String sign(String purpose,byte[] what,PrivateKey key){
        return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(purpose,AuthzContract.ALGORITHM,what,key));
    }
    public static final class RoleCompatibility implements org.h2.api.Trigger {
        @Override public void fire(Connection c,Object[] old,Object[] now)throws SQLException{
            // 实际原表固定头部为id/profile_type/deleted/owner/broker，H2 适配原 MySQL 同事务角色CAS。
            if(Objects.equals(old[3],now[3])&&Objects.equals(old[4],now[4]))return;
            try(var stmt=c.prepareStatement("UPDATE customer_profile_role SET owner_user_id=?,broker_id=?,role_version=role_version+1 WHERE profile_id=? AND role_code=? AND owner_user_id=? AND broker_id=?")){
                stmt.setObject(1,now[3]);stmt.setObject(2,now[4]);stmt.setObject(3,old[0]);stmt.setObject(4,old[1]);stmt.setObject(5,old[3]);stmt.setObject(6,old[4]);
                if(stmt.executeUpdate()!=1)throw new SQLException("合成角色兼容 CAS 冲突");
            }
        }
    }
}
