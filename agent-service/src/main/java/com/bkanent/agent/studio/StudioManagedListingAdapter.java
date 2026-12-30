package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.config.AgentRagConsumerProperties;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.StudioManagedListingRef;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.ListingBusinessSourceRpcService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import static com.bkanent.common.listing.StudioManagedListingRef.*;

/** 工作台登记的真实房源无需所属会话；每次读取重新核对本人、本单房源版本与当前权限。 */
@Component
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public final class StudioManagedListingAdapter implements StudioConversationIngress.RefAdapter {
    private final AgentRagConsumerProperties transport;
    private final ObjectProvider<ListingBusinessSourceRpcService> listing;
    public StudioManagedListingAdapter(AgentRagConsumerProperties transport,
            @Qualifier("listingBusinessSourceRpcServiceBridge") ObjectProvider<ListingBusinessSourceRpcService> listing){
        this.transport=transport;this.listing=listing;
    }
    public boolean accepts(String type){return "LISTING".equals(type);}
    public Map<String,Object> resolve(String actor,String type,String id,Long version){return resolve(actor,type,id,version,false);}
    public Map<String,Object> resolveOwn(String actor,String id,long version){return resolve(actor,"LISTING",id,version,true);}
    private Map<String,Object> resolve(String actor,String type,String id,Long version,boolean ownOnly){
        if(!accepts(type)||id==null||!id.matches("[1-9][0-9]{0,18}"))throw StudioException.invalid("请选择有效房源");
        long numeric;try{numeric=Long.parseLong(id);}catch(NumberFormatException e){throw StudioException.invalid("无效房源编号");}
        var entry=AgentAuthorizationScope.current();
        if(entry==null)throw new StudioException(HttpStatus.UNAUTHORIZED,"AUTH_401","请重新登录");
        var session=entry.session();
        try{
            entry.requireActor(actor);
            if(ownOnly){session.requirePermission(com.bkanent.common.marketing.StudioMarketingGeneration.OPERATION);session.requirePermission("listing.read");}
            else session.requirePermission(session.context().allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read");
        }catch(AuthzException rejected){
            if(rejected.code()==AuthzErrorCode.PERMISSION_DENIED)throw new StudioException(HttpStatus.FORBIDDEN,"ACTION_NOT_ALLOWED","当前角色无房源读取权限");
            if(rejected.code().httpStatus()==401)throw new StudioException(HttpStatus.UNAUTHORIZED,"AUTH_401","登录授权已失效");
            throw unavailable();
        }
        var rpc=listing.getIfAvailable();var secret=transport.getSigningSecret();
        if(rpc==null || transport.getKeyId()==null || secret==null || secret.getBytes(StandardCharsets.UTF_8).length<32)throw unavailable();
        var key=secret.getBytes(StandardCharsets.UTF_8);
        var auth=new AuthzResponse(session.snapshot(),session.context(),session.freshness());
        var req=new Request(UUID.randomUUID().toString(),numeric,version,AuthzCanonicalHash.signedResponseHash(auth),ownOnly);
        long now=Instant.now().getEpochSecond(),expires=Math.min(now+45,Math.min(session.freshness().notAfterEpochSecond(),
                Math.min(session.context().expiresAtEpochSecond(),session.context().runHardDeadlineEpochSecond())));
        if(expires<=now)throw new StudioException(HttpStatus.UNAUTHORIZED,"AUTH_401","授权已过期");
        var caller=RagRequestSigner.sign(new RagAuthEnvelope(1,transport.getKeyId(),PROVIDER,CONSUMER,
                RagOperation.READ,req.requestId(),req.digest(),RagActorMode.USER,actor,now,expires,null,null),key);
        try{
            var response=rpc.readStudioManagedListing(req,caller,auth);
            if(response==null || response.fact()==null || response.proof()==null)throw unavailable();
            var fact=response.fact();var proof=response.proof();
            if(fact.listingId()!=numeric || version!=null && version!=fact.rowVersion() || !actor.equals(proof.actorId())
                    || proof.actorMode()!=RagActorMode.USER || proof.expiresAtEpochSecond()>expires)throw unavailable();
            RagRequestSigner.verify(proof,StudioManagedListingRef.responseDigest(req,fact),CONSUMER,RagOperation.READ,req.requestId(),null,
                    new RagSigningKey(caller.keyId(),PROVIDER,null,Set.of(RagOperation.READ),key),Instant.now());
            entry.requireActor(actor);
            var result=new LinkedHashMap<String,Object>(Map.of("type","managedListing","id",id,"label",fact.title(),"sourceSystem","listing-management",
                    "sourceRevision","row:"+fact.rowVersion(),"managedStatus",fact.status(),"readReceipt",StudioManagedListingRef.responseDigest(req,fact)));
            if(ownOnly)result.put("generationSource",fact.generationSource());
            return Map.copyOf(result);
        }catch(RagException rejected){
            switch(rejected.code()){
                case SOURCE_VERSION_CONFLICT: throw StudioException.conflict("SOURCE_VERSION_CONFLICT","房源资料已变化，请刷新后重选");
                case NOT_FOUND,FORBIDDEN: throw new StudioException(HttpStatus.NOT_FOUND,"SOURCE_NOT_ACCESSIBLE","房源不存在或当前账号无权访问");
                default: throw unavailable();
            }
        }catch(AuthzException rejected){
            if(rejected.code()==AuthzErrorCode.PERMISSION_DENIED)throw new StudioException(HttpStatus.NOT_FOUND,"SOURCE_NOT_ACCESSIBLE","房源不存在或当前账号无权访问");
            throw unavailable();
        }catch(StudioException e){throw e;}catch(RuntimeException transportFailure){throw unavailable();}
    }
    private static StudioException unavailable(){return StudioException.unavailable("房源管理来源未就绪，未回退在售检索");}
}
