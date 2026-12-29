package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.util.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Pin;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Target;
import com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource;
import com.bkanent.common.authz.HrHandoffEffectiveVisibilityRpc;
import java.security.KeyPairGenerator;
import com.bkanent.common.authz.SigningWaitlistQualification.Outcome;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.UUID;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 部署脚本同表的 SQL 级回归；不把代理资格或直接夹具写入当实际 API 验收。 */
class ListingSigningWaitlistStateTest {
    @Test void missingEvidenceNeverSkipsAndExactExpiryGivesNextFull72Hours() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:waitlist-state-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(ds);var manager=new DataSourceTransactionManager(ds);
        jdbc.execute("CREATE TABLE listing_info(id BIGINT PRIMARY KEY,version BIGINT,owner_customer_id BIGINT,owner_user_id BIGINT,broker_id BIGINT,status VARCHAR(18),deleted INT)");
        jdbc.execute("CREATE TABLE listing_signing_registration(signing_id CHAR(36) PRIMARY KEY)");
        jdbc.execute("CREATE TABLE listing_signing_primary_hold(listing_id BIGINT PRIMARY KEY,hold_id CHAR(36),signing_id CHAR(36) NOT NULL)");
        jdbc.execute("CREATE TABLE listing_application(listing_id BIGINT,application_id CHAR(36),owner_customer_id BIGINT)");
        jdbc.execute("CREATE TABLE listing_status_record(id BIGINT,listing_id BIGINT,action VARCHAR(32),to_status VARCHAR(32))");
        jdbc.execute("CREATE TABLE listing_application_review(review_id CHAR(36),listing_id BIGINT,application_id CHAR(36),status_record_id BIGINT,decision VARCHAR(18),listing_status VARCHAR(18),application_status VARCHAR(18),index_event_id VARCHAR(48),resulting_version BIGINT)");
        String ddl=Files.readString(Path.of("../sql/migrations/20261223_listing_signing_waitlist.sql"))
                .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB","").replace(" STORED","");
        for(String s:ddl.split(";(?=\\n|$)"))if(!s.isBlank())jdbc.execute(s);
        var sale=UUID.randomUUID();var first=UUID.randomUUID();var second=UUID.randomUUID();var third=UUID.randomUUID();
        jdbc.update("INSERT INTO listing_info VALUES(4,9,77,103,203,'ON_SALE',0)");
        jdbc.update("INSERT INTO listing_application VALUES(4,?,77)",sale.toString());
        jdbc.update("INSERT INTO listing_status_record VALUES(99,4,'LISTING_APPROVED','ON_SALE')");
        jdbc.update("INSERT INTO listing_application_review VALUES(?,4,?,99,'APPROVE','ON_SALE','APPROVED','index',9)",sale.toString(),sale.toString());
        var now=new AtomicLong(2_000_000_000_000L);Clock testClock=new Clock(){
            @Override public ZoneId getZone(){return ZoneOffset.UTC;}
            @Override public Clock withZone(ZoneId zone){return this;}
            @Override public Instant instant(){return Instant.ofEpochMilli(now.get());}
        };
        jdbc.update("INSERT INTO listing_signing_waitlist_cycle(listing_id,sale_review_id,opened_ms) VALUES(4,?,?)",sale.toString(),now.get());
        seed(jdbc,sale,first,1,9,now.get());seed(jdbc,sale,second,2,10,now.get());seed(jdbc,sale,third,3,11,now.get());
        var choice=new AtomicReference<>(Outcome.UNKNOWN);
        var thirdFacts=new AtomicReference<>(Outcome.ELIGIBLE);
        var genesis=KeyPairGenerator.getInstance("Ed25519");
        var authKey=genesis.generateKeyPair();var customerKey=genesis.generateKeyPair();var listingKey=genesis.generateKeyPair();
        var props=new com.bkanent.listing.config.ListingAuthorizationProperties();props.setEnabled(true);
        props.setAuthorityPublicKeys(Map.of("sales42-waitlist-auth",ServiceIdentityCrypto.encodePublicKey(authKey.getPublic())));
        var sourceKey=Files.createTempFile("sales42-controlled-waitlist-key-",".pem");
        ListingSigningWaitlistQualificationClient elig;
        try{
            Files.writeString(sourceKey,"-----BEGIN PRIVATE KEY-----\n"+Base64.getEncoder().encodeToString(listingKey.getPrivate().getEncoded())+"\n-----END PRIVATE KEY-----\n");
            var env=new org.springframework.mock.env.MockEnvironment()
                .withProperty("listing.signing-waitlist.current-proof.key-id","sales42-waitlist-listing")
                .withProperty("listing.signing-waitlist.current-proof.private-key-file",sourceKey.toString())
                .withProperty("listing.signing-waitlist.current-proof.customer-key-id","sales42-waitlist-customer")
                .withProperty("listing.signing-waitlist.current-proof.customer-public-key",ServiceIdentityCrypto.encodePublicKey(customerKey.getPublic()));
            elig=new ListingSigningWaitlistQualificationClient(env,props);
        }finally{Files.deleteIfExists(sourceKey);}
        // 真实资格客户端分别核签两域的受控合成结果；不冒充目标Auth/Customer跨域服务。
        var authSource=mock(AuthAuthorizationRpcService.class);
        var customerSource=mock(com.bkanent.common.rpc.ListingSigningIdentityRpcService.class);
        when(authSource.checkSigningWaitlistBroker(any(),any())).thenAnswer(inv->{
            SigningWaitlistQualification.Target target=inv.getArgument(0);CallerProof proof=inv.getArgument(1);
            verifyProof(target,proof,SigningWaitlistQualification.AUTH,AuthzRpcOperation.CHECK_SIGNING_WAITLIST_BROKER,listingKey);
            return SigningWaitlistQualification.SignedResult.sign(SigningWaitlistQualification.AUTH,target,proof,
                    target.order().equals(first)?choice.get():Outcome.ELIGIBLE,Instant.now(),"sales42-waitlist-auth",authKey.getPrivate());
        });
        when(customerSource.checkSigningWaitlistFacts(any(),any())).thenAnswer(inv->{
            SigningWaitlistQualification.Target target=inv.getArgument(0);CallerProof proof=inv.getArgument(1);
            verifyProof(target,proof,SigningWaitlistQualification.CUSTOMER,AuthzRpcOperation.CHECK_SIGNING_WAITLIST_CUSTOMER,listingKey);
            return SigningWaitlistQualification.SignedResult.sign(SigningWaitlistQualification.CUSTOMER,target,proof,
                    target.order().equals(third)?thirdFacts.get():Outcome.ELIGIBLE,Instant.now(),"sales42-waitlist-customer",customerKey.getPrivate());
        });
        org.springframework.test.util.ReflectionTestUtils.setField(elig,"auth",authSource);
        org.springframework.test.util.ReflectionTestUtils.setField(elig,"customer",customerSource);
        var provider=new StaticListableBeanFactory();
        var service=new ListingSigningWaitlist(jdbc,manager,elig,provider.getBeanProvider(ListingHrWaitlistResponsibility.class),
                provider.getBeanProvider(ListingHrScopeAdmission.class),testClock);
        var write=new TransactionTemplate(manager);var release=UUID.randomUUID();
        assertThrows(AuthzException.class,()->write.executeWithoutResult(st->service.afterOriginalReleased(4,release)));
        assertEquals("WAITING",state(jdbc,first));assertEquals("WAITING",state(jdbc,second));
        choice.set(Outcome.INELIGIBLE);
        write.executeWithoutResult(st->service.afterOriginalReleased(4,release));
        assertEquals("INELIGIBLE",state(jdbc,first));assertEquals("RESERVED",state(jdbc,second));
        assertEquals("WAITING",state(jdbc,third));
        // 实际候补HTTP控制器与正式签名Filter，无资格、非本经办或未递补不得靠确认绕过。
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders
            .standaloneSetup(new com.bkanent.listing.controller.ListingSigningWaitlistController(service,null,null))
            .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(new com.bkanent.listing.rag.ListingAuthorizationIngressFilter(props)).build();
        String confirm="/listings/4/signing/waitlist/"+third+"/confirm";
        var ops=SigningWaitlistQualification.buyerOperations(SigningWaitlistQualification.Mode.SINGLE);
        var deniedBody="{\"requestId\":\"before-reserved\",\"expectedVersion\":1}";
        assertEquals(401,mvc.perform(signedWaitlist(authKey,confirm,deniedBody,103L,203L,ops)).andReturn().getResponse().getStatus());
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM listing_signing_waitlist_action",Integer.class));
        assertEquals(release.toString(),jdbc.queryForObject("SELECT promotion_trigger_id FROM listing_signing_waitlist_entry WHERE waitlist_id=?",
                String.class,second.toString()));
        long expiry=jdbc.queryForObject("SELECT expires_ms FROM listing_signing_waitlist_entry WHERE waitlist_id=?",Long.class,second.toString());
        assertEquals(now.get()+259_200_000L,expiry);
        now.set(expiry-1);service.expireDue();assertEquals("RESERVED",state(jdbc,second));
        now.set(expiry);service.expireDue();assertEquals("EXPIRED",state(jdbc,second));assertEquals("RESERVED",state(jdbc,third));
        assertEquals(expiry+259_200_000L,jdbc.queryForObject("SELECT expires_ms FROM listing_signing_waitlist_entry WHERE waitlist_id=?",
                Long.class,third.toString()));
        service.expireDue();assertEquals("RESERVED",state(jdbc,third));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM listing_signing_registration",Integer.class));
        assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM listing_signing_waitlist_notice",Integer.class));
        long originalDeadline=jdbc.queryForObject("SELECT expires_ms FROM listing_signing_waitlist_entry WHERE waitlist_id=?",Long.class,third.toString());
        var body="{\"requestId\":\"sales42-one-confirm\",\"expectedVersion\":2}";
        assertEquals(403,mvc.perform(signedWaitlist(authKey,confirm,body,103L,203L,List.of())).andReturn().getResponse().getStatus());
        assertEquals(403,mvc.perform(signedWaitlist(authKey,confirm,body,105L,205L,ops)).andReturn().getResponse().getStatus());
        thirdFacts.set(Outcome.UNKNOWN);
        var unknown=mvc.perform(signedWaitlist(authKey,confirm,body,103L,203L,ops)).andReturn().getResponse();
        assertTrue(unknown.getStatus()>=400);assertEquals("RESERVED",state(jdbc,third));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM listing_signing_waitlist_action",Integer.class));
        thirdFacts.set(Outcome.ELIGIBLE);
        var accepted=mvc.perform(signedWaitlist(authKey,confirm,body,103L,203L,ops)).andReturn().getResponse();
        assertEquals(200,accepted.getStatus(),accepted.getContentAsString());
        var replay=mvc.perform(signedWaitlist(authKey,confirm,body,103L,203L,ops)).andReturn().getResponse();
        assertEquals(200,replay.getStatus());
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        assertEquals(json.readTree(accepted.getContentAsString()),json.readTree(replay.getContentAsString()));
        assertEquals("CONFIRMED",state(jdbc,third));
        assertEquals(103L,jdbc.queryForObject("SELECT confirmed_by FROM listing_signing_waitlist_entry WHERE waitlist_id=?",Long.class,third.toString()));
        assertEquals(originalDeadline,jdbc.queryForObject("SELECT expires_ms FROM listing_signing_waitlist_entry WHERE waitlist_id=?",Long.class,third.toString()));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM listing_signing_waitlist_action WHERE action_kind='CONFIRM'",Integer.class));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM listing_signing_registration",Integer.class));
        var secondConfirm="{\"requestId\":\"sales42-second-confirm\",\"expectedVersion\":3}";
        assertTrue(mvc.perform(signedWaitlist(authKey,confirm,secondConfirm,103L,203L,ops)).andReturn().getResponse().getStatus()>=400);
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM listing_signing_waitlist_action WHERE action_kind='CONFIRM'",Integer.class));
        System.out.println("SALES42_WAITLIST_SIGNED_CURRENT_OWNER_SINGLE_CONFIRMATION_NOT_CONTRACT_APPROVAL_OK");
    }
    private static void verifyProof(SigningWaitlistQualification.Target target,CallerProof proof,String audience,
            AuthzRpcOperation op,java.security.KeyPair listingKey){
        AuthzSignature.verifyCallerProof(proof,SigningWaitlistQualification.LISTING,audience,op,target.order().toString(),
                target.digest(),proof.nonce(),Set.of(op),Map.of("sales42-waitlist-listing",listingKey.getPublic()),Instant.now());
    }
    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder signedWaitlist(java.security.KeyPair key,
            String path,String content,long actor,long broker,List<String> permissions){
        byte[] body=content.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String hash=AuthzCanonicalHash.bodyHash(body),user=Long.toString(actor),token="sales42-synthetic-token",keyId="sales42-waitlist-auth";
        byte[] bytes=new byte[32];new java.security.SecureRandom().nextBytes(bytes);
        String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);long now=Instant.now().getEpochSecond();
        var binding=new RequestBinding("gateway","listing-master-service","POST",path,path,List.of(),UUID.randomUUID().toString(),
                null,null,hash,hash,nonce,now,now+60);
        var ids=Map.of("COMPANY",50L,"ORG_STORE",881L,"STORE",1881L,"BROKER",broker);
        var snapshot=AuthzSignature.sign(new AuthorizationSnapshot(user,1,1,false,permissions,null,ids,AuthzContract.ALGORITHM,keyId,null),key.getPrivate());
        var snapshotHash=AuthzCanonicalHash.snapshotHash(snapshot);
        var ctx=AuthzSignature.sign(new AuthorizationContext(user,1,0,snapshotHash,permissions,"listing-master-service",binding.requestId(),
                null,null,hash,AuthzCanonicalHash.resolveRequestHash(token,binding),nonce,now,now+60,now+300,ids,AuthzContract.ALGORITHM,keyId,null),key.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness(user,1,0,AuthorizationStatus.ACTIVE,snapshotHash,now,now+30,nonce,
                AuthzContract.ALGORITHM,keyId,null),key.getPrivate());
        return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).content(body).header("Authorization","Bearer "+token)
                .header(AuthzTransportHeaders.RESPONSE_HEADER,AuthzWireCodec.encodeResponse(new AuthzResponse(snapshot,ctx,fresh)))
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER,AuthzWireCodec.encodeBinding(binding));
    }
    @Test void signedSourceSketchReadsSamePreparedOriginalOnlyWithoutSwitchingHolder() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:waitlist-prepared-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE listing_info(id BIGINT PRIMARY KEY)");
        jdbc.execute("CREATE TABLE listing_signing_registration(signing_id CHAR(36) PRIMARY KEY)");
        String ddl=Files.readString(Path.of("../sql/migrations/20261223_listing_signing_waitlist.sql"))
                .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB","").replace(" STORED","");
        for(String s:ddl.split(";(?=\\n|$)"))if(!s.isBlank())jdbc.execute(s);
        jdbc.execute("CREATE TABLE listing_hr_domain_prepare (domain_prepared CHAR(64) PRIMARY KEY,case_ref CHAR(36),version_no BIGINT,target_digest CHAR(64))");
        jdbc.execute("CREATE TABLE listing_hr_domain_prepare_item (domain_prepared CHAR(64),member_key VARCHAR(180))");
        jdbc.execute("CREATE TABLE listing_hr_vacant_receipt (case_ref CHAR(36),version_no BIGINT,binding_digest CHAR(64),recipient_broker BIGINT,prepare_digest CHAR(64),effect_digest CHAR(64))");
        UUID cycle=UUID.randomUUID(), order=UUID.randomUUID(), ref=UUID.randomUUID();
        jdbc.update("INSERT INTO listing_info VALUES(4)");
        jdbc.update("INSERT INTO listing_signing_waitlist_cycle(listing_id,sale_review_id,opened_ms) VALUES(4,?,1)",cycle.toString());
        seed(jdbc,cycle,order,1,9,1);
        var market=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var listing=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var visibility=mock(HrHandoffEffectiveVisibilityRpc.class);
        var local=new ListingHrWaitlistResponsibility(jdbc,visibility,new Pin("marketing",market.getPublic()),
                new Pin("listing",listing.getPublic()),listing.getPrivate(),Clock.systemUTC());
        var caseSource=new CaseSource(ref,50,103,105,"a".repeat(64));
        var actual=new Target(caseSource,881,3,"b".repeat(64));
        String sketchDigest=HrHandoffCompletionEvidence.digest("listing-native-vacant-source-only");
        var sketch=new Target(caseSource,881,1,sketchDigest);
        var first=local.bounded(actual,false).get(0);
        assertEquals(List.of(first),local.boundedPage(actual,List.of(order.toString())));
        assertThrows(AuthzException.class,()->local.boundedPage(actual,List.of(UUID.randomUUID().toString())));
        System.out.println("HR_LISTING_WAITLIST_SELECTED_ORIGINAL_ACTUAL_ROW_SAME_SOURCE_NO_NEW_EFFECT_OK");
        String source=first.item().versionDigest();
        String prepared=ListingSigningWaitlist.stamp("候补交接准备",actual.binding(),source,first.predecessor(),205L);
        String aggregate="c".repeat(64);
        jdbc.update("""
                INSERT INTO listing_hr_waitlist_handler(waitlist_id,listing_id,case_ref,version_no,target_digest,previous_actor,
                    previous_broker,next_actor,next_broker,original_store,predecessor,source_digest,prepared_id)
                VALUES(?,4,?,3,?,103,203,105,205,881,?,?,?)
                """,order.toString(),ref.toString(),actual.binding(),first.predecessor(),source,prepared);
        var receipt=new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.SIGNING_WAITLIST,4,order,prepared);
        jdbc.update("INSERT INTO listing_hr_domain_prepare VALUES(?,?,3,?)",aggregate,ref.toString(),actual.binding());
        jdbc.update("INSERT INTO listing_hr_vacant_receipt VALUES(?,3,?,205,?,NULL)",ref.toString(),actual.binding(),aggregate);
        assertThrows(AuthzException.class,()->local.bounded(sketch,true)); // 缺精确成员，不得签源。
        jdbc.update("INSERT INTO listing_hr_domain_prepare_item VALUES(?,?)",aggregate,receipt.row());
        assertEquals(first,local.bounded(sketch,true).get(0));
        assertEquals(first,local.bounded(actual,false).get(0));
        assertEquals(103L,local.holder(first.row(),false).actor());
        assertThrows(AuthzException.class,()->local.bounded(sketch,false));
        assertThrows(AuthzException.class,()->local.bounded(new Target(caseSource,881,2,sketchDigest),true));
        assertThrows(AuthzException.class,()->local.bounded(new Target(caseSource,881,2,actual.manifestDigest()),false));
        var different=new CaseSource(UUID.randomUUID(),50,103,105,caseSource.registeredDigest());
        assertThrows(AuthzException.class,()->local.bounded(new Target(different,881,1,sketchDigest),true));
        var changed=new CaseSource(ref,50,103,105,"d".repeat(64));
        assertThrows(AuthzException.class,()->local.bounded(new Target(changed,881,1,sketchDigest),true));
        jdbc.update("UPDATE listing_signing_waitlist_entry SET version_no=2 WHERE waitlist_id=?",order.toString());
        assertThrows(AuthzException.class,()->local.bounded(sketch,true));
        verifyNoInteractions(visibility); // 准备只核本域真实原件，不能冒认为已生效。
    }
    @Test void committedPageUsesRealWaitlistHolderAndKeepsBusinessReceiptAndSequence() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:waitlist-committed-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var j=new JdbcTemplate(ds);j.execute("CREATE TABLE listing_info(id BIGINT PRIMARY KEY)");j.execute("CREATE TABLE listing_signing_registration(signing_id CHAR(36) PRIMARY KEY)");
        for(var path:List.of("../scripts/verification/fixtures/listing-hr-vacant-scope.sql","../sql/migrations/20261223_listing_signing_waitlist.sql",
                "../sql/migrations/20261225_hr_local_source_index.sql","../sql/migrations/20261225_hr_local_partial_prepare.sql",
                "../sql/migrations/20261225_hr_final_prepare.sql","../sql/migrations/20261225_hr_committed_page.sql","../sql/migrations/20261225_listing_hr_paged_member.sql")){
            for(var sql:Files.readString(Path.of(path)).replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB","").replace(" STORED","")
                    .replace(",KEY ix_listing_hr_scope_actor(actor_id,company_id,original_store)","").split(";(?=\\n|$)"))if(!sql.isBlank())j.execute(sql);
        }
        j.execute("CREATE TABLE listing_hr_domain_prepare(domain_prepared CHAR(64),case_ref CHAR(36),version_no BIGINT,target_digest CHAR(64))");
        j.execute("CREATE TABLE listing_hr_domain_prepare_item(domain_prepared CHAR(64),member_key VARCHAR(180))");
        j.execute("CREATE TABLE listing_hr_domain_effect(domain_effect CHAR(64),case_ref CHAR(36),version_no BIGINT,target_digest CHAR(64))");
        j.execute("CREATE TABLE listing_hr_domain_effect_item(domain_effect CHAR(64),member_key VARCHAR(180))");
        UUID cycle=UUID.randomUUID(),order=UUID.randomUUID(),ref=UUID.randomUUID();
        j.update("INSERT INTO listing_info VALUES(4)");j.update("INSERT INTO listing_signing_waitlist_cycle(listing_id,sale_review_id,opened_ms) VALUES(4,?,1)",cycle.toString());
        seed(j,cycle,order,1,9,1);
        var keys=KeyPairGenerator.getInstance("Ed25519");var marketKey=keys.generateKeyPair();var localKey=keys.generateKeyPair();var authKey=keys.generateKeyPair();
        var market=new Pin("waitlist-market",marketKey.getPublic());var local=new Pin("waitlist-listing",localKey.getPublic());var auth=new Pin("waitlist-auth",authKey.getPublic());
        var clock=Clock.systemUTC();var visible=new AtomicReference<String>();
        HrHandoffEffectiveVisibilityRpc visibility=q->{q.verify(local,clock.instant());
            if(visible.get()==null||q.use()!=HrHandoffEffectiveVisibilityRpc.Purpose.VISIBLE_AFTER_COMPLETE||!visible.get().equals(q.receipt()))
                throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            return HrHandoffEffectiveVisibilityRpc.Proof.sign(q,clock.instant(),market.id(),marketKey.getPrivate());};
        var scope=new ListingHrScopeAdmission(j,50,clock,visibility,market,local,localKey.getPrivate());
        var waitlist=new ListingHrWaitlistResponsibility(j,visibility,market,local,localKey.getPrivate(),clock);
        var domain=new ListingHrVacantDomain(j,scope,50,market,auth,clock,()->true);domain.bindWaitlist(waitlist);
        var target=new Target(new CaseSource(ref,50,103,105,"a".repeat(64)),881,1,"b".repeat(64));
        var family=Family.LISTING_APPOINTMENTS_AND_OTHER_WORK;
        java.util.function.Supplier<HrHandoffLocalSourcePublication.LocalCut> actual=()->{
            var candidate=waitlist.boundedPage(target,List.of(order.toString())).get(0);
            var link=HrHandoffStoreDraftJoin.signingWaitlistWitness(candidate.item().opaqueRef(),candidate.row().mode());
            var member=new HrHandoffLocalSourceIndex.Member(family,candidate.item(),link,"WAITLIST",List.of("4",order.toString(),candidate.row().cycle().toString(),
                    Long.toString(candidate.row().sequence()),candidate.predecessor()));
            var cuts=Arrays.stream(Family.values()).filter(f->f.domain()==Domain.LISTING).map(f->new FamilyCut(f,
                    f==family?HrHandoffStoreDraftJoin.coverage(List.of(link)):HrHandoffCompletionEvidence.digest("controlled-other-family:"+f),f==family?List.of(candidate.item()):List.of(),f==family?List.of(link):List.of())).toList();
            return new HrHandoffLocalSourcePublication.LocalCut(cuts,List.of(member),List.of());
        };
        // 本测试是真实候补物理行和原权属方法，其他族与中央权限为明确受控对手，不冒称原生全域。
        var index=new HrHandoffLocalSourceIndex(j,Domain.LISTING,local,clock);var pub=new HrHandoffLocalSourcePublication(Domain.LISTING,index,local,localKey.getPrivate(),clock);
        var peer=ControlledHrDomainSourceFixture.create(target,Domain.LISTING,market,marketKey.getPrivate(),local,localKey.getPrivate(),auth,authKey.getPrivate(),clock,actual.get().cuts());
        var captured=pub.publish(peer.observation(),actual);
        var accepted=seal(Action.RECIPIENT_ACCEPT,target,UUID.randomUUID(),105,205,target.manifestDigest(),auth,authKey.getPrivate(),clock);
        var reviewed=seal(Action.INDEPENDENT_REVIEW,target,UUID.randomUUID(),106,205,decision(target,accepted),auth,authKey.getPrivate(),clock);
        var approval=decision(target,reviewed);var command=HrHandoffCompletionEvidence.digest("controlled-waitlist-original-command");var original=reviewed.request();var attempt=UUID.randomUUID();
        var canCommit=new java.util.concurrent.atomic.AtomicBoolean(false);
        HrHandoffCommandStateRpc central=q->{q.verify(local,clock.instant());assertEquals(target,q.target());assertEquals(original,q.request());assertEquals(command,q.command());
            if(q.purpose()!=HrHandoffCommandStateRpc.Purpose.COMMITTED_EFFECT||!canCommit.get())throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            return HrHandoffCommandStateRpc.Proof.sign(q,approval,clock.instant(),market.id(),marketKey.getPrivate());};
        var worker=new ListingHrPartialPreparation(j,50,market,auth,local,localKey.getPrivate(),central,index,domain,clock);
        var pages=peer.pages().stream().map(p->HrHandoffBatchPlan.fromVerifiedSourcePage(target,p)).toList();
        String partial=null;
        for(var page:pages){
            var q=HrHandoffBatchPrepareRpc.Request.sign(target,original,command,approval,attempt,Domain.LISTING,page,clock.instant(),market.id(),marketKey.getPrivate());
            var permit=HrHandoffBatchPrepareRpc.Reply.sign(q,captured.capture(),captured.root(),205,clock.instant().getEpochSecond()+8,clock.instant(),auth.id(),authKey.getPrivate());
            partial=worker.prepare(q,permit).partialRef();
        }
        assertNotNull(partial);final String partialRef=partial;
        var nextCase=new Target(new CaseSource(UUID.randomUUID(),50,105,106,"a".repeat(64)),881,1,"b".repeat(64));
        var incomingTx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        incomingTx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
        assertThrows(AuthzException.class,()->incomingTx.executeWithoutResult(st->domain.lockPartialScope(nextCase)));

        assertEquals(0,j.queryForObject("SELECT COUNT(*) FROM listing_hr_waitlist_handler",Integer.class));
        var finalPeer=ControlledHrDomainSourceFixture.create(target,Domain.LISTING,market,marketKey.getPrivate(),local,localKey.getPrivate(),auth,authKey.getPrivate(),clock,actual.get().cuts());
        var rechecked=pub.publish(finalPeer.observation(),actual);assertEquals(captured.root(),rechecked.root());
        var finalAttempt=UUID.randomUUID();String prepared=null;
        for(var page:pages){
            var q=HrHandoffFinalPreparePageRpc.Request.sign(target,original,command,approval,attempt,finalAttempt,Domain.LISTING,page,partialRef,clock.instant(),market.id(),marketKey.getPrivate());
            var permit=HrHandoffFinalPreparePageRpc.Reply.sign(q,captured.capture(),rechecked.capture(),rechecked.root(),205,clock.instant().getEpochSecond()+8,clock.instant(),auth.id(),authKey.getPrivate());
            prepared=worker.finalizePage(q,permit).preparedReceipt();
        }
        assertNotNull(prepared);assertEquals(0,j.queryForObject("SELECT COUNT(*) FROM listing_hr_waitlist_handler",Integer.class));
        var all=new EnumMap<Domain,String>(Domain.class);
        for(var d:Domain.values())all.put(d,d==Domain.LISTING?prepared:HrHandoffCompletionEvidence.digest("controlled-other-final:"+d));
        String prior=HrHandoffCompletionEvidence.digest(approval+"\n"+String.join("\n",Arrays.stream(Domain.values()).map(all::get).toList()));
        var activation=seal(Action.ACTIVATE,target,HrHandoffAuthorityRpc.activationKey(target,original),106,205,prior,auth,authKey.getPrivate(),clock);
        var before=j.queryForList("SELECT * FROM listing_signing_waitlist_entry");
        java.util.function.BiFunction<HrHandoffCommittedPageRpc.Mode,HrHandoffBatchPlan.Page,HrHandoffCommittedPageRpc.View> commit=(mode,page)->{
            var q=HrHandoffCommittedPageRpc.Command.sign(mode,target,command,approval,accepted,reviewed,activation,all,Domain.LISTING,captured.root(),partialRef,finalAttempt,page,clock.instant(),market.id(),marketKey.getPrivate());
            var r=mode==HrHandoffCommittedPageRpc.Mode.APPLY?worker.committedPort().apply(q):worker.committedPort().observe(q);r.verify(q,local,clock.instant());return r;
        };
        assertThrows(AuthzException.class,()->commit.apply(HrHandoffCommittedPageRpc.Mode.APPLY,pages.get(0)));
        canCommit.set(true);HrHandoffCommittedPageRpc.View last=null;
        for(var page:pages){
            last=commit.apply(HrHandoffCommittedPageRpc.Mode.APPLY,page);
            assertEquals(last.localEffect(),commit.apply(HrHandoffCommittedPageRpc.Mode.OBSERVE,page).localEffect());
            assertEquals(last.localEffect(),commit.apply(HrHandoffCommittedPageRpc.Mode.APPLY,page).localEffect());
        }
        assertNotNull(last);assertNotNull(last.effectReceipt());assertEquals(before,j.queryForList("SELECT * FROM listing_signing_waitlist_entry"));
        assertEquals(1,j.queryForObject("SELECT COUNT(*) FROM listing_hr_waitlist_handler WHERE next_actor=105 AND next_broker=205 AND effect_id IS NOT NULL",Integer.class));
        assertEquals(1,j.queryForObject("SELECT COUNT(*) FROM listing_hr_paged_member WHERE effect_id IS NOT NULL",Integer.class));
        var row=j.query(ListingSigningWaitlist.ENTRY+" WHERE waitlist_id=?",ListingSigningWaitlist::row,order.toString()).get(0);
        assertThrows(AuthzException.class,()->waitlist.holder(row,false));
        visible.set(last.effectReceipt());assertEquals(105,waitlist.holder(row,false).actor());
        incomingTx.executeWithoutResult(st->domain.lockPartialScope(nextCase));
        assertEquals(before,j.queryForList("SELECT * FROM listing_signing_waitlist_entry"));
        System.out.println("HR_LISTING_REAL_WAITLIST_TYPED_COMMITTED_PAGE_ORIGINAL_QUEUE_AND_COMPLETE_PROOF_OK");
    }
    private static String decision(Target t,UserSeal seal){
        return HrHandoffCompletionEvidence.digest(seal.action().name()+"\n"+t.binding()+"\n"+seal.actor()+"\n"+seal.request()+"\n"+seal.previousStep());
    }
    private static UserSeal seal(Action a,Target t,UUID request,long actor,long broker,String previous,Pin pin,java.security.PrivateKey key,Clock clock){
        long at=clock.instant().getEpochSecond();
        var unsigned=new UserSeal(a,t.binding(),request,actor,broker,"d".repeat(64),previous,at,at+8,pin.id(),null);
        return new UserSeal(a,t.binding(),request,actor,broker,"d".repeat(64),previous,at,at+8,pin.id(),ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(
                "bkanent:hr-handoff:completion:v1:auth:"+HrHandoffCompletionEvidence.purposeToken(a),AuthzContract.ALGORITHM,unsigned.bytes(),key)));
    }
    private static void seed(JdbcTemplate jdbc,UUID sale,UUID id,int seq,long buyer,long when){
        jdbc.update("""
            INSERT INTO listing_signing_waitlist_entry(waitlist_id,listing_id,sale_review_id,queue_sequence,company_id,original_store,
             listing_version,buyer_profile,seller_profile,buyer_attestation,buyer_identity_version,seller_attestation,seller_identity_version,
             original_actor,original_broker,seller_actor,seller_broker,intake_origin,intake_mode,intake_digest,enqueued_ms,stage,version_no)
             VALUES (?,4,?,?,50,881,9,?,77,?,1,?,1,103,203,103,203,?,'SINGLE',?,?,'WAITING',1)
            """,id.toString(),sale.toString(),seq,buyer,UUID.randomUUID().toString(),UUID.randomUUID().toString(),UUID.randomUUID().toString(),"a".repeat(64),when);
    }
    private static String state(JdbcTemplate jdbc,UUID key){
        return jdbc.queryForObject("SELECT stage FROM listing_signing_waitlist_entry WHERE waitlist_id=?",String.class,key.toString());
    }
}
