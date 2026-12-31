package com.bkanent.agent.studio;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** 浏览器只接测试机上的原房源、原买方和原草稿回读；案件动作仍由同一真实 Supervisor 发起。 */
public final class StudioScopedSigningBrowser {
    public static void main(String[] args)throws Exception{
        var root=Path.of(System.getProperty("maven.multiModuleProjectDirectory",".")).toAbsolutePath().normalize();
        try(var suite=new StudioScopedGraphActual.Suite(100,88,8,false,false);
            var fx=StudioSigningAgentFixture.open(root,Map.of("k-auth",ServiceIdentityCrypto.encodePublicKey(suite.issuer.getPublic())))){
            var routes=List.of(
                new StudioScopedBrowser.DomainRoute("listing-master-service",(method,path)->"GET".equals(method)&&
                        (path.equals("/listings/11")||path.matches("/listings/11/signing/drafts/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")),fx.domain.originalMvc),
                new StudioScopedBrowser.DomainRoute("customer-service",(method,path)->"GET".equals(method)&&path.equals("/customers/800"),fx.domain.customerMvc));
            StudioScopedBrowser.serve(suite,Path.of(args[0]),List.of(fx.adapter),List.of(fx.listings,fx.buyers),msg->{
                String text=msg.isTextual()?msg.asText():msg.path("content").asText();
                for(var goal:List.of("SIGNING_PRECHECK","SIGNING_DRAFT"))if(StudioSigningActionAdapter.affirmative(goal,text))return goal;
                return null;
            },routes,Map.of("lane","signing","listingId",11,"listingVersion",5,"buyerProfileId",800));
        }
    }
}
