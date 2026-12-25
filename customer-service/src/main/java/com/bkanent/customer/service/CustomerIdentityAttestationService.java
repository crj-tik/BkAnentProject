package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.bkanent.common.rag.ListingSigningIdentityRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/** Records an explicit, scoped human document check; never reports official identity verification. */
@Service
public class CustomerIdentityAttestationService {
    public static final String ATTEST = "customer.identity.attest.own";
    public static final String READ = "customer.identity.read.own";
    public static final String SIGNING_CHECK = ListingSigningIdentityRequest.CUSTOMER_OPERATION;
    private static final int[] WEIGHTS = {7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2};
    private static final String CHECK_DIGITS = "10X98765432";
    private final JdbcTemplate jdbc;
    private final byte[] key;

    private com.bkanent.customer.service.CustomerHrCaseBusinessFence caseFence;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrCaseFence(com.bkanent.customer.service.CustomerHrCaseBusinessFence fence) { this.caseFence=fence; }

    public CustomerIdentityAttestationService(JdbcTemplate jdbc,
            @Value("${customer.identity.lookup-key-base64:}") String encodedKey) {
        this.jdbc = jdbc;
        this.key = decode(encodedKey);
    }

    private CustomerPersonStore people;
    @org.springframework.beans.factory.annotation.Autowired
    void bindPersonStore(CustomerPersonStore store) { this.people=store; }

    byte[] registrationDigest(String... fields) {
        checkKey(true);
        String[] parts=new String[fields.length+1];
        parts[0]="CUSTOMER_REGISTRATION:v1";
        System.arraycopy(fields,0,parts,1,fields.length);
        return mac(parts);
    }

    /** 内部人员角色投影：先由调用方核本人实际业务源。仅返回当前共同证件能确证的姓名，不返回证件或目标ID。 */
    String verifiedNameForPerson(String person) {
        record Canonical(long profile,String attestation,String name,Profile source){}
        var rows=jdbc.query("""
            SELECT i.canonical_profile_id,i.current_attestation_id,c.name,p.name,p.profile_type,p.identity_revision
            FROM customer_person_identity i JOIN customer_person c ON c.person_id=i.person_id
             AND c.anchor_profile_id=i.canonical_profile_id
            JOIN customer_person_source s ON s.profile_id=i.canonical_profile_id AND s.person_id=c.person_id
             AND s.provisional_person_id=c.person_id
            JOIN customer_profile p ON p.id=s.profile_id AND p.deleted=0 AND UPPER(p.profile_type)=s.role_code
            JOIN customer_profile_role r ON r.profile_id=p.id AND r.role_code=s.role_code
             AND (r.owner_user_id=p.owner_user_id OR (r.owner_user_id IS NULL AND p.owner_user_id IS NULL))
             AND (r.broker_id=p.broker_id OR (r.broker_id IS NULL AND p.broker_id IS NULL)) AND r.role_version>=1
            WHERE i.person_id=? AND (SELECT COUNT(*) FROM customer_profile_role rr WHERE rr.profile_id=p.id)=1
            """,(r,n)->new Canonical(r.getLong(1),r.getString(2),r.getString(3),new Profile(r.getString(4),r.getString(5),r.getLong(6))),person);
        if(rows.size()!=1) return null;
        var row=rows.get(0);
        var proof=find(row.profile());
        if(proof==null || !row.attestation().equals(proof.id()) || !name(row.name()).equals(name(row.source().name()))) return null;
        try { checkKey(false); }
        catch(AuthzException unavailable) {
            // 真实证明不能当前核验时不输出共同姓名，仍保留本人原来源的可读资料。
            if(unavailable.code()!=AuthzErrorCode.AUTHORIZATION_UNAVAILABLE) throw unavailable;
            return null;
        }
        return MessageDigest.isEqual(proof.profile(),fingerprint(row.profile(),row.source())) ? row.source().name() : null;
    }

    void requireRegistrationSource(long id,String role,String operation) {
        if(people==null) throw unavailable();
        var profile=ownProfile(id,operation,false);
        if(!role.equals(profile.role())) throw conflict();
        people.requireOwnSource(id,role);
    }

    /** 本人源证件核验，命中已存在的人仅归档本人源，不复制交易证明或返回对方资料。 */
    @Transactional
    public String registerPersonIdentity(long id,String role,Check request) {
        requireRegistrationSource(id,role,ATTEST);
        if(request==null || !Boolean.TRUE.equals(request.originalChecked())) throw invalid();
        String observed=name(request.documentName());
        String number=document(request.documentNumber());
        if(observed.isEmpty()) throw invalid();
        // 全部新旧证件写先取得唯一查重 guard，再锁定源档，避免彼此持有对方档案再争用 guard。
        checkKey(true);
        var profile=ownProfile(id,ATTEST,true);
        if(!role.equals(profile.role()) || !observed.equals(name(profile.name()))) throw conflict();
        people.requireOwnSource(id,role);
        byte[] lookup=mac("CN_RESIDENT_ID:v1",number);
        var matched=jdbc.queryForList("SELECT profile_id FROM customer_identity_attestation WHERE document_lookup_key=? FOR UPDATE",Long.class,lookup);
        if(matched.isEmpty() || (matched.size()==1 && matched.get(0)==id)) {
            // 保留旧证明唯一键、指纹、旧合同及其复查语义。
            attest(id,request);
            return "IDENTITY_CONFIRMED";
        }
        if(matched.size()!=1 || find(id,true)!=null) throw conflict();
        long target=matched.get(0);
        var targets=jdbc.query("""
            SELECT name,profile_type,identity_revision FROM customer_profile
            WHERE id=? AND deleted=0 AND profile_type IN ('CUSTOMER','OWNER') FOR UPDATE
            """,(r,n)->new Profile(r.getString(1),r.getString(2),r.getLong(3)),target);
        if(targets.size()!=1) throw conflict();
        var targetProfile=targets.get(0);
        var proof=find(target,true);
        if(proof==null || !MessageDigest.isEqual(proof.document(),lookup)
                || !MessageDigest.isEqual(proof.profile(),fingerprint(target,targetProfile))
                || !observed.equals(name(targetProfile.name()))) throw conflict();
        var targetRole=people.currentRole(target,targetProfile.role());
        people.requireSameCompany(id,target,targetRole);
        people.archiveOwnSource(id,role,target,targetProfile.role(),proof.id());
        // 同证归档只确认实际本人原源和角色；既有唯一证件证明仍只有原件。
        recordSourceConfirmation(id,profile,proof.id());
        AuthzRequestScope.requireOperation(ATTEST);
        return "IDENTITY_ARCHIVED";
    }

    private static String sourceConfirmationTable(String role) {
        return switch(role) {
            case "OWNER" -> "customer_owner_source_confirmation";
            case "CUSTOMER" -> "customer_buyer_source_confirmation";
            default -> throw denied();
        };
    }
    private void recordSourceConfirmation(long id, Profile profile, String proof) {
        String table=sourceConfirmationTable(profile.role());
        var sources = jdbc.queryForList("SELECT person_id FROM customer_person_source WHERE profile_id=? AND role_code=? AND person_id<>provisional_person_id", String.class,id,profile.role());
        if (sources.size()!=1) throw conflict();
        var current = jdbc.queryForList("""
            SELECT person_id FROM %s
            WHERE profile_id=? AND identity_revision=? AND canonical_attestation_id=? FOR UPDATE
            """.formatted(table),String.class,id,profile.revision(),proof);
        if (current.isEmpty()) {
            jdbc.update("""
                INSERT INTO %s(profile_id,identity_revision,canonical_attestation_id,
                    person_id,source_fingerprint,verified_by_user_id,verified_at_ms)
                VALUES (?,?,?,?,?,?,?)
                """.formatted(table),id,profile.revision(),proof,sources.get(0),fingerprint(id,profile),
                AuthzRequestScope.actorId(),System.currentTimeMillis());
        } else if (current.size()!=1 || !sources.equals(current)) throw conflict();
    }

    /** 仅供已验证 Listing 当前原 OWNER 窄操作调用，不授予原档资料读取或新版签约资格。 */
    public record FormalOwnerSourceEvidence(String attestationRef,long identityRevision) {}

    public String currentFormalOwnerEvidence(long id,long company) {
        var evidence=currentFormalOwnerSourceEvidence(id,company);
        return evidence==null?null:evidence.attestationRef();
    }

    public FormalOwnerSourceEvidence currentFormalOwnerSourceEvidence(long id, long company) {
        var evidence=currentFormalSourceEvidence(id,company,"OWNER");
        return evidence==null?null:new FormalOwnerSourceEvidence(evidence.attestationRef(),evidence.identityRevision());
    }

    /** 仅供原买方业务的当前可信本人源；不能从档案可见或同一人员关系推得业务权限。 */
    public record BuyerProjectSourceEvidence(String personId,String attestationRef,long identityRevision) {}

    public BuyerProjectSourceEvidence currentOwnBuyerProjectSourceEvidence(long id,long company) {
        AuthzRequestScope.requireOperation("customer.inquiry.write.own");
        if(company<=0||!Long.valueOf(company).equals(AuthzRequestScope.requireCurrent().context().companyId())) throw denied();
        var profile=ownProfile(id,AuthzRequestScope.actorId(),AuthzRequestScope.requireBrokerIdentity(),false);
        if(!"CUSTOMER".equals(profile.role())) throw denied();
        var evidence=currentFormalSourceEvidence(id,company,"CUSTOMER");
        if(evidence==null||evidence.personId()==null)return null;
        if(!exactCurrentRole(id,"CUSTOMER",AuthzRequestScope.actorId(),AuthzRequestScope.requireBrokerIdentity()))
            throw denied();
        AuthzRequestScope.requireOperation("customer.inquiry.write.own");
        return new BuyerProjectSourceEvidence(evidence.personId(),evidence.attestationRef(),evidence.identityRevision());
    }

    /** 首次归属落库前锁住规范人当前真实证明，避免归档源引用的原证明并发失效。 */
    boolean lockCurrentProjectCanonical(BuyerProjectSourceEvidence expected) {
        record Canonical(long source,String proof,Profile profile){}
        var rows=jdbc.query("""
            SELECT i.canonical_profile_id,i.current_attestation_id,p.name,p.profile_type,p.identity_revision
            FROM customer_person_identity i JOIN customer_profile p ON p.id=i.canonical_profile_id AND p.deleted=0
            WHERE i.person_id=? FOR UPDATE
            """,(r,n)->new Canonical(r.getLong(1),r.getString(2),new Profile(r.getString(3),r.getString(4),r.getLong(5))),expected.personId());
        if(rows.size()!=1||!expected.attestationRef().equals(rows.get(0).proof()))return false;
        var canonical=rows.get(0);
        var proof=find(canonical.source(),true);
        checkKey(false);
        return proof!=null&&expected.attestationRef().equals(proof.id())&&MessageDigest.isEqual(proof.profile(),fingerprint(canonical.source(),canonical.profile()));
    }

    private boolean exactCurrentRole(long id,String role,long actor,long broker) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM customer_profile p JOIN customer_profile_role r ON r.profile_id=p.id
                AND r.role_code=p.profile_type AND r.owner_user_id=p.owner_user_id AND r.broker_id=p.broker_id AND r.role_version>=1
            WHERE p.id=? AND p.deleted=0 AND p.profile_type=? AND p.owner_user_id=? AND p.broker_id=?
                AND (SELECT COUNT(*) FROM customer_profile_role x WHERE x.profile_id=p.id)=1)
            """,Boolean.class,id,role,actor,broker));
    }

    private record FormalSourceEvidence(String personId,String attestationRef,long identityRevision) {}

    private FormalSourceEvidence currentFormalSourceEvidence(long id,long company,String role) {
        var origins=jdbc.queryForList("""
            SELECT company_id FROM customer_profile_creation_origin WHERE profile_id=?
            UNION SELECT company_id FROM customer_profile_original_store WHERE profile_id=?
            """,Long.class,id,id);
        if (origins.size()>1 || (!origins.isEmpty() && !Objects.equals(origins.get(0),company))) throw denied();
        // 原公司未证实或原档仍未核验，保留普通资料但不能记正式首归属。
        if (origins.isEmpty()) return null;
        var sources=jdbc.query("""
            SELECT name,profile_type,identity_revision FROM customer_profile
             WHERE id=? AND deleted=0 AND profile_type=?
            """,(r,n)->new Profile(r.getString(1),r.getString(2),r.getLong(3)),id,role);
        if (sources.size()!=1) throw denied();
        var source=sources.get(0);
        var direct=find(id);
        if (direct!=null) {
            checkKey(false);
            if(!MessageDigest.isEqual(direct.profile(),fingerprint(id,source)))return null;
            // 原直接证明继续有效；新的 Person 首次归属只接受实际已经关联的规范身份。
            String person=null;
            if("CUSTOMER".equals(role)){
                var known=jdbc.queryForList("""
                    SELECT s.person_id FROM customer_person_source s JOIN customer_person_identity i ON i.person_id=s.person_id
                    WHERE s.profile_id=? AND s.role_code=? AND s.person_id=s.provisional_person_id
                     AND i.canonical_profile_id=s.profile_id AND i.current_attestation_id=?
                    """,String.class,id,role,direct.id());
                if(known.size()>1)throw conflict();
                if(known.size()==1&&verifiedNameForPerson(known.get(0))!=null)person=known.get(0);
            }
            return new FormalSourceEvidence(person,direct.id(),source.revision());
        }
        record Archived(String person,String proof,byte[] fingerprint){}
        var archived=jdbc.query("""
            SELECT s.person_id,i.current_attestation_id,c.source_fingerprint
              FROM customer_person_source s JOIN customer_person_identity i ON i.person_id=s.person_id
              JOIN %s c ON c.profile_id=s.profile_id AND c.person_id=s.person_id
                AND c.identity_revision=? AND c.canonical_attestation_id=i.current_attestation_id
             WHERE s.profile_id=? AND s.role_code=? AND s.person_id<>s.provisional_person_id
               AND s.archived_by_user_id IS NOT NULL AND s.archived_ms IS NOT NULL AND s.archive_attestation_id IS NOT NULL
            """.formatted(sourceConfirmationTable(role)),(r,n)->new Archived(r.getString(1),r.getString(2),r.getBytes(3)),source.revision(),id,role);
        if (archived.isEmpty()) return null;
        if (archived.size()!=1) throw conflict();
        var row=archived.get(0);
        checkKey(false);
        String verifiedName=verifiedNameForPerson(row.person());
        // 同一人员的另一角色仅证明共同身份；本原源必须另有当时真实的核验及当前修订。
        return verifiedName!=null && name(verifiedName).equals(name(source.name()))
                && MessageDigest.isEqual(row.fingerprint(),fingerprint(id,source))?new FormalSourceEvidence(row.person(),row.proof(),source.revision()):null;
    }

    @Transactional
    public Evidence attest(long id, Check request) {
        // 原权限先核；身份登记统一使用 guard→源档锁次序。
        ownProfile(id, ATTEST, false);
        if (request == null || !Boolean.TRUE.equals(request.originalChecked())) throw invalid();
        checkKey(true);
        var profile = ownProfile(id, ATTEST, true);
        if(people!=null) people.refuseArchivedProofChange(id,profile.role());
        if (request == null || !Boolean.TRUE.equals(request.originalChecked())) throw invalid();
        String observedName = name(request.documentName());
        if (observedName.isEmpty() || !observedName.equals(name(profile.name()))) throw invalid();
        String number = document(request.documentNumber());
        byte[] lookup = mac("CN_RESIDENT_ID:v1", number);
        byte[] fingerprint = fingerprint(id, profile);
        // 预检可能已开启 MySQL 一致性读快照；取得 guard 后必须读取当前已提交证明。
        var existing = find(id,true);
        if (existing != null) {
            if (!MessageDigest.isEqual(existing.document(), lookup)) throw conflict();
            if (MessageDigest.isEqual(existing.profile(), fingerprint)) {
                if(people!=null) people.recordCanonical(id,profile.role(),existing.id());
                AuthzRequestScope.requireOperation(ATTEST);
                return evidence(existing, profile);
            }
        }
        var row = new Row(UUID.randomUUID().toString(), lookup, fingerprint,
                AuthzRequestScope.actorId(), System.currentTimeMillis());
        if (existing == null) {
            // guard 串行化证件登记，唯一键是最终防线。不能用旧快照 EXISTS 看漏前一事务。
            if (!jdbc.queryForList("""
                    SELECT profile_id FROM customer_identity_attestation WHERE document_lookup_key=? FOR UPDATE
                    """, Long.class, lookup).isEmpty()) throw conflict();
            jdbc.update("""
                    INSERT INTO customer_identity_attestation(profile_id,attestation_id,document_lookup_key,profile_fingerprint,
                        verified_by_user_id,verified_at_ms) VALUES (?,?,?,?,?,?)
                    """, id, row.id(), row.document(), row.profile(), row.actor(), row.at());
        } else {
            // Manual re-check of the same document supersedes, never rewrites, earlier evidence.
            jdbc.update("""
                    INSERT INTO customer_identity_attestation_history(attestation_id,profile_id,profile_fingerprint,
                        verified_by_user_id,verified_at_ms,superseded_at_ms) VALUES (?,?,?,?,?,?)
                    """, existing.id(), id, existing.profile(), existing.actor(), existing.at(), row.at());
            jdbc.update("""
                    UPDATE customer_identity_attestation SET attestation_id=?,profile_fingerprint=?,
                        verified_by_user_id=?,verified_at_ms=? WHERE profile_id=? AND attestation_id=?
                    """, row.id(), row.profile(), row.actor(), row.at(), id, existing.id());
        }
        if(people!=null) people.recordCanonical(id,profile.role(),row.id());
        AuthzRequestScope.requireOperation(ATTEST);
        return evidence(row, profile);
    }

    @Transactional(readOnly = true)
    public Evidence read(long id) {
        var profile = ownProfile(id, READ, false);
        var row = find(id);
        if (row == null) return new Evidence("NOT_CHECKED", null, null, null, null);
        checkKey(false);
        if (!MessageDigest.isEqual(row.profile(), fingerprint(id, profile))) {
            return new Evidence("PROFILE_CHANGED", null, null, null, null);
        }
        return evidence(row, profile);
    }

    /**
     * Domain-only precondition. The caller must derive the seller from Listing truth; this method is not a
     * transport endpoint, does not confer listing access, and cannot create a draft or acquire a hold.
     */
    @Transactional(readOnly = true)
    public SigningPair requireSigningPair(long buyerId, long authoritativeSellerId) {
        AuthzRequestScope.requireOperation(SIGNING_CHECK);
        var result = checkPair(buyerId, authoritativeSellerId, AuthzRequestScope.actorId(),
                AuthzRequestScope.requireBrokerIdentity(),AuthzRequestScope.requireCurrent().context().companyId());
        AuthzRequestScope.requireOperation(SIGNING_CHECK);
        return result;
    }

    /** Caller must already have validated a service HMAC and both operations in signed user evidence. */
    @Transactional(readOnly = true)
    public SigningPair requirePairForVerifiedListing(long buyerId, long authoritativeSellerId, long actor, Long broker) {
        return requirePairForVerifiedListing(buyerId,authoritativeSellerId,actor,broker,null);
    }

    @Transactional(readOnly = true)
    public SigningPair requirePairForVerifiedListing(long buyerId,long authoritativeSellerId,long actor,Long broker,Long company) {
        if (broker == null) throw denied();
        return checkPair(buyerId,authoritativeSellerId,actor,broker,company);
    }

    /** 双经纪新入口只接受明确归属到当前平台用户的正式买方。 */
    @Transactional(readOnly = true)
    public SigningParty requireOwnBuyerForVerifiedCollaboration(long buyerId, long actor, Long broker) {
        return requireOwnBuyerForVerifiedCollaboration(buyerId,actor,broker,null);
    }

    @Transactional(readOnly = true)
    public SigningParty requireOwnBuyerForVerifiedCollaboration(long buyerId,long actor,Long broker,Long company) {
        return requireOwnCollaborationParty(buyerId,actor,broker,"CUSTOMER",company);
    }

    /** 核对当前房源绑定的本人业主；角色由服务端固定。 */
    @Transactional(readOnly = true)
    public SigningParty requireOwnSellerForVerifiedCollaboration(long sellerId, long actor, Long broker) {
        return requireOwnSellerForVerifiedCollaboration(sellerId,actor,broker,null);
    }

    @Transactional(readOnly = true)
    public SigningParty requireOwnSellerForVerifiedCollaboration(long sellerId,long actor,Long broker,Long company) {
        return requireOwnCollaborationParty(sellerId,actor,broker,"OWNER",company);
    }

    /** 内部签约前复查：对照两个已冻结档案的当前证据，不返回双方资料。 */
    @Transactional(readOnly = true)
    public void requireCurrentRegistrationQualification(com.bkanent.common.authz.SigningRegistrationQualification.Request request,
                                                        long sellerUser, Long sellerBroker, long buyerBroker) {
        requireCurrentRegistrationQualification(request,sellerUser,sellerBroker,buyerBroker,null);
    }

    @Transactional(readOnly = true)
    public void requireCurrentRegistrationQualification(com.bkanent.common.authz.SigningRegistrationQualification.Request request,
                                                         long sellerUser,Long sellerBroker,long buyerBroker,Long company) {
        requireSameParty(request.seller(),requireOwnCollaborationParty(request.seller().profileId(),sellerUser,sellerBroker,"OWNER",company));
        requireSameParty(request.buyer(),requireOwnCollaborationParty(request.buyer().profileId(),request.buyerUserId(),buyerBroker,"CUSTOMER",company));
    }

    @Transactional(readOnly = true)
    public void requireCurrentCorrectionQualification(com.bkanent.common.authz.SigningRegistrationQualification.CorrectionRequest request,
                                                        long sellerUser, Long sellerBroker, long buyerBroker) {
        // 比较的是各侧补正确认所用的确切核验，不接受仅同名、同店或旧证明。
        requireCurrentCorrectionQualification(request,sellerUser,sellerBroker,buyerBroker,null);
    }

    @Transactional(readOnly = true)
    public void requireCurrentCorrectionQualification(com.bkanent.common.authz.SigningRegistrationQualification.CorrectionRequest request,
                                                      long sellerUser,Long sellerBroker,long buyerBroker,Long company) {
        requireSameParty(request.seller(),requireOwnCollaborationParty(request.seller().profileId(),sellerUser,sellerBroker,"OWNER",company));
        requireSameParty(request.buyer(),requireOwnCollaborationParty(request.buyer().profileId(),request.buyerUserId(),buyerBroker,"CUSTOMER",company));
    }

    private static void requireSameParty(com.bkanent.common.authz.SigningRegistrationQualification.PartyFact expected,
                                         SigningParty current) {
        if (!expected.attestationId().equals(current.attestationId()) || expected.identityRevision() != current.identityRevision()) {
            throw denied();
        }
    }

    private SigningParty requireOwnCollaborationParty(long id, long actor, Long broker, String role,Long company) {
        if (id <= 0 || actor <= 0 || broker == null || broker <= 0) throw denied();
        // 不能借管理员读权、同店或旧经纪号认领别人的档案。
        var matches = jdbc.query("""
                SELECT name,profile_type,identity_revision FROM customer_profile
                WHERE id=? AND deleted=0 AND owner_user_id=? AND profile_type=?
                """, (r, n) -> new Profile(r.getString(1), r.getString(2), r.getLong(3)), id, actor, role);
        if (matches.size() != 1) throw denied();
        var profile = matches.get(0);
        return actualSigningSource(id,profile,actor,broker,company);
    }

    /** 直接原件仍按原合同；本人同证归档只接受当前真实原角色、原修订及同公司权威证据。 */
    private SigningParty actualSigningSource(long id,Profile profile,long actor,long broker,Long company) {
        var direct=find(id);
        if(direct!=null){
            checkKey(false);
            if(!MessageDigest.isEqual(direct.profile(),fingerprint(id,profile)))throw denied();
            return new SigningParty(id,direct.id(),profile.revision());
        }
        if(company==null||company<=0||!exactCurrentRole(id,profile.role(),actor,broker))throw denied();
        if(caseFence!=null)caseFence.profile(id,actor,broker);
        var archived=currentFormalSourceEvidence(id,company,profile.role());
        if(archived==null||archived.personId()==null||archived.identityRevision()!=profile.revision())throw denied();
        // 返回原业务档 ID 与本源真实修订，只引用同一规范证明，不复制身份证明。
        return new SigningParty(id,archived.attestationRef(),archived.identityRevision());
    }

    /** 仅供已验签的候补原件复核。卖方从原房源侧锁定，不将买方经办转成卖方资料权限。 */
    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.SERIALIZABLE)
    public com.bkanent.common.authz.SigningWaitlistQualification.Outcome currentWaitlistFacts(
            com.bkanent.common.authz.SigningWaitlistQualification.Target item){
        var buy=waitlistParty(item.buyer(),"CUSTOMER",item.handler(),item.handlerBroker(),item.company());
        var sell=waitlistParty(item.seller(),"OWNER",null,null,item.company());
        if(buy==com.bkanent.common.authz.SigningWaitlistQualification.Outcome.UNKNOWN
                ||sell==com.bkanent.common.authz.SigningWaitlistQualification.Outcome.UNKNOWN)
            return com.bkanent.common.authz.SigningWaitlistQualification.Outcome.UNKNOWN;
        return buy==com.bkanent.common.authz.SigningWaitlistQualification.Outcome.ELIGIBLE
                &&sell==com.bkanent.common.authz.SigningWaitlistQualification.Outcome.ELIGIBLE?
                com.bkanent.common.authz.SigningWaitlistQualification.Outcome.ELIGIBLE:
                com.bkanent.common.authz.SigningWaitlistQualification.Outcome.INELIGIBLE;
    }
    private com.bkanent.common.authz.SigningWaitlistQualification.Outcome waitlistParty(
            com.bkanent.common.authz.SigningWaitlistQualification.Party expected,String role,Long handler,Long broker,long company){
        record Found(Profile profile,Long owner,Long broker,int deleted){}
        var rows=jdbc.query("SELECT name,profile_type,identity_revision,owner_user_id,broker_id,deleted FROM customer_profile WHERE id=?",
                (r,n)->new Found(new Profile(r.getString(1),r.getString(2),r.getLong(3)),r.getObject(4,Long.class),
                        r.getObject(5,Long.class),r.getInt(6)),expected.profileId());
        if(rows.size()!=1)return com.bkanent.common.authz.SigningWaitlistQualification.Outcome.UNKNOWN;
        var row=rows.get(0);
        if(row.deleted()!=0||!role.equals(row.profile().role()))
            return com.bkanent.common.authz.SigningWaitlistQualification.Outcome.INELIGIBLE;
        if(handler!=null&&(!handler.equals(row.owner())||!broker.equals(row.broker())))
            return com.bkanent.common.authz.SigningWaitlistQualification.Outcome.UNKNOWN;
        if(handler!=null&&caseFence!=null)caseFence.profile(expected.profileId(),handler,broker);
        var proof=find(expected.profileId());
        if(proof==null){
            if(row.owner()==null||row.broker()==null||!exactCurrentRole(expected.profileId(),role,row.owner(),row.broker()))
                return com.bkanent.common.authz.SigningWaitlistQualification.Outcome.UNKNOWN;
            var archived=currentFormalSourceEvidence(expected.profileId(),company,role);
            if(archived==null||archived.personId()==null)return com.bkanent.common.authz.SigningWaitlistQualification.Outcome.UNKNOWN;
            return archived.attestationRef().equals(expected.attestationId())&&archived.identityRevision()==expected.revision()
                    ?com.bkanent.common.authz.SigningWaitlistQualification.Outcome.ELIGIBLE:com.bkanent.common.authz.SigningWaitlistQualification.Outcome.INELIGIBLE;
        }
        checkKey(false);
        return proof.id().equals(expected.attestationId())&&row.profile().revision()==expected.revision()
                &&MessageDigest.isEqual(proof.profile(),fingerprint(expected.profileId(),row.profile()))?
                com.bkanent.common.authz.SigningWaitlistQualification.Outcome.ELIGIBLE:
                com.bkanent.common.authz.SigningWaitlistQualification.Outcome.INELIGIBLE;
    }

    private SigningPair checkPair(long buyerId, long authoritativeSellerId, long actor, long broker,Long company) {
        if (buyerId == authoritativeSellerId) throw denied();
        var buyer = ownProfile(buyerId, actor, broker, false);
        var seller = ownProfile(authoritativeSellerId, actor, broker, false);
        if (!"CUSTOMER".equals(buyer.role()) || !"OWNER".equals(seller.role())) throw denied();
        var buyerParty=actualSigningSource(buyerId,buyer,actor,broker,company);
        var sellerParty=actualSigningSource(authoritativeSellerId,seller,actor,broker,company);
        var buyProof=find(buyerId);var sellProof=find(authoritativeSellerId);
        // 直接证明同证件仍拒；归档源共享唯一 canonical 证明，同一自然人也不能充当双方。
        if(buyerParty.attestationId().equals(sellerParty.attestationId())
                ||buyProof!=null&&sellProof!=null&&MessageDigest.isEqual(buyProof.document(),sellProof.document()))throw denied();
        return new SigningPair(buyerParty,sellerParty);
    }

    /** Resolves only an already verified own formal buyer, not a caller-provided profile or proof number. */
    SigningParty requireOwnBuyerForTemporaryLink(String observedName, String observedDocument) {
        AuthzRequestScope.requireOperation(CustomerTemporaryBuyerLinkService.LINK);
        long actor = AuthzRequestScope.actorId();
        long broker = AuthzRequestScope.requireBrokerIdentity();
        checkKey(false);
        byte[] lookup = mac("CN_RESIDENT_ID:v1", document(observedDocument));
        var matches = jdbc.queryForList("""
                SELECT c.id FROM customer_profile c JOIN customer_identity_attestation e ON e.profile_id=c.id
                WHERE e.document_lookup_key=? AND c.deleted=0 AND c.profile_type='CUSTOMER'
                  AND (c.owner_user_id=? OR (c.owner_user_id IS NULL AND c.broker_id=?))
                """, Long.class, lookup, actor, broker);
        // Other owners, absent proof and changed proof are all the same unavailable match to this actor.
        if (matches.size() != 1) throw conflict();
        long id = matches.get(0);
        var profile = ownProfile(id, actor, broker, true);
        var evidence = find(id, true);
        if (!"CUSTOMER".equals(profile.role()) || evidence == null || !MessageDigest.isEqual(evidence.document(), lookup)
                || !MessageDigest.isEqual(evidence.profile(), fingerprint(id, profile))
                || !CustomerTemporaryBuyerService.name(observedName).equals(CustomerTemporaryBuyerService.name(profile.name()))) {
            throw conflict();
        }
        requireCurrentTemporaryLinkScope(id, false);
        AuthzRequestScope.requireOperation(CustomerTemporaryBuyerLinkService.LINK);
        return new SigningParty(id, evidence.id(), profile.revision());
    }

    /** Internal identity match only; the link permission is not an authorization to read this profile. */
    SigningParty requireBuyerForRestrictedArchive(String observedName, String observedDocument) {
        AuthzRequestScope.requireOperation(CustomerTemporaryBuyerLinkService.RESTRICTED_ARCHIVE);
        checkKey(false);
        byte[] lookup = mac("CN_RESIDENT_ID:v1", document(observedDocument));
        var ids = jdbc.queryForList("""
                SELECT profile_id FROM customer_identity_attestation WHERE document_lookup_key=?
                """, Long.class, lookup);
        if (ids.size() != 1) throw conflict();
        long id = ids.get(0);
        var profiles = jdbc.query("""
                SELECT name,profile_type,identity_revision FROM customer_profile
                WHERE id=? AND deleted=0 AND profile_type='CUSTOMER' FOR UPDATE
                """, (r, n) -> new Profile(r.getString(1), r.getString(2), r.getLong(3)), id);
        if (profiles.size() != 1) throw conflict();
        var profile = profiles.get(0);
        var evidence = find(id, true);
        if (evidence == null || !MessageDigest.isEqual(evidence.document(), lookup)
                || !MessageDigest.isEqual(evidence.profile(), fingerprint(id, profile))
                || !CustomerTemporaryBuyerService.name(observedName).equals(CustomerTemporaryBuyerService.name(profile.name()))) {
            throw conflict();
        }
        requireCurrentTemporaryLinkScope(id, true);
        AuthzRequestScope.requireOperation(CustomerTemporaryBuyerLinkService.RESTRICTED_ARCHIVE);
        return new SigningParty(id, evidence.id(), profile.revision());
    }

    private void requireCurrentTemporaryLinkScope(long id, boolean restrictedArchive) {
        // 正式档已在本次事务锁定。核对当前买方角色真源与兼容主档，不由旧身份凭证推导现负责人。
        record BuyerRole(Long profileOwner, Long profileBroker, String role, Long owner, Long broker, Long version) {}
        var roles = jdbc.query("""
                SELECT p.owner_user_id,p.broker_id,r.role_code,r.owner_user_id,r.broker_id,r.role_version
                FROM customer_profile p LEFT JOIN customer_profile_role r ON r.profile_id=p.id
                WHERE p.id=? AND p.deleted=0 AND p.profile_type='CUSTOMER'
                """, (r, n) -> new BuyerRole(r.getObject(1, Long.class), r.getObject(2, Long.class),
                r.getString(3), r.getObject(4, Long.class), r.getObject(5, Long.class), r.getObject(6, Long.class)), id);
        if (roles.size() != 1) throw conflict();
        var role = roles.get(0);
        if (!"CUSTOMER".equals(role.role()) || role.version() == null || role.version() < 1
                || !Objects.equals(role.owner(), role.profileOwner()) || !Objects.equals(role.broker(), role.profileBroker())) {
            throw conflict();
        }
        boolean own = role.owner() != null ? role.owner() == AuthzRequestScope.actorId()
                : Objects.equals(role.broker(), AuthzRequestScope.businessIdentity("BROKER"));
        if (own) return; // 本人原经办路径不需要推测旧档案没有记录的公司事实。
        if (!restrictedArchive) throw conflict();
        // 跨经纪窄归档必须核实正式买方原公司。缺原店不等于缺公司；不同真源冲突亦不猜。
        Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        var origins = jdbc.query("""
                SELECT company_id FROM customer_profile_creation_origin WHERE profile_id=?
                UNION SELECT company_id FROM customer_profile_original_store WHERE profile_id=?
                """, (r, n) -> r.getObject(1, Long.class), id, id);
        // 沿用无法建立关联的统一冲突回执，不暴露他人档案、负责人或是否命中。
        if (company == null || company <= 0 || origins.size() != 1 || !company.equals(origins.get(0))) {
            throw conflict();
        }
    }

    private Profile ownProfile(long id, String operation, boolean lock) {
        AuthzRequestScope.requireOperation(operation);
        return ownProfile(id, AuthzRequestScope.actorId(), AuthzRequestScope.requireBrokerIdentity(), lock);
    }

    private Profile ownProfile(long id, long actor, long broker, boolean lock) {
        if (id <= 0 || actor <= 0 || broker <= 0) throw denied();
        var rows = jdbc.query("""
                SELECT name,profile_type,identity_revision FROM customer_profile WHERE id=? AND deleted=0
                  AND (owner_user_id=? OR (owner_user_id IS NULL AND broker_id=?))
                  AND profile_type IN ('CUSTOMER','OWNER')
                """ + (lock ? " FOR UPDATE" : ""), (r, n) ->
                new Profile(r.getString(1), r.getString(2), r.getLong(3)), id, actor, broker);
        if (rows.isEmpty()) throw denied();
        if (caseFence!=null) {
            if (lock) caseFence.requireProfileWrite(id,actor,broker);
            else caseFence.profile(id,actor,broker);
        }
        return rows.get(0);
    }

    private void checkKey(boolean lock) {
        byte[] fingerprint = mac("KEY_GUARD:v1");
        byte[] prior = jdbc.queryForObject("SELECT key_fingerprint FROM customer_identity_key_guard WHERE guard_id=1"
                + (lock ? " FOR UPDATE" : ""), byte[].class);
        if (prior == null && lock) {
            jdbc.update("UPDATE customer_identity_key_guard SET key_fingerprint=? WHERE guard_id=1", fingerprint);
        } else if (prior == null || !MessageDigest.isEqual(prior, fingerprint)) throw unavailable();
    }

    private Row find(long profile) { return find(profile, false); }

    private Row find(long profile, boolean lock) {
        var rows = jdbc.query("""
                SELECT attestation_id,document_lookup_key,profile_fingerprint,verified_by_user_id,verified_at_ms
                FROM customer_identity_attestation WHERE profile_id=?
                """ + (lock ? " FOR UPDATE" : ""), (r, n) -> new Row(r.getString(1), r.getBytes(2), r.getBytes(3), r.getLong(4), r.getLong(5)), profile);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private byte[] fingerprint(long id, Profile profile) {
        return mac("CUSTOMER_PROFILE:v2", Long.toString(id), name(profile.name()), profile.role(), Long.toString(profile.revision()));
    }

    private byte[] mac(String... fields) {
        if (key == null) throw unavailable();
        try {
            var hmac = Mac.getInstance("HmacSHA256");
            hmac.init(new SecretKeySpec(key, "HmacSHA256"));
            for (String field : fields) {
                byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
                hmac.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                hmac.update(bytes);
            }
            return hmac.doFinal();
        } catch (GeneralSecurityException ex) {
            throw unavailable();
        }
    }

    private static byte[] decode(String base64) {
        try {
            byte[] decoded = Base64.getDecoder().decode(base64);
            return decoded.length == 32 ? decoded : null;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String name(String value) {
        if (value == null || value.length() > 128) return "";
        return Normalizer.normalize(value.strip(), Normalizer.Form.NFC);
    }

    private static String document(String value) {
        if (value == null || value.length() > 32) throw invalid();
        String id = value.strip().toUpperCase(Locale.ROOT);
        if (!id.matches("[0-9]{17}[0-9X]") || id.startsWith("000000")) throw invalid();
        try {
            LocalDate birth = LocalDate.parse(id.substring(6, 14), DateTimeFormatter.BASIC_ISO_DATE);
            if (birth.getYear() < 1800 || birth.isAfter(LocalDate.now(java.time.ZoneOffset.UTC))) throw invalid();
        } catch (DateTimeParseException invalidDate) {
            throw invalid();
        }
        int sum = 0;
        for (int i = 0; i < WEIGHTS.length; i++) sum += (id.charAt(i) - '0') * WEIGHTS[i];
        if (CHECK_DIGITS.charAt(sum % 11) != id.charAt(17)) throw invalid();
        return id;
    }

    private static Evidence evidence(Row row, Profile profile) {
        return new Evidence("DOCUMENT_CHECK_RECORDED", row.id(), profile.role(), row.actor(), Instant.ofEpochMilli(row.at()));
    }

    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }

    public record Check(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String documentName,
                        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String documentNumber, Boolean originalChecked) {
        @Override public String toString() { return "IdentityCheck[redacted]"; }
    }
    public record Evidence(String status, String attestationId, String profileRole, Long checkedByUserId, Instant checkedAt) {}
    public record SigningParty(long profileId, String attestationId, long identityRevision) {}
    public record SigningPair(SigningParty buyer, SigningParty seller) {}
    private record Profile(String name, String role, long revision) {}
    private record Row(String id, byte[] document, byte[] profile, long actor, long at) {}
}
