package com.bkanent.agent.studio;

import com.bkanent.common.rpc.StudioOwnerTradeRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.interview.service.StudioOwnerTradeRealFixture;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

/** 真实原资格、原图与同库原场次回读的合成浏览器入口。没有外部邀请、参与者凭证或代答入口。 */
public final class StudioScopedSellerBrowser {
    private static String goal(JsonNode body) {
        return switch(body.path("content").asText()) {
            case "核验所选已成交卖方访谈资格", "请核验所选已成交卖方访谈资格" -> "SELLER_INTERVIEW_ELIGIBILITY";
            case "发起所选已成交卖方访谈", "请发起所选已成交卖方访谈" -> "SELLER_INTERVIEW_START";
            default -> "";
        };
    }
    public static void main(String[] args)throws Exception{
        if(args.length!=1)throw new IllegalArgumentException("需要独立的 ready 文件路径");
        var key=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        try(var suite=new StudioScopedGraphActual.Suite(101,51,151,Boolean.getBoolean("bk.v3.explicitSafety"),false);
                var fixture=StudioOwnerTradeRealFixture.open("k-auth",suite.issuer,"k-agent",suite.caller,"k-interview",key)){
            suite.beans.registerSingleton("owner-trade-source",fixture.provider());
            var adapter=new StudioOwnerTradeAdapter(suite.keys,suite.beans.getBeanProvider(StudioOwnerTradeRpcService.class),
                    "k-interview",ServiceIdentityCrypto.encodePublicKey(key.getPublic()));
            var t=fixture.target();
            // 仅原资格查询、原场次列表与同单读取转入真实 Interview MVC/鉴权过滤器。
            var route=new StudioScopedBrowser.DomainRoute("interview-service",(method,path)->
                    "POST".equals(method)&&path.equals("/interviews/owner-trade/eligibility")
                    ||"GET".equals(method)&&(path.equals("/interviews")
                       ||path.matches("/interviews/[1-9][0-9]{0,18}(?:/owner-trade|/owner-invitations)?")),fixture.originalMvc());
            var metadata=Map.<String,Object>of(
                    "lane","seller","listingId",Long.toString(t.listingId()),"signingId",t.signingId().toString(),"completionId",t.completionId().toString(),
                    "sellerProfileId",Long.toString(t.sellerProfileId()),"sourceRef",t.sourceRef(),"targetId",t.id(),"targetVersion",t.version(),"explicitSafety",Boolean.getBoolean("bk.v3.explicitSafety"));
            StudioScopedBrowser.serve(suite,Path.of(args[0]),List.of(adapter),List.of(adapter),StudioScopedSellerBrowser::goal,List.of(route),metadata);
            var counts=fixture.counts();
            assertEquals(0,counts.get("invitations"));assertEquals(0,counts.get("respondLeases"));
            assertEquals(1,counts.get("sessions"));assertEquals(1,counts.get("bindings"));
            System.out.println("SCOPED_SELLER_BROWSER_ORIGINAL_DRAFT_NO_INVITATION PASS");
        }
    }
}
