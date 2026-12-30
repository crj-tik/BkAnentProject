package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.LocalDraftBoundAuthorization;
import java.security.KeyPairGenerator;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 原首条应答才可打开房源，历史回显不抢占；实际打开后仍由房源原组件重查数据。 */
class StudioConversationPresentationTest {
    @Test void onlyExplicitCurrentlyAllowedOriginalListingCanOpenOnceWithoutSpawningAWork()throws Exception{
        var f=new StudioV3IngressFixture();String actor="42";
        var cid=(String)f.conversations.create(actor,Map.of("requestId","nav-c")).get("conversationId");
        var exists=new AtomicBoolean(true);
        var listing=new StudioConversationIngress.RefAdapter(){
            public boolean accepts(String type){return "LISTING".equals(type);}
            public Map<String,Object> resolve(String owner,String type,String id,Long version){
                if(!exists.get())throw StudioException.missing();
                return Map.of("type","managedListing","id",id,"sourceRevision","row:7","readReceipt","a".repeat(64),"sourceSystem","listing-management","label","原工作台房源");
            }
        };
        var catalog=mock(StudioCapabilityService.class);var available=new AtomicBoolean(true);
        when(catalog.list(eq(false),isNull(),isNull(),eq(41L),isNull(),isNull(),anyList())).thenAnswer(i->
                List.of(Map.of("id","listings","availability",available.get()?"AVAILABLE":"UNKNOWN","directOperations",List.of("READ"))));
        var ingress=new StudioConversationIngress(f.db,f.json,f.conversations,f.workspaces,new StudioConversationIntentGraph(f.model,f.mapper),List.of(listing));
        ingress.bindPresentation(new StudioConversationPresentation(catalog));
        var signed=new LocalDraftBoundAuthorization(KeyPairGenerator.getInstance("Ed25519").generateKeyPair(),actor,"present-session",List.of("listing.read"),Map.of("BROKER",41L));
        var refs=List.of(Map.of("type","LISTING","id","39","version",7));var req=Map.<String,Object>of("requestId","open1","content","请打开选中的房源详情","businessRefs",refs);
        try(var scope=signed.open("present-run","present-request","a".repeat(64))){
            f.choose("NEW_WORK",null);var one=ingress.submit(actor,cid,req,()->{});
            assertEquals("CHAT",one.get("intent"));var hint=f.json.object(one.get("presentation"));
            assertEquals("listings",hint.get("capabilityId"));assertEquals("open1",hint.get("requestId"));
            assertEquals("39",f.json.object(hint.get("ref")).get("id"));
            assertFalse(ingress.receipt(actor,cid,"open1").containsKey("presentation"));
            assertFalse(ingress.submit(actor,cid,req,()->{}).containsKey("presentation"));
            f.choose("CHAT",null);assertFalse(ingress.submit(actor,cid,Map.of("requestId","no","content","不要打开房源详情","businessRefs",refs),()->{}).containsKey("presentation"));
            available.set(false);var unknown=ingress.submit(actor,cid,Map.of("requestId","hidden","content","打开这套房源详情","businessRefs",refs),()->{});
            assertEquals("CLARIFY",unknown.get("intent"));assertFalse(unknown.containsKey("presentation"));
            exists.set(false);assertEquals(404,assertThrows(StudioException.class,()->ingress.submit(actor,cid,Map.of("requestId","lost","content","打开这套房源详情","businessRefs",refs),()->{})).status().value());
            assertEquals(0,f.jdbc.queryForObject("SELECT COUNT(*) FROM studio_work",Integer.class));
        }
    }
}
