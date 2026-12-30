package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.common.authz.AuthzException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import java.util.*;

/** 显式查看原房源详情只是导航，不产生工作也不办理业务；原组件仍须按原 ID 再核权。 */
@Component
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public final class StudioConversationPresentation {
    private final StudioCapabilityService catalog;
    public StudioConversationPresentation(StudioCapabilityService catalog){this.catalog=catalog;}
    static boolean explicit(String text){
        return text!=null&&text.strip().matches("(?:请(?:帮我)?|帮我)?(?:打开|展开)(?:(?:我)?(?:当前|刚才)?选中(?:的)?|这套|刚才那套|所选)?房源(?:的)?(?:详情(?:页|面板)?|工作台)[。！!]?");
    }
    Map<String,Object> listing(String owner,String request,List<Map<String,Object>> refs){
        if(refs.size()!=1)return null;var ref=refs.get(0);
        if(!"managedListing".equals(ref.get("type"))||!"listing-management".equals(ref.get("sourceSystem"))
            ||!(ref.get("id") instanceof String id)||!id.matches("[1-9][0-9]{0,18}")
            ||!(ref.get("sourceRevision") instanceof String rev)||!rev.matches("row:(?:0|[1-9][0-9]{0,15})")
            ||!(ref.get("readReceipt") instanceof String proof)||!proof.matches("[a-f0-9]{64}"))return null;
        long version=Long.parseLong(rev.substring(4));if(version>9007199254740991L)return null;
        var entry=AgentAuthorizationScope.current();if(entry==null)return null;entry.requireActor(owner);
        var session=entry.session();var ctx=session.context();
        var ops=session.snapshot().permissions().stream().filter(ctx.allowedOperations()::contains).toList();
        String permission=ops.contains("listing.read.all")?"listing.read.all":"listing.read";
        if(!ops.contains(permission))return null;
        session.requirePermission(permission);var ids=ctx.businessIdentities();
        List<Map<String,Object>> items;
        try{items=catalog.list(false,ids.get("STORE"),ids.get("ORG_STORE"),ids.get("BROKER"),ids.get("COMPANY"),ids.get("DEPARTMENT"),ops);}
        catch(AuthzException e){throw e;}catch(RuntimeException missing){return null;}
        boolean allowed=items.stream().anyMatch(v->"listings".equals(v.get("id"))&&"AVAILABLE".equals(v.get("availability"))
            &&v.get("directOperations") instanceof List<?> operations&&operations.contains("READ"));
        if(!allowed)return null;
        entry.requireActor(owner);session.requirePermission(permission);
        return Map.of("mode","OPEN_SURFACE","capabilityId","listings","requestId",request,"ref",Map.of("type","LISTING","id",id,"version",version));
    }
}
