package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.listing.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.config.ListingRagProperties;
import com.bkanent.listing.rag.ListingRagIdentity;
import com.bkanent.listing.rpc.ListingBusinessSourceRpcServiceImpl;
import com.bkanent.listing.source.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** 实际 H2/MyBatis prospect 查询+签名 RPC 入口；旧缓存或原不可用不能被当作本次候选。 */
class ListingBuyerMatchSourceTest {
    private static final String KEY="customer-read-current",SECRET="synthetic-customer-read-probe-012345678901",AUTH="auth-test";
    private static final String DISTRICT="440106";
    private final ObjectMapper json=new ObjectMapper();
    record Execution(AuthorizationContext context,AuthzFreshness freshness){}
    private Execution execution(KeyPair key,List<String> operations,long company,AuthorizationStatus status){
        long now=Instant.now().getEpochSecond();
        String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]),hash="a".repeat(64);
        var context=AuthzSignature.sign(new AuthorizationContext("42",10,1,hash,operations,"agent-service","parent-req",
                "run-23","session-23","b".repeat(64),"c".repeat(64),nonce,now,now+60,now+120,
                Map.of("BROKER",41L,AuthzContract.COMPANY_IDENTITY,company),"Ed25519",AUTH,null),key.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness("42",10,1,status,hash,now,now+30,nonce,"Ed25519",AUTH,null),key.getPrivate());
        return new Execution(context,fresh);
    }
    private RagContextAuthorizedBuyerMatchReadRequest request(Execution e,ListingBuyerMatchRead.Query q){
        return new RagContextAuthorizedBuyerMatchReadRequest(1,UUID.randomUUID().toString(),33L,"customer.match.own",q,e.context(),e.freshness());
    }
    private RagAuthEnvelope sign(RagContextAuthorizedBuyerMatchReadRequest r){
        long now=Instant.now().getEpochSecond();
        return RagRequestSigner.sign(new RagAuthEnvelope(1,KEY,"listing-master-service","customer-service",RagOperation.READ,
                r.requestId(),RagCanonicalHash.requestHash(r),RagActorMode.USER,r.authorizationContext().actorId(),now,
                Math.min(now+15,r.freshness().notAfterEpochSecond()),null,null),SECRET.getBytes(StandardCharsets.UTF_8));
    }
    private ListingBusinessSourceRpcServiceImpl rpc(ListingMybatisH2Fixture f,KeyPair key){
        var props=new ListingRagProperties();var trusted=new ListingRagProperties.TrustedCaller();
        trusted.setCallerService("customer-service");trusted.setSecret(SECRET);props.setTrustedCallers(Map.of(KEY,trusted));
        var identity=new ListingRagIdentity(props,new StaticListableBeanFactory().getBeanProvider(com.bkanent.common.rpc.RagPrincipalRpcService.class));
        var auth=new ListingAuthorizationProperties();auth.setEnabled(true);auth.setAuthorityPublicKeys(Map.of(AUTH,ServiceIdentityCrypto.encodePublicKey(key.getPublic())));
        var rpc=new ListingBusinessSourceRpcServiceImpl(identity,auth,mock(ListingBusinessSourceService.class),mock(ListingMarketingCandidateService.class),json);
        var buyerSource=new ListingBuyerMatchSource(f.newDomainService(),f.jdbc,new ListingSourceProperties(),json);
        var management=new com.bkanent.listing.service.impl.ListingManagementServiceImpl(f.newDomainService(),new com.bkanent.listing.converter.ListingConverter(),
                null,null,null,identity,null,null,null,null,null,null,null,null);
        ReflectionTestUtils.setField(buyerSource,"management",management);
        ReflectionTestUtils.setField(rpc,"buyerMatchSource",buyerSource);
        return rpc;
    }
    private void row(ListingMybatisH2Fixture f,long id,String status,String district,String layout,BigDecimal yuan,BigDecimal wan,Long company,int deleted){
        f.insertListing(id,9L,status,"2026-11-05 10:00:00",BigDecimal.valueOf(100),yuan,wan,district,"合成项目",layout,deleted);
        if(company!=null)f.jdbc.update("UPDATE listing_info SET seller_first_company=? WHERE id=?",company,id);
    }
    private ListingBuyerMatchRead.Query query(List<ListingBuyerMatchRead.Expected> refs,String cursor){
        return new ListingBuyerMatchRead.Query(DISTRICT,"3000000",cursor,3,2,refs);
    }
    private ListingBuyerMatchRead.Reply read(ListingMybatisH2Fixture f,ListingBusinessSourceRpcServiceImpl rpc,Execution e,ListingBuyerMatchRead.Query q){
        f.clearMapperSessionCache();
        var r=request(e,q);var reply=rpc.buyerMatchRead(r,sign(r));
        assertEquals(r.requestId(),reply.requestId());assertNotNull(reply.proof());
        assertDoesNotThrow(()->RagRequestSigner.verify(reply.proof(),RagCanonicalHash.buyerMatchReplyHash(RagCanonicalHash.requestHash(r),reply),
                "customer-service",RagOperation.READ,r.requestId(),null,new RagSigningKey(KEY,"listing-master-service",null,Set.of(RagOperation.READ),SECRET.getBytes(StandardCharsets.UTF_8)),Instant.now()));
        return reply;
    }
    @Test void signedComparisonCandidatesPagesAllEligibleSourcesAndRejectsChangedProofOrMissingRole()throws Exception{
        try(var f=new ListingMybatisH2Fixture()){
            f.jdbc.execute("CREATE TABLE IF NOT EXISTS listing_registration_store_origin(listing_id BIGINT PRIMARY KEY,company_id BIGINT NOT NULL)");
            f.jdbc.execute("CREATE TABLE IF NOT EXISTS listing_registration_day_store_origin(listing_id BIGINT PRIMARY KEY,company_id BIGINT NOT NULL)");
            for(int i=1000;i<1102;i++)row(f,i,"ON_SALE",DISTRICT,"三房两厅",new BigDecimal("3000000"),BigDecimal.valueOf(300),50L,0);
            row(f,1200,"ON_SALE",DISTRICT,"三房两厅",new BigDecimal("3000000.01"),BigDecimal.valueOf(300),50L,0);
            row(f,1201,"ON_SALE",DISTRICT,"三房两厅",BigDecimal.valueOf(1000000),BigDecimal.valueOf(100),51L,0);
            row(f,1202,"OFFLINE",DISTRICT,"三房两厅",BigDecimal.valueOf(1000000),BigDecimal.valueOf(100),50L,0);
            var generator=KeyPairGenerator.getInstance("Ed25519");var authority=generator.generateKeyPair();var agent=generator.generateKeyPair();
            var authProps=new com.bkanent.common.a2a.A2aAuthorizationProperties();authProps.setEnabled(true);
            authProps.setAuthorityPublicKeys(Map.of(AUTH,ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
            authProps.setTrustedCallerPublicKeys(Map.of("agent-pair",ServiceIdentityCrypto.encodePublicKey(agent.getPublic())));
            var identity=new ListingRagIdentity(new ListingRagProperties(),new StaticListableBeanFactory().getBeanProvider(com.bkanent.common.rpc.RagPrincipalRpcService.class));
            var rpc=new com.bkanent.listing.rpc.ListingRecommendationSourceRpcServiceImpl(
                new ListingBuyerMatchSource(f.newDomainService(),f.jdbc,new ListingSourceProperties(),json),identity,authProps,json);
            var criteria=json.createObjectNode().put("budgetUpperYuan","3000000");criteria.putArray("regionRefs").add(DISTRICT);
            criteria.putObject("exactLayout").put("bedrooms",3).put("livingRooms",2);
            java.util.function.Function<List<String>,AuthzResponse> issue=ops->{
                long now=Instant.now().getEpochSecond();String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
                var ids=Map.of("BROKER",41L,AuthzContract.COMPANY_IDENTITY,50L);
                var snapshot=AuthzSignature.sign(new AuthorizationSnapshot("42",10,1,false,ops,null,ids,"Ed25519",AUTH,null),authority.getPrivate());
                var hash=AuthzCanonicalHash.snapshotHash(snapshot);
                var context=AuthzSignature.sign(new AuthorizationContext("42",10,1,hash,ops,"agent-service","candidate-read",
                    null,null,"b".repeat(64),"c".repeat(64),nonce,now,now+60,now+120,ids,"Ed25519",AUTH,null),authority.getPrivate());
                var fresh=AuthzSignature.sign(new AuthzFreshness("42",10,1,AuthorizationStatus.ACTIVE,hash,now,now+30,nonce,"Ed25519",AUTH,null),authority.getPrivate());
                return new AuthzResponse(snapshot,context,fresh);
            };
            var signed=issue.apply(List.of("listing.read","compare.report.create"));
            String cursor=null;Set<String> ids=new HashSet<>();int pages=0;
            do{
                f.clearMapperSessionCache();
                var query=new RecommendationSelectionSource.CandidatesQuery(criteria.toString(),DISTRICT,cursor,null,signed);
                var proof=RecommendationSelectionSource.sign("listing-master-service",AuthzRpcOperation.READ_LISTING_RECOMMENDATION_CANDIDATES,
                    query.digest(),"agent-pair",agent.getPrivate());
                var reply=rpc.candidates(query,proof);assertEquals(proof.requestId(),reply.requestId());
                for(var row:reply.items())assertTrue(ids.add(row.listingRef().sourceId()));
                cursor=reply.nextCursor();assertTrue(++pages<=4);
                var changed=new RecommendationSelectionSource.CandidatesQuery(criteria.toString(),"440105",null,null,signed);
                assertThrows(AuthzException.class,()->rpc.candidates(changed,proof));
            }while(cursor!=null);
            assertEquals(102,ids.size());assertTrue(pages>=2);assertFalse(ids.contains("1200"));assertFalse(ids.contains("1201"));assertFalse(ids.contains("1202"));
            var readOnly=new RecommendationSelectionSource.CandidatesQuery(criteria.toString(),DISTRICT,null,null,issue.apply(List.of("listing.read")));
            var proof=RecommendationSelectionSource.sign("listing-master-service",AuthzRpcOperation.READ_LISTING_RECOMMENDATION_CANDIDATES,
                readOnly.digest(),"agent-pair",agent.getPrivate());
            assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,()->rpc.candidates(readOnly,proof)).code());
            System.out.println("COMPARISON13_SIGNED_OTHER_CANDIDATE_REAL_PAGINATION_102_DISTINCT_PROOF_AND_ROLE_DENIAL_OK");
        }
    }

    @Test void recommendationReadbackUsesSeparateSignedProspectCheckAndRejectsStaleOrWrongScope() throws Exception {
        try(var f=new ListingMybatisH2Fixture()){
            f.jdbc.execute("CREATE TABLE IF NOT EXISTS listing_registration_store_origin(listing_id BIGINT PRIMARY KEY,company_id BIGINT NOT NULL)");
            f.jdbc.execute("CREATE TABLE IF NOT EXISTS listing_registration_day_store_origin(listing_id BIGINT PRIMARY KEY,company_id BIGINT NOT NULL)");
            row(f,71,"ON_SALE",DISTRICT,"三房两厅",new BigDecimal("2500000"),BigDecimal.valueOf(250),50L,0);
            row(f,72,"ON_SALE",DISTRICT,"三房两厅",new BigDecimal("2500000"),BigDecimal.valueOf(250),51L,0);
            f.jdbc.update("UPDATE listing_info SET owner_user_id=999,version=5 WHERE id IN (71,72)");
            var authority=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            var props=new ListingRagProperties();var trusted=new ListingRagProperties.TrustedCaller();
            trusted.setCallerService("agent-service");trusted.setSecret(SECRET);props.setTrustedCallers(Map.of(KEY,trusted));
            var identity=new ListingRagIdentity(props,new StaticListableBeanFactory().getBeanProvider(com.bkanent.common.rpc.RagPrincipalRpcService.class));
            var authProps=new ListingAuthorizationProperties();authProps.setEnabled(true);
            authProps.setAuthorityPublicKeys(Map.of(AUTH,ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
            var rpc=new ListingBusinessSourceRpcServiceImpl(identity,authProps,mock(ListingBusinessSourceService.class),mock(ListingMarketingCandidateService.class),json);
            org.springframework.test.util.ReflectionTestUtils.setField(rpc,"buyerMatchSource",new ListingBuyerMatchSource(f.newDomainService(),f.jdbc,new ListingSourceProperties(),json));
            long now=Instant.now().getEpochSecond();String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
            var identities=Map.of("BROKER",41L,AuthzContract.COMPANY_IDENTITY,50L);
            var snapshot=AuthzSignature.sign(new AuthorizationSnapshot("42",10,1,false,List.of("listing.read"),null,identities,"Ed25519",AUTH,null),authority.getPrivate());
            var hash=AuthzCanonicalHash.snapshotHash(snapshot);
            var ctx=AuthzSignature.sign(new AuthorizationContext("42",10,1,hash,List.of("listing.read"),"agent-service","recommendation-read",
                    null,null,"b".repeat(64),"c".repeat(64),nonce,now,now+60,now+120,identities,"Ed25519",AUTH,null),authority.getPrivate());
            var freshness=AuthzSignature.sign(new AuthzFreshness("42",10,1,AuthorizationStatus.ACTIVE,hash,now,now+30,nonce,"Ed25519",AUTH,null),authority.getPrivate());
            var auth=new AuthzResponse(snapshot,ctx,freshness);
            java.util.function.Function<Long,Boolean> verify=id->{
                var body=new ListingSnapshotCheckRequest(ListingBusinessResponse.VERSION,List.of(new ListingSourceVersionRef(new ListingRef("legacy-local",Long.toString(id)),"listing-v5")));
                var check=new RagAuthorizedListingRecommendationCheckRequest(1,UUID.randomUUID().toString(),body,AuthzCanonicalHash.signedResponseHash(auth));
                assertNotEquals(RagCanonicalHash.requestHash(new RagAuthorizedListingBusinessCheckRequest(1,check.requestId(),body,check.authorizationEvidenceHash())),RagCanonicalHash.requestHash(check));
                var signed=RagRequestSigner.sign(new RagAuthEnvelope(1,KEY,"listing-master-service","agent-service",RagOperation.READ,
                        check.requestId(),RagCanonicalHash.requestHash(check),RagActorMode.USER,"42",now,now+15,null,null),SECRET.getBytes(StandardCharsets.UTF_8));
                f.clearMapperSessionCache();return rpc.recommendationVersionsCurrent(check,signed,auth);
            };
            assertTrue(verify.apply(71L));assertFalse(verify.apply(72L));
            f.jdbc.update("UPDATE listing_info SET version=6 WHERE id=71");assertFalse(verify.apply(71L));
            System.out.println("COMPARISON12_SIGNED_READBACK_CURRENT_COMPANY_PROSPECT_VERSION_OK");
        }
    }

    @Test void signedProspectReadAndCurrentRecheckExcludeAllUnavailableAndStaleFacts() throws Exception{
        try(var f=new ListingMybatisH2Fixture()){
            f.jdbc.execute("CREATE TABLE listing_registration_store_origin(listing_id BIGINT PRIMARY KEY,company_id BIGINT NOT NULL)");
            f.jdbc.execute("CREATE TABLE listing_registration_day_store_origin(listing_id BIGINT PRIMARY KEY,company_id BIGINT NOT NULL)");
            var cap=new BigDecimal("3000000");var lo=new BigDecimal("2500000");var key=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            for(long id:new long[]{1,2,3,4,13,14,16})row(f,id,"ON_SALE",DISTRICT,"三房两厅",lo,BigDecimal.valueOf(250),50L,0);
            row(f,5,"ON_SALE",DISTRICT,"三房两厅",new BigDecimal("3100000"),BigDecimal.valueOf(310),50L,0);
            row(f,6,"ON_SALE","440105","三房两厅",lo,BigDecimal.valueOf(250),50L,0);
            row(f,7,"ON_SALE",DISTRICT,"两房两厅",lo,BigDecimal.valueOf(250),50L,0);
            row(f,8,"ON_SALE",DISTRICT,"三房",lo,BigDecimal.valueOf(250),50L,0);
            row(f,9,"ON_SALE",DISTRICT,"3室2厅",null,BigDecimal.valueOf(300),null,0);
            f.jdbc.update("INSERT INTO listing_registration_store_origin VALUES(9,50)");
            row(f,10,"ON_SALE",DISTRICT,"三房两厅",lo,BigDecimal.valueOf(250),51L,0);
            row(f,11,"ON_SALE",DISTRICT,"三房两厅",lo,BigDecimal.valueOf(250),null,0);
            row(f,12,"ON_SALE",DISTRICT,"三房两厅",lo,BigDecimal.valueOf(250),50L,0);
            f.jdbc.update("INSERT INTO listing_registration_day_store_origin VALUES(12,51)");
            var rpc=rpc(f,key);var good=execution(key,List.of("customer.match.own","listing.read"),50,AuthorizationStatus.ACTIVE);
            var addr=new com.bkanent.listing.model.ListingPhysicalAddress(DISTRICT,"合成甲","一号路","一栋","一单元","101");
            f.jdbc.update("UPDATE listing_info SET project_name=?,project_address=?,building_no=?,unit_no=?,room_no=?,physical_identity_key=?,physical_address_guard_key=? WHERE id=1",
                addr.projectName(),addr.projectAddress(),addr.buildingNo(),addr.unitNo(),addr.roomNo(),addr.key(),addr.addressGuardKey());
            var explicitKey=com.bkanent.common.rpc.ListingProjectEvidence.fromCanonicalAddress(DISTRICT,addr.projectName(),addr.projectAddress()).projectKey();
            var scoped=read(f,rpc,good,new ListingBuyerMatchRead.Query(DISTRICT,"3000000",null,3,2,List.of(),explicitKey));
            assertEquals(List.of("1"),scoped.items().stream().map(i->i.listingRef().sourceId()).toList());
            var foreign=read(f,rpc,good,new ListingBuyerMatchRead.Query(DISTRICT,"3000000",null,3,2,List.of(),"b".repeat(64)));
            assertTrue(foreign.items().isEmpty());
            System.out.println("CUSTOMER45_REAL_LISTING_PROJECT_FROM_FIXED_ADDRESS_NO_OTHER_OR_MISSING_KEY_OK");
            var first=read(f,rpc,good,query(List.of(),null));
            var ids=first.items().stream().map(x->Long.parseLong(x.listingRef().sourceId())).collect(java.util.stream.Collectors.toSet());
            assertEquals(Set.of(1L,2L,3L,4L,9L,13L,14L,16L),ids);
            var old=first.items().stream().filter(x->x.listingRef().sourceId().equals("9")).findFirst().orElseThrow().snapshot();
            assertEquals(cap,new BigDecimal(old.facts().totalPrice().amount()));assertEquals("listing-v0",old.revision());
            assertEquals(DISTRICT,old.facts().attributes().get("districtCode"));
            for(var item:first.items()){
                assertEquals(ListingSourceStatus.CURRENT,item.status());
                assertNotNull(item.snapshot().observedAt());assertEquals(64,item.snapshot().contentHash().length());
                assertFalse(item.snapshot().facts().attributes().containsKey("ownerName"));
            }
            f.jdbc.update("UPDATE listing_info SET status='OFFLINE' WHERE id=2");
            f.jdbc.update("UPDATE listing_info SET status='SOLD' WHERE id=3");
            f.jdbc.update("UPDATE listing_info SET deleted=1 WHERE id=4");
            f.jdbc.update("UPDATE listing_info SET asking_price_yuan=2400000 WHERE id=13"); // 即便原版本未改变，实际内容摘要变化
            f.jdbc.update("UPDATE listing_info SET version=1 WHERE id=14");
            seedApproved(f,16);
            var refs=first.items().stream().map(x->new ListingBuyerMatchRead.Expected(x.listingRef(),x.snapshot().revision(),x.snapshot().contentHash())).toList();
            var check=read(f,rpc,good,query(refs,null));
            var statuses=new HashMap<String,ListingSourceStatus>();for(var item:check.items())statuses.put(item.listingRef().sourceId(),item.status());
            assertEquals(ListingSourceStatus.CURRENT,statuses.get("1"));assertEquals(ListingSourceStatus.CURRENT,statuses.get("9"));
            for(String id:List.of("2","3","4","16"))assertEquals(ListingSourceStatus.NOT_ACCESSIBLE,statuses.get(id));
            for(String id:List.of("13","14"))assertEquals(ListingSourceStatus.STALE,statuses.get(id));
            assertTrue(check.items().stream().filter(x->x.status()!=ListingSourceStatus.CURRENT).allMatch(x->x.snapshot()==null));
            assertThrows(RagException.class,()->read(f,rpc,execution(key,List.of("customer.match.own"),50,AuthorizationStatus.ACTIVE),query(refs,null)));
            assertThrows(RagException.class,()->read(f,rpc,execution(key,List.of("listing.read.all","customer.read.all"),50,AuthorizationStatus.ACTIVE),query(refs,null)));
            assertThrows(RagException.class,()->read(f,rpc,execution(key,List.of("customer.match.own","listing.read"),50,AuthorizationStatus.DISABLED),query(refs,null)));
            long now=Instant.now().getEpochSecond();
            var nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
            var noCompanyContext=AuthzSignature.sign(new AuthorizationContext("42",10,1,"a".repeat(64),
                    List.of("customer.match.own","listing.read.all"),"agent-service","parent-req","run-23","session-23",
                    "b".repeat(64),"c".repeat(64),nonce,now,now+60,now+120,Map.of("BROKER",41L),"Ed25519",AUTH,null),key.getPrivate());
            var noCompanyFresh=AuthzSignature.sign(new AuthzFreshness("42",10,1,AuthorizationStatus.ACTIVE,"a".repeat(64),
                    now,now+30,nonce,"Ed25519",AUTH,null),key.getPrivate());
            var noCompany=new Execution(noCompanyContext,noCompanyFresh);
            assertEquals(RagErrorCode.AUTHENTICATION_FAILED,
                    assertThrows(RagException.class,()->read(f,rpc,noCompany,query(refs,null))).code());
            var otherCompany=read(f,rpc,execution(key,List.of("customer.match.own","listing.read.all"),51,AuthorizationStatus.ACTIVE),query(refs,null));
            assertTrue(otherCompany.items().stream().allMatch(x->x.status()==ListingSourceStatus.NOT_ACCESSIBLE));
            var newer=request(good,query(refs,null));
            assertThrows(RagException.class,()->RagRequestSigner.verify(check.proof(),RagCanonicalHash.buyerMatchReplyHash(RagCanonicalHash.requestHash(newer),check),
                    "customer-service",RagOperation.READ,newer.requestId(),null,new RagSigningKey(KEY,"listing-master-service",null,Set.of(RagOperation.READ),SECRET.getBytes(StandardCharsets.UTF_8)),Instant.now()));
            assertEquals(1,f.jdbc.queryForObject("SELECT COUNT(*) FROM listing_signing_primary_hold",Integer.class));
            System.out.println("CUSTOMER23_REAL_LISTING_MYBATIS_PROSPECT_SIGNED_RECHECK_OFFLINE_SOLD_DELETED_APPROVED_STALE_REVOKED_OK");
            // 当前真实 HTTP 权限签名 + 原房源精确复查，沿用同一真实 prospect H2 真源。
            var currentAuth=httpAuthorization(key,List.of("customer.match.own","listing.read.all"),50);
            var currentCheck=recordRead(rpc,currentAuth,query(refs,null));
            assertEquals(statuses,currentCheck.items().stream().collect(java.util.stream.Collectors.toMap(
                    item->item.listingRef().sourceId(),ListingSnapshotBatchReadItem::status)));
            assertTrue(currentCheck.items().stream().filter(x->x.status()!=ListingSourceStatus.CURRENT).allMatch(x->x.snapshot()==null));
            assertThrows(RagException.class,()->recordRead(rpc,httpAuthorization(key,List.of("listing.read.all","customer.read.all"),50),query(refs,null)));
            assertThrows(RagException.class,()->recordRead(rpc,httpAuthorization(key,List.of("customer.match.own"),50),query(refs,null)));
            var other=recordRead(rpc,httpAuthorization(key,List.of("customer.match.own","listing.read.all"),51),query(refs,null));
            assertTrue(other.items().stream().allMatch(x->x.status()==ListingSourceStatus.NOT_ACCESSIBLE));
            assertThrows(RuntimeException.class,()->new RagAuthorizedBuyerMatchRecordCheck(1,"not-a-check",33L,"customer.match.own",
                    query(List.of(),null),AuthzCanonicalHash.signedResponseHash(currentAuth)));
            System.out.println("CUSTOMER43_REAL_LISTING_HTTP_SIGNED_ORIGINAL_RECORD_ONLY_CURRENT_RECHECK_OK");
            f.jdbc.update("UPDATE listing_info SET owner_user_id=42,broker_id=41 WHERE id=2");
            f.clearMapperSessionCache();
            var history=recordRead(rpc,currentAuth,query(refs,null),true);
            var historical=history.items().stream().collect(java.util.stream.Collectors.toMap(
                    item->item.listingRef().sourceId(),ListingSnapshotBatchReadItem::status));
            assertEquals(ListingSourceStatus.STALE,historical.get("2"));
            assertEquals(ListingSourceStatus.NOT_ACCESSIBLE,historical.get("3"));
            assertEquals(ListingSourceStatus.NOT_ACCESSIBLE,historical.get("4"));
            assertEquals(ListingSourceStatus.STALE,historical.get("13"));
            assertTrue(history.items().stream().filter(i->i.status()!=ListingSourceStatus.CURRENT).allMatch(i->i.snapshot()==null));
            var historyOther=recordRead(rpc,httpAuthorization(key,List.of("customer.match.own","listing.read.all"),51),query(refs,null),true);
            assertTrue(historyOther.items().stream().allMatch(i->i.status()==ListingSourceStatus.NOT_ACCESSIBLE));
            System.out.println("CUSTOMER43_REAL_LISTING_HISTORY_CURRENT_MANAGEMENT_PERMISSION_SEPARATE_FROM_AVAILABILITY_OK");

        }
    }
    private AuthzResponse httpAuthorization(KeyPair key,List<String> operations,long company){
        long now=Instant.now().getEpochSecond();String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var identities=Map.of("BROKER",41L,AuthzContract.COMPANY_IDENTITY,company);
        var snapshot=AuthzSignature.sign(new AuthorizationSnapshot("42",10,1,false,
                operations.stream().toList(),null,identities,"Ed25519",AUTH,null),key.getPrivate());
        String hash=AuthzCanonicalHash.snapshotHash(snapshot);
        var context=AuthzSignature.sign(new AuthorizationContext("42",10,1,hash,operations,"customer-service","record-http",
                null,null,"b".repeat(64),"c".repeat(64),nonce,now,now+60,now+120,identities,"Ed25519",AUTH,null),key.getPrivate());
        var freshness=AuthzSignature.sign(new AuthzFreshness("42",10,1,AuthorizationStatus.ACTIVE,hash,now,now+30,nonce,"Ed25519",AUTH,null),key.getPrivate());
        return new AuthzResponse(snapshot,context,freshness);
    }
    private ListingBuyerMatchRead.Reply recordRead(ListingBusinessSourceRpcServiceImpl rpc,AuthzResponse authorization,ListingBuyerMatchRead.Query query){
        return recordRead(rpc,authorization,query,false);
    }
    private ListingBuyerMatchRead.Reply recordRead(ListingBusinessSourceRpcServiceImpl rpc,AuthzResponse authorization,ListingBuyerMatchRead.Query query,boolean history){
        String id=UUID.randomUUID().toString();long now=Instant.now().getEpochSecond();
        var request=new RagAuthorizedBuyerMatchRecordCheck(1,id,33L,"customer.match.own",query,AuthzCanonicalHash.signedResponseHash(authorization),history);
        String hash=RagCanonicalHash.requestHash(request);
        var proof=RagRequestSigner.sign(new RagAuthEnvelope(1,KEY,"listing-master-service","customer-service",RagOperation.READ,
                id,hash,RagActorMode.USER,"42",now,now+15,null,null),SECRET.getBytes(StandardCharsets.UTF_8));
        var reply=rpc.buyerMatchRecordCheck(request,proof,authorization);
        RagRequestSigner.verify(reply.proof(),RagCanonicalHash.buyerMatchReplyHash(hash,reply),"customer-service",RagOperation.READ,id,null,
                new RagSigningKey(KEY,"listing-master-service",null,Set.of(RagOperation.READ),SECRET.getBytes(StandardCharsets.UTF_8)),Instant.now());
        return reply;
    }
    private void seedApproved(ListingMybatisH2Fixture f,long id){
        String d=UUID.randomUUID().toString(),s=UUID.randomUUID().toString(),h=UUID.randomUUID().toString();
        f.jdbc.update("""
                INSERT INTO listing_signing_draft(draft_id,listing_id,listing_version,buyer_profile_id,seller_profile_id,
                  actor_user_id,broker_id,request_id,created_ms) VALUES (?,?,0,9,901,42,41,?,1)
                """,d,id,"draft"+id);
        f.jdbc.update("""
                INSERT INTO listing_signing_registration(signing_id,draft_id,initial_hold_id,actor_user_id,request_id,
                  request_hash,signed_at_ms,declared_price_yuan,declared_evidence,buyer_attestation_id,buyer_identity_revision,
                  seller_attestation_id,seller_identity_revision,registered_ms,status,registration_revision)
                VALUES (?,?,?,42,?,?,1,100,'synthetic',?,1,?,1,1,'APPROVED',2)
                """,s,d,h,"registration"+id,new byte[32],d,d);
        f.jdbc.update("INSERT INTO listing_signing_primary_hold(listing_id,hold_id,signing_id,held_ms) VALUES (?,?,?,1)",id,h,s);
    }
}
