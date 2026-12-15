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
    private static final String READ = "bkanent:auth:handoff-listing-departed-read-only:v1";
    private static final String MARKETING_LIVE = "bkanent:marketing:handoff-listing-departed-cut-current:v1";
    private static final String AUTH_LIVE = "bkanent:auth:handoff-listing-departed-grant-current:v1";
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

    public record FrozenStore(long organization,long business,long mappingRevision,long originMembership,String businessDate) {
        public FrozenStore {
            AuthzContract.require(organization>0 && business>0 && mappingRevision>0 && originMembership>0
                    && businessDate!=null && businessDate.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"));
        }

        private String wire() {
            return organization+":"+business+":"+mappingRevision+":"+originMembership+":"+businessDate;
        }

        public boolean matches(Store actual) {
            return actual!=null && organization==actual.organization() && business==actual.business()
                    && mappingRevision==actual.mappingRevision() && originMembership==actual.originMembership()
                    && businessDate.equals(actual.businessDate());
        }
    }

    /** 限 Listing 门店摘要读取，不能用于批准、查询正文或替代最终业务票。 */
    public record ReadPermit(String departmentHash,FrozenStore store,UUID grantId,long grantVersion,long permissionRevision,
                             UUID nonce,long issuedAt,long expiresAt,String keyId,String signature) {
        private String body() {
            return departmentHash+"\\n"+store.wire()+"\\n"+grantId+"\\n"+grantVersion+"\\n"+permissionRevision+"\\n"
                    +nonce+"\\n"+issuedAt+"\\n"+expiresAt+"\\n"+keyId;
        }
    }

    public record LiveCheck(String permitHash,UUID challenge,long checkedAt,String keyId,String signature) {
        private String body() { return permitHash+"\\n"+challenge+"\\n"+checkedAt+"\\n"+keyId; }
    }

    public static ReadPermit issueReadPermit(DepartmentProof department,FrozenStore store,UUID grantId,long grantVersion,
            long permissionRevision,long at,long until,String keyId,PrivateKey key) {
        var body=new ReadPermit(departmentDigest(department),store,grantId,grantVersion,permissionRevision,
                UUID.randomUUID(),at,until,keyId,null);
        return new ReadPermit(body.departmentHash(),store,grantId,grantVersion,permissionRevision,body.nonce(),at,until,keyId,
                sign(READ,body.body(),key));
    }

    public static void verifyReadPermit(DepartmentProof department,ReadPermit permit,String keyId,PublicKey key,Instant clock) {
        if (permit==null || permit.store()==null || permit.nonce()==null || permit.grantId()==null || permit.grantVersion()<1
                || permit.permissionRevision()<1 || keyId==null || !keyId.equals(permit.keyId())
                || !departmentDigest(department).equals(permit.departmentHash())
                || !verify(READ,permit.body(),permit.signature(),key)) throw denied();
        long now=clock.getEpochSecond();
        if (now<permit.issuedAt() || now>=permit.expiresAt() || permit.expiresAt()>department.scope().expiresAt()
                || permit.expiresAt()-permit.issuedAt()>5) throw new AuthzException(AuthzErrorCode.EXPIRED);
    }

    public static LiveCheck attestMarketingCurrent(ReadPermit permit,UUID challenge,Instant at,String kid,PrivateKey key) {
        return live(permit,challenge,at,kid,key,MARKETING_LIVE);
    }

    public static LiveCheck attestAuthCurrent(ReadPermit permit,UUID challenge,Instant at,String kid,PrivateKey key) {
        return live(permit,challenge,at,kid,key,AUTH_LIVE);
    }

    public static void verifyLiveMarketing(ReadPermit permit,UUID challenge,LiveCheck check,Instant now,String kid,PublicKey key) {
        verifyLive(permit,challenge,check,now,kid,key,MARKETING_LIVE);
    }

    public static void verifyLiveAuth(ReadPermit permit,UUID challenge,LiveCheck check,Instant now,String kid,PublicKey key) {
        verifyLive(permit,challenge,check,now,kid,key,AUTH_LIVE);
    }

    private static LiveCheck live(ReadPermit permit,UUID challenge,Instant at,String kid,PrivateKey key,String domain) {
        AuthzContract.require(permit!=null && challenge!=null && permit.signature()!=null);
        var unsigned=new LiveCheck(permitHash(permit),challenge,at.getEpochSecond(),kid,null);
        return new LiveCheck(unsigned.permitHash(),challenge,unsigned.checkedAt(),kid,sign(domain,unsigned.body(),key));
    }

    private static void verifyLive(ReadPermit permit,UUID challenge,LiveCheck check,Instant now,String kid,PublicKey key,String domain) {
        if (check==null || challenge==null || !challenge.equals(check.challenge()) || !permitHash(permit).equals(check.permitHash())
                || !kid.equals(check.keyId()) || !verify(domain,check.body(),check.signature(),key)) throw denied();
        long sec=now.getEpochSecond();
        if (check.checkedAt()<permit.issuedAt() || check.checkedAt()>sec || sec-check.checkedAt()>2 || sec>=permit.expiresAt()) {
            throw new AuthzException(AuthzErrorCode.EXPIRED);
        }
    }

    private static String permitHash(ReadPermit permit) {
        return AuthzCanonicalHash.bodyHash((permit.body()+"\\n"+permit.signature()).getBytes(StandardCharsets.US_ASCII));
    }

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
