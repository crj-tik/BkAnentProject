package com.bkanent.common.viewing;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.rag.RagAuthEnvelope;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** 原本人实际登记与反馈分别定向只读；绝不从预约时间、模型文本或另一请求推断已发生/已确认。 */
public final class StudioViewingHuman {
    public static final String AGENT="agent-service",CUSTOMER="customer-service";
    public static final String READ="customer.viewing.read.own",WRITE="customer.viewing.write.own",
        FEEDBACK="customer.viewing.feedback.confirm.own",FEEDBACK_TEMP="customer.viewing.feedback.confirm.temporary.own",
        TEMP_READ="customer.temporary-buyer.read.own";
    public enum Mode { ACTUAL,FEEDBACK }
    public enum Source { FORMAL,TEMPORARY }
    private StudioViewingHuman(){}
    public record Ref(Mode mode,Source source,String buyer,String target,long listingId) implements Serializable {
        public Ref {
            require(mode!=null&&source!=null&&(source==Source.FORMAL?positive(buyer):uuid(buyer)));
            require(mode==Mode.FEEDBACK?uuid(target)&&listingId>0:positive(target)&&(source==Source.FORMAL?listingId==0:listingId==Long.parseLong(target)));
        }
        public String id(){return source.name()+":"+buyer+":"+target+(mode==Mode.FEEDBACK?":"+listingId:"");}
        public String base(){return "/customers/"+(source==Source.TEMPORARY?"temporary-buyers/":"")+buyer+"/actual-viewings";}
        public String path(){return mode==Mode.ACTUAL?base():base()+"/"+target+"/items/"+listingId+"/feedback/v1";}
        public static Ref parse(Mode mode,String text){
            try{var p=text.split(":",-1);require(p.length==(mode==Mode.FEEDBACK?4:3));Source source=Source.valueOf(p[0]);
                long listing=mode==Mode.FEEDBACK?Long.parseLong(p[3]):source==Source.TEMPORARY?Long.parseLong(p[2]):0;
                var r=new Ref(mode,source,p[1],p[2],listing);require(r.id().equals(text));return r;
            }catch(RuntimeException bad){throw new IllegalArgumentException("实看来源引用无效");}
        }
    }
    public record Request(String requestId,Ref ref,Long expectedVersion,Long frozenListingId,String frozenSourceVersion,String actionRequestId,String authHash) implements Serializable {
        public Request {
            require(id(requestId)&&ref!=null&&hashValue(authHash)&&(frozenListingId==null||frozenListingId>0)
                &&(frozenSourceVersion==null||version(frozenSourceVersion))&&(actionRequestId==null||
                    actionRequestId.matches((ref.mode==Mode.ACTUAL?"v3-actual-":"v3-feedback-")+"[a-f0-9]{64}")));
            require(ref.mode==Mode.ACTUAL&&ref.source==Source.FORMAL?expectedVersion==null:expectedVersion!=null&&expectedVersion>=0&&expectedVersion<Long.MAX_VALUE);
            require((frozenListingId==null)==(frozenSourceVersion==null)&& (actionRequestId==null||frozenListingId!=null));
        }
        public String digest(){return hash("studio.viewing.human.read.v1",requestId,ref.mode.name(),ref.id(),text(expectedVersion),text(frozenListingId),text(frozenSourceVersion),text(actionRequestId),authHash);}
    }
    public record Fact(Ref ref,long listingId,String sourceVersion,boolean sourceVerified,boolean canSubmit,Long occurredAtMs,
                       String receiptId,Long receiptVersion) implements Serializable {
        public Fact {
            require(ref!=null&&listingId>0&&version(sourceVersion)&&(occurredAtMs==null||occurredAtMs>0)
                &&(receiptId==null||uuid(receiptId)&&sourceVerified&&occurredAtMs!=null)
                &&(receiptVersion==null||receiptVersion>0&&ref.mode==Mode.FEEDBACK&&receiptId!=null)
                &&(ref.mode!=Mode.FEEDBACK||occurredAtMs!=null&&sourceVerified&&(receiptId==null)==(receiptVersion==null))
                &&(ref.mode!=Mode.ACTUAL||receiptVersion==null&&(receiptId==null)==(occurredAtMs==null))
                &&(sourceVerified||ref.mode==Mode.ACTUAL&&ref.source==Source.TEMPORARY&&receiptId==null)
                &&(receiptId==null||!canSubmit));
        }
        public String digest(){return hash("studio.viewing.human.fact.v1",ref.mode.name(),ref.id(),Long.toString(listingId),sourceVersion,
            Boolean.toString(sourceVerified),Boolean.toString(canSubmit),text(occurredAtMs),text(receiptId),text(receiptVersion));}
    }
    public record Reply(Fact fact,RagAuthEnvelope proof) implements Serializable {public Reply{require(fact!=null&&proof!=null);}}
    public static String responseDigest(Request q,Fact f){
        require(q.ref.equals(f.ref)&&(q.frozenListingId==null||q.frozenListingId==f.listingId)
            &&(q.frozenSourceVersion==null||q.frozenSourceVersion.equals(f.sourceVersion))&&(q.actionRequestId!=null||f.receiptId==null)
            &&(q.ref.mode!=Mode.ACTUAL||q.ref.source!=Source.TEMPORARY||f.sourceVersion.equals(q.expectedVersion.toString()))
            &&(q.ref.mode!=Mode.FEEDBACK||f.sourceVersion.equals(q.expectedVersion.toString())
                &&(f.receiptVersion==null||f.receiptVersion==q.expectedVersion+1)));
        return hash("studio.viewing.human.response.v1",q.digest(),f.digest());
    }
    private static boolean positive(String x){try{return x!=null&&x.matches("[1-9][0-9]{0,18}")&&Long.parseLong(x)>0;}catch(NumberFormatException bad){return false;}}
    private static boolean uuid(String x){return x!=null&&x.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")&&UUID.fromString(x).toString().equals(x);}
    private static boolean id(String x){return x!=null&&x.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");}
    private static boolean hashValue(String x){return x!=null&&x.matches("[a-f0-9]{64}");}
    private static boolean version(String x){return x!=null&&!x.isBlank()&&x.length()<=128&&!x.codePoints().anyMatch(Character::isISOControl);}
    private static void require(boolean value){if(!value)throw new IllegalArgumentException("实看原事实证明无效");}
    private static String text(Object value){return value==null?"-":value.toString();}
    private static String hash(String... parts){var b=new StringBuilder();for(var p:parts)b.append(p.length()).append(':').append(p);return AuthzCanonicalHash.bodyHash(b.toString().getBytes(StandardCharsets.UTF_8));}
}
