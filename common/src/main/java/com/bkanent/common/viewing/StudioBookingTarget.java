package com.bkanent.common.viewing;
import com.bkanent.common.authz.*;
import com.bkanent.common.authz.StudioScopedAction.*;
import com.bkanent.common.rag.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

/** 预约只绑定本次选定的问询或临客、房源原版本及明确时刻。 */
public record StudioBookingTarget(StudioViewingAppointment.Source source,long listingId,long listingVersion,String subject,long plannedMs) implements java.io.Serializable {
    public static final String TYPE="VIEWING_BOOKING_TARGET", GOAL="VIEWING_BOOKING_CREATE";
    public StudioBookingTarget {
        if(source==null||listingId<=0||listingVersion<0||plannedMs<=0||plannedMs>253402300799000L||subject==null)throw invalid();
        if(source==StudioViewingAppointment.Source.FORMAL){if(!subject.matches("[1-9][0-9]{0,18}")||Long.parseLong(subject)<=0)throw invalid();}
        else if(!subject.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")||!UUID.fromString(subject).toString().equals(subject))throw invalid();
    }
    public String id(){return source.name()+":"+listingId+":"+subject+":"+plannedMs;}
    public static StudioBookingTarget parse(String id,Long version){
        if(id==null||id.length()>125||version==null)throw invalid();
        try{var p=id.split(":",-1);if(p.length!=4)throw invalid();
            var t=new StudioBookingTarget(StudioViewingAppointment.Source.valueOf(p[0]),Long.parseLong(p[1]),version,p[2],Long.parseLong(p[3]));
            if(!t.id().equals(id))throw invalid();return t;
        }catch(RuntimeException e){throw invalid();}
    }
    public boolean formal(){return source==StudioViewingAppointment.Source.FORMAL;}
    public Instant plannedAt(){return Instant.ofEpochMilli(plannedMs);}
    public Action action(){return formal()?Action.VIEWING_FORMAL_BOOK:Action.VIEWING_TEMPORARY_BOOK;}
    public String payloadHash(){return hash("studio.viewing.book.target.v1",id(),Long.toString(listingVersion));}
    public void require(Command c){if(c==null||action()!=c.action()||!id().equals(c.targetId())||listingVersion!=c.version()||!payloadHash().equals(c.payloadHash()))throw invalid();}
    public String businessKey(Command c){require(c);return "v3-book:"+hash("studio.viewing.book.key.v1",c.workId(),c.runId());}
    public String sourcePermission(){return formal()?ListingViewingAppointmentRequest.CUSTOMER_OPERATION:ListingTemporaryAppointmentRequest.CUSTOMER_OPERATION;}
    public String receiptId(String appointment){return new StudioViewingAppointment.Ref(source,listingId,appointment).id();}
    public String askHash(Command c,String id){require(c);return hash("studio.viewing.book.customer.v1",c.digest(),id);}
    public String replyHash(Command c,String id,String proofHash,long buyer){return hash("studio.viewing.book.source.v1",askHash(c,id),proofHash,Long.toString(buyer));}
    public String commandHash(String key){if(key==null||!key.matches("[A-Za-z0-9._:-]{1,96}"))throw invalid();return AuthzCanonicalHash.bodyHash(((formal()?"listing-viewing-appointment:v1":"temporary-appointment:v1")+"\n"+listingId+"\n"+listingVersion+"\n"+subject+"\n"+plannedMs).getBytes(StandardCharsets.UTF_8));}
    public static String hash(String...data){var b=new StringBuilder();for(String s:data)b.append(s.length()).append(':').append(s);return AuthzCanonicalHash.bodyHash(b.toString().getBytes(StandardCharsets.UTF_8));}
    public static final String AGENT="agent-service",LISTING="listing-master-service",CUSTOMER="customer-service";
    public static RagAuthEnvelope sign(String kid,byte[] key,String to,String from,RagOperation op,String id,String hash,String actor,long until){
        var now=Instant.now().getEpochSecond();if(key==null||key.length<32||until<=now)throw denied();
        return RagRequestSigner.sign(new RagAuthEnvelope(1,kid,to,from,op,id,hash,RagActorMode.USER,actor,now,until,null,null),key);
    }
    public static void verify(RagAuthEnvelope p,byte[] key,String to,String from,RagOperation op,String id,String digest,String actor,long since,long until){
        if(p==null||key==null||key.length<32||p.actorMode()!=RagActorMode.USER||!actor.equals(p.actorId())||!from.equals(p.callerService())||
                p.issuedAtEpochSecond()<since||p.expiresAtEpochSecond()>until)throw denied();
        RagRequestSigner.verify(p,digest,to,op,id,null,new RagSigningKey(p.keyId(),from,null,java.util.Set.of(op),key),Instant.now());
    }
    public static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("预约对象、版本或预约时间无效");}
}
