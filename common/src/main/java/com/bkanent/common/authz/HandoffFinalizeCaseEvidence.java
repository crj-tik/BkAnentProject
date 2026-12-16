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
    private static final String LISTING_ADDITIONAL_READ = "bkanent:auth:handoff-listing-additional-read-only:v1";
    private static final String LISTING_ADDITIONAL_MARKETING_LIVE = "bkanent:marketing:handoff-listing-additional-cut-current:v1";
    private static final String LISTING_ADDITIONAL_AUTH_LIVE = "bkanent:auth:handoff-listing-additional-grant-current:v1";
    private static final String LISTING_ADDITIONAL_PROOF = "bkanent:listing:handoff-pending-signing-and-formal-appointment-partial:v1";
    private static final String LISTING_FIVE_READ = "bkanent:auth:handoff-listing-five-same-cut-read-only:v1";
    private static final String LISTING_FIVE_MARKETING_LIVE = "bkanent:marketing:handoff-listing-five-same-cut-current:v1";
    private static final String LISTING_FIVE_AUTH_LIVE = "bkanent:auth:handoff-listing-five-same-cut-grant-current:v1";
    private static final String LISTING_FIVE_PROOF = "bkanent:listing:handoff-five-kinds-one-native-cut-partial:v1";
    private static final String CUSTOMER_READ = "bkanent:auth:handoff-customer-inquiry-read-only:v1";
    private static final String CUSTOMER_MOVED_READ = "bkanent:auth:handoff-moved-customer-asset-read-only:v1";
    private static final String CUSTOMER_MOVED_MARKETING_LIVE = "bkanent:marketing:handoff-moved-customer-asset-cut-current:v1";
    private static final String CUSTOMER_MOVED_AUTH_LIVE = "bkanent:auth:handoff-moved-customer-asset-grant-current:v1";
    private static final String CUSTOMER_MARKETING_LIVE = "bkanent:marketing:handoff-customer-inquiry-cut-current:v1";
    private static final String CUSTOMER_AUTH_LIVE = "bkanent:auth:handoff-customer-inquiry-grant-current:v1";
    private static final String CUSTOMER_INQUIRIES = "bkanent:customer:handoff-open-inquiries-partial:v1";
    private static final String CUSTOMER_ITEM_READ="bkanent:marketing:handoff-customer-inquiry-selected-read:v1";
    private static final String CUSTOMER_ITEM_PROOF="bkanent:customer:handoff-customer-inquiry-selected-partial:v1";
    private static final String CUSTOMER_OPAQUE_ITEM="bkanent:customer:handoff-opaque-inquiry-item:v1";
    private static final String LISTING_PENDING_ITEM_READ="bkanent:marketing:handoff-pending-signing-exact-item-read:v1";
    private static final String LISTING_PENDING_ITEM_PROOF="bkanent:listing:handoff-pending-signing-exact-item-partial:v1";
    private static final String LISTING_PENDING_OPAQUE_ITEM="bkanent:listing:handoff-pending-signing-opaque-item:v1";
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
        return issueReadPermit(department,store,grantId,grantVersion,permissionRevision,at,until,keyId,key,READ);
    }

    public static ReadPermit issueCustomerReadPermit(DepartmentProof department,FrozenStore store,UUID grantId,long grantVersion,
            long permissionRevision,long at,long until,String keyId,PrivateKey key) {
        return issueReadPermit(department,store,grantId,grantVersion,permissionRevision,at,until,keyId,key,CUSTOMER_READ);
    }

    private static ReadPermit issueReadPermit(DepartmentProof department,FrozenStore store,UUID grantId,long grantVersion,
            long permissionRevision,long at,long until,String keyId,PrivateKey key,String domain) {
        var body=new ReadPermit(departmentDigest(department),store,grantId,grantVersion,permissionRevision,
                UUID.randomUUID(),at,until,keyId,null);
        return new ReadPermit(body.departmentHash(),store,grantId,grantVersion,permissionRevision,body.nonce(),at,until,keyId,
                sign(domain,body.body(),key));
    }

    public static void verifyReadPermit(DepartmentProof department,ReadPermit permit,String keyId,PublicKey key,Instant clock) {
        verifyReadPermit(department,permit,keyId,key,clock,READ);
    }

    public static void verifyCustomerReadPermit(DepartmentProof department,ReadPermit permit,String keyId,PublicKey key,Instant clock) {
        verifyReadPermit(department,permit,keyId,key,clock,CUSTOMER_READ);
    }

    /** 调店在岗的短票只供原资产排查，不能替代离职、签收或办结。 */
    public static ReadPermit issueMovedCustomerAssetReadPermit(DepartmentProof department,FrozenStore store,UUID grantId,
            long grantVersion,long permissionRevision,long at,long until,String keyId,PrivateKey key) {
        return issueReadPermit(department,store,grantId,grantVersion,permissionRevision,at,until,keyId,key,CUSTOMER_MOVED_READ);
    }

    public static void verifyMovedCustomerAssetReadPermit(DepartmentProof department,ReadPermit permit,String keyId,PublicKey key,Instant clock) {
        verifyReadPermit(department,permit,keyId,key,clock,CUSTOMER_MOVED_READ);
    }

    public static LiveCheck attestMovedCustomerAssetMarketingCurrent(ReadPermit permit,UUID challenge,Instant at,String keyId,PrivateKey key) {
        return live(permit,challenge,at,keyId,key,CUSTOMER_MOVED_MARKETING_LIVE);
    }

    public static LiveCheck attestMovedCustomerAssetAuthCurrent(ReadPermit permit,UUID challenge,Instant at,String keyId,PrivateKey key) {
        return live(permit,challenge,at,keyId,key,CUSTOMER_MOVED_AUTH_LIVE);
    }

    public static void verifyMovedCustomerAssetLiveMarketing(ReadPermit permit,UUID challenge,LiveCheck check,Instant now,String keyId,PublicKey key) {
        verifyLive(permit,challenge,check,now,keyId,key,CUSTOMER_MOVED_MARKETING_LIVE);
    }

    public static void verifyMovedCustomerAssetLiveAuth(ReadPermit permit,UUID challenge,LiveCheck check,Instant now,String keyId,PublicKey key) {
        verifyLive(permit,challenge,check,now,keyId,key,CUSTOMER_MOVED_AUTH_LIVE);
    }

    private static void verifyReadPermit(DepartmentProof department,ReadPermit permit,String keyId,PublicKey key,Instant clock,String domain) {
        if (permit==null || permit.store()==null || permit.nonce()==null || permit.grantId()==null || permit.grantVersion()<1
                || permit.permissionRevision()<1 || keyId==null || !keyId.equals(permit.keyId())
                || !departmentDigest(department).equals(permit.departmentHash())
                || !verify(domain,permit.body(),permit.signature(),key)) throw denied();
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

    /** 追加两类使用独立读权信封、活性挑战和摘要用途，不能替代旧三类或正式办结。 */
    public static ReadPermit issueListingAdditionalReadPermit(DepartmentProof department,FrozenStore store,UUID grantId,
            long grantVersion,long permissionRevision,long at,long until,String keyId,PrivateKey key) {
        return issueReadPermit(department,store,grantId,grantVersion,permissionRevision,at,until,keyId,key,LISTING_ADDITIONAL_READ);
    }

    public static void verifyListingAdditionalReadPermit(DepartmentProof department,ReadPermit permit,String keyId,PublicKey key,Instant now) {
        verifyReadPermit(department,permit,keyId,key,now,LISTING_ADDITIONAL_READ);
    }

    public static LiveCheck attestListingAdditionalMarketingCurrent(ReadPermit permit,UUID challenge,Instant at,String kid,PrivateKey key) {
        return live(permit,challenge,at,kid,key,LISTING_ADDITIONAL_MARKETING_LIVE);
    }

    public static LiveCheck attestListingAdditionalAuthCurrent(ReadPermit permit,UUID challenge,Instant at,String kid,PrivateKey key) {
        return live(permit,challenge,at,kid,key,LISTING_ADDITIONAL_AUTH_LIVE);
    }

    public static void verifyListingAdditionalLiveMarketing(ReadPermit permit,UUID challenge,LiveCheck check,Instant now,String kid,PublicKey key) {
        verifyLive(permit,challenge,check,now,kid,key,LISTING_ADDITIONAL_MARKETING_LIVE);
    }

    public static void verifyListingAdditionalLiveAuth(ReadPermit permit,UUID challenge,LiveCheck check,Instant now,String kid,PublicKey key) {
        verifyLive(permit,challenge,check,now,kid,key,LISTING_ADDITIONAL_AUTH_LIVE);
    }

    public record ListingAdditionalProof(String permitHash,String pendingSigningDigest,String formalAppointmentDigest,String keyId,String signature) {
        private String body() { return permitHash+"\n"+pendingSigningDigest+"\n"+formalAppointmentDigest+"\n"+keyId; }
    }

    public static ListingAdditionalProof issueListingAdditionalProof(ReadPermit permit,String pending,String formal,String kid,PrivateKey key) {
        AuthzContract.hash(pending);
        AuthzContract.hash(formal);
        var body=new ListingAdditionalProof(permitHash(permit),pending,formal,kid,null);
        return new ListingAdditionalProof(body.permitHash(),pending,formal,kid,sign(LISTING_ADDITIONAL_PROOF,body.body(),key));
    }

    public static ListingAdditionalProof verifyListingAdditionalProof(DepartmentProof department,ReadPermit permit,ListingAdditionalProof proof,
            String authId,PublicKey auth,String listingId,PublicKey listing,Instant now) {
        verifyListingAdditionalReadPermit(department,permit,authId,auth,now);
        if (proof==null || listing==null || auth.equals(listing) || listingId==null || !listingId.equals(proof.keyId())
                || !permitHash(permit).equals(proof.permitHash())
                || !verify(LISTING_ADDITIONAL_PROOF,proof.body(),proof.signature(),listing)) throw denied();
        AuthzContract.hash(proof.pendingSigningDigest());
        AuthzContract.hash(proof.formalAppointmentDigest());
        return proof;
    }

    /** 五类同一 Listing 原生截点的只读票，不能借旧用途或当全域。 */
    public static ReadPermit issueListingFiveReadPermit(DepartmentProof department,FrozenStore store,UUID grantId,
            long grantVersion,long permissionRevision,long at,long until,String keyId,PrivateKey key) {
        return issueReadPermit(department,store,grantId,grantVersion,permissionRevision,at,until,keyId,key,LISTING_FIVE_READ);
    }

    public static void verifyListingFiveReadPermit(DepartmentProof department,ReadPermit permit,String keyId,PublicKey key,Instant now) {
        verifyReadPermit(department,permit,keyId,key,now,LISTING_FIVE_READ);
    }

    public static LiveCheck attestListingFiveMarketingCurrent(ReadPermit permit,UUID challenge,Instant at,String kid,PrivateKey key) {
        return live(permit,challenge,at,kid,key,LISTING_FIVE_MARKETING_LIVE);
    }

    public static LiveCheck attestListingFiveAuthCurrent(ReadPermit permit,UUID challenge,Instant at,String kid,PrivateKey key) {
        return live(permit,challenge,at,kid,key,LISTING_FIVE_AUTH_LIVE);
    }

    public static void verifyListingFiveLiveMarketing(ReadPermit permit,UUID challenge,LiveCheck check,Instant now,String kid,PublicKey key) {
        verifyLive(permit,challenge,check,now,kid,key,LISTING_FIVE_MARKETING_LIVE);
    }

    public static void verifyListingFiveLiveAuth(ReadPermit permit,UUID challenge,LiveCheck check,Instant now,String kid,PublicKey key) {
        verifyLive(permit,challenge,check,now,kid,key,LISTING_FIVE_AUTH_LIVE);
    }

    public record ListingFiveProof(String permitHash,String sameSnapshotDigest,String keyId,String signature) {
        private String body() { return permitHash+"\n"+sameSnapshotDigest+"\n"+keyId; }
    }

    public static ListingFiveProof issueListingFiveProof(ReadPermit permit,String snapshot,String kid,PrivateKey key) {
        AuthzContract.hash(snapshot);
        var body=new ListingFiveProof(permitHash(permit),snapshot,kid,null);
        return new ListingFiveProof(body.permitHash(),snapshot,kid,sign(LISTING_FIVE_PROOF,body.body(),key));
    }

    public static ListingFiveProof verifyListingFiveProof(DepartmentProof department,ReadPermit permit,ListingFiveProof proof,
            String authId,PublicKey auth,String listingId,PublicKey listing,Instant now) {
        verifyListingFiveReadPermit(department,permit,authId,auth,now);
        if (proof==null || listing==null || auth.equals(listing) || listingId==null || !listingId.equals(proof.keyId())
                || !permitHash(permit).equals(proof.permitHash())
                || !verify(LISTING_FIVE_PROOF,proof.body(),proof.signature(),listing)) throw denied();
        AuthzContract.hash(proof.sameSnapshotDigest());
        return proof;
    }

    /** 原业务引用只可在签名服务之间流转，接手人只收到匿名引用。 */
    public record ListingPendingSigningItemSelection(String signingId,long listingId,String holdId,long registrationRevision,
            long listingVersion,String materialDigest,String businessDate,String fiveCutDigest) {
        public ListingPendingSigningItemSelection {
            AuthzContract.require(signingId!=null && signingId.matches("[A-Za-z0-9._:-]{1,96}") && listingId>0
                    && holdId!=null && holdId.matches("[A-Za-z0-9._:-]{1,96}") && registrationRevision>0 && listingVersion>=0
                    && businessDate!=null && businessDate.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"));
            AuthzContract.hash(materialDigest);
            AuthzContract.hash(fiveCutDigest);
        }
        private String versionBody() {
            return signingId+"\n"+listingId+"\n"+holdId+"\n"+registrationRevision+"\n"+listingVersion+"\n"
                    +materialDigest+"\n"+businessDate;
        }
        private String body() { return versionBody()+"\n"+fiveCutDigest; }
        public String versionDigest() {
            // 版摘要独立于案卷随机数，完整共同截点由受签选择另验。
            return AuthzCanonicalHash.bodyHash(versionBody().getBytes(StandardCharsets.US_ASCII));
        }
    }
    public record ListingPendingSigningItemRequest(String permitHash,ListingPendingSigningItemSelection selection,UUID requestNonce,
            String keyId,String signature) {
        private String body() { return permitHash+"\n"+selection.body()+"\n"+requestNonce+"\n"+keyId; }
    }
    public record ListingPendingSigningItemProof(String selectionHash,String opaqueRef,String versionDigest,String keyId,String signature) {
        private String body() { return selectionHash+"\n"+opaqueRef+"\n"+versionDigest+"\n"+keyId; }
    }

    /** 稳定匿名引用不随短票变化，不能反查原签约号。 */
    public static String listingPendingSigningOpaqueRef(DepartmentProof department,String signingId,String keyId,PrivateKey key) {
        var c=department.scope();
        var stable=c.company()+":"+c.department()+":"+c.outgoing()+":"+c.receiver()+":"+c.assigner()+":"+c.assignment()
                +":"+c.assignmentVersion()+":"+c.dutyVersion()+":"+c.archiveVersion()+":"+c.cutDigest()+"\n"+signingId+"\n"+keyId;
        return AuthzCanonicalHash.bodyHash(sign(LISTING_PENDING_OPAQUE_ITEM,stable,key).getBytes(StandardCharsets.US_ASCII));
    }

    public static ListingPendingSigningItemRequest issueListingPendingSigningItemRequest(ReadPermit permit,ListingPendingSigningItemSelection selection,
            String keyId,PrivateKey key) {
        AuthzContract.require(selection!=null);
        var item=new ListingPendingSigningItemRequest(permitHash(permit),selection,UUID.randomUUID(),keyId,null);
        return new ListingPendingSigningItemRequest(item.permitHash(),selection,item.requestNonce(),keyId,sign(LISTING_PENDING_ITEM_READ,item.body(),key));
    }

    public static void verifyListingPendingSigningItemRequest(ReadPermit permit,ListingPendingSigningItemRequest request,String keyId,PublicKey key) {
        if (request==null || request.selection()==null || request.requestNonce()==null || keyId==null || !keyId.equals(request.keyId())
                || !permitHash(permit).equals(request.permitHash()) || !verify(LISTING_PENDING_ITEM_READ,request.body(),request.signature(),key)) throw denied();
    }

    public static ListingPendingSigningItemProof issueListingPendingSigningItemProof(ListingPendingSigningItemRequest request,
            String opaqueRef,String versionDigest,String keyId,PrivateKey key) {
        AuthzContract.hash(opaqueRef);
        AuthzContract.hash(versionDigest);
        var hash=AuthzCanonicalHash.bodyHash((request.body()+"\n"+request.signature()).getBytes(StandardCharsets.US_ASCII));
        var proof=new ListingPendingSigningItemProof(hash,opaqueRef,versionDigest,keyId,null);
        return new ListingPendingSigningItemProof(hash,opaqueRef,versionDigest,keyId,sign(LISTING_PENDING_ITEM_PROOF,proof.body(),key));
    }

    public static ListingPendingSigningItemProof verifyListingPendingSigningItemProof(DepartmentProof department,ReadPermit permit,ListingPendingSigningItemRequest request,
            ListingPendingSigningItemProof proof,String authId,PublicKey auth,String marketingId,PublicKey marketing,
            String listingId,PublicKey listing,Instant now) {
        verifyDepartment(department,marketingId,marketing,now);
        verifyListingFiveReadPermit(department,permit,authId,auth,now);
        verifyListingPendingSigningItemRequest(permit,request,marketingId,marketing);
        if (proof==null || listing==null || auth.equals(listing) || marketing.equals(listing) || listingId==null || !listingId.equals(proof.keyId())
                || !AuthzCanonicalHash.bodyHash((request.body()+"\n"+request.signature()).getBytes(StandardCharsets.US_ASCII)).equals(proof.selectionHash())
                || !verify(LISTING_PENDING_ITEM_PROOF,proof.body(),proof.signature(),listing)) throw denied();
        AuthzContract.hash(proof.opaqueRef());
        if (!request.selection().versionDigest().equals(proof.versionDigest())) throw denied();
        return proof;
    }

    /** Customer 独立签名用途：不得拿 Listing 读票/挑战作为 Customer 准入。 */
    public static LiveCheck attestCustomerMarketingCurrent(ReadPermit permit,UUID challenge,Instant at,String kid,PrivateKey key) {
        return live(permit,challenge,at,kid,key,CUSTOMER_MARKETING_LIVE);
    }

    public static LiveCheck attestCustomerAuthCurrent(ReadPermit permit,UUID challenge,Instant at,String kid,PrivateKey key) {
        return live(permit,challenge,at,kid,key,CUSTOMER_AUTH_LIVE);
    }

    public static void verifyCustomerLiveMarketing(ReadPermit permit,UUID challenge,LiveCheck check,Instant now,String kid,PublicKey key) {
        verifyLive(permit,challenge,check,now,kid,key,CUSTOMER_MARKETING_LIVE);
    }

    public static void verifyCustomerLiveAuth(ReadPermit permit,UUID challenge,LiveCheck check,Instant now,String kid,PublicKey key) {
        verifyLive(permit,challenge,check,now,kid,key,CUSTOMER_AUTH_LIVE);
    }

    /** 仅这份同案、同票、即时双活核验下的 Customer 咨询切片，不包含逐项内容或全集声明。 */
    public record CustomerInquiryProof(String permitHash,String inquiryDigest,String keyId,String signature) { }

    public static CustomerInquiryProof issueCustomerInquiryProof(ReadPermit permit,String digest,String kid,PrivateKey key) {
        AuthzContract.hash(digest);
        var hash=permitHash(permit);
        return new CustomerInquiryProof(hash,digest,kid,sign(CUSTOMER_INQUIRIES,hash+"\n"+digest+"\n"+kid,key));
    }

    public static String verifyCustomerInquiryProof(DepartmentProof department,ReadPermit permit,CustomerInquiryProof proof,
            String authId,PublicKey auth,String customerId,PublicKey customer,Instant now) {
        verifyCustomerReadPermit(department,permit,authId,auth,now);
        if (proof==null || auth.equals(customer) || customerId==null || !customerId.equals(proof.keyId())
                || !permitHash(permit).equals(proof.permitHash())) throw denied();
        AuthzContract.hash(proof.inquiryDigest());
        if (!verify(CUSTOMER_INQUIRIES,proof.permitHash()+"\n"+proof.inquiryDigest()+"\n"+proof.keyId(),proof.signature(),customer)) throw denied();
        return proof.inquiryDigest();
    }

    /** 窄单项查询，要求 Marketing 以本案客户只读票签入已知的原记录与确切版本。 */
    private static final String CUSTOMER_OPEN_ENUM_READ="bkanent:marketing:handoff-customer-open-inquiries-bounded-read:v1";
    private static final String CUSTOMER_OPEN_ENUM_PROOF="bkanent:customer:handoff-customer-open-inquiries-bounded-proof:v1";

    public record CustomerOpenInquiryRequest(String permitHash,UUID nonce,String keyId,String signature) {
        private String body() { return permitHash+"\n"+nonce+"\n"+keyId; }
    }

    public record CustomerOpenInquiryProof(String requestHash,java.util.List<ListingDraftItemsEvidence.Item> items,
                                           String keyId,String signature) {
        public CustomerOpenInquiryProof { items=java.util.List.copyOf(items); }
        private String body() {
            var out=new StringBuilder(requestHash+"\n"+keyId+"\n"+items.size());
            items.forEach(item->out.append('\n').append(item.opaqueRef()).append('\n').append(item.versionDigest()));
            return out.toString();
        }
    }

    public static CustomerOpenInquiryRequest issueCustomerOpenInquiryRequest(ReadPermit permit,String keyId,PrivateKey key) {
        var unsigned=new CustomerOpenInquiryRequest(permitHash(permit),UUID.randomUUID(),keyId,null);
        return new CustomerOpenInquiryRequest(unsigned.permitHash(),unsigned.nonce(),keyId,
                sign(CUSTOMER_OPEN_ENUM_READ,unsigned.body(),key));
    }

    public static void verifyCustomerOpenInquiryRequest(ReadPermit permit,CustomerOpenInquiryRequest req,String keyId,PublicKey key) {
        if (req==null || req.nonce()==null || keyId==null || !keyId.equals(req.keyId()) || !permitHash(permit).equals(req.permitHash())
                || !verify(CUSTOMER_OPEN_ENUM_READ,req.body(),req.signature(),key)) throw denied();
    }

    public static CustomerOpenInquiryProof issueCustomerOpenInquiryProof(CustomerOpenInquiryRequest req,
            java.util.List<ListingDraftItemsEvidence.Item> items,String keyId,PrivateKey key) {
        requireCustomerOpenItems(items);
        var draft=new CustomerOpenInquiryProof(customerOpenRequestHash(req),items,keyId,null);
        return new CustomerOpenInquiryProof(draft.requestHash(),items,keyId,sign(CUSTOMER_OPEN_ENUM_PROOF,draft.body(),key));
    }

    public static CustomerOpenInquiryProof verifyCustomerOpenInquiryProof(DepartmentProof department,ReadPermit permit,
            CustomerOpenInquiryRequest req,CustomerOpenInquiryProof proof,String authId,PublicKey auth,String marketingId,
            PublicKey marketing,String customerId,PublicKey customer,Instant now) {
        verifyCustomerReadPermit(department,permit,authId,auth,now);
        verifyCustomerOpenInquiryRequest(permit,req,marketingId,marketing);
        if (proof==null || customer==null || auth.equals(customer) || marketing.equals(customer) || customerId==null
                || !customerId.equals(proof.keyId()) || !customerOpenRequestHash(req).equals(proof.requestHash())) throw denied();
        requireCustomerOpenItems(proof.items());
        if (!verify(CUSTOMER_OPEN_ENUM_PROOF,proof.body(),proof.signature(),customer)) throw denied();
        return proof;
    }

    private static final String CUSTOMER_ASSET_OPEN_READ="bkanent:marketing:handoff-customer-open-inquiry-assets-read:v1";
    private static final String CUSTOMER_ASSET_OPEN_PROOF="bkanent:customer:handoff-customer-open-inquiry-assets-proof:v1";

    /** 原资产店与旧经营归因是不同来源，两种签名不可互认。 */
    public static CustomerOpenInquiryRequest issueCustomerOpenInquiryAssetRequest(ReadPermit permit,String keyId,PrivateKey key) {
        var draft=new CustomerOpenInquiryRequest(permitHash(permit),UUID.randomUUID(),keyId,null);
        return new CustomerOpenInquiryRequest(draft.permitHash(),draft.nonce(),keyId,
                sign(CUSTOMER_ASSET_OPEN_READ,draft.body(),key));
    }

    public static void verifyCustomerOpenInquiryAssetRequest(ReadPermit permit,CustomerOpenInquiryRequest req,String keyId,PublicKey key) {
        if (req==null || req.nonce()==null || keyId==null || !keyId.equals(req.keyId()) || !permitHash(permit).equals(req.permitHash())
                || !verify(CUSTOMER_ASSET_OPEN_READ,req.body(),req.signature(),key)) throw denied();
    }

    public static CustomerOpenInquiryProof issueCustomerOpenInquiryAssetProof(CustomerOpenInquiryRequest req,
            java.util.List<ListingDraftItemsEvidence.Item> items,String keyId,PrivateKey key) {
        requireCustomerOpenItems(items);
        if (items.isEmpty()) throw denied();
        var draft=new CustomerOpenInquiryProof(customerOpenRequestHash(req),items,keyId,null);
        return new CustomerOpenInquiryProof(draft.requestHash(),items,keyId,sign(CUSTOMER_ASSET_OPEN_PROOF,draft.body(),key));
    }

    public static CustomerOpenInquiryProof verifyCustomerOpenInquiryAssetProof(DepartmentProof department,ReadPermit permit,
            CustomerOpenInquiryRequest req,CustomerOpenInquiryProof proof,String authId,PublicKey auth,String marketingId,
            PublicKey marketing,String customerId,PublicKey customer,Instant now) {
        return verifyCustomerOpenInquiryAssetProof(department,permit,req,proof,authId,auth,marketingId,marketing,customerId,customer,now,false);
    }

    public static CustomerOpenInquiryProof verifyCustomerOpenInquiryAssetProof(DepartmentProof department,ReadPermit permit,
            CustomerOpenInquiryRequest req,CustomerOpenInquiryProof proof,String authId,PublicKey auth,String marketingId,
            PublicKey marketing,String customerId,PublicKey customer,Instant now,boolean moved) {
        if (moved) verifyMovedCustomerAssetReadPermit(department,permit,authId,auth,now);
        else verifyCustomerReadPermit(department,permit,authId,auth,now);
        verifyCustomerOpenInquiryAssetRequest(permit,req,marketingId,marketing);
        if (proof==null || customer==null || auth.equals(customer) || marketing.equals(customer) || customerId==null
                || !customerId.equals(proof.keyId()) || !customerOpenRequestHash(req).equals(proof.requestHash())) throw denied();
        requireCustomerOpenItems(proof.items());
        if (proof.items().isEmpty() || !verify(CUSTOMER_ASSET_OPEN_PROOF,proof.body(),proof.signature(),customer)) throw denied();
        return proof;
    }

    private static String customerOpenRequestHash(CustomerOpenInquiryRequest req) {
        if (req==null || req.signature()==null) throw denied();
        return AuthzCanonicalHash.bodyHash((req.body()+"\n"+req.signature()).getBytes(StandardCharsets.US_ASCII));
    }

    private static void requireCustomerOpenItems(java.util.List<ListingDraftItemsEvidence.Item> items) {
        if (items==null || items.size()>64) throw denied();
        String previous="";
        for (var item:items) {
            if (item==null || previous.compareTo(item.opaqueRef())>=0) throw denied();
            previous=item.opaqueRef();
        }
    }

    public record CustomerInquiryItemSelection(long inquiry,long listing,String listingVersion,String phase,String businessDate,String commandDigest) {
        public CustomerInquiryItemSelection {
            AuthzContract.require(inquiry>0 && listing>0 && listingVersion!=null && listingVersion.matches("0|[1-9][0-9]{0,18}")
                    && ("OPEN".equals(phase) || "FOLLOWING".equals(phase)) && businessDate!=null && businessDate.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"));
            AuthzContract.hash(commandDigest);
        }
        private String body() { return inquiry+":"+listing+":"+listingVersion+":"+phase+":"+businessDate+":"+commandDigest; }
    }
    public record CustomerInquiryItemRequest(String permitHash,CustomerInquiryItemSelection selection,UUID requestNonce,
            String keyId,String signature) {
        private String body() { return permitHash+"\n"+selection.body()+"\n"+requestNonce+"\n"+keyId; }
    }
    public record CustomerInquiryItemProof(String selectionHash,String opaqueRef,String versionDigest,String keyId,String signature) {
        private String body() { return selectionHash+"\n"+opaqueRef+"\n"+versionDigest+"\n"+keyId; }
    }

    /** 同一档版与原项用服务自己的密钥生成稳定引用，不随新挑战变化，也不能离线反查咨询编号。 */
    public static String customerInquiryOpaqueRef(DepartmentProof department,long inquiry,String keyId,PrivateKey key) {
        var c=department.scope();
        var stable=c.company()+":"+c.department()+":"+c.outgoing()+":"+c.receiver()+":"+c.assigner()+":"+c.assignment()
                +":"+c.assignmentVersion()+":"+c.dutyVersion()+":"+c.archiveVersion()+":"+c.cutDigest()+":"+inquiry+":"+keyId;
        return AuthzCanonicalHash.bodyHash(sign(CUSTOMER_OPAQUE_ITEM,stable,key).getBytes(StandardCharsets.US_ASCII));
    }

    public static CustomerInquiryItemRequest issueCustomerInquiryItemRequest(ReadPermit permit,CustomerInquiryItemSelection selection,
            String keyId,PrivateKey key) {
        AuthzContract.require(selection!=null);
        var item=new CustomerInquiryItemRequest(permitHash(permit),selection,UUID.randomUUID(),keyId,null);
        return new CustomerInquiryItemRequest(item.permitHash(),selection,item.requestNonce(),keyId,sign(CUSTOMER_ITEM_READ,item.body(),key));
    }

    public static void verifyCustomerInquiryItemRequest(ReadPermit permit,CustomerInquiryItemRequest request,String keyId,PublicKey key) {
        if (request==null || request.selection()==null || request.requestNonce()==null || keyId==null || !keyId.equals(request.keyId())
                || !permitHash(permit).equals(request.permitHash()) || !verify(CUSTOMER_ITEM_READ,request.body(),request.signature(),key)) throw denied();
    }

    public static CustomerInquiryItemProof issueCustomerInquiryItemProof(CustomerInquiryItemRequest request,
            String opaqueRef,String versionDigest,String keyId,PrivateKey key) {
        AuthzContract.hash(opaqueRef);
        AuthzContract.hash(versionDigest);
        var hash=AuthzCanonicalHash.bodyHash((request.body()+"\n"+request.signature()).getBytes(StandardCharsets.US_ASCII));
        var proof=new CustomerInquiryItemProof(hash,opaqueRef,versionDigest,keyId,null);
        return new CustomerInquiryItemProof(hash,opaqueRef,versionDigest,keyId,sign(CUSTOMER_ITEM_PROOF,proof.body(),key));
    }

    public static CustomerInquiryItemProof verifyCustomerInquiryItemProof(DepartmentProof department,ReadPermit permit,CustomerInquiryItemRequest request,
            CustomerInquiryItemProof proof,String authId,PublicKey auth,String marketingId,PublicKey marketing,
            String customerId,PublicKey customer,Instant now) {
        verifyDepartment(department,marketingId,marketing,now);
        verifyCustomerReadPermit(department,permit,authId,auth,now);
        verifyCustomerInquiryItemRequest(permit,request,marketingId,marketing);
        if (proof==null || auth.equals(customer) || marketing.equals(customer) || customerId==null || !customerId.equals(proof.keyId())
                || !AuthzCanonicalHash.bodyHash((request.body()+"\n"+request.signature()).getBytes(StandardCharsets.US_ASCII)).equals(proof.selectionHash())
                || !verify(CUSTOMER_ITEM_PROOF,proof.body(),proof.signature(),customer)) throw denied();
        AuthzContract.hash(proof.opaqueRef());
        AuthzContract.hash(proof.versionDigest());
        return proof;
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
