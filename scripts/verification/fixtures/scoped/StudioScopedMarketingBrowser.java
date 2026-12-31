package com.bkanent.agent.studio;

import com.bkanent.common.rpc.StudioIndependentTextRpcService;
import com.bkanent.marketing.draft.StudioIndependentTextProviderTest;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** 同库真实原稿、原人工决定、部门受理与 V3 原图的独立合成浏览器入口；不提供最终入队路由。 */
public final class StudioScopedMarketingBrowser {
    static final String PREFIX="/marketing/drafts/independent-text/v1/";
    static String goal(JsonNode body) {
        return switch(body.path("content").asText()) {
            case "将这份独立原文送审","请将这份独立原文送审" -> "MARKETING_INDEPENDENT_TEXT_SUBMIT";
            case "为这份已审核原文申请部门发布","请为这份已审核原文申请部门发布" -> "MARKETING_DEPARTMENT_APPLICATION";
            default -> "";
        };
    }
    static boolean offers(String method,String path){
        if(!path.startsWith(PREFIX))return false;
        var rest=path.substring(PREFIX.length());
        return switch(method){
            case "GET" -> rest.matches("[^/]+/reviews/[^/]+/[^/]+/(?:packets/[^/]+|receipts/(?:submissions|department-applications)/[^/]+)");
            case "PUT" -> rest.matches("[^/]+|[^/]+/reviews/[^/]+/[^/]+/(?:submissions/[^/]+|packets/[^/]+/decisions/[^/]+(?:/department-applications/[^/]+)?)");
            default -> false;
        };
    }
    public static void main(String[] args)throws Exception{
        if(args.length!=1)throw new IllegalArgumentException("需要独立的 ready 文件路径");
        Path repo=Path.of(System.getProperty("maven.multiModuleProjectDirectory")).toAbsolutePath();
        String kid="scoped-marketing-browser";
        byte[] random=new SecureRandom().generateSeed(48);String secret=Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        try(var suite=new StudioScopedGraphActual.Suite(100,900,1900,false,true)){
            // 与同公司部门其他用户分离：额外用户真实有本人审核点，仍不能代作者审这单。
            String other=suite.auth.addScopedReviewer(456,87,Set.of("marketing.draft.review.own","agent.workflow.read","agent.chat.use"));
            var probe=StudioIndependentTextProviderTest.browserProbe(repo,suite.keys.authorityKeys(),kid,secret.getBytes(StandardCharsets.UTF_8),123,100,87,1);
            assertEquals(Map.of("originals",0,"reviews",0,"decisions",0,"applications",0,"enqueues",0),probe.counts());
            suite.beans.registerSingleton("independent-text",probe.provider());
            var adapter=new StudioIndependentTextActionAdapter(suite.beans.getBeanProvider(StudioIndependentTextRpcService.class),kid,secret);
            var route=new StudioScopedBrowser.DomainRoute("marketing-content-service",StudioScopedMarketingBrowser::offers,
                probe.originalMvc(Map.of("k-auth",com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(suite.issuer.getPublic()))));
            var metadata=Map.<String,Object>of("lane","marketing","authorUserId",123,"departmentId",87,"otherUserId",456,"otherUserToken",other,"reviewKind","AUTHOR_EXPLICIT_REVIEW");
            StudioScopedBrowser.serve(suite,Path.of(args[0]),List.of(adapter),List.of(),StudioScopedMarketingBrowser::goal,List.of(route),metadata);
            // 只允许原作者手工保存并批准一次；Agent 仅受限送审和受理，不代人审、不代入队。
            assertEquals(Map.of("originals",1,"reviews",1,"decisions",1,"applications",1,"enqueues",0),probe.counts());
            System.out.println("SCOPED_MARKETING_BROWSER_SAVE_HUMAN_REVIEW_APPLICATION_NO_ENQUEUE PASS");
        }
    }
}
