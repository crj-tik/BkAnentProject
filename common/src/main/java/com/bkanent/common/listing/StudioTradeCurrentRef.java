package com.bkanent.common.listing;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.rag.RagAuthEnvelope;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 签约与过户原当前态的精确只读引用；不含可操作摘要、金额、原文、原件或其他私人事实。 */
public final class StudioTradeCurrentRef {
    public static final String AGENT="agent-service", LISTING="listing-master-service";
    public static final String SIGNING="SIGNING_REGISTRATION",TRANSFER="TRANSFER_EVIDENCE";
    public static final String SIGNING_OWN="listing.signing.write.own", SIGNING_REVIEW="listing.signing.review.read";
    public static final String TRANSFER_OWN="listing.transfer.evidence.write.own",TRANSFER_REVIEW="listing.transfer.evidence.review.read";
    public static final String NO_SUBMISSION="none";
    public enum OriginalView { SIGNING_CURRENT, TRANSFER_OWN_CURRENT, TRANSFER_REVIEW_CURRENT }
    private StudioTradeCurrentRef(){}
    public record Ref(String type,long listingId,String signingId,String submissionId) implements Serializable {
        public Ref{
            check(type!=null&&Set.of(SIGNING,TRANSFER).contains(type)&&listingId>0&&uuid(signingId));
            check(SIGNING.equals(type)?submissionId==null:NO_SUBMISSION.equals(submissionId)||uuid(submissionId));
        }
        public String id(){return listingId+":"+signingId+(TRANSFER.equals(type)?":"+submissionId:"");}
        public UUID signingUuid(){return UUID.fromString(signingId);}
        public static Ref parse(String type,String id){
            check(id!=null&&id.length()<=100);
            String[] parts=id.split(":",-1);check(parts.length==(SIGNING.equals(type)?2:3)&&parts[0].matches("[1-9][0-9]{0,18}"));
            try{return new Ref(type,Long.parseLong(parts[0]),parts[1],parts.length==3?parts[2]:null);}
            catch(NumberFormatException invalid){throw new IllegalArgumentException("原交易对象编号无效");}
        }
    }
    public record Request(String requestId,Ref ref,Long expectedVersion,String authHash) implements Serializable{
        public Request{
            check(requestId!=null&&requestId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")&&ref!=null
                    &&expectedVersion!=null&&expectedVersion>=0&&authHash!=null&&authHash.matches("[a-f0-9]{64}"));
            check(SIGNING.equals(ref.type())?expectedVersion>0:((expectedVersion==0)==NO_SUBMISSION.equals(ref.submissionId())));
        }
        public String digest(){return hash("studio.trade.current.read.v1",AGENT,LISTING,requestId,ref.type(),ref.id(),expectedVersion.toString(),authHash);}
    }
    public record Fact(Ref ref,long sourceVersion,long registrationRevision,String status,OriginalView originalView) implements Serializable{
        public Fact {
            check(ref!=null&&sourceVersion>=0&&registrationRevision>0&&status!=null&&originalView!=null);
            if(SIGNING.equals(ref.type())){
                check(originalView==OriginalView.SIGNING_CURRENT&&sourceVersion==registrationRevision
                     &&Set.of("PENDING_REVIEW","CORRECTION_REQUIRED","APPROVED","CANCELLED").contains(status));
            }else{
                check(originalView==OriginalView.TRANSFER_OWN_CURRENT||originalView==OriginalView.TRANSFER_REVIEW_CURRENT);
                if("NOT_SUBMITTED".equals(status))check(sourceVersion==0&&NO_SUBMISSION.equals(ref.submissionId()));
                else check(sourceVersion>0&&uuid(ref.submissionId())&&Set.of("SUBMITTED","RETURNED","CONFIRMED").contains(status));
            }
        }
        public String digest(){return hash("studio.trade.current.fact.v1",ref.type(),ref.id(),Long.toString(sourceVersion),Long.toString(registrationRevision),status,originalView.name());}
    }
    public record Reply(Fact fact,RagAuthEnvelope proof) implements Serializable{
        public Reply{check(fact!=null&&proof!=null);}
    }
    public static String responseDigest(Request request,Fact fact){
        check(request!=null&&fact!=null&&request.ref().equals(fact.ref())&&request.expectedVersion()==fact.sourceVersion());
        return hash("studio.trade.current.response.v1",LISTING,AGENT,request.digest(),fact.digest());
    }
    private static boolean uuid(String s){try{return s!=null&&UUID.fromString(s).toString().equals(s);}catch(IllegalArgumentException invalid){return false;}}
    private static String hash(String... parts){var b=new StringBuilder();for(String p:parts)b.append(p.length()).append(':').append(p);
        return AuthzCanonicalHash.bodyHash(b.toString().getBytes(StandardCharsets.UTF_8));}
    private static void check(boolean ok){if(!ok)throw new IllegalArgumentException("原交易只读引用无效");}
}
