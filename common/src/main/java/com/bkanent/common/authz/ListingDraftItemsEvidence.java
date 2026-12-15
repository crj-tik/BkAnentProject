package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 同案五类共截点中的明确签约或过户来源，只能证明脱敏来源，不能授权签收。 */
public final class ListingDraftItemsEvidence {
    private static final String READ="bkanent:marketing:handoff-listing-unsubmitted-drafts-selected:v1";
    private static final String PROOF="bkanent:listing:handoff-listing-unsubmitted-drafts-partial:v1";
    private static final String OPAQUE="bkanent:listing:handoff-listing-unsubmitted-draft-opaque:v1";
    public static final String KIND="LISTING_UNSUBMITTED_SIGNING_DRAFT";
    public static final String RETURNED_KIND="LISTING_RETURNED_SIGNING";
    private static final String RETURNED_READ="bkanent:marketing:handoff-listing-returned-signing-selected:v1";
    private static final String RETURNED_PROOF="bkanent:listing:handoff-listing-returned-signing-partial:v1";
    private static final String RETURNED_OPAQUE="bkanent:listing:handoff-listing-returned-signing-opaque:v1";
    public static final String RETURNED_TRANSFER_KIND="LISTING_RETURNED_TRANSFER";
    private static final String RETURNED_TRANSFER_READ="bkanent:marketing:handoff-listing-returned-transfer-selected:v1";
    private static final String RETURNED_TRANSFER_PROOF="bkanent:listing:handoff-listing-returned-transfer-partial:v1";
    private static final String RETURNED_TRANSFER_OPAQUE="bkanent:listing:handoff-listing-returned-transfer-opaque:v1";
    public static final String FORMAL_APPOINTMENT_KIND="LISTING_FUTURE_FORMAL_APPOINTMENT";
    private static final String APPOINTMENT_READ="bkanent:marketing:handoff-listing-future-formal-appointment-selected:v1";
    private static final String APPOINTMENT_PROOF="bkanent:listing:handoff-listing-future-formal-appointment-partial:v1";
    private static final String APPOINTMENT_OPAQUE="bkanent:listing:handoff-listing-future-formal-appointment-opaque:v1";
    private ListingDraftItemsEvidence() { }

    public record Item(String opaqueRef,String versionDigest) {
        public Item { AuthzContract.hash(opaqueRef); AuthzContract.hash(versionDigest); }
    }
    public record Request(String permitDigest,String cutDigest,UUID nonce,String kind,String keyId,String signature) {
        private String body() { return permitDigest+"\n"+cutDigest+"\n"+nonce+"\n"+kind+"\n"+keyId; }
    }
    public record Proof(String requestDigest,String kind,List<Item> items,String keyId,String signature) {
        public Proof { items=List.copyOf(items); }
        private String body() {
            var fields=new StringBuilder(requestDigest+"\n"+kind+"\n"+keyId+"\n"+items.size());
            items.forEach(item->fields.append('\n').append(item.opaqueRef()).append('\n').append(item.versionDigest()));
            return fields.toString();
        }
    }

    public static Request request(HandoffFinalizeCaseEvidence.ReadPermit permit,String cutDigest,String keyId,PrivateKey signer) {
        return issueRequest(permit,cutDigest,keyId,signer,KIND,READ);
    }

    public static Request returnedRequest(HandoffFinalizeCaseEvidence.ReadPermit permit,String cutDigest,String keyId,PrivateKey signer) {
        return issueRequest(permit,cutDigest,keyId,signer,RETURNED_KIND,RETURNED_READ);
    }

    public static Request returnedTransferRequest(HandoffFinalizeCaseEvidence.ReadPermit permit,String cutDigest,String keyId,PrivateKey signer) {
        return issueRequest(permit,cutDigest,keyId,signer,RETURNED_TRANSFER_KIND,RETURNED_TRANSFER_READ);
    }

    public static Request formalAppointmentRequest(HandoffFinalizeCaseEvidence.ReadPermit permit,String cutDigest,String keyId,PrivateKey signer) {
        return issueRequest(permit,cutDigest,keyId,signer,FORMAL_APPOINTMENT_KIND,APPOINTMENT_READ);
    }

    private static Request issueRequest(HandoffFinalizeCaseEvidence.ReadPermit permit,String cutDigest,String keyId,
            PrivateKey signer,String kind,String domain) {
        AuthzContract.hash(cutDigest);
        var body=new Request(permitDigest(permit),cutDigest,UUID.randomUUID(),kind,keyId,null);
        return new Request(body.permitDigest(),cutDigest,body.nonce(),kind,keyId,sign(domain,body.body(),signer));
    }

    public static void verifyRequest(HandoffFinalizeCaseEvidence.ReadPermit permit,Request request,String id,PublicKey key) {
        checkRequest(permit,request,id,key,KIND,READ);
    }

    public static void verifyReturnedRequest(HandoffFinalizeCaseEvidence.ReadPermit permit,Request request,String id,PublicKey key) {
        checkRequest(permit,request,id,key,RETURNED_KIND,RETURNED_READ);
    }

    public static void verifyReturnedTransferRequest(HandoffFinalizeCaseEvidence.ReadPermit permit,Request request,String id,PublicKey key) {
        checkRequest(permit,request,id,key,RETURNED_TRANSFER_KIND,RETURNED_TRANSFER_READ);
    }

    public static void verifyFormalAppointmentRequest(HandoffFinalizeCaseEvidence.ReadPermit permit,Request request,String id,PublicKey key) {
        checkRequest(permit,request,id,key,FORMAL_APPOINTMENT_KIND,APPOINTMENT_READ);
    }

    private static void checkRequest(HandoffFinalizeCaseEvidence.ReadPermit permit,Request request,String id,PublicKey key,
            String kind,String domain) {
        if (request==null || request.nonce()==null || !kind.equals(request.kind()) || id==null || !id.equals(request.keyId())
                || !permitDigest(permit).equals(request.permitDigest()) || !verify(domain,request.body(),request.signature(),key)) throw denied();
        AuthzContract.hash(request.cutDigest());
    }

    public static Proof proof(Request request,List<Item> items,String keyId,PrivateKey signer) {
        return issueProof(request,items,keyId,signer,KIND,PROOF);
    }

    public static Proof returnedProof(Request request,List<Item> items,String keyId,PrivateKey signer) {
        return issueProof(request,items,keyId,signer,RETURNED_KIND,RETURNED_PROOF);
    }

    public static Proof returnedTransferProof(Request request,List<Item> items,String keyId,PrivateKey signer) {
        return issueProof(request,items,keyId,signer,RETURNED_TRANSFER_KIND,RETURNED_TRANSFER_PROOF);
    }

    public static Proof formalAppointmentProof(Request request,List<Item> items,String keyId,PrivateKey signer) {
        return issueProof(request,items,keyId,signer,FORMAL_APPOINTMENT_KIND,APPOINTMENT_PROOF);
    }

    private static Proof issueProof(Request request,List<Item> items,String keyId,PrivateKey signer,String kind,String domain) {
        if (request==null || !kind.equals(request.kind())) throw denied();
        checkItems(items);
        var body=new Proof(digest(request.body()+"\n"+request.signature()),kind,items,keyId,null);
        return new Proof(body.requestDigest(),kind,items,keyId,sign(domain,body.body(),signer));
    }

    public static Proof verifyProof(HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.ListingFiveProof five,Request request,Proof proof,String authId,PublicKey auth,
            String marketingId,PublicKey marketing,String listingId,PublicKey listing,Instant now) {
        return checkProof(department,permit,five,request,proof,authId,auth,marketingId,marketing,listingId,listing,now,KIND,READ,PROOF);
    }

    public static Proof verifyReturnedProof(HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.ListingFiveProof five,Request request,Proof proof,String authId,PublicKey auth,
            String marketingId,PublicKey marketing,String listingId,PublicKey listing,Instant now) {
        return checkProof(department,permit,five,request,proof,authId,auth,marketingId,marketing,listingId,listing,now,
                RETURNED_KIND,RETURNED_READ,RETURNED_PROOF);
    }

    public static Proof verifyReturnedTransferProof(HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.ListingFiveProof five,Request request,Proof proof,String authId,PublicKey auth,
            String marketingId,PublicKey marketing,String listingId,PublicKey listing,Instant now) {
        return checkProof(department,permit,five,request,proof,authId,auth,marketingId,marketing,listingId,listing,now,
                RETURNED_TRANSFER_KIND,RETURNED_TRANSFER_READ,RETURNED_TRANSFER_PROOF);
    }

    public static Proof verifyFormalAppointmentProof(HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.ListingFiveProof five,Request request,Proof proof,String authId,PublicKey auth,
            String marketingId,PublicKey marketing,String listingId,PublicKey listing,Instant now) {
        return checkProof(department,permit,five,request,proof,authId,auth,marketingId,marketing,listingId,listing,now,
                FORMAL_APPOINTMENT_KIND,APPOINTMENT_READ,APPOINTMENT_PROOF);
    }

    private static Proof checkProof(HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.ListingFiveProof five,Request request,Proof proof,String authId,PublicKey auth,
            String marketingId,PublicKey marketing,String listingId,PublicKey listing,Instant now,String kind,String read,String evidence) {
        HandoffFinalizeCaseEvidence.verifyListingFiveProof(department,permit,five,authId,auth,listingId,listing,now);
        checkRequest(permit,request,marketingId,marketing,kind,read);
        if (proof==null || listing==null || auth.equals(listing) || marketing.equals(listing) || !kind.equals(proof.kind())
                || !five.sameSnapshotDigest().equals(request.cutDigest()) || !listingId.equals(proof.keyId())
                || !digest(request.body()+"\n"+request.signature()).equals(proof.requestDigest())) throw denied();
        checkItems(proof.items());
        if (!verify(evidence,proof.body(),proof.signature(),listing)) throw denied();
        return proof;
    }

    public static String opaque(HandoffFinalizeCaseEvidence.DepartmentProof department,String draft,String keyId,PrivateKey signer) {
        return opaqueFor(department,draft,keyId,signer,OPAQUE);
    }

    public static String returnedOpaque(HandoffFinalizeCaseEvidence.DepartmentProof department,String returnId,String keyId,PrivateKey signer) {
        return opaqueFor(department,returnId,keyId,signer,RETURNED_OPAQUE);
    }

    public static String returnedTransferOpaque(HandoffFinalizeCaseEvidence.DepartmentProof department,String returnId,String keyId,PrivateKey signer) {
        return opaqueFor(department,returnId,keyId,signer,RETURNED_TRANSFER_OPAQUE);
    }

    public static String formalAppointmentOpaque(HandoffFinalizeCaseEvidence.DepartmentProof department,String appointmentId,String keyId,PrivateKey signer) {
        return opaqueFor(department,appointmentId,keyId,signer,APPOINTMENT_OPAQUE);
    }

    private static String opaqueFor(HandoffFinalizeCaseEvidence.DepartmentProof department,String original,String keyId,
            PrivateKey signer,String purpose) {
        var c=department.scope();
        var stable=c.company()+":"+c.department()+":"+c.outgoing()+":"+c.receiver()+":"+c.assigner()+":"+c.assignment()
                +":"+c.assignmentVersion()+":"+c.dutyVersion()+":"+c.archiveVersion()+":"+c.cutDigest()+"\n"+original+"\n"+keyId;
        return digest(sign(purpose,stable,signer));
    }

    private static void checkItems(List<Item> items) {
        if (items==null || items.size()>64) throw denied();
        var previous="";
        for (var item:items) {
            if (item==null || previous.compareTo(item.opaqueRef())>=0) throw denied();
            previous=item.opaqueRef();
        }
    }

    private static String permitDigest(HandoffFinalizeCaseEvidence.ReadPermit permit) {
        if (permit==null || permit.signature()==null) throw denied();
        return digest(permit.signature());
    }
    private static String digest(String value) { return AuthzCanonicalHash.bodyHash(value.getBytes(StandardCharsets.US_ASCII)); }
    private static String sign(String purpose,String body,PrivateKey signer) {
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ServiceIdentityCrypto.sign(
                purpose,AuthzContract.ALGORITHM,body.getBytes(StandardCharsets.US_ASCII),signer));
    }
    private static boolean verify(String purpose,String body,String signature,PublicKey signer) {
        if (signer==null || signature==null) return false;
        try {
            return ServiceIdentityCrypto.verify(purpose,AuthzContract.ALGORITHM,body.getBytes(StandardCharsets.US_ASCII),
                    java.util.Base64.getUrlDecoder().decode(signature),signer);
        } catch (IllegalArgumentException malformed) { return false; }
    }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
}
