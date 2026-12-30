package com.bkanent.listing.rag;

import com.bkanent.common.rag.RagException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** 仅显式组合验收装入 Customer 测试制品，缺失即失败；不向 Listing 正式依赖图增加 Customer。 */
class StudioListingApplicationOwnerDomainIT extends StudioListingApplicationSubmitFixture {
    @Test void realOwnerSourceAcceptedBeforeIndependentReviewAndRevokedRoleDeniesTheNextSubmission() throws Exception {
        try (var live=StudioListingApplicationRehearsal.attach(this,KEY_ID,authority.getPublic(),"studio",agentKey)) {
            port=(com.bkanent.listing.rpc.ListingBusinessSourceRpcServiceImpl)live.rpc();
            live.changeOwnerRevision(71L);
            var first=submit(auth("same-command","work","run","123",BROKER,RIGHTS,0)).fact();
            assertEquals(71,value("SELECT owner_identity_revision FROM listing_application"));
            assertEquals("PENDING",first.status());
            var same=submit(auth("same-command","work","run","123",BROKER,RIGHTS,0)).fact();
            assertEquals(first,same);assertApplications(1);

            reviewScopes.setQueueCompanyIds(Set.of(100L));
            var body=json.writeValueAsBytes(Map.of("requestId","independent","decision","APPROVE","expectedSubmittedVersion",0));
            var route="/listings/"+listing+"/listing-applications/"+first.applicationId()+"/review";
            var approved=accepted(registrationMvc.perform(signedAs(body,List.of("listing.application.review"),
                    Map.of("COMPANY",100L),route,false,"456",HttpMethod.POST)).andReturn());
            assertEquals("ON_SALE",approved.path("listingStatus").asText());
            assertEquals(1,value("SELECT COUNT(*) FROM listing_application_review"));
            var other=accepted(registrationMvc.perform(signed(request("second-manual",null))).andReturn());
            listing=other.path("id").longValue();
            live.removeOwnerRole();
            assertThrows(RagException.class,()->submit(auth("second-command","work2","run2","123",BROKER,RIGHTS,0)));
            assertEquals(0,value("SELECT COUNT(*) FROM listing_application WHERE listing_id="+listing));
            assertEquals(1,value("SELECT COUNT(*) FROM listing_application"));
            assertEquals(0,ownerCalls.get(),"两笔提审均须经过真实 Customer Provider，而非测试回执");
        }
    }
}
