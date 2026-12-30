package com.bkanent.common.viewing;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.rag.RagAuthEnvelope;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** 仅查询本人明确选中预约及原手工取消的精确回执；不签发取消、实看或评分权限。 */
public final class StudioViewingAppointment {
    public static final String AGENT="agent-service",LISTING="listing-master-service";
    public static final String READ="listing.viewing.appointment.read.own",CANCEL="listing.viewing.appointment.cancel.own";
    private StudioViewingAppointment(){}
    public enum Source { FORMAL,TEMPORARY }
    public record Ref(Source source,long listingId,String appointmentId) implements Serializable {
        public Ref { require(source!=null&&listingId>0&&uuid(appointmentId)); }
        public String id(){return source.name()+":"+listingId+":"+appointmentId;}
        public String path(){return "/listings/"+listingId+"/"+(source==Source.FORMAL?"viewing-appointments":"temporary-viewing-appointments")+"/"+appointmentId;}
        public static Ref parse(String id){
            try{
                var parts=id.split(":",-1);if(parts.length!=3)throw new IllegalArgumentException();
                var ref=new Ref(Source.valueOf(parts[0]),Long.parseLong(parts[1]),parts[2]);require(ref.id().equals(id));return ref;
            }catch(RuntimeException invalid){throw new IllegalArgumentException("预约引用无效");}
        }
    }
    public record Request(String requestId,Ref ref,Long bookedListingVersion,String cancellationRequestId,String authHash) implements Serializable {
        public Request {require(id(requestId)&&ref!=null&&(bookedListingVersion==null||bookedListingVersion>=0)
                &&(cancellationRequestId==null||cancellationRequestId.matches("v3-viewing-[a-f0-9]{64}"))&&hashValue(authHash));}
        public String digest(){return hash("studio.appointment.read.v1",requestId,ref.id(),text(bookedListingVersion),text(cancellationRequestId),authHash);}
    }
    // bookedListingVersion 是预约登记时房源版本，不是预约自己的可更新版本。
    public record Fact(Ref ref,long bookedListingVersion,String status,long plannedAtMs,long createdAtMs,Long cancelledAtMs,
                       String cancellationId) implements Serializable {
        public Fact {
            require(ref!=null&&bookedListingVersion>=0&&("SCHEDULED".equals(status)||"CANCELLED".equals(status))
                    &&plannedAtMs>0&&createdAtMs>0&&(cancelledAtMs==null||cancelledAtMs>0)
                    &&(!"SCHEDULED".equals(status)||cancelledAtMs==null&&cancellationId==null)
                    &&(cancellationId==null||uuid(cancellationId)&&cancelledAtMs!=null&&"CANCELLED".equals(status)));
        }
        public String digest(){return hash("studio.appointment.fact.v1",ref.id(),Long.toString(bookedListingVersion),status,
                Long.toString(plannedAtMs),Long.toString(createdAtMs),text(cancelledAtMs),text(cancellationId));}
    }
    public record Reply(Fact fact,RagAuthEnvelope proof) implements Serializable {public Reply{require(fact!=null&&proof!=null);}}
    public static String responseDigest(Request request,Fact fact){
        require(request.ref.equals(fact.ref)&& (request.bookedListingVersion==null||request.bookedListingVersion==fact.bookedListingVersion)
                &&(request.cancellationRequestId!=null||fact.cancellationId==null));
        return hash("studio.appointment.response.v1",request.digest(),fact.digest());
    }
    private static boolean uuid(String v){return v!=null&&v.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")&&UUID.fromString(v).toString().equals(v);}
    private static boolean id(String v){return v!=null&&v.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");}
    private static boolean hashValue(String v){return v!=null&&v.matches("[a-f0-9]{64}");}
    private static String text(Object v){return v==null?"-":v.toString();}
    private static void require(boolean ok){if(!ok)throw new IllegalArgumentException("预约证明无效");}
    private static String hash(String... values){var b=new StringBuilder();for(String v:values)b.append(v.length()).append(':').append(v);return AuthzCanonicalHash.bodyHash(b.toString().getBytes(StandardCharsets.UTF_8));}
}
