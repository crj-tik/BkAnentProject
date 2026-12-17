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
    public static final String PENDING_KIND="LISTING_PENDING_SIGNING";
    public static final String PENDING_TRANSFER_KIND="LISTING_PENDING_TRANSFER";
    private static final String TRANSFER_PENDING_READ="bkanent:marketing:handoff-listing-pending-transfer-selected:v1";
    private static final String TRANSFER_PENDING_PROOF="bkanent:listing:handoff-listing-pending-transfer-partial:v1";
    private static final String TRANSFER_PENDING_OPAQUE="bkanent:listing:handoff-listing-pending-transfer-opaque:v1";
    public static final String PENDING_TRANSFER_RECEIPT_SOURCE="LISTING_PENDING_TRANSFER_RECEIPT_SOURCE";
    private static final String TRANSFER_RECEIPT_READ="bkanent:marketing:handoff-listing-pending-transfer-receipt-selected:v1";
    private static final String TRANSFER_RECEIPT_PROOF="bkanent:listing:handoff-listing-pending-transfer-receipt-source:v1";
    private static final String FIVE_KIND="LISTING_FIVE_EXACT_WORK_ITEMS";
    private static final String FIVE_READ="bkanent:marketing:handoff-listing-five-exact-items-selected:v1";
    private static final String FIVE_PROOF="bkanent:listing:handoff-listing-five-exact-items-partial:v1";
    private static final List<String> FIVE_TYPES=List.of(PENDING_KIND,KIND,RETURNED_KIND,RETURNED_TRANSFER_KIND,FORMAL_APPOINTMENT_KIND);

    // 在同一真实读取中交换两个独立用途挑战和各自的脱敏签名；旧五类协议不变。
    public record PendingTransferChallenges(Request five,Request pending) { }
    public record PendingTransferBundle(HandoffFinalizeCaseEvidence.ListingFiveProof cut,FiveItemsProof five,Proof pending) { }

    public record Group(String kind,List<Item> items) {
        public Group { items=List.copyOf(items); }
    }
    public record FiveItemsProof(String requestDigest,List<Group> groups,String keyId,String signature) {
        public FiveItemsProof { groups=List.copyOf(groups); }
        private String body() {
            var fields=new StringBuilder(requestDigest+"\n"+keyId+"\n"+groups.size());
            for (var group:groups) {
                fields.append('\n').append(group.kind()).append('\n').append(group.items().size());
                group.items().forEach(item->fields.append('\n').append(item.opaqueRef()).append('\n').append(item.versionDigest()));
            }
            return fields.toString();
        }
    }

    public static Request fiveItemsRequest(HandoffFinalizeCaseEvidence.ReadPermit permit,String cut,String id,PrivateKey signer) {
        return issueRequest(permit,cut,id,signer,FIVE_KIND,FIVE_READ);
    }

    public static void verifyFiveItemsRequest(HandoffFinalizeCaseEvidence.ReadPermit permit,Request request,String id,PublicKey key) {
        checkRequest(permit,request,id,key,FIVE_KIND,FIVE_READ);
    }

    public static FiveItemsProof fiveItemsProof(Request request,List<Group> groups,String id,PrivateKey signer) {
        if (request==null || !FIVE_KIND.equals(request.kind())) throw denied();
        requireFiveTypes(groups);
        var body=new FiveItemsProof(digest(request.body()+"\n"+request.signature()),groups,id,null);
        return new FiveItemsProof(body.requestDigest(),groups,id,sign(FIVE_PROOF,body.body(),signer));
    }

    public static FiveItemsProof verifyFiveItemsProof(HandoffFinalizeCaseEvidence.DepartmentProof department,
            HandoffFinalizeCaseEvidence.ReadPermit permit,HandoffFinalizeCaseEvidence.ListingFiveProof five,Request request,
            FiveItemsProof proof,String authId,PublicKey auth,String marketingId,PublicKey marketing,
            String listingId,PublicKey listing,Instant now) {
        HandoffFinalizeCaseEvidence.verifyListingFiveProof(department,permit,five,authId,auth,listingId,listing,now);
        verifyFiveItemsRequest(permit,request,marketingId,marketing);
        if (proof==null || listing.equals(marketing) || !listingId.equals(proof.keyId())
                || !request.cutDigest().equals(five.sameSnapshotDigest())
                || !digest(request.body()+"\n"+request.signature()).equals(proof.requestDigest())) throw denied();
        requireFiveTypes(proof.groups());
        if (!verify(FIVE_PROOF,proof.body(),proof.signature(),listing)) throw denied();
        return proof;
    }

    private static void requireFiveTypes(List<Group> groups) {
        // 缺组不是空组；五组顺序和组内匿名引用都必须唯一且有界。
        if (groups==null || !FIVE_TYPES.equals(groups.stream().map(Group::kind).toList())) throw denied();
        var refs=new java.util.HashSet<String>();
        for (var group:groups) {
            checkItems(group.items());
            if (!group.items().stream().allMatch(item->refs.add(item.opaqueRef()))) throw denied();
        }
    }

    private ListingDraftItemsEvidence() { }

    public record Item(String opaqueRef,String versionDigest) implements java.io.Serializable {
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

    public static Request pendingTransferRequest(HandoffFinalizeCaseEvidence.ReadPermit permit,String cut,String id,PrivateKey signer) {
        return issueRequest(permit,cut,id,signer,PENDING_TRANSFER_KIND,TRANSFER_PENDING_READ);
    }

    public static void verifyPendingTransferRequest(HandoffFinalizeCaseEvidence.ReadPermit permit,Request request,String id,PublicKey key) {
        checkRequest(permit,request,id,key,PENDING_TRANSFER_KIND,TRANSFER_PENDING_READ);
    }

    public static Proof pendingTransferProof(Request request,List<Item> items,String id,PrivateKey signer) {
        return issueProof(request,items,id,signer,PENDING_TRANSFER_KIND,TRANSFER_PENDING_PROOF);
    }

    public static Proof verifyPendingTransferProof(HandoffFinalizeCaseEvidence.DepartmentProof department,
            HandoffFinalizeCaseEvidence.ReadPermit permit,HandoffFinalizeCaseEvidence.ListingFiveProof five,
            Request request,Proof proof,String authId,PublicKey auth,String marketingId,PublicKey marketing,
            String listingId,PublicKey listing,Instant now) {
        return checkProof(department,permit,five,request,proof,authId,auth,marketingId,marketing,listingId,listing,now,
                PENDING_TRANSFER_KIND,TRANSFER_PENDING_READ,TRANSFER_PENDING_PROOF);
    }

    public static String pendingTransferOpaque(HandoffFinalizeCaseEvidence.DepartmentProof department,String material,String id,PrivateKey signer) {
        return opaqueFor(department,material,id,signer,TRANSFER_PENDING_OPAQUE);
    }

    public static Request pendingTransferReceiptRequest(HandoffFinalizeCaseEvidence.ReadPermit permit,String cut,UUID attempt,
            String id,PrivateKey signer) {
        AuthzContract.hash(cut);
        if (attempt==null) throw denied();
        var body=new Request(permitDigest(permit),cut,attempt,PENDING_TRANSFER_RECEIPT_SOURCE,id,null);
        return new Request(body.permitDigest(),cut,attempt,body.kind(),id,sign(TRANSFER_RECEIPT_READ,body.body(),signer));
    }

    public static void verifyPendingTransferReceiptRequest(HandoffFinalizeCaseEvidence.ReadPermit permit,Request request,
            String id,PublicKey key) {
        checkRequest(permit,request,id,key,PENDING_TRANSFER_RECEIPT_SOURCE,TRANSFER_RECEIPT_READ);
    }

    public static Proof pendingTransferReceiptProof(Request request,List<Item> items,String id,PrivateKey signer) {
        return issueProof(request,items,id,signer,PENDING_TRANSFER_RECEIPT_SOURCE,TRANSFER_RECEIPT_PROOF);
    }

    public static Proof verifyPendingTransferReceiptProof(HandoffFinalizeCaseEvidence.DepartmentProof department,
            HandoffFinalizeCaseEvidence.ReadPermit permit,HandoffFinalizeCaseEvidence.ListingFiveProof five,
            Request request,Proof proof,String authId,PublicKey auth,String marketingId,PublicKey marketing,
            String listingId,PublicKey listing,Instant now) {
        return checkProof(department,permit,five,request,proof,authId,auth,marketingId,marketing,listingId,listing,now,
                PENDING_TRANSFER_RECEIPT_SOURCE,TRANSFER_RECEIPT_READ,TRANSFER_RECEIPT_PROOF);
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
