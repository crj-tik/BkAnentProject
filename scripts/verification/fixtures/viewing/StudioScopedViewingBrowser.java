package com.bkanent.agent.studio;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.rag.*;
import java.util.*;
import java.nio.file.*;
/** 正式问询和临客共用原选取、原预约及原回读。 */
public final class StudioScopedViewingBrowser {
    public static void main(String[] args)throws Exception{
        Path root=Path.of(System.getProperty("maven.multiModuleProjectDirectory"));try(var s=new StudioScopedGraphActual.Suite(100,900,1900,false,false)){
            var keys=Map.of("k-auth",ServiceIdentityCrypto.encodePublicKey(s.issuer.getPublic()));
            try(var domain=StudioBookingOriginalChain.open(root,keys)){
                var workbench=StudioBookingWorkbenchFixture.create(domain,keys);var adapter=StudioBookingAgentFixture.adapter(domain,s.f.db,s.f.json);
                var routes=List.of(new StudioScopedBrowser.DomainRoute("listing-master-service",(m,p)->"GET".equals(m)&&(Set.of("/listings/buyer/search","/listings/11/viewing-appointment-source/v1","/listings/11/temporary-viewing-appointment-source/v1").contains(p)||p.matches("/listings/11/(temporary-)?viewing-appointments/[a-f0-9-]{36}")),workbench.listing()),
                    new StudioScopedBrowser.DomainRoute("customer-service",(m,p)->"GET".equals(m)&&(p.equals("/customers/55/inquiries")||p.equals("/customers/temporary-buyers/"+domain.temporaryRef())),workbench.customer()));
                String outsider=s.auth.addScopedReviewer(456,900,Set.of("agent.workflow.read","agent.chat.use"));
                var meta=new java.util.LinkedHashMap<String,Object>(Map.of("lane","viewing","buyerId",55,"formalBuyerId",55,"formalInquiryId",39,"formalListingId",11,"temporaryBuyerRef",domain.temporaryRef(),"temporaryListingId",11,"communityName","预约合成小区","formalListingVersion",5,"temporaryListingVersion",5));
                meta.put("otherToken",outsider);
                StudioScopedBrowser.serve(s,Path.of(args[0]),List.of(adapter),List.of(adapter),body->"VIEWING_BOOKING_TARGET".equals(body.at("/businessRefs/0/type").asText())?"VIEWING_BOOKING_CREATE":null,routes,
                    meta);
                domain.verifyBrowserCounts();
                System.out.println("SCOPED_VIEWING_BROWSER_FORMAL_TEMPORARY_EXACTLY_ONCE PASS");
            }
        }
    }
}
