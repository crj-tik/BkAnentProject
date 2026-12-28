package com.bkanent.common.interview;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.rag.RagAuthEnvelope;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** 原成交核验契约，只含确切业务引用、正式身份核验凭证引用，不提供证件、姓名、电话或原件。 */
public final class OwnerTradeInterview {
    private OwnerTradeInterview(){}
    public static final String CALLER="interview-service", LISTING="listing-master-service", CUSTOMER="customer-service";
    public static final String MATERIAL="listing.transfer.evidence.write.own", CUSTOMER_READ="customer.read";
    public enum Purpose { OPEN,HISTORY;
        public String operation(){return this==OPEN?"interview.initiate":"interview.read";}
    }
    public enum Outcome { SUCCESS,FAILURE }
    public record TradeRequest(String requestId,long listingId,UUID signingId,UUID completionId,Purpose purpose,
                               String authorizationEvidenceHash) implements Serializable {
        public TradeRequest{
            uuid(requestId);positive(listingId);required(signingId);required(completionId);required(purpose);hex(authorizationEvidenceHash);
        }
        public String hash(){return digest("owner-trade-interview-listing-request:v1",requestId,listingId,signingId,completionId,purpose,authorizationEvidenceHash);}
        @Override public String toString(){return "OwnerTradeInterview.TradeRequest[REDACTED]";}
    }
    public record Facts(long listingId,UUID signingId,UUID completionId,long sellerProfileId,String attestationId,long identityRevision,
                        long companyId,long completedMs,UUID voidConfirmationId,Long voidedMs,String sourceRef,Outcome outcome) implements Serializable {
        public Facts{
            positive(listingId);required(signingId);required(completionId);positive(sellerProfileId);uuid(attestationId);
            if(identityRevision<0)throw invalid();positive(companyId);positive(completedMs);source(sourceRef);required(outcome);
            if(outcome==Outcome.FAILURE?(voidConfirmationId==null||voidedMs==null||voidedMs<completedMs):(voidConfirmationId!=null||voidedMs!=null))throw invalid();
        }
        public String proofHash(String requestHash){
            return digest("owner-trade-interview-listing-reply:v1",requestHash,listingId,signingId,completionId,sellerProfileId,
                    attestationId,identityRevision,companyId,completedMs,voidConfirmationId,voidedMs,sourceRef,outcome);
        }
        @Override public String toString(){return "OwnerTradeInterview.Facts[REDACTED]";}
    }
    public record TradeReply(Facts facts,RagAuthEnvelope proof) implements Serializable{
        public TradeReply{required(facts);required(proof);}
        @Override public String toString(){return "OwnerTradeInterview.TradeReply[REDACTED]";}
    }
    public record OwnerRequest(String requestId,long ownerProfileId,String expectedAttestationId,long expectedIdentityRevision,
                               long companyId,String sourceRef,Purpose purpose,String authorizationEvidenceHash) implements Serializable{
        public OwnerRequest{
            uuid(requestId);positive(ownerProfileId);uuid(expectedAttestationId);if(expectedIdentityRevision<0)throw invalid();
            positive(companyId);source(sourceRef);required(purpose);hex(authorizationEvidenceHash);
        }
        public String hash(){return digest("owner-trade-interview-customer-request:v1",requestId,ownerProfileId,expectedAttestationId,
                expectedIdentityRevision,companyId,sourceRef,purpose,authorizationEvidenceHash);}
        @Override public String toString(){return "OwnerTradeInterview.OwnerRequest[REDACTED]";}
    }
    public record OwnerReply(boolean verified,RagAuthEnvelope proof) implements Serializable{
        public OwnerReply{required(proof);}
    }
    public static String ownerProofHash(String requestHash,boolean verified){return digest("owner-trade-interview-customer-reply:v1",requestHash,verified);}
    public static String sourceRef(long listingId,UUID signingId,UUID completionId,long sellerProfileId,String attestationId,
                                   long identityRevision,long companyId,long completedMs,String materialDigest,UUID voidId,Long voidMs){
        return "owner-trade:"+digest("owner-trade-interview-source:v1",listingId,signingId,completionId,sellerProfileId,attestationId,
                identityRevision,companyId,completedMs,materialDigest,voidId,voidMs);
    }
    private static String digest(Object... fields){
        // 字段固定类型、长度定界；不使用原始客户资料。
        var text=new StringBuilder();
        for(Object f:fields){String value=f==null?"":f.toString();text.append(value.getBytes(StandardCharsets.UTF_8).length).append(':').append(value).append(';');}
        return AuthzCanonicalHash.bodyHash(text.toString().getBytes(StandardCharsets.UTF_8));
    }
    public static void source(String value){if(value==null||!value.matches("owner-trade:[a-f0-9]{64}"))throw invalid();}
    private static void hex(String value){if(value==null||!value.matches("[0-9a-f]{64}"))throw invalid();}
    private static void uuid(String v){try{if(v==null||!UUID.fromString(v).toString().equals(v))throw invalid();}catch(RuntimeException e){throw invalid();}}
    private static void positive(long v){if(v<=0)throw invalid();}
    private static void required(Object value){if(value==null)throw invalid();}
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("invalid owner trade interview reference");}
}
