package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.ListingBusinessSourceRpcService;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

@Component
// 已存在的成交案例 MQ 不依赖新增站内展示开关；只在真正开始新案件投递时读取权威状态。
class TradeCaseListingStatusClient {
    @DubboReference(check=false,timeout=3000,retries=0,parameters={"serialization=fastjson2ctor"})
    private ListingBusinessSourceRpcService listings;
    @Value("${marketing.listing-read.key-id:marketing-read-current}")
    private String keyId;
    @Value("${marketing.listing-read.signing-secret:}")
    private String secret;
    private final JdbcTemplate jdbc;
    TradeCaseListingStatusClient(JdbcTemplate jdbc){this.jdbc=jdbc;}
    record Source(long listing,long version,String basis){}

    Source source(String draft,long revision,long author){
        var rows=jdbc.query("""
            SELECT source_id,listing_version,basis_ref FROM marketing_trade_draft_revision
            WHERE draft_id=? AND revision=? AND actor_user_id=? AND marketing_use='COMPLETED_CASE' AND source_system='legacy-local'
            """,(r,n)->{
                var l=r.getString(1);var v=r.getString(2);var basis=r.getString(3);
                if(l==null||!l.matches("[1-9][0-9]{0,18}")||v==null||!v.matches("listing-v(0|[1-9][0-9]{0,18})")
                        ||basis==null||!basis.matches("transfer-completion:[0-9a-f]{64}"))throw conflict();
                return new Source(Long.parseLong(l),Long.parseLong(v.substring(9)),basis);
            },draft,revision,author);
        if(rows.size()!=1)throw conflict();
        return rows.get(0);
    }
    ListingTradeCaseStatusCheck.Status status(long company,long author,Source s){
        var req=new ListingTradeCaseStatusCheck(UUID.randomUUID().toString(),company,author,s.listing(),s.version(),s.basis());
        if(listings==null||secret==null||secret.getBytes(StandardCharsets.UTF_8).length<32)
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        long now=Instant.now().getEpochSecond();
        var auth=RagRequestSigner.sign(new RagAuthEnvelope(1,keyId,"listing-master-service",ListingAcceptedPublicationCheck.MARKETING,
                RagOperation.GET_STATUS,req.requestId(),RagCanonicalHash.requestHash(req),RagActorMode.SERVICE,
                ListingAcceptedPublicationCheck.MARKETING,now,now+10,null,null),secret.getBytes(StandardCharsets.UTF_8));
        try{
            var answer=listings.tradeCaseStatus(req,auth);
            if(answer!=null)return answer;
        }catch(RuntimeException unavailable){/* 缺源或下游失败均不得透传内部数据或回退到旧站内凭证。 */}
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }
    void requireActive(long company,long author,String draft,long revision){
        if(!"ACTIVE".equals(status(company,author,source(draft,revision,author)).state()))throw conflict();
    }
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
