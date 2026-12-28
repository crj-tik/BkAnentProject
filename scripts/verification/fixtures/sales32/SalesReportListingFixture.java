package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.controller.ListingCommissionController;
import com.bkanent.listing.rpc.ListingSalesFactsRpcServiceImpl;
import com.bkanent.listing.rag.ListingAuthorizationIngressFilter;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.math.BigDecimal;
import java.util.*;

/** 合成原签约/审批/过户事实，复用真实冻结、佣金生成和签名 HTTP 确认；并非完整外部签约流程。 */
public final class SalesReportListingFixture implements AutoCloseable{
    public static final long COMPANY=50, BUYER=103,SELLER=109, BUYER_BROKER=203,SELLER_BROKER=209;
    public static final long STORE_A=779,STORE_B=781,STORE_C=783, BUSINESS_A=1779,BUSINESS_B=1781,BUSINESS_C=1783;
    public record Deal(long listing,String signing,String hold,String approval,String completion,UUID buyerFee,UUID sellerFee){}
    private final JdbcTemplate j;
    private final TransactionTemplate tx;
    public final KeyPair keys;
    public final ListingSalesFactsRpcServiceImpl provider;
    public final MockMvc feeHttp;
    private final ListingCommissionTerms terms;
    private final ListingCommissionService ledger;
    private final Path keyFile;
    public SalesReportListingFixture(KeyPair auth,KeyPair platform)throws Exception{
        var ds=new DriverManagerDataSource("jdbc:h2:mem:sales32-listing-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        j=new JdbcTemplate(ds);ListingCommissionHrSourceFixture.schema(j);
        for(var ddl:List.of(
            "ALTER TABLE listing_signing_draft ADD COLUMN seller_profile_id BIGINT",
            "ALTER TABLE listing_signing_registration ADD COLUMN signed_at_ms BIGINT",
            "ALTER TABLE listing_signing_registration ADD COLUMN registered_ms BIGINT",
            "ALTER TABLE listing_signing_revision ADD COLUMN signed_at_ms BIGINT",
            "ALTER TABLE listing_signing_revision ADD COLUMN recorded_ms BIGINT",
            "ALTER TABLE listing_signing_collaboration_registration ADD COLUMN collaboration_version BIGINT",
            "ALTER TABLE listing_signing_collaboration ADD COLUMN listing_id BIGINT",
            "ALTER TABLE listing_signing_collaboration ADD COLUMN company_id BIGINT",
            "ALTER TABLE listing_signing_collaboration ADD COLUMN seller_broker_id BIGINT",
            "ALTER TABLE listing_signing_collaboration ADD COLUMN buyer_broker_id BIGINT",
            "ALTER TABLE listing_signing_collaboration ADD COLUMN seller_profile_id BIGINT",
            "ALTER TABLE listing_signing_single_submission_day_store_origin ADD COLUMN attributed_store_org_id BIGINT",
            "ALTER TABLE listing_signing_single_submission_day_store_origin ADD COLUMN attributed_store_business_id BIGINT",
            "ALTER TABLE listing_signing_single_submission_day_store_origin ADD COLUMN declaration_digest CHAR(64)",
            "ALTER TABLE listing_signing_single_submission_day_store_origin ADD COLUMN attributed_membership_id BIGINT",
            "ALTER TABLE listing_signing_single_submission_day_store_origin ADD COLUMN attributed_mapping_version BIGINT",
            "ALTER TABLE listing_signing_cancellation ADD COLUMN cancellation_id CHAR(36)",
            "ALTER TABLE listing_signing_cancellation ADD COLUMN cancelled_ms BIGINT",
            "ALTER TABLE listing_signing_cancellation ADD COLUMN listing_id BIGINT",
            "ALTER TABLE listing_signing_cancellation ADD COLUMN released_hold_id CHAR(36)",
            "ALTER TABLE listing_signing_cancellation ADD COLUMN revision_before BIGINT",
            "ALTER TABLE listing_signing_cancellation ADD COLUMN revision_after BIGINT",
            "ALTER TABLE listing_transfer_termination ADD COLUMN termination_id CHAR(36)",
            "ALTER TABLE listing_transfer_termination ADD COLUMN terminated_ms BIGINT",
            "ALTER TABLE listing_transfer_termination ADD COLUMN listing_id BIGINT",
            "ALTER TABLE listing_transfer_termination ADD COLUMN released_hold_id CHAR(36)",
            "ALTER TABLE listing_transfer_termination ADD COLUMN approval_id CHAR(36)",
            "ALTER TABLE listing_transfer_termination ADD COLUMN revision_before BIGINT",
            "ALTER TABLE listing_transfer_termination ADD COLUMN revision_after BIGINT",
            "CREATE TABLE listing_hr_commission_handler(commission_id CHAR(36),next_actor BIGINT,next_broker BIGINT,effect_id CHAR(64))",
            "CREATE TABLE listing_hr_commission_origin_handler(commission_id CHAR(36),next_actor BIGINT,next_broker BIGINT)",
            "CREATE TABLE listing_hr_scope_reservation(actor_id BIGINT,company_id BIGINT,original_store BIGINT)"
        ))j.execute(ddl);
        for(String file:List.of("20261228_listing_commission_terms","20261228_listing_commission_ledger","20261216_listing_completed_transfer_void","20261228_listing_sales_report_projection")){
            var ddl=Files.readString(Path.of("../sql/migrations/"+file+".sql")).replace(" CHARACTER SET ascii COLLATE ascii_bin","").replaceAll(" ENGINE=InnoDB[^;]*","");
            for(String statement:ddl.split(";(?=\\n|$)"))if(!statement.isBlank())j.execute(statement);
        }
        var manager=new DataSourceTransactionManager(ds);tx=new TransactionTemplate(manager);
        terms=new ListingCommissionTerms(j);ReflectionTestUtils.setField(terms,"freezeEnabled",true);
        var beans=new StaticListableBeanFactory();
        ledger=new ListingCommissionService(j,manager,terms,beans.getBeanProvider(ListingCommissionAuthority.class),beans.getBeanProvider(ListingCommissionManagerAuthority.class));
        var authProps=new ListingAuthorizationProperties();authProps.setEnabled(true);
        authProps.setAuthorityPublicKeys(Map.of("sales32-auth",ServiceIdentityCrypto.encodePublicKey(auth.getPublic())));
        keys=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        keyFile=Files.createTempFile("sales32-synthetic-listing-key-", ".pem");
        Files.writeString(keyFile,"-----BEGIN PRIVATE KEY-----\n"+Base64.getEncoder().encodeToString(keys.getPrivate().getEncoded())+"\n-----END PRIVATE KEY-----\n");
        provider=new ListingSalesFactsRpcServiceImpl(new ListingSalesFactsService(j,manager,terms),authProps,ServiceIdentityCrypto.encodePublicKey(platform.getPublic()),"sales32-listing",keyFile.toString());
        ReflectionTestUtils.setField(provider,"projectionEnabled",true);
        feeHttp=MockMvcBuilders.standaloneSetup(new ListingCommissionController(ledger))
            .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(new ListingAuthorizationIngressFilter(authProps)).build();
    }
    private static String id(){return UUID.randomUUID().toString();}
    static long time(String text){return Instant.parse(text).toEpochMilli();}
    /** 真实业务方法根据合成确切登记合同冻结；不是手工拼接已确认佣金金额或其来源摘要。 */
    public Deal seed(long listing, boolean completed,boolean known,boolean dual,String amount,long signedAt,long registeredAt,long transferredAt){
        String signing=id(),draft=id(),hold=id(),approval=id(),submission=id(),completion=id();byte[] digest=new byte[32];Arrays.fill(digest,(byte)7);
        long seller=SELLER,sellerBroker=SELLER_BROKER;long buyer=dual?BUYER:seller,buyerBroker=dual?BUYER_BROKER:sellerBroker;
        return tx.execute(st->{
            j.update("INSERT INTO listing_info(id,version,deleted,owner_user_id,broker_id) VALUES(?,5,0,?,?)",listing,seller,sellerBroker);
            j.update("INSERT INTO listing_signing_draft(draft_id,listing_id,listing_version,actor_user_id,broker_id,seller_profile_id) VALUES(?,?,5,?,?,1)",draft,listing,seller,sellerBroker);
            j.update("""
                INSERT INTO listing_signing_registration(signing_id,initial_hold_id,draft_id,registered_company_id,status,registration_revision,actor_user_id,declared_price_yuan,request_hash,request_id,signed_at_ms,registered_ms)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                """,signing,hold,draft,COMPANY,completed?"APPROVED":"PENDING_REVIEW",completed?2:1,seller,new BigDecimal(amount),digest,"synth-register-"+listing,signedAt,registeredAt);
            j.update("INSERT INTO listing_signing_primary_hold(listing_id,signing_id,hold_id) VALUES(?,?,?)",listing,signing,hold);
            if(dual){
                String co=id();j.update("INSERT INTO listing_signing_collaboration(collaboration_id,seller_user_id,buyer_user_id,listing_id,company_id,seller_broker_id,buyer_broker_id,seller_profile_id) VALUES(?,?,?,?,?,?,?,1)",co,seller,buyer,listing,COMPANY,sellerBroker,buyerBroker);
                j.update("INSERT INTO listing_signing_collaboration_registration(signing_id,collaboration_id,collaboration_version) VALUES(?,?,1)",signing,co);
            }
            if(known)terms.freeze(listing,signing,hold,COMPANY,Instant.ofEpochMilli(registeredAt).atZone(ZoneId.of("Asia/Shanghai")).toLocalDate().toString(),
                buyer,buyerBroker,new ListingRegistrationDayStoreReceipt.Store(dual?7:8,dual?STORE_A:STORE_B,dual?BUSINESS_A:BUSINESS_B,1),
                seller,sellerBroker,new ListingRegistrationDayStoreReceipt.Store(8,STORE_B,BUSINESS_B,1),new BigDecimal(amount),digest,"synthetic-day-receipt",registeredAt);
            if(!completed)return new Deal(listing,signing,hold,approval,null,null,null);
            long approvedAt=registeredAt+100,submittedAt=transferredAt+100,confirmedAt=submittedAt+100;
            j.update("INSERT INTO listing_signing_approval(approval_id,hold_id,signing_id,listing_id,revision_after,actor_user_id,facts_revision,approved_ms) VALUES(?,?,?,?,2,700,1,?)",approval,hold,signing,listing,approvedAt);
            j.update("INSERT INTO listing_transfer_submission(submission_id,listing_id,signing_id,approval_id,hold_id,signing_revision,evidence_revision,actor_user_id,content_digest,reported_transfer_ms,submitted_ms) VALUES(?,?,?,?,?,2,1,?,?,?,?)",submission,listing,signing,approval,hold,seller,digest,transferredAt,submittedAt);
            j.update("INSERT INTO listing_transfer_completion(completion_id,listing_id,signing_id,submission_id,approval_id,hold_id,signing_revision,evidence_revision,actor_user_id,content_digest,transferred_ms,confirmed_ms) VALUES(?,?,?,?,?,?,2,1,701,?,?,?)",completion,listing,signing,submission,approval,hold,digest,transferredAt,confirmedAt);
            ledger.recordCompletion(listing,signing,completion);
            return new Deal(listing,signing,hold,approval,completion,known?fee(signing,"BUYER"):null,known?fee(signing,"SELLER"):null);
        });
    }
    /** 待审合同先进入真实签约月，再登记合成原审批/过户事实，由实际佣金服务在完成事务生成侧别。 */
    public Deal completeExisting(Deal deal,long transferredAt){
        String submission=id(),completion=id();byte[] digest=new byte[32];Arrays.fill(digest,(byte)7);
        return tx.execute(st->{
            long registered=j.queryForObject("SELECT registered_ms FROM listing_signing_registration WHERE signing_id=?",Long.class,deal.signing());
            long approvalAt=registered+100,submittedAt=transferredAt+100,confirmedAt=submittedAt+100;
            if(j.update("UPDATE listing_signing_registration SET status='APPROVED',registration_revision=2 WHERE signing_id=? AND registration_revision=1 AND status='PENDING_REVIEW'",deal.signing())!=1)throw new IllegalStateException("隔离原合同不是待审");
            j.update("INSERT INTO listing_signing_approval(approval_id,hold_id,signing_id,listing_id,revision_after,actor_user_id,facts_revision,approved_ms) VALUES(?,?,?,?,2,700,1,?)",deal.approval(),deal.hold(),deal.signing(),deal.listing(),approvalAt);
            j.update("INSERT INTO listing_transfer_submission(submission_id,listing_id,signing_id,approval_id,hold_id,signing_revision,evidence_revision,actor_user_id,content_digest,reported_transfer_ms,submitted_ms) VALUES(?,?,?,?,?,2,1,?,?,?,?)",submission,deal.listing(),deal.signing(),deal.approval(),deal.hold(),SELLER,digest,transferredAt,submittedAt);
            j.update("INSERT INTO listing_transfer_completion(completion_id,listing_id,signing_id,submission_id,approval_id,hold_id,signing_revision,evidence_revision,actor_user_id,content_digest,transferred_ms,confirmed_ms) VALUES(?,?,?,?,?,?,2,1,701,?,?,?)",completion,deal.listing(),deal.signing(),submission,deal.approval(),deal.hold(),digest,transferredAt,confirmedAt);
            ledger.recordCompletion(deal.listing(),deal.signing(),completion);
            return new Deal(deal.listing(),deal.signing(),deal.hold(),deal.approval(),completion,fee(deal.signing(),"BUYER"),fee(deal.signing(),"SELLER"));
        });
    }
    public int projectionCount(){return j.queryForObject("SELECT COUNT(*) FROM listing_sales_report_projection",Integer.class);}
    private UUID fee(String signing,String side){return UUID.fromString(j.queryForObject("SELECT commission_id FROM listing_commission_side WHERE signing_id=? AND fee_side=?",String.class,signing,side));}
    public String feeHash(UUID fee){return j.queryForObject("SELECT data_hash FROM listing_commission_side WHERE commission_id=?",String.class,fee.toString());}
    public String cancel(Deal deal,long when){String decision=id();tx.executeWithoutResult(st->{
        j.update("INSERT INTO listing_signing_cancellation(signing_id,cancellation_id,cancelled_ms,listing_id,released_hold_id,revision_before,revision_after) VALUES(?,?,?,?,?,1,2)",deal.signing(),decision,when,deal.listing(),deal.hold());
        j.update("UPDATE listing_signing_registration SET status='CANCELLED',registration_revision=2 WHERE signing_id=?",deal.signing());j.update("DELETE FROM listing_signing_primary_hold WHERE signing_id=?",deal.signing());
    });return decision;}
    public String proposeVoid(Deal deal,long when){
        String p=id();j.update("INSERT INTO listing_transfer_void_request(proposal_id,completion_id,company_id,proposer_user_id,proposer_key,completion_digest,proposal_digest,proposed_ms) VALUES(?,?,50,450,?,?,?,?)",p,deal.completion(),p,new byte[32],new byte[32],when);return p;
    }
    public String confirmVoid(Deal deal,String proposal,long when){String decision=id();tx.executeWithoutResult(st->{
        j.update("INSERT INTO listing_transfer_void_confirmation(confirmation_id,proposal_id,completion_id,proposer_user_id,reviewer_user_id,reviewer_key,decision_digest,confirmed_ms,authority_version,permission_revision,credential_epoch) VALUES(?,?,?,450,451,?,?,?,1,1,1)",decision,proposal,deal.completion(),proposal,new byte[32],when);
        j.update("UPDATE listing_signing_registration SET status='CANCELLED',registration_revision=3 WHERE signing_id=?",deal.signing());j.update("DELETE FROM listing_signing_primary_hold WHERE signing_id=?",deal.signing());
    });return decision;}
    @Override public void close()throws Exception{Files.deleteIfExists(keyFile);}
}
