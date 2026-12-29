package com.bkanent.common.listing;

import com.bkanent.common.authz.*;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Instant;
import java.util.*;

/** 仅当前已保存推荐的两套选择使用；当前签名用户与固定 Agent 调用方分别验证。 */
public final class RecommendationSelectionSource {
    private RecommendationSelectionSource() {}
    public record CustomerQuery(String runId,String sessionId,String recordId,String customerId,
        long relationId,long relationVersion,String bindingRef,String criteriaHash,AuthzResponse authorization) implements Serializable {
        public CustomerQuery {
            if(runId==null||sessionId==null||recordId==null||customerId==null||relationId<=0||relationVersion<=0
                    ||!hash(bindingRef)||!hash(criteriaHash)||authorization==null)throw invalid();
        }
        public String digest(){return digestParts("customer-recommendation-source-v1",runId,sessionId,recordId,customerId,
            Long.toString(relationId),Long.toString(relationVersion),bindingRef,criteriaHash,AuthzCanonicalHash.signedResponseHash(authorization));}
    }
    public record CustomerCriteria(String criteriaJson,String projectKey) implements Serializable {
        public CustomerCriteria {if(criteriaJson==null||criteriaJson.length()>32768||!hash(projectKey))throw invalid();}
    }
    public record CandidatesQuery(String criteriaJson,String districtCode,String cursor,String projectKey,AuthzResponse authorization) implements Serializable {
        public CandidatesQuery {
            if(criteriaJson==null||criteriaJson.length()>32768||districtCode==null||!districtCode.matches("[0-9]{6}")
                    ||cursor!=null&&(cursor.isBlank()||cursor.length()>512)||projectKey!=null&&!hash(projectKey)||authorization==null)throw invalid();
        }
        public String digest(){return digestParts("listing-recommendation-candidates-v1",criteriaJson,districtCode,
            cursor==null?"":cursor,projectKey==null?"":projectKey,AuthzCanonicalHash.signedResponseHash(authorization));}
    }
    /** 只含已存储原引用、版本/摘要，不接受前端自报事实；reportId 为空仅用于存量通用 Studio 工件。 */
    public record HistorySource(ListingRef listingRef,String revision,String contentHash) implements Serializable {
        public HistorySource { if(listingRef==null||revision==null||revision.isBlank()||!hash(contentHash))throw invalid(); }
    }
    public record HistoryQuery(String reportId,List<HistorySource> sources,AuthzResponse authorization) implements Serializable {
        public HistoryQuery {
            if(reportId!=null&&!reportId.matches("[a-f0-9]{32}")||sources==null||sources.size()<2||sources.size()>6
                    ||sources.stream().anyMatch(Objects::isNull)||sources.stream().map(HistorySource::listingRef).distinct().count()!=sources.size()
                    ||authorization==null)throw invalid();
            sources=List.copyOf(sources);
        }
        public String digest(){
            List<String> values=new ArrayList<>(List.of("listing-comparison-history-v1",reportId==null?"":reportId));
            for(var source:sources)values.addAll(List.of(source.listingRef().sourceSystem(),source.listingRef().sourceId(),source.revision(),source.contentHash()));
            values.add(AuthzCanonicalHash.signedResponseHash(authorization));
            return digestParts(values.toArray(String[]::new));
        }
    }
    /** 通用 Studio 原入口仅提交实际选中的 2–6 套版本及摘要，不接收自报报告或房源事实。 */
    public record StudioComparisonQuery(List<HistorySource> sources,AuthzResponse authorization) implements Serializable {
        public StudioComparisonQuery {
            if(sources==null||sources.size()<2||sources.size()>6||sources.stream().anyMatch(Objects::isNull)
                    ||sources.stream().map(HistorySource::listingRef).distinct().count()!=sources.size()||authorization==null)throw invalid();
            sources=List.copyOf(sources);
        }
        public String digest(){
            List<String> values=new ArrayList<>(List.of("listing-studio-comparison-v1"));
            for(var source:sources)values.addAll(List.of(source.listingRef().sourceSystem(),source.listingRef().sourceId(),source.revision(),source.contentHash()));
            values.add(AuthzCanonicalHash.signedResponseHash(authorization));
            return digestParts(values.toArray(String[]::new));
        }
    }
    public record StudioComparisonReply(String requestId,String reportId,String rulesVersion,String createdAt,
            List<ListingSourceSnapshot> sources) implements Serializable {
        public StudioComparisonReply {
            if(requestId==null||requestId.isBlank()||reportId==null||!reportId.matches("[a-f0-9]{32}")
                    ||rulesVersion==null||rulesVersion.isBlank()||createdAt==null||sources==null||sources.size()<2||sources.size()>6)throw invalid();
            Instant.parse(createdAt);sources=List.copyOf(sources);
        }
    }
    public enum HistoryObservation { CURRENT, CHANGED, UNVERIFIED }
    public record HistoryReply(String requestId,HistoryObservation observation,String checkedAt) implements Serializable {
        public HistoryReply {
            if(requestId==null||requestId.isBlank()||observation==null)throw invalid();
            ComparisonFreshness.at(observation,checkedAt);
        }
        public HistoryReply(String requestId,HistoryObservation observation){
            this(requestId,observation,Instant.now().toString());
        }
        public ComparisonFreshness freshness(){return ComparisonFreshness.at(observation,checkedAt);}
    }
    public static CallerProof sign(String audience,AuthzRpcOperation operation,String hash,String keyId,PrivateKey key){
        long now=Instant.now().getEpochSecond();String id=UUID.randomUUID().toString();
        String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(new SecureRandom().generateSeed(32));
        return AuthzSignature.sign(new CallerProof("agent-service",audience,operation,id,hash,nonce,now,now+10,
            AuthzContract.ALGORITHM,keyId,null),key);
    }
    public static AuthzRequestScope.Scope verify(String audience,AuthzRpcOperation operation,String hash,AuthzResponse response,
            CallerProof proof,Map<String,PublicKey> callers,Map<String,PublicKey> authority){
        if(proof==null||response==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        var now=Instant.now();
        AuthzSignature.verifyCallerProof(proof,"agent-service",audience,operation,proof.requestId(),hash,proof.nonce(),
            Set.of(operation),callers,now);
        return AuthzRequestScope.verifyAndOpenForwarded(response,"agent-service",authority,now);
    }
    private static String digestParts(String... values){
        // 长度前缀避免任意字段内容形成歧义。
        StringBuilder out=new StringBuilder();for(String value:values)out.append(value.length()).append(':').append(value);
        return AuthzCanonicalHash.bodyHash(out.toString().getBytes(StandardCharsets.UTF_8));
    }
    private static boolean hash(String v){return v!=null&&v.matches("[a-f0-9]{64}");}
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("INVALID_RECOMMENDATION_SELECTION_SOURCE");}
}
