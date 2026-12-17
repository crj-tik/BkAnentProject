package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.HandoffFinalizeCaseEvidence;
import com.bkanent.common.authz.ListingDraftItemsEvidence;
import com.bkanent.common.authz.MarketingHandoffEffectiveMove;
import com.bkanent.common.authz.MarketingHandoffFirstView;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.Objects;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** 只追加新案缓存的最小可读投影；不签收、不授权业务处理、不代替当前入站校验。 */
final class MarketingHandoffParticipantCut {
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Instant cutover;
    private final TransactionTemplate tx;
    private final TransactionTemplate read;

    MarketingHandoffParticipantCut(JdbcTemplate jdbc,Clock clock,Instant cutover) {
        this.jdbc=Objects.requireNonNull(jdbc);
        this.clock=Objects.requireNonNull(clock);
        this.cutover=Objects.requireNonNull(cutover);
        tx=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        tx.setTimeout(4);
        read=new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        read.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        read.setReadOnly(true);
        read.setTimeout(4);
    }

    void bindVerified(HandoffFinalizeCaseEvidence.Case scope,HandoffFinalizeCaseEvidence.ReadPermit permit,
            List<ListingDraftItemsEvidence.Item> items) {
        // 仅既有审阅两活和域内正证通过后的内部调用；此处不接受人员或门店请求参数。
        var store=Objects.requireNonNull(permit.store());
        if (items==null || items.isEmpty() || items.size()>64 || store.organization()==scope.department()) throw unavailable();
        String previous="";
        var rows=new StringBuilder();
        for (var item:items) {
            if (item==null || !sha(item.opaqueRef()) || !sha(item.versionDigest()) || previous.compareTo(item.opaqueRef())>=0)
                throw unavailable();
            if (!rows.isEmpty()) rows.append('\n');
            rows.append(item.opaqueRef()).append(':').append(item.versionDigest());
            previous=item.opaqueRef();
        }
        var data=rows.toString();
        String witness=hash(permit.signature());
        try {
            tx.executeWithoutResult(status->{
                Instant at=currentTime(scope,permit);
                // 锁住原指派、指定接手的当班记录与同版归档；新指派或归档漂移不能发布旧投影。
                var a=lockEvidence(MarketingHandoffEvidenceLedger.Kind.ASSIGNMENT,scope.company(),scope.outgoing());
                var d=lockEvidence(MarketingHandoffEvidenceLedger.Kind.DUTY,scope.company(),scope.receiver());
                var anchors=jdbc.query("""
                        SELECT case_ref,auth_event_id,scope_hash,assigner_user_id,duty_verifier_user_id,created_at,duty_ref
                        FROM marketing_handoff_move_case WHERE assignment_ref=? AND assignment_version=? AND duty_ref=? AND duty_version=?
                            AND company_id=? AND outgoing_user_id=? AND receiver_user_id=? AND original_store_id=? AND original_membership_id=?
                        LIMIT 2
                        """,(r,n)->anchor(r),scope.assignment().toString(),scope.assignmentVersion(),d.ref().toString(),scope.dutyVersion(),
                        scope.company(),scope.outgoing(),scope.receiver(),store.organization(),store.originMembership());
                // 旧 canonical 只作内部证据索引；无此次真实调店与专项指派的绑定，不从旧记录补造新案。
                if (anchors.isEmpty()) return;
                if (anchors.size()!=1) throw conflict();
                var anchor=anchors.get(0);
                if (anchor.formedAt().isBefore(cutover)) return;
                if (anchor.formedAt().isAfter(at) || !validAnchor(anchor,a,d,scope.assignment(),scope.dutyVersion())
                        || anchor.assigner()!=scope.assigner()) throw conflict();
                if (!a.ref().equals(scope.assignment()) || a.version()!=scope.assignmentVersion() || d.version()!=scope.dutyVersion()
                        || a.company()!=scope.company() || d.company()!=scope.company() || a.outgoing()!=scope.outgoing() || d.outgoing()!=0
                        || a.receiver()!=scope.receiver() || d.receiver()!=scope.receiver() || a.broker()!=d.broker()
                        || !a.active(at) || !d.active(at)) throw conflict();
                var head=jdbc.query("""
                        SELECT cut_version,item_hash,observed_at FROM marketing_handoff_joint_cut
                        WHERE assignment_ref=? AND department_id=? ORDER BY cut_version DESC LIMIT 1 FOR UPDATE
                        """,(r,n)->new Archive(r.getLong(1),r.getString(2),r.getTimestamp(3).toInstant()),scope.assignment().toString(),scope.department());
                if (head.size()!=1 || head.get(0).version()!=scope.archiveVersion() || !scope.cutDigest().equals(head.get(0).digest())
                        || head.get(0).observed().isBefore(anchor.formedAt()) || head.get(0).observed().isAfter(at)) throw conflict();
                String projection=projection(anchor,scope.assignment(),scope.department(),scope.archiveVersion(),scope.assignmentVersion(),
                        scope.dutyVersion(),scope.company(),scope.outgoing(),scope.receiver(),store.organization(),store.originMembership(),
                        store.mappingRevision(),store.business(),store.businessDate(),scope.cutDigest(),data);
                var prior=jdbc.queryForList("""
                        SELECT projection_digest FROM marketing_handoff_participant_cut
                        WHERE assignment_ref=? AND department_id=? AND archive_version=? FOR UPDATE
                        """,String.class,scope.assignment().toString(),scope.department(),scope.archiveVersion());
                currentTime(scope,permit);
                if (prior.size()==1) {
                    // 同版同内容安全重跑；新短票不覆盖首个原证，同版内容漂移必须另开案版。
                    if (!projection.equals(prior.get(0))) throw conflict();
                    return;
                }
                if (!prior.isEmpty()) throw conflict();
                int wrote=jdbc.update("""
                        INSERT INTO marketing_handoff_participant_cut(assignment_ref,department_id,archive_version,assignment_version,
                            duty_version,company_id,outgoing_id,receiver_id,original_store_id,original_membership_id,original_mapping_version,
                            original_business_store_id,original_business_date,archive_digest,auth_read_witness,projection_digest,opaque_items,sealed_at)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """,scope.assignment().toString(),scope.department(),scope.archiveVersion(),scope.assignmentVersion(),scope.dutyVersion(),
                        scope.company(),scope.outgoing(),scope.receiver(),store.organization(),store.originMembership(),store.mappingRevision(),
                        store.business(),java.sql.Date.valueOf(store.businessDate()),scope.cutDigest(),witness,projection,data,Timestamp.from(at));
                if (wrote!=1) throw unavailable();
                currentTime(scope,permit);
            });
        } catch (DataAccessException | TransactionException invalid) { throw unavailable(); }
    }

    boolean bindFirstView(MarketingHandoffFirstView.Offer offer,MarketingHandoffFirstView.Permit permit,
            MarketingHandoffFirstView.Proof proof,MarketingHandoffFirstView.Trust trust,
            MarketingHandoffJointArchive.Snapshot privateArchive,MarketingHandoffEffectiveMove.Fact move) {
        var scope=MarketingHandoffFirstView.verify(offer,permit,trust,clock.instant());
        MarketingHandoffFirstView.verifyProof(offer,permit,proof,trust,clock.instant());
        if ((privateArchive==null)!=(move==null)) throw conflict();
        try {
            return Boolean.TRUE.equals(tx.execute(status->{
                var at=clock.instant();
                MarketingHandoffFirstView.verifyProof(offer,permit,proof,trust,at);
                var a=lockEvidence(MarketingHandoffEvidenceLedger.Kind.ASSIGNMENT,scope.company(),scope.outgoing());
                var d=lockEvidence(MarketingHandoffEvidenceLedger.Kind.DUTY,scope.company(),scope.receiver());
                var anchors=jdbc.query("""
                        SELECT case_ref,auth_event_id,scope_hash,assigner_user_id,duty_verifier_user_id,created_at,duty_ref
                        FROM marketing_handoff_move_case WHERE case_ref=? AND assignment_ref=? AND assignment_version=?
                            AND duty_ref=? AND duty_version=? AND company_id=? AND outgoing_user_id=? AND receiver_user_id=?
                            AND original_store_id=? AND original_membership_id=? LIMIT 2
                        """,(r,n)->anchor(r),scope.caseRef().toString(),a.ref().toString(),scope.assignmentVersion(),
                        d.ref().toString(),scope.dutyVersion(),scope.company(),scope.outgoing(),scope.receiver(),scope.originalStore(),scope.originalMembership());
                if (anchors.size()!=1) throw conflict();
                var anchor=anchors.get(0);
                if (!anchor.event().equals(scope.authEvent()) || !anchor.scopeHash().equals(scope.anchorHash())
                        || anchor.assigner()!=scope.assigner() || anchor.dutyVerifier()!=scope.dutyVerifier()
                        || anchor.formedAt().isBefore(cutover) || anchor.formedAt().isAfter(at)
                        || !validAnchor(anchor,a,d,a.ref(),scope.dutyVersion()) || a.version()!=scope.assignmentVersion() || d.version()!=scope.dutyVersion()
                        || a.company()!=scope.company() || d.company()!=scope.company() || a.outgoing()!=scope.outgoing() || d.outgoing()!=0
                        || a.receiver()!=scope.receiver() || d.receiver()!=scope.receiver() || a.broker()!=d.broker()
                        || !a.active(at) || !d.active(at)) throw conflict();
                var heads=jdbc.query("""
                        SELECT cut_version,item_hash,observed_at FROM marketing_handoff_joint_cut WHERE assignment_ref=? AND department_id=?
                        ORDER BY cut_version DESC LIMIT 1 FOR UPDATE
                        """,(r,n)->new Archive(r.getLong(1),r.getString(2),r.getTimestamp(3).toInstant()),a.ref().toString(),scope.archiveDepartment());
                if (heads.size()!=1 || heads.get(0).version()!=scope.archiveVersion() || !heads.get(0).digest().equals(scope.archiveHash())
                        || heads.get(0).observed().isBefore(anchor.formedAt()) || heads.get(0).observed().isAfter(at)) throw conflict();
                var combined=new TreeMap<String,String>();
                for (var item:proof.items()) addItem(combined,item.opaqueRef(),item.versionDigest());
                if (privateArchive!=null) {
                    // 不用当前任职反推素材归属；只看原经办在 Auth 调店生效前的私有导入账。
                    if (!privateArchive.ref().assignment().equals(a.ref()) || privateArchive.ref().department()!=scope.archiveDepartment()
                            || privateArchive.ref().version()!=scope.archiveVersion() || !privateArchive.digest().equals(scope.archiveHash())
                            || !privateArchive.observedAt().equals(heads.get(0).observed()) || !move.event().equals(anchor.event())
                            || move.company()!=scope.company() || move.outgoing()!=scope.outgoing() || move.originalStore()!=scope.originalStore()
                            || move.originalMembership()!=scope.originalMembership() || move.effectiveAt().isAfter(anchor.formedAt())) throw conflict();
                    var source=jdbc.query("""
                            SELECT image_uuid,content_hash FROM marketing_private_image_import
                            WHERE owner_user_id=? AND created_at<? ORDER BY image_uuid LIMIT 33
                            """,(r,n)->Map.entry(UUID.fromString(r.getString(1)),r.getString(2)),scope.outgoing(),Timestamp.from(move.effectiveAt()));
                    var originals=new HashMap<UUID,String>();
                    for (var row:source) if (originals.put(row.getKey(),row.getValue())!=null) throw conflict();
                    for (var item:privateFirstView(scope,privateArchive,originals)) addItem(combined,item.opaqueRef(),item.versionDigest());
                }
                // 两个已证切片都无正项才留待核；不能封成完整空案或打开确认。
                if (combined.isEmpty()) return false;
                String data=String.join("\n",combined.entrySet().stream().map(i->i.getKey()+":"+i.getValue()).toList());
                var day=heads.get(0).observed().atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate();
                String digest=projection(anchor,a.ref(),scope.archiveDepartment(),scope.archiveVersion(),scope.assignmentVersion(),scope.dutyVersion(),
                        scope.company(),scope.outgoing(),scope.receiver(),scope.originalStore(),scope.originalMembership(),scope.storeMapping(),
                        scope.storeBusiness(),day.toString(),scope.archiveHash(),data);
                var prior=jdbc.queryForList("""
                        SELECT projection_digest FROM marketing_handoff_participant_cut WHERE assignment_ref=? AND department_id=? AND archive_version=? FOR UPDATE
                        """,String.class,a.ref().toString(),scope.archiveDepartment(),scope.archiveVersion());
                if (!prior.isEmpty()) {
                    if (prior.size()!=1 || !digest.equals(prior.get(0))) throw conflict();
                    return true;
                }
                int wrote=jdbc.update("""
                        INSERT INTO marketing_handoff_participant_cut(assignment_ref,department_id,archive_version,assignment_version,
                            duty_version,company_id,outgoing_id,receiver_id,original_store_id,original_membership_id,original_mapping_version,
                            original_business_store_id,original_business_date,archive_digest,auth_read_witness,projection_digest,opaque_items,sealed_at)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """,a.ref().toString(),scope.archiveDepartment(),scope.archiveVersion(),scope.assignmentVersion(),scope.dutyVersion(),
                        scope.company(),scope.outgoing(),scope.receiver(),scope.originalStore(),scope.originalMembership(),scope.storeMapping(),
                        scope.storeBusiness(),java.sql.Date.valueOf(day),scope.archiveHash(),hash(permit.signature()),digest,data,Timestamp.from(at));
                if (wrote!=1) throw unavailable();
                MarketingHandoffFirstView.verifyProof(offer,permit,proof,trust,clock.instant());
                return true;
            }));
        } catch (DataAccessException | TransactionException invalid) { throw unavailable(); }
    }

    static List<ListingDraftItemsEvidence.Item> privateFirstView(MarketingHandoffFirstView.Scope scope,
            MarketingHandoffJointArchive.Snapshot snapshot,Map<UUID,String> originals) {
        if (originals.size()>32) throw conflict();
        var rows=new HashMap<UUID,com.bkanent.marketing.draft.MarketingOwnedMaterialInventory.Entry>();
        for (var asset:snapshot.payload().materials()) {
            if (!originals.containsKey(asset.id())) continue;
            // 当前是私有不等于从未使用。只采不可发布的外部私有导入，跨账撞号也不接受。
            if (!"EXTERNAL_UPLOAD".equals(asset.kind()) || !asset.privateForReceipt() || asset.head().version()!=1
                    || !asset.head().hash().equals(originals.get(asset.id())) || rows.put(asset.id(),asset)!=null) throw conflict();
        }
        if (rows.size()!=originals.size()) throw conflict();
        return rows.values().stream().map(asset->{
            // 仅投影本案本版摘要；不返回源 UUID、原图摘要、作者、地址、谱系或图片内容。
            String opaque=hash("handoff-private-import-ref-v1\n"+scope.digest()+"\n"+asset.id());
            return new ListingDraftItemsEvidence.Item(opaque,
                    hash("handoff-private-import-version-v1\n"+opaque+"\n"+asset.head().version()+"\n"+asset.head().hash()));
        }).toList();
    }

    private static void addItem(Map<String,String> rows,String opaque,String digest) {
        if (!sha(opaque) || !sha(digest) || rows.size()>=64 || rows.putIfAbsent(opaque,digest)!=null) throw conflict();
    }

    Frozen readForMember(UUID caseRef,long version,long company,long actor) {
        try {
            return Objects.requireNonNull(read.execute(status->{
                var rows=jdbc.query("""
                        SELECT c.case_ref,c.auth_event_id,c.scope_hash,c.assigner_user_id,c.duty_verifier_user_id,c.created_at,
                               p.assignment_ref,p.department_id,p.assignment_version,p.duty_version,p.outgoing_id,p.receiver_id,p.original_store_id,
                               p.original_membership_id,p.original_mapping_version,p.original_business_store_id,p.original_business_date,
                               p.archive_digest,p.projection_digest,p.opaque_items,c.duty_ref
                        FROM marketing_handoff_move_case c
                        JOIN marketing_handoff_participant_cut p ON p.assignment_ref=c.assignment_ref AND p.assignment_version=c.assignment_version
                            AND p.duty_version=c.duty_version AND p.company_id=c.company_id AND p.outgoing_id=c.outgoing_user_id
                            AND p.receiver_id=c.receiver_user_id AND p.original_store_id=c.original_store_id AND p.original_membership_id=c.original_membership_id
                        JOIN marketing_handoff_joint_cut a ON a.assignment_ref=p.assignment_ref AND a.department_id=p.department_id
                            AND a.cut_version=p.archive_version AND a.item_hash=p.archive_digest
                        WHERE c.case_ref=? AND c.created_at>=? AND c.created_at<=p.sealed_at AND c.created_at<=a.observed_at
                          AND p.archive_version=? AND p.company_id=? AND (p.outgoing_id=? OR p.receiver_id=?)
                          AND NOT EXISTS (SELECT 1 FROM marketing_handoff_joint_cut newer WHERE newer.assignment_ref=p.assignment_ref
                              AND newer.department_id=p.department_id AND newer.cut_version>p.archive_version)
                        LIMIT 2
                        """,(r,n)->new Frozen(anchor(r),UUID.fromString(r.getString(7)),r.getLong(8),r.getLong(9),r.getLong(10),
                                r.getLong(11),r.getLong(12),r.getLong(13),r.getLong(14),r.getLong(15),r.getLong(16),
                                r.getDate(17).toLocalDate().toString(),r.getString(18),r.getString(19),r.getString(20)),
                        caseRef.toString(),Timestamp.from(cutover),version,company,actor,actor);
                if (rows.size()!=1) throw denied();
                var frozen=rows.get(0);
                var a=latestEvidence(MarketingHandoffEvidenceLedger.Kind.ASSIGNMENT,company,frozen.outgoing(),false);
                var d=latestEvidence(MarketingHandoffEvidenceLedger.Kind.DUTY,company,frozen.receiver(),false);
                // 指派与当班印章换人、撤回、升版或过期，旧读结果立即作废。
                var now=clock.instant();
                if (!frozen.anchor().ref().equals(caseRef) || frozen.anchor().formedAt().isAfter(now)
                        || !validAnchor(frozen.anchor(),a,d,frozen.assignment(),frozen.dutyVersion())
                        || a.version()!=frozen.assignmentVersion() || d.version()!=frozen.dutyVersion()
                        || a.company()!=company || d.company()!=company || a.outgoing()!=frozen.outgoing() || d.outgoing()!=0
                        || a.receiver()!=frozen.receiver() || d.receiver()!=frozen.receiver() || a.broker()!=d.broker()
                        || !a.active(now) || !d.active(now)) throw denied();
                // 绑定新案号、真实事件及指派来源摘要；旧摘要即使能联表也不得对外回读。
                if (!frozen.projectionDigest().equals(projection(frozen.anchor(),frozen.assignment(),frozen.department(),version,
                        frozen.assignmentVersion(),frozen.dutyVersion(),company,frozen.outgoing(),frozen.receiver(),frozen.store(),
                        frozen.membership(),frozen.mapping(),frozen.storeBusiness(),frozen.businessDate(),frozen.archiveDigest(),frozen.items()))) throw denied();
                return frozen;
            }));
        } catch (DataAccessException | TransactionException failure) { throw unavailable(); }
    }

    private Evidence lockEvidence(MarketingHandoffEvidenceLedger.Kind kind,long company,long anchor) {
        return latestEvidence(kind,company,anchor,true);
    }

    private Evidence latestEvidence(MarketingHandoffEvidenceLedger.Kind kind,long company,long anchor,boolean lock) {
        var id=MarketingHandoffEvidenceLedger.canonicalKey(kind,company,anchor).ref();
        var rows=jdbc.query("""
                SELECT evidence_version,company_id,outgoing_user_id,receiver_user_id,receiver_broker_id,
                    valid_from,expires_at,revoked,administrator_id,evidence_code FROM marketing_handoff_evidence
                WHERE evidence_kind=? AND evidence_ref=? ORDER BY evidence_version DESC LIMIT 1
                """+(lock?" FOR UPDATE":""),(r,n)->new Evidence(id,r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getLong(5),
                        r.getTimestamp(6).toInstant(),r.getTimestamp(7).toInstant(),r.getBoolean(8),r.getLong(9),r.getString(10)),kind.name(),id.toString());
        if (rows.size()!=1) throw lock?conflict():denied();
        return rows.get(0);
    }

    private static CaseAnchor anchor(java.sql.ResultSet r) throws java.sql.SQLException {
        return new CaseAnchor(UUID.fromString(r.getString(1)),UUID.fromString(r.getString(2)),r.getString(3),
                r.getLong(4),r.getLong(5),r.getTimestamp(6).toInstant(),UUID.fromString(r.getString("duty_ref")));
    }
    private static boolean validAnchor(CaseAnchor anchor,Evidence a,Evidence d,UUID assignment,long dutyVersion) {
        return !anchor.ref().equals(assignment) && sha(anchor.scopeHash()) && a.ref().equals(assignment)
                && anchor.assigner()==a.administrator() && anchor.dutyVerifier()==d.administrator() && anchor.dutyRef().equals(d.ref())
                && MarketingHandoffEffectiveMove.assignmentCode(anchor.event(),dutyVersion).equals(a.code())
                && MarketingHandoffEffectiveMove.dutyCode(anchor.event()).equals(d.code());
    }
    private static String projection(CaseAnchor anchor,UUID assignment,long department,long version,long assignmentVersion,long dutyVersion,
            long company,long outgoing,long receiver,long originalStore,long originalMembership,long mapping,long businessStore,
            String date,String cutHash,String data) {
        return hash(String.join("\n","CUSTOMER_OPEN_INQUIRY_MOVE_CASE_PARTIAL_V2",anchor.ref().toString(),anchor.event().toString(),
                anchor.scopeHash(),assignment.toString(),Long.toString(department),Long.toString(version),Long.toString(assignmentVersion),
                Long.toString(dutyVersion),Long.toString(company),Long.toString(outgoing),Long.toString(receiver),Long.toString(originalStore),
                Long.toString(originalMembership),Long.toString(mapping),Long.toString(businessStore),date,cutHash,data));
    }

    private Instant currentTime(HandoffFinalizeCaseEvidence.Case scope,HandoffFinalizeCaseEvidence.ReadPermit permit) {
        var at=clock.instant(); long now=at.getEpochSecond();
        if (now<permit.issuedAt() || now>=permit.expiresAt() || now>=scope.expiresAt()) throw new AuthzException(AuthzErrorCode.EXPIRED);
        return at;
    }

    private static boolean sha(String value) { return value!=null && value.matches("[0-9a-f]{64}"); }
    private static String hash(String value) { return AuthzCanonicalHash.bodyHash(value.getBytes(StandardCharsets.US_ASCII)); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    record Frozen(CaseAnchor anchor,UUID assignment,long department,long assignmentVersion,long dutyVersion,long outgoing,long receiver,long store,long membership,
                  long mapping,long storeBusiness,String businessDate,String archiveDigest,String projectionDigest,String items) {
        @Override public String toString() { return "HandoffParticipantCut[受限]"; }
    }
    private record CaseAnchor(UUID ref,UUID event,String scopeHash,long assigner,long dutyVerifier,Instant formedAt,UUID dutyRef) { }
    private record Archive(long version,String digest,Instant observed) { }
    private record Evidence(UUID ref,long version,long company,long outgoing,long receiver,long broker,Instant from,Instant to,boolean revoked,
                            long administrator,String code) {
        private boolean active(Instant now) { return !revoked && !now.isBefore(from) && now.isBefore(to); }
    }
}
