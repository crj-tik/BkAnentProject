package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.common.sales.SalesBusinessEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.common.message.Message;
import java.util.function.Function;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.controller.ListingCommissionController;
import com.bkanent.listing.controller.ListingCommissionRefundController;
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
import java.nio.charset.StandardCharsets;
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
    public final MockMvc refundHttp;
    public static final long REFUND_REVIEWER=121;
    private final ListingCommissionTerms terms;
    private final ListingSalesFactsService facts;
    private final ListingCommissionService ledger;
    private final ListingSalesEventOutbox outbox;
    private final ListingSalesCompanyRecovery recovery;
    private final KeyPair originalAuthority;
    private final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    private final Path keyFile;
    public SalesReportListingFixture(KeyPair auth,KeyPair platform)throws Exception{
        this.originalAuthority=auth;
        var ds=new DriverManagerDataSource("jdbc:h2:mem:sales32-listing-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        j=new JdbcTemplate(ds);ListingCommissionHrSourceFixture.schema(j);
        // H2 的本地 SQL 方言适配：MySQL SHA2(...,256) 原值等价，只用于实际迁移快照表达式。
        j.execute("CREATE ALIAS IF NOT EXISTS SHA2 FOR 'com.bkanent.listing.rag.ListingRecoverySqlTestFunctions.sha2'");
        for(var ddl:List.of(
            "ALTER TABLE listing_signing_draft ADD COLUMN seller_profile_id BIGINT",
            "ALTER TABLE listing_signing_draft ADD COLUMN buyer_profile_id BIGINT",
            "ALTER TABLE listing_signing_draft ADD COLUMN created_ms BIGINT",
            "ALTER TABLE listing_signing_registration ADD COLUMN signed_at_ms BIGINT",
            "ALTER TABLE listing_signing_registration ADD COLUMN registered_ms BIGINT",
            "ALTER TABLE listing_signing_registration ADD COLUMN buyer_attestation_id CHAR(36)",
            "ALTER TABLE listing_signing_registration ADD COLUMN buyer_identity_revision BIGINT",
            "ALTER TABLE listing_signing_registration ADD COLUMN seller_attestation_id CHAR(36)",
            "ALTER TABLE listing_signing_registration ADD COLUMN seller_identity_revision BIGINT",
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
            "ALTER TABLE listing_signing_single_submission_day_store_origin ADD COLUMN listing_version BIGINT",
            "ALTER TABLE listing_signing_single_submission_day_store_origin ADD COLUMN draft_digest CHAR(64)",
            "ALTER TABLE listing_signing_single_submission_day_store_origin ADD COLUMN party_proof_digest CHAR(64)",
            "ALTER TABLE listing_signing_single_submission_day_store_origin ADD COLUMN business_date DATE",
            "ALTER TABLE listing_signing_single_submission_day_store_origin ADD COLUMN current_membership_id BIGINT",
            "ALTER TABLE listing_signing_single_submission_day_store_origin ADD COLUMN current_store_business_id BIGINT",
            "ALTER TABLE listing_signing_single_submission_day_store_origin ADD COLUMN current_mapping_version BIGINT",
            "ALTER TABLE listing_signing_single_submission_day_store_origin ADD COLUMN operation_digest CHAR(64)",
            "ALTER TABLE listing_signing_single_submission_day_store_origin ADD COLUMN ingress_body_hash CHAR(64)",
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
        // 保留真正双经纪日票表字段，合成残缺业务表没有相同外键索引，测试中仅省去这三个FK。
        j.execute(Files.readString(Path.of("../sql/migrations/20261215_listing_signing_collab_registration_day_store_origin.sql"))
            .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replaceAll(" ENGINE=InnoDB[^;]*","")
            .replaceAll("(?m)^\\s*CONSTRAINT fk_collab_register_day_.*?,\\s*$",""));
        for(String file:List.of("20261228_listing_commission_terms","20261228_listing_commission_ledger","20261229_listing_commission_refunds","20261216_listing_completed_transfer_void","20261228_listing_sales_report_projection","20261228_listing_sales_event_outbox","20261228_listing_sales_company_recovery")){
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
        facts=new ListingSalesFactsService(j,manager,terms);
        outbox=new ListingSalesEventOutbox(j,json,facts);
        recovery=new ListingSalesCompanyRecovery(j,manager,outbox);
        ledger.bindSalesEvents(outbox);
        provider=new ListingSalesFactsRpcServiceImpl(facts,authProps,ServiceIdentityCrypto.encodePublicKey(platform.getPublic()),"sales32-listing",keyFile.toString());
        ReflectionTestUtils.setField(provider,"projectionEnabled",true);
        feeHttp=MockMvcBuilders.standaloneSetup(new ListingCommissionController(ledger))
            .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(new ListingAuthorizationIngressFilter(authProps)).build();
        // 退款额外资格使用受控短签源：实际 Auth 网关仍解析真实 H2 明确角色；真实新 Auth RPC 单独组合验收。
        var caller=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();var clock=Clock.systemUTC();
        var refundAdapter=new ListingCommissionRefundAuthClient((target,original,credential,authorization,proof)->{
            long actor=Long.parseLong(authorization.context().actorId());
            if(target.handlerActor()!=BUYER||target.handlerBroker()!=BUYER_BROKER||target.companyId()!=COMPANY
                    ||target.mode().own()&&actor!=BUYER||!target.mode().own()&&actor!=REFUND_REVIEWER)
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            var ids=authorization.context().businessIdentities();
            if(!Objects.equals(ids.get(AuthzContract.ORG_STORE_IDENTITY),STORE_C)||!Objects.equals(ids.get("STORE"),BUSINESS_C))
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            var handlerStore=new ListingRegistrationDayStoreReceipt.Store(301,STORE_C,BUSINESS_C,1);
            var operatorStore=target.mode().own()?handlerStore:new ListingRegistrationDayStoreReceipt.Store(actor,STORE_C,BUSINESS_C,1);
            return ListingCommissionRefundScopeReceipt.issue(target,authorization,original,proof,actor,COMPANY,handlerStore,operatorStore,
                    !target.mode().own(),clock.instant(),proof.expiresAtEpochSecond(),"sales32-auth",auth.getPrivate());
        },"sales35-controlled-refund-caller",caller.getPrivate(),Map.of("sales32-auth",auth.getPublic()),clock);
        beans.addBean("controlledRefundAuthority",refundAdapter);
        // 明确隔离模拟外部只读核实，真实退款服务登记入口在核实后自动确认；测试不执行真实付款。
        beans.addBean("isolatedRefundVerification",new ListingCommissionRefundVerification.IsolatedSimulation(clock));
        var refunds=new ListingCommissionRefundService(j,manager,ledger,beans.getBeanProvider(ListingCommissionRefundAuthority.class),outbox,
                beans.getBeanProvider(ListingCommissionRefundVerification.class));
        refundHttp=MockMvcBuilders.standaloneSetup(new ListingCommissionRefundController(refunds))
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
            // 夹具中的正式合同前件为合成持久事实；事务内调用实际出箱方法，完整签约 HTTP 钩子另有生产入口回归。
            outbox.append(SalesBusinessEvent.Kind.SIGNED,signing,signing,registeredAt);
            if(!completed)return new Deal(listing,signing,hold,approval,null,null,null);
            long approvedAt=registeredAt+100,submittedAt=transferredAt+100,confirmedAt=submittedAt+100;
            j.update("INSERT INTO listing_signing_approval(approval_id,hold_id,signing_id,listing_id,revision_after,actor_user_id,facts_revision,approved_ms) VALUES(?,?,?,?,2,700,1,?)",approval,hold,signing,listing,approvedAt);
            j.update("INSERT INTO listing_transfer_submission(submission_id,listing_id,signing_id,approval_id,hold_id,signing_revision,evidence_revision,actor_user_id,content_digest,reported_transfer_ms,submitted_ms) VALUES(?,?,?,?,?,2,1,?,?,?,?)",submission,listing,signing,approval,hold,seller,digest,transferredAt,submittedAt);
            j.update("INSERT INTO listing_transfer_completion(completion_id,listing_id,signing_id,submission_id,approval_id,hold_id,signing_revision,evidence_revision,actor_user_id,content_digest,transferred_ms,confirmed_ms) VALUES(?,?,?,?,?,?,2,1,701,?,?,?)",completion,listing,signing,submission,approval,hold,digest,transferredAt,confirmedAt);
            ledger.recordCompletion(listing,signing,completion);
            outbox.append(SalesBusinessEvent.Kind.TRANSFER_COMPLETED,signing,completion,confirmedAt);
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
            outbox.append(SalesBusinessEvent.Kind.TRANSFER_COMPLETED,deal.signing(),completion,confirmedAt);
            return new Deal(deal.listing(),deal.signing(),deal.hold(),deal.approval(),completion,fee(deal.signing(),"BUYER"),fee(deal.signing(),"SELLER"));
        });
    }
    public com.bkanent.listing.rpc.ReviewListingSourceRpcProvider reviewSource(KeyPair platform,boolean enabled,Clock clock){
        return reviewSource(platform,enabled,clock,keys.getPrivate());
    }
    public com.bkanent.listing.rpc.ReviewListingSourceRpcProvider reviewSource(KeyPair platform,boolean enabled,Clock clock,PrivateKey signingKey){
        return new com.bkanent.listing.rpc.ReviewListingSourceRpcProvider(facts,()->Map.of("sales32-auth",originalAuthority.getPublic()),enabled,
                "review-listing-source-platform",ServiceIdentityCrypto.encodePublicKey(platform.getPublic()),"sales32-listing",()->signingKey,clock);
    }
    /** 验证正式复盘来源读取前后所有受影响源账的真实字节摘要，不按计数冒称无修改。 */
    public String reviewSourceState()throws Exception{
        var all=new TreeMap<String,List<String>>();
        for(String table:List.of("listing_info","listing_signing_registration","listing_signing_revision","listing_signing_approval","listing_transfer_completion",
                "listing_commission_terms","listing_commission_side","listing_commission_action","listing_commission_refund_request","listing_commission_refund_actual",
                "listing_commission_refund_action","listing_sales_event_outbox","listing_sales_report_projection")){
            var rows=new ArrayList<String>();
            for(var row:j.queryForList("SELECT * FROM "+table))rows.add(json.writeValueAsString(new TreeMap<>(row)));
            Collections.sort(rows);all.put(table,rows);
        }
        return com.bkanent.common.sales.SalesReportFacts.digest(List.of(json.writeValueAsString(all)));
    }
    public int projectionCount(){return j.queryForObject("SELECT COUNT(*) FROM listing_sales_report_projection",Integer.class);}
    private UUID fee(String signing,String side){return UUID.fromString(j.queryForObject("SELECT commission_id FROM listing_commission_side WHERE signing_id=? AND fee_side=?",String.class,signing,side));}
    public String feeHash(UUID fee){return j.queryForObject("SELECT data_hash FROM listing_commission_side WHERE commission_id=?",String.class,fee.toString());}
    public String cancel(Deal deal,long when){String decision=id();tx.executeWithoutResult(st->{
        j.update("INSERT INTO listing_signing_cancellation(signing_id,cancellation_id,cancelled_ms,listing_id,released_hold_id,revision_before,revision_after) VALUES(?,?,?,?,?,1,2)",deal.signing(),decision,when,deal.listing(),deal.hold());
        j.update("UPDATE listing_signing_registration SET status='CANCELLED',registration_revision=2 WHERE signing_id=?",deal.signing());j.update("DELETE FROM listing_signing_primary_hold WHERE signing_id=?",deal.signing());
        outbox.append(SalesBusinessEvent.Kind.CANCELLED,deal.signing(),decision,when);
    });return decision;}
    public String proposeVoid(Deal deal,long when){
        String p=id();j.update("INSERT INTO listing_transfer_void_request(proposal_id,completion_id,company_id,proposer_user_id,proposer_key,completion_digest,proposal_digest,proposed_ms) VALUES(?,?,50,450,?,?,?,?)",p,deal.completion(),p,new byte[32],new byte[32],when);return p;
    }
    public String confirmVoid(Deal deal,String proposal,long when){String decision=id();tx.executeWithoutResult(st->{
        j.update("INSERT INTO listing_transfer_void_confirmation(confirmation_id,proposal_id,completion_id,proposer_user_id,reviewer_user_id,reviewer_key,decision_digest,confirmed_ms,authority_version,permission_revision,credential_epoch) VALUES(?,?,?,450,451,?,?,?,1,1,1)",decision,proposal,deal.completion(),proposal,new byte[32],when);
        j.update("UPDATE listing_signing_registration SET status='CANCELLED',registration_revision=3 WHERE signing_id=?",deal.signing());j.update("DELETE FROM listing_signing_primary_hold WHERE signing_id=?",deal.signing());
        outbox.append(SalesBusinessEvent.Kind.TRANSFER_VOIDED,deal.signing(),decision,when);
    });return decision;}
    /**
     * 合成历史登记：在原登记固定时钟签发并验证真正格式的单经纪日店短票，保存与生产同形的原证明。
     * 只是隔离历史夹具，不是给今日用户补签历史票；无原冻结佣金数据，保持旧费率未知。迁移前不产生新业务事件。
     */
    public Deal legacyCompanyMissing(long listing,long signedAt,long registeredAt,long transferredAt,String amount){
        String signing=id(),draft=id(),hold=id(),approval=id(),submission=id(),completion=id(),buyerAtt=id(),sellerAtt=id(),command=id();
        long created=registeredAt-10000,buyer=2201,seller=2202;
        byte[] declaration=HexFormat.of().parseHex(hash("synthetic-legacy-declaration:"+signing+":"+amount+":"+signedAt));
        String draftDigest=hash("single-signing-draft:v1\n"+draft+":"+listing+":5:"+buyer+":"+seller+":"+SELLER+":"+created);
        String parties=hash("single-signing-party-proof:v1\n"+buyerAtt+":1:"+buyer+"\n"+sellerAtt+":1:"+seller);
        var target=new ListingSingleSigningSubmissionDayStoreReceipt.Target(listing,5,UUID.fromString(draft),UUID.fromString(signing),
                UUID.fromString(hold),draftDigest,HexFormat.of().formatHex(declaration),parties);
        Instant issued=Instant.ofEpochMilli(registeredAt).minusSeconds(1);long epoch=issued.getEpochSecond();
        byte[] body=("synthetic-original-signing-command:"+command).getBytes(StandardCharsets.US_ASCII);
        String path="/listings/"+listing+"/signing/drafts/"+draft+"/submit",token="historical-synthetic-fixture-token";
        String bodyHash=AuthzCanonicalHash.bodyHash(body),policy=hash("synthetic-original-policy");
        var original=new RequestBinding("gateway","listing-master-service","POST",path,path,List.of(),id(),null,null,bodyHash,policy,nonce(),epoch,epoch+30);
        var ids=Map.of(AuthzContract.COMPANY_IDENTITY,COMPANY,AuthzContract.ORG_STORE_IDENTITY,STORE_B,"STORE",BUSINESS_B,"BROKER",SELLER_BROKER);
        var grants=List.of(ListingSingleSigningSubmissionDayStoreReceipt.OPERATION,com.bkanent.common.rag.ListingSigningIdentityRequest.OPERATION,
                com.bkanent.common.rag.ListingSigningIdentityRequest.CUSTOMER_OPERATION).stream().sorted().toList();
        String authorityId="historical-synthetic-auth",callerId="historical-synthetic-listing";
        var snapshot=AuthzSignature.sign(new AuthorizationSnapshot(Long.toString(SELLER),1,1,false,grants,null,ids,
                AuthzContract.ALGORITHM,authorityId,null),originalAuthority.getPrivate());
        String snapshotHash=AuthzCanonicalHash.snapshotHash(snapshot),requestHash=AuthzCanonicalHash.resolveRequestHash(token,original);
        var context=AuthzSignature.sign(new AuthorizationContext(Long.toString(SELLER),1,1,snapshotHash,grants,"listing-master-service",
                original.requestId(),null,null,policy,requestHash,original.nonce(),epoch,epoch+30,epoch+30,ids,
                AuthzContract.ALGORITHM,authorityId,null),originalAuthority.getPrivate());
        var freshness=AuthzSignature.sign(new AuthzFreshness(Long.toString(SELLER),1,1,AuthorizationStatus.ACTIVE,snapshotHash,
                epoch,epoch+25,original.nonce(),AuthzContract.ALGORITHM,authorityId,null),originalAuthority.getPrivate());
        var ingress=new AuthzResponse(snapshot,context,freshness);
        AuthzSignature.verifyResponse(ingress,"listing-master-service",original.requestId(),requestHash,original.nonce(),
                Map.of(authorityId,originalAuthority.getPublic()),issued);
        var proof=AuthzSignature.sign(new CallerProof("listing-master-service","auth-service",AuthzRpcOperation.CHECK_LISTING_SINGLE_SIGNING_SUBMISSION_DAY_STORE,
                id(),ListingSingleSigningSubmissionDayStoreReceipt.callerHash(target,ingress,original),nonce(),epoch,epoch+5,
                AuthzContract.ALGORITHM,callerId,null),keys.getPrivate());
        AuthzSignature.verifyCallerProof(proof,"listing-master-service","auth-service",AuthzRpcOperation.CHECK_LISTING_SINGLE_SIGNING_SUBMISSION_DAY_STORE,
                proof.requestId(),ListingSingleSigningSubmissionDayStoreReceipt.callerHash(target,ingress,original),proof.nonce(),
                Set.of(AuthzRpcOperation.CHECK_LISTING_SINGLE_SIGNING_SUBMISSION_DAY_STORE),Map.of(callerId,keys.getPublic()),issued);
        LocalDate day=ListingRegistrationDayStoreReceipt.businessDate(issued);
        var store=new ListingRegistrationDayStoreReceipt.Store(8,STORE_B,BUSINESS_B,1);
        var receipt=ListingSingleSigningSubmissionDayStoreReceipt.issue(target,ingress,original,proof,SELLER,COMPANY,SELLER_BROKER,day,
                store,store,issued,epoch+5,authorityId,originalAuthority.getPrivate());
        receipt.verify(target,ingress,original,AuthzCanonicalHash.credentialDigest(token),proof,Map.of(authorityId,originalAuthority.getPublic()),
                Instant.ofEpochMilli(registeredAt));
        return tx.execute(st->{
            j.update("INSERT INTO listing_info(id,version,deleted,owner_user_id,broker_id) VALUES(?,5,0,?,?)",listing,SELLER,SELLER_BROKER);
            j.update("INSERT INTO listing_signing_draft(draft_id,listing_id,listing_version,actor_user_id,broker_id,buyer_profile_id,seller_profile_id,created_ms) VALUES(?,?,5,?,?,?,?,?)",
                    draft,listing,SELLER,SELLER_BROKER,buyer,seller,created);
            j.update("""
                INSERT INTO listing_signing_registration(signing_id,initial_hold_id,draft_id,registered_company_id,status,registration_revision,actor_user_id,
                  declared_price_yuan,request_hash,request_id,signed_at_ms,registered_ms,buyer_attestation_id,buyer_identity_revision,seller_attestation_id,seller_identity_revision)
                VALUES(?,?,?,NULL,'APPROVED',2,?,?,?,?,?,?,?,1,?,1)
                """,signing,hold,draft,SELLER,new BigDecimal(amount),declaration,command,signedAt,registeredAt,buyerAtt,sellerAtt);
            j.update("""
                INSERT INTO listing_signing_single_submission_day_store_origin(signing_id,draft_id,hold_id,listing_id,listing_version,draft_digest,declaration_digest,
                party_proof_digest,business_date,company_id,actor_user_id,broker_id,attributed_membership_id,attributed_store_org_id,attributed_store_business_id,
                attributed_mapping_version,current_membership_id,current_store_org_id,current_store_business_id,current_mapping_version,command_id,
                operation_digest,ingress_body_hash,receipt_digest,verified_at_epoch)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,signing,draft,hold,listing,5,draftDigest,target.declarationsDigest(),parties,java.sql.Date.valueOf(day),
                    receipt.company(),receipt.actor(),receipt.broker(),store.membership(),store.organization(),store.business(),store.mappingVersion(),
                    store.membership(),store.organization(),store.business(),store.mappingVersion(),command,receipt.requestHash(),bodyHash,hash(receipt.signature()),receipt.issuedAt());
            long approved=registeredAt+100,submitted=transferredAt+100,confirmed=submitted+100;
            j.update("INSERT INTO listing_signing_primary_hold(listing_id,signing_id,hold_id) VALUES(?,?,?)",listing,signing,hold);
            j.update("INSERT INTO listing_signing_approval(approval_id,hold_id,signing_id,listing_id,revision_after,actor_user_id,facts_revision,approved_ms) VALUES(?,?,?,?,2,700,1,?)",approval,hold,signing,listing,approved);
            j.update("INSERT INTO listing_transfer_submission(submission_id,listing_id,signing_id,approval_id,hold_id,signing_revision,evidence_revision,actor_user_id,content_digest,reported_transfer_ms,submitted_ms) VALUES(?,?,?,?,?,2,1,?,?,?,?)",
                    submission,listing,signing,approval,hold,SELLER,declaration,transferredAt,submitted);
            j.update("INSERT INTO listing_transfer_completion(completion_id,listing_id,signing_id,submission_id,approval_id,hold_id,signing_revision,evidence_revision,actor_user_id,content_digest,transferred_ms,confirmed_ms) VALUES(?,?,?,?,?,?,2,1,701,?,?,?)",
                    completion,listing,signing,submission,approval,hold,declaration,transferredAt,confirmed);
            return new Deal(listing,signing,hold,approval,completion,null,null);
        });
    }
    private static String nonce(){byte[] random=new byte[32];new SecureRandom().nextBytes(random);return Base64.getUrlEncoder().withoutPadding().encodeToString(random);}
    private static String hash(String original){return AuthzCanonicalHash.bodyHash(original.getBytes(StandardCharsets.US_ASCII));}
    public void seedCompanyRecoveryCandidates()throws Exception{
        String ddl=Files.readString(Path.of("../sql/migrations/20261228_listing_sales_company_recovery.sql"))
                .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replaceAll(" ENGINE=InnoDB[^;]*","");
        for(String statement:ddl.split(";(?=\\n|$)"))if(!statement.isBlank())j.execute(statement);
    }
    public void recoverPendingCompany(){recovery.recoverPending();}
    public String recoveryState(String signing){return j.queryForObject("SELECT state FROM listing_sales_company_recovery WHERE signing_id=?",String.class,signing);}
    public Long originalRegisteredCompany(String signing){return j.queryForObject("SELECT registered_company_id FROM listing_signing_registration WHERE signing_id=?",Long.class,signing);}
    public int recoveryEventCount(String signing){return j.queryForObject("SELECT COUNT(*) FROM listing_sales_event_outbox WHERE event_kind='SOURCE_RECOVERED' AND fact_ref=?",Integer.class,signing);}
    public String recoveryDigest(String signing){return j.queryForObject("SELECT source_digest FROM listing_sales_company_recovery WHERE signing_id=?",String.class,signing);}

    // 不启动或连接Broker，且只替换真实生产适配器最底层的网络send。
    public ListingSalesEventDispatcher dispatcher(Function<Message,SendResult> transport){
        var controlled=new DefaultMQProducer("sales32-composed-controlled-producer"){
            @Override public SendResult send(Message message,long timeout){return transport.apply(message);}
        };
        var beans=new StaticListableBeanFactory();
        beans.addBean("transport",new ListingSalesEventMqConfiguration().listingSalesEventTransport(controlled));
        return new ListingSalesEventDispatcher(j,json,beans.getBeanProvider(ListingSalesEventDispatcher.Transport.class),
                "sales32-listing",keyFile.toString());
    }
    public int outboxCount(){return j.queryForObject("SELECT COUNT(*) FROM listing_sales_event_outbox",Integer.class);}
    public String eventState(String eventId){return j.queryForObject("SELECT state FROM listing_sales_event_outbox WHERE event_id=?",String.class,eventId);}
    public void retryTransportAfterElapsed(String eventId){
        if(j.update("UPDATE listing_sales_event_outbox SET next_attempt_ms=0 WHERE event_id=? AND state='RETRY_PENDING' AND lease_token IS NULL",eventId)!=1)
            throw new IllegalStateException("缺少可恢复的原传输待办");
    }

    @Override public void close()throws Exception{Files.deleteIfExists(keyFile);}
}
