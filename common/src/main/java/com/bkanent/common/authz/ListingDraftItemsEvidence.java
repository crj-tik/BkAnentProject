package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 同案五类共截点中的未提交签约草稿，只能证明脱敏来源，不能授权签收。 */
public final class ListingDraftItemsEvidence {
    private static final String READ="bkanent:marketing:handoff-listing-unsubmitted-drafts-selected:v1";
    private static final String PROOF="bkanent:listing:handoff-listing-unsubmitted-drafts-partial:v1";
    private static final String OPAQUE="bkanent:listing:handoff-listing-unsubmitted-draft-opaque:v1";
    public static final String KIND="LISTING_UNSUBMITTED_SIGNING_DRAFT";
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
        AuthzContract.hash(cutDigest);
        var body=new Request(permitDigest(permit),cutDigest,UUID.randomUUID(),KIND,keyId,null);
        return new Request(body.permitDigest(),cutDigest,body.nonce(),KIND,keyId,sign(READ,body.body(),signer));
    }

    public static void verifyRequest(HandoffFinalizeCaseEvidence.ReadPermit permit,Request request,String id,PublicKey key) {
        if (request==null || request.nonce()==null || !KIND.equals(request.kind()) || id==null || !id.equals(request.keyId())
                || !permitDigest(permit).equals(request.permitDigest()) || !verify(READ,request.body(),request.signature(),key)) throw denied();
        AuthzContract.hash(request.cutDigest());
    }

    public static Proof proof(Request request,List<Item> items,String keyId,PrivateKey signer) {
        checkItems(items);
        var body=new Proof(digest(request.body()+"\n"+request.signature()),KIND,items,keyId,null);
        return new Proof(body.requestDigest(),KIND,items,keyId,sign(PROOF,body.body(),signer));
    }

    public static Proof verifyProof(HandoffFinalizeCaseEvidence.DepartmentProof department,HandoffFinalizeCaseEvidence.ReadPermit permit,
            HandoffFinalizeCaseEvidence.ListingFiveProof five,Request request,Proof proof,String authId,PublicKey auth,
            String marketingId,PublicKey marketing,String listingId,PublicKey listing,Instant now) {
        HandoffFinalizeCaseEvidence.verifyListingFiveProof(department,permit,five,authId,auth,listingId,listing,now);
        verifyRequest(permit,request,marketingId,marketing);
        if (proof==null || listing==null || auth.equals(listing) || marketing.equals(listing) || !KIND.equals(proof.kind())
                || !five.sameSnapshotDigest().equals(request.cutDigest()) || !listingId.equals(proof.keyId())
                || !digest(request.body()+"\n"+request.signature()).equals(proof.requestDigest())
                || !verify(PROOF,proof.body(),proof.signature(),listing)) throw denied();
        checkItems(proof.items());
        return proof;
    }

    public static String opaque(HandoffFinalizeCaseEvidence.DepartmentProof department,String draft,String keyId,PrivateKey signer) {
        var c=department.scope();
        var stable=c.company()+":"+c.department()+":"+c.outgoing()+":"+c.receiver()+":"+c.assigner()+":"+c.assignment()
                +":"+c.assignmentVersion()+":"+c.dutyVersion()+":"+c.archiveVersion()+":"+c.cutDigest()+"\n"+draft+"\n"+keyId;
        return digest(sign(OPAQUE,stable,signer));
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
