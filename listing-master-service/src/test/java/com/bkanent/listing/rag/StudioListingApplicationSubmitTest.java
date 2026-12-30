package com.bkanent.listing.rag;

import com.bkanent.common.authz.*;
import com.bkanent.common.listing.StudioListingApplication.*;
import com.bkanent.common.rag.*;
import org.junit.jupiter.api.*;
import org.springframework.http.HttpMethod;

import java.time.Instant;
import java.util.*;

import static com.bkanent.common.listing.StudioListingApplication.*;
import static org.junit.jupiter.api.Assertions.*;

class StudioListingApplicationSubmitTest extends StudioListingApplicationSubmitFixture {
    @Test void manualRegistrationThenExactDelegationThenIndependentExistingApproval() throws Exception {
        var initial=auth("cmd-1","work-1","run-1","123",BROKER,RIGHTS,0);
        var first=submit(initial);
        assertEquals(new Fact(first.fact().applicationId(),listing,0,"PENDING"), first.fact());
        UUID.fromString(first.fact().applicationId());
        RagRequestSigner.verify(first.proof(),responseDigest(initial.c(),first.fact()),AGENT,RagOperation.SUBMIT,
                initial.c().requestId(),null,new RagSigningKey("studio",LISTING,null,Set.of(RagOperation.SUBMIT),agentSecret),Instant.now());
        assertFalse(AuthzRequestScope.present());
        assertApplications(1);
        assertEquals("PENDING_REVIEW",jdbc.queryForObject("SELECT status FROM listing_info WHERE id=?",String.class,listing));
        assertEquals(17, value("SELECT owner_identity_revision FROM listing_application"));
        assertEquals(0,value("SELECT COUNT(*) FROM listing_application_review"));
        assertEquals(first.fact(),submit(auth("cmd-1","work-1","run-1","123",BROKER,RIGHTS,0)).fact());
        assertEquals("requestId",assertThrows(RagException.class,()->submit(auth("another-key","work-1","run-1","123",BROKER,RIGHTS,0))).field());
        assertEquals("pendingApplication",assertThrows(RagException.class,()->submit(auth("another-cmd","new-work","new-run","123",BROKER,RIGHTS,0))).field());

        reviewScopes.setQueueCompanyIds(Set.of(100L));
        var body=json.writeValueAsBytes(Map.of("requestId","real-review","decision","APPROVE","expectedSubmittedVersion",0));
        var route="/listings/"+listing+"/listing-applications/"+first.fact().applicationId()+"/review";
        assertEquals(403, registrationMvc.perform(signedAs(body,List.of("listing.application.review"),BROKER,route,false,"123",HttpMethod.POST)).andReturn().getResponse().getStatus());
        var approved=accepted(registrationMvc.perform(signedAs(body,List.of("listing.application.review"),
                Map.of("COMPANY",100L),route,false,"456",HttpMethod.POST)).andReturn());
        assertEquals("APPROVED",approved.path("applicationStatus").asText());
        assertEquals("ON_SALE",approved.path("listingStatus").asText());
        assertEquals(1,value("SELECT COUNT(*) FROM listing_application_review"));
        // 原命令重放的是不可变受理凭据，不把当前已上架伪装为原审批结果，也不再次送审。
        assertEquals(first.fact(),submit(auth("cmd-1","work-1","run-1","123",BROKER,RIGHTS,0)).fact());
        assertEquals(first.fact(),read(readAuth("123",List.of("listing.read")),"work-1","run-1",first.fact().applicationId(),0).fact());
        assertEquals(1,ownerCalls.get());
        jdbc.update("UPDATE listing_info SET broker_id=77 WHERE id=?",listing);
        assertThrows(AuthzException.class,()->submit(auth("cmd-1","work-1","run-1","123",BROKER,RIGHTS,0)));
    }

    @Test void reloadRequiresCurrentDomainReadAndAnActualAtomicWorkReceipt() {
        var fact=submit(auth("cmd","work","run","123",BROKER,RIGHTS,0)).fact();
        var auth=readAuth("123",List.of("listing.read"));
        var seen=read(auth,"work","run",fact.applicationId(),0);
        assertEquals(fact,seen.fact());
        assertThrows(AuthzException.class,()->read(auth,"work-other","run",fact.applicationId(),0));
        assertThrows(AuthzException.class,()->read(auth,"work","run-other",fact.applicationId(),0));
        assertThrows(AuthzException.class,()->read(auth,"work","run",fact.applicationId(),7));
        assertThrows(AuthzException.class,()->read(readAuth("321",List.of("listing.read.all")),"work","run",fact.applicationId(),0));
        assertThrows(AuthzException.class,()->read(readAuth("123",List.of("agent.chat.use")),"work","run",fact.applicationId(),0));
        // 原申请可办理人员、房源查看或格式相似的手工键，均不能补成 Work 身份凭证。
        jdbc.update("DELETE FROM listing_command_receipt WHERE operation='studio.listing.first.application'");
        assertThrows(AuthzException.class,()->read(auth,"work","run",fact.applicationId(),0));
        assertThrows(AuthzException.class,()->submit(auth("cmd","work","run","123",BROKER,RIGHTS,0)));
        assertApplications(1);
    }
    private com.bkanent.common.listing.StudioListingApplicationReceipt.Reply read(AuthzResponse auth,String work,String run,String id,long version) {
        var req=new com.bkanent.common.listing.StudioListingApplicationReceipt.Request("read-r",work,run,listing,id,version,
                AuthzCanonicalHash.signedResponseHash(auth));
        long n=Instant.now().getEpochSecond();
        var sig=RagRequestSigner.sign(new RagAuthEnvelope(1,"studio",LISTING,AGENT,RagOperation.READ,req.requestId(),req.digest(),
                RagActorMode.USER,auth.context().actorId(),n,n+10,null,null),agentSecret);
        var result=port.readStudioListingApplicationReceipt(req,sig,auth);
        RagRequestSigner.verify(result.proof(),com.bkanent.common.listing.StudioListingApplicationReceipt.responseDigest(req,result.fact()),
                AGENT,RagOperation.READ,req.requestId(),null,new RagSigningKey("studio",LISTING,null,Set.of(RagOperation.READ),agentSecret),Instant.now());
        return result;
    }
    @Test void transactionRollsBackTheOriginalApplicationWhenItsWorkReceiptCannotBeStored() {
        jdbc.execute("ALTER TABLE listing_command_receipt ADD CONSTRAINT no_work_receipt CHECK (operation <> 'studio.listing.first.application')");
        assertThrows(org.springframework.dao.DataAccessException.class,()->submit(auth("cmd","work","run","123",BROKER,RIGHTS,0)));
        assertApplications(0);assertEquals(1,ownerCalls.get());
    }

    @Test void changedBindingRoleCompanyAndVersionRejectBeforeOwnerRpc() {
        var good=auth("cmd","work","run","123",BROKER,RIGHTS,0);
        var unsigned=new Delegation(good.d().ingress(),good.d().execution(),good.d().bound());
        assertThrows(AuthzException.class,()->port.submitStudioListingApplication(good.c(),env(good.c(),"123"),unsigned));
        var rebound=new Command("cmd","other-work","run",listing,0,good.c().authHash());
        assertThrows(AuthzException.class,()->port.submitStudioListingApplication(rebound,env(rebound,"123"),good.d()));
        assertThrows(RagException.class,()->port.submitStudioListingApplication(good.c(),env(good.c(),"999"),good.d()));
        assertThrows(RagException.class,()->submit(auth("cmd","work","run","123",BROKER,List.of(OPERATION),0)));
        assertThrows(AuthzException.class,()->submit(auth("cmd","work","run","777",BROKER,RIGHTS,0)));
        assertThrows(AuthzException.class,()->submit(auth("cmd","work","run","123",Map.of("BROKER",41L,"COMPANY",999L,"ORG_STORE",88L),RIGHTS,0)));
        assertEquals("expectedVersion",assertThrows(RagException.class,()->submit(auth("cmd","work","run","123",BROKER,RIGHTS,1))).field());
        assertEquals(0,ownerCalls.get());assertApplications(0);
    }

    @Test void customerDenialOrUnsignedResultNeverCreatesAnApplication() {
        var a=auth("cmd","work","run","123",BROKER,RIGHTS,0);
        ownerVerified=false;
        assertEquals(RagErrorCode.FORBIDDEN,assertThrows(RagException.class,()->submit(a)).code());
        ownerVerified=true;wrongSignature=true;
        assertThrows(RagException.class,()->submit(a));
        assertApplications(0);
    }

    @Test void ownershipOrVersionDriftWhileCustomerChecksRollsBack() {
        var a=auth("cmd","work","run","123",BROKER,RIGHTS,0);
        duringCustomer = check -> jdbc.update("UPDATE listing_info SET broker_id=77 WHERE id=?",listing);
        assertThrows(AuthzException.class,()->submit(a));
        jdbc.update("UPDATE listing_info SET broker_id=41 WHERE id=?",listing);
        duringCustomer = check -> jdbc.update("UPDATE listing_info SET version=version+1 WHERE id=?",listing);
        assertEquals("expectedVersion",assertThrows(RagException.class,()->submit(a)).field());assertApplications(0);
    }

    @Test void offlineWithoutItsOwnRelistEvidenceDoesNotUseFirstSubmission() {
        jdbc.update("UPDATE listing_info SET status='OFFLINE' WHERE id=?",listing);
        assertEquals("firstSubmissionPrerequisite",assertThrows(RagException.class,()->submit(auth("cmd","work","run","123",BROKER,RIGHTS,0))).field());
        assertEquals(0,ownerCalls.get());assertApplications(0);
    }

}
