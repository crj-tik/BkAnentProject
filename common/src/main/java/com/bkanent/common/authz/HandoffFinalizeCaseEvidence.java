package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

/** 两个不同来源的短期验明信封；只证明范围，不证明全集、接任或办结。 */
public final class HandoffFinalizeCaseEvidence {
    private static final String DEPARTMENT = "bkanent:marketing:handoff-finalize-department-cut:v1";
    private static final String WORK_STORE = "bkanent:listing:handoff-finalize-work-store-cut:v1";
    private HandoffFinalizeCaseEvidence() { }

    public record Case(long company, long department, long outgoing, long receiver, long reviewer, long assigner,
                       UUID assignment, long assignmentVersion, long dutyVersion, long archiveVersion,
                       String cutDigest, UUID nonce, long issuedAt, long expiresAt) {
        public Case {
            AuthzContract.require(company>0 && department>0 && outgoing>0 && receiver>0 && reviewer>0 && assigner>0
                    && outgoing!=receiver && reviewer!=outgoing && reviewer!=receiver && reviewer!=assigner
                    && assigner!=outgoing && assigner!=receiver && assignment!=null && nonce!=null
                    && assignmentVersion>0 && dutyVersion>0 && archiveVersion>0);
            AuthzContract.hash(cutDigest);
            AuthzContract.period(issuedAt,expiresAt,15);
        }

        private String canonical() {
            return company + ":" + department + ":" + outgoing + ":" + receiver + ":" + reviewer + ":" + assigner + ":"
                    + assignment + ":" + assignmentVersion + ":" + dutyVersion + ":" + archiveVersion + ":" + cutDigest + ":"
                    + nonce + ":" + issuedAt + ":" + expiresAt;
        }
    }

    public record DepartmentProof(Case scope, String keyId, String signature) { }

    public record Store(long organization, long business, long mappingRevision, long originMembership, String businessDate,
                        String threeKindsDigest) {
        public Store {
            AuthzContract.require(organization>0 && business>0 && mappingRevision>0 && originMembership>0
                    && businessDate!=null && businessDate.matches("\\d{4}-\\d{2}-\\d{2}"));
            AuthzContract.hash(threeKindsDigest);
        }

        private String canonical() {
            return organization + ":" + business + ":" + mappingRevision + ":" + originMembership + ":" + businessDate + ":"
                    + threeKindsDigest;
        }
    }

    public record ListingProof(String departmentDigest, Store store, String keyId, String signature) { }

    public static DepartmentProof issueDepartment(Case scope, String keyId, PrivateKey key) {
        return new DepartmentProof(scope,keyId,sign(DEPARTMENT,scope.canonical()+"\n"+keyId,key));
    }

    public static Case verifyDepartment(DepartmentProof proof, String keyId, PublicKey key, Instant now) {
        if (proof==null || proof.scope()==null || keyId==null || !keyId.equals(proof.keyId())) throw denied();
        var scope=proof.scope();
        if (!verify(DEPARTMENT,scope.canonical()+"\n"+keyId,proof.signature(),key)) throw denied();
        if (now.getEpochSecond()<scope.issuedAt() || now.getEpochSecond()>=scope.expiresAt()) throw new AuthzException(AuthzErrorCode.EXPIRED);
        return scope;
    }

    public static ListingProof issueListing(DepartmentProof department, Store store, String keyId, PrivateKey key) {
        String hash=departmentDigest(department);
        return new ListingProof(hash,store,keyId,sign(WORK_STORE,hash+"\n"+store.canonical()+"\n"+keyId,key));
    }

    public static Store verifyListing(DepartmentProof department, ListingProof listing, String keyId, PublicKey key) {
        String hash=departmentDigest(department);
        if (listing==null || listing.store()==null || keyId==null || !keyId.equals(listing.keyId())
                || !hash.equals(listing.departmentDigest()) || !verify(WORK_STORE,
                hash+"\n"+listing.store().canonical()+"\n"+keyId,listing.signature(),key)) throw denied();
        return listing.store();
    }

    private static String departmentDigest(DepartmentProof scope) {
        if (scope==null || scope.scope()==null || scope.keyId()==null || scope.signature()==null) throw denied();
        return AuthzCanonicalHash.bodyHash((scope.scope().canonical()+"\n"+scope.keyId()+"\n"+scope.signature()).getBytes(StandardCharsets.US_ASCII));
    }

    private static String sign(String domain,String body,PrivateKey key) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(ServiceIdentityCrypto.sign(
                domain,AuthzContract.ALGORITHM,body.getBytes(StandardCharsets.US_ASCII),key));
    }

    private static boolean verify(String domain,String body,String signature,PublicKey key) {
        if (signature==null || key==null) return false;
        try {
            return ServiceIdentityCrypto.verify(domain,AuthzContract.ALGORITHM,body.getBytes(StandardCharsets.US_ASCII),
                    Base64.getUrlDecoder().decode(signature),key);
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
}
