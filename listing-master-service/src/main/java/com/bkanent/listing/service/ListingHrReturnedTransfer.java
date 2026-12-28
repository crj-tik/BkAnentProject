package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** 续办命令使用实际的人，原草稿、签约及退回前件仍用各自历史办理人。 */
final class ListingHrReturnedTransfer {
    static final String SWITCH="handoff.hr-rehearsal.listing-linked-returned-transfer-enabled";
    private final boolean nativeDay;
    private final JdbcTemplate jdbc;
    private final HrHandoffEffectiveVisibilityRpc central;
    private final Pin marketing;
    private final String keyId;
    private final PrivateKey key;
    private final Clock clock;
    private final ListingHrSuccessorHandler successors;
    ListingHrReturnedTransfer(JdbcTemplate jdbc,HrHandoffEffectiveVisibilityRpc central,Pin marketing,String keyId,PrivateKey key,Clock clock) {
        this(jdbc,central,marketing,keyId,key,clock,false);
    }
    ListingHrReturnedTransfer(JdbcTemplate jdbc,HrHandoffEffectiveVisibilityRpc central,Pin marketing,String keyId,PrivateKey key,Clock clock,boolean nativeDay) {
        this.jdbc=jdbc; this.central=central; this.marketing=marketing; this.keyId=keyId; this.key=key; this.clock=clock;this.nativeDay=nativeDay;
        successors=new ListingHrSuccessorHandler(jdbc,central,keyId,marketing,key,clock);
    }
    record Origin(long listing,String signing,String approval,String hold,long signingRevision,String returned,String submission,
                  long evidenceRevision,String material,long actor,long broker,String commitment) { }
    boolean successorEnabled(){return nativeDay;}
    Origin origin(Target t,long listing,String signing,String expectedReturn) {
        var c=chain(listing,signing,false);
        long original=c==null?t.source().outgoing():c.head().original();
        var raw=original(t,listing,signing,expectedReturn,original);
        if(c==null)return raw;
        if(raw==null||raw.broker()!=c.head().originalBroker())throw conflict();
        return new Origin(raw.listing(),raw.signing(),raw.approval(),raw.hold(),raw.signingRevision(),raw.returned(),raw.submission(),
                raw.evidenceRevision(),raw.material(),raw.actor(),raw.broker(),HrHandoffCompletionEvidence.digest(raw.commitment()+"\n"+successors.predecessor(t,c)));
    }
    private Origin original(Target t,long listing,String signing,String expectedReturn,long originalActor){
        var rows=jdbc.query("""
                SELECT l.id,r.signing_id,s.approval_id,s.hold_id,s.signing_revision,x.return_id,s.submission_id,s.evidence_revision,
                       s.content_digest,s.actor_user_id,s.broker_id,p.receipt_digest,
                       f.receipt_digest,c.receipt_digest,f.operation_digest,c.operation_digest,f.material_digest,c.material_digest
                FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.actor_user_id=r.actor_user_id
                JOIN listing_info l ON l.id=d.listing_id AND l.deleted=0 AND l.status='ON_SALE' AND l.owner_user_id=r.actor_user_id
                    AND l.owner_customer_id=d.seller_profile_id AND l.broker_id=d.broker_id
                JOIN %s p ON p.listing_id=l.id AND p.company_id=r.registered_company_id AND p.%s=?
                    AND p.listing_version=0 AND p.verified_at_epoch>0%s
                JOIN listing_signing_primary_hold h ON h.listing_id=l.id AND h.signing_id=r.signing_id AND h.hold_id=r.initial_hold_id
                JOIN listing_signing_approval a ON a.listing_id=l.id AND a.signing_id=r.signing_id AND a.hold_id=h.hold_id
                    AND a.revision_after=r.registration_revision
                JOIN listing_transfer_submission s ON s.listing_id=l.id AND s.signing_id=r.signing_id AND s.signing_revision=r.registration_revision
                    AND s.approval_id=a.approval_id AND s.hold_id=h.hold_id AND s.actor_user_id=r.actor_user_id AND s.broker_id=d.broker_id
                JOIN listing_transfer_return x ON x.submission_id=s.submission_id AND x.listing_id=l.id AND x.signing_id=r.signing_id
                    AND x.evidence_revision=s.evidence_revision AND x.actor_user_id<>s.actor_user_id AND x.returned_ms>=s.submitted_ms
                LEFT JOIN listing_transfer_first_day_store_origin f ON f.submission_id=s.submission_id AND f.listing_id=s.listing_id
                    AND f.signing_id=s.signing_id AND f.approval_id=s.approval_id AND f.hold_id=s.hold_id AND f.signing_revision=s.signing_revision
                    AND f.evidence_revision=s.evidence_revision AND f.actor_user_id=s.actor_user_id AND f.broker_id=s.broker_id AND f.command_id=s.request_id
                    AND f.company_id=r.registered_company_id AND f.current_store_org_id=p.%s AND f.current_store_business_id=p.%s
                    AND f.verified_at_epoch>0 AND s.evidence_revision=1
                LEFT JOIN listing_transfer_correction_day_store_origin c ON c.submission_id=s.submission_id AND c.listing_id=s.listing_id
                    AND c.signing_id=s.signing_id AND c.approval_id=s.approval_id AND c.hold_id=s.hold_id AND c.signing_revision=s.signing_revision
                    AND c.evidence_revision=s.evidence_revision AND c.actor_user_id=s.actor_user_id AND c.broker_id=s.broker_id AND c.command_id=s.request_id
                    AND c.company_id=r.registered_company_id AND c.current_store_org_id=p.%s AND c.current_store_business_id=p.%s
                    AND c.verified_at_epoch>0 AND s.evidence_revision>1
                WHERE l.id=? AND r.signing_id=? AND r.registered_company_id=? AND r.actor_user_id=? AND x.return_id=? AND r.status='APPROVED'
                  AND NOT EXISTS (SELECT 1 FROM listing_transfer_submission n WHERE n.signing_id=r.signing_id AND n.evidence_revision>s.evidence_revision)
                  AND NOT EXISTS (SELECT 1 FROM listing_transfer_completion done WHERE done.signing_id=r.signing_id)
                  AND NOT EXISTS (SELECT 1 FROM listing_transfer_termination dead WHERE dead.signing_id=r.signing_id) LIMIT 2
                """.formatted(nativeDay?"listing_registration_day_store_origin":"listing_registration_store_origin",
                        nativeDay?"current_store_org_id":"store_org_id",
                        nativeDay?" AND p.actor_user_id=r.actor_user_id AND p.broker_id=d.broker_id":"",
                        nativeDay?"current_store_org_id":"store_org_id",nativeDay?"current_store_business_id":"store_business_id",
                        nativeDay?"current_store_org_id":"store_org_id",nativeDay?"current_store_business_id":"store_business_id"),(r,n)->{
            String first=r.getString(13),corrected=r.getString(14),receipt=first==null?corrected:first;
            String operation=first==null?r.getString(16):r.getString(15);
            var rawMaterial=r.getBytes(9);
            if ((first==null)==(corrected==null) || !hash(receipt) || !hash(operation) || !hash(r.getString(12))
                    || rawMaterial==null || rawMaterial.length!=32) throw conflict();
            String material=HexFormat.of().formatHex(rawMaterial);
            if (!material.equals(r.getString(first==null?18:17))) throw conflict();
            var exact=new ArrayList<String>();
            for(int i=1;i<=12;i++) exact.add(i==9?material:r.getString(i));
            exact.add(receipt);exact.add(operation);
            return new Origin(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),r.getLong(5),r.getString(6),r.getString(7),r.getLong(8),
                    material,r.getLong(10),r.getLong(11),HrHandoffCompletionEvidence.digest(String.join("\n",exact)));
        },t.originalStore(),listing,signing,t.source().company(),originalActor,expectedReturn);
        if(rows.size()!=1)return null;
        var hit=rows.get(0);if(!nativeDay)return hit;
        var f=forward(t,hit);if(f==null)return null;
        return new Origin(hit.listing(),hit.signing(),hit.approval(),hit.hold(),hit.signingRevision(),hit.returned(),hit.submission(),
                hit.evidenceRevision(),hit.material(),hit.actor(),hit.broker(),
                HrHandoffCompletionEvidence.digest(hit.commitment()+"\n"+String.join("\n",f)));
    }
    record Admitted(Origin origin,String draft,String closedApplication) {}
    List<Admitted> bounded(Target t,ListingHrRegisteredProperty property){return bounded(t,property,null,Set.of());}
    List<Admitted> boundedPage(Target t,ListingHrRegisteredProperty property,List<String> selected){
        if(selected==null||selected.isEmpty()||selected.size()>HrHandoffJdbcPages.PAGE_SIZE
                ||!selected.equals(selected.stream().distinct().sorted().toList()))throw conflict();
        return bounded(t,property,selected,Set.of());
    }
    List<Admitted> boundedExceptConsumed(Target t,ListingHrRegisteredProperty property,Set<String> consumed){
        return bounded(t,property,null,consumed);
    }
    private List<Admitted> bounded(Target t,ListingHrRegisteredProperty property,List<String> selected,Set<String> consumed) {
        var args=new java.util.ArrayList<Object>(List.of(t.source().outgoing(),t.source().outgoing(),t.source().outgoing()));
        var exactFilter=selected==null?"":" AND s.signing_id IN ("+String.join(",",java.util.Collections.nCopies(selected.size(),"?"))+")";
        if(selected!=null)args.addAll(selected);
        // 枚举原经办人真实退回的候选；任何额外原始未结行仍由整域逐表检查，不能因已有一条就被排除。
        var keys=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
            SELECT s.listing_id,s.signing_id,x.return_id FROM listing_transfer_submission s
             JOIN listing_transfer_return x ON x.submission_id=s.submission_id AND x.listing_id=s.listing_id
                 AND x.signing_id=s.signing_id AND x.evidence_revision=s.evidence_revision
            WHERE (s.actor_user_id=? OR EXISTS(SELECT 1 FROM listing_hr_transfer_handler h
                WHERE h.signing_id=s.signing_id AND h.next_actor=?)
              OR EXISTS(SELECT 1 FROM listing_hr_successor_handler h WHERE h.member_kind='RETURNED_TRANSFER'
                AND h.stable_id=s.signing_id AND h.next_actor=?))
            AND NOT EXISTS (SELECT 1 FROM listing_transfer_submission n WHERE n.signing_id=s.signing_id AND n.evidence_revision>s.evidence_revision)
            """+exactFilter+" ORDER BY s.listing_id,s.signing_id /* HR_PAGE */",
            (r,n)->List.of(r.getString(1),r.getString(2),r.getString(3)),args.toArray());
        if(property==null&&!keys.isEmpty())throw conflict();
        var exact=new java.util.ArrayList<Admitted>();
        for(var k:keys){
            long listing=Long.parseLong(k.get(0));
            var c=chain(listing,k.get(1),false);
            if(c!=null&&c.head().current()!=t.source().outgoing()){successors.requireComplete(c.head());continue;}
            var o=origin(t,listing,k.get(1),k.get(2));
            if(o==null)throw conflict();
            var f=forward(t,o);if(f==null)throw conflict();
            exact.add(new Admitted(o,f.get(0),property.closedOriginalApplication(t,o.listing(),o.actor())));
        }
        if(selected!=null){
            if(!exact.stream().map(x->x.origin().signing()).sorted().toList().equals(selected))throw conflict();
            return List.copyOf(exact);
        }
        var previous=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
            SELECT DISTINCT listing_id,signing_id FROM listing_hr_transfer_handler WHERE next_actor=?
            UNION SELECT DISTINCT listing_id,stable_id FROM listing_hr_successor_handler
             WHERE member_kind='RETURNED_TRANSFER' AND next_actor=? ORDER BY listing_id,signing_id /* HR_PAGE */
            """,(r,n)->new String[]{r.getString(1),r.getString(2)},t.source().outgoing(),t.source().outgoing());
        for(var h:previous){
            var c=chain(Long.parseLong(h[0]),h[1],false);if(c==null)throw conflict();
            if(!consumed.contains(h[1])&&c.head().current()==t.source().outgoing()&&exact.stream().noneMatch(x->x.origin().signing().equals(h[1])))throw conflict();
            successors.requireComplete(c.head());
        }
        return List.copyOf(exact);
    }
    private List<String> forward(Target t,Origin hit){
        if(hit.evidenceRevision()!=1)return null; // 不将此前多轮补件假定为已交代。
        var rows=jdbc.query("""
            SELECT d.draft_id,p.receipt_digest,g.receipt_digest,z.receipt_digest,f.receipt_digest,z.draft_digest,z.declaration_digest,z.party_proof_digest,
                   a.request_hash,x.request_hash,d0.authority_digest,t0.authority_digest,l0.authority_digest
             FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.actor_user_id=r.actor_user_id
             JOIN listing_registration_day_store_origin p ON p.listing_id=d.listing_id AND p.company_id=r.registered_company_id
                 AND p.actor_user_id=d.actor_user_id AND p.broker_id=d.broker_id AND p.verified_at_epoch>0 AND p.listing_version=0
             JOIN listing_signing_draft_day_store_origin g ON g.draft_id=d.draft_id AND g.listing_id=p.listing_id AND g.listing_version=d.listing_version
                 AND g.actor_user_id=d.actor_user_id AND g.broker_id=d.broker_id AND g.company_id=p.company_id AND g.command_id=d.request_id
                 AND g.current_store_org_id=p.current_store_org_id AND g.current_store_business_id=p.current_store_business_id AND g.verified_at_epoch>0
             JOIN listing_signing_single_submission_day_store_origin z ON z.signing_id=r.signing_id AND z.draft_id=d.draft_id AND z.hold_id=r.initial_hold_id
                 AND z.listing_id=p.listing_id AND z.listing_version=d.listing_version AND z.actor_user_id=r.actor_user_id AND z.broker_id=d.broker_id
                 AND z.company_id=p.company_id AND z.command_id=r.request_id AND z.current_store_org_id=p.current_store_org_id
                 AND z.current_store_business_id=p.current_store_business_id AND z.verified_at_epoch>0
             JOIN listing_signing_approval a ON a.approval_id=? AND a.signing_id=r.signing_id AND a.hold_id=z.hold_id
                 AND a.listing_id=p.listing_id AND a.revision_before=1 AND a.revision_after=2 AND r.registration_revision=2
                 AND a.facts_revision=1 AND a.actor_user_id<>r.actor_user_id AND a.listing_version=d.listing_version
             JOIN listing_transfer_first_day_store_origin f ON f.submission_id=? AND f.signing_id=r.signing_id AND f.approval_id=a.approval_id
                 AND f.hold_id=z.hold_id AND f.current_store_org_id=p.current_store_org_id AND f.company_id=p.company_id AND f.verified_at_epoch>0
             JOIN listing_transfer_submission s ON s.submission_id=f.submission_id AND s.submitted_ms>=a.approved_ms
             JOIN listing_transfer_return x ON x.return_id=? AND x.submission_id=f.submission_id AND x.actor_user_id<>r.actor_user_id
             JOIN listing_hr_scope_admission d0 ON d0.kind='DRAFT' AND CAST(d0.entry_id AS BINARY)=CAST(d.draft_id AS BINARY)
                 AND d0.actor_id=d.actor_user_id AND d0.company_id=p.company_id AND d0.original_store=p.current_store_org_id
             JOIN listing_hr_scope_admission t0 ON t0.kind='TRANSFER' AND CAST(t0.entry_id AS BINARY)=CAST(s.submission_id AS BINARY)
                 AND t0.actor_id=s.actor_user_id AND t0.company_id=p.company_id AND t0.original_store=p.current_store_org_id
             JOIN listing_hr_scope_admission l0 ON l0.kind='LISTING' AND CAST(l0.entry_id AS BINARY)=CAST(CAST(p.listing_id AS CHAR) AS BINARY)
                 AND l0.actor_id=r.actor_user_id AND l0.company_id=p.company_id AND l0.original_store=p.current_store_org_id
            WHERE r.signing_id=? AND r.actor_user_id=? AND p.listing_id=? AND p.company_id=? AND p.current_store_org_id=?
               AND p.current_membership_id>0 AND p.current_mapping_version>0
               AND NOT EXISTS(SELECT 1 FROM listing_signing_collaboration_registration c WHERE c.signing_id=r.signing_id)
               AND NOT EXISTS(SELECT 1 FROM listing_signing_cancellation c WHERE c.signing_id=r.signing_id)
            LIMIT 2
            """,(r,n)->{
                var proof=new ArrayList<String>();proof.add(r.getString(1));
                for(int i=2;i<=13;i++){
                    String v;
                    if(i==9||i==10){var raw=r.getBytes(i); v=raw==null?null:HexFormat.of().formatHex(raw);}
                    else v=r.getString(i);
                    if(!hash(v))throw conflict();proof.add(v);
                }
                return List.copyOf(proof);
            },hit.approval(),hit.submission(),hit.returned(),hit.signing(),hit.actor(),hit.listing(),t.source().company(),t.originalStore());
        return rows.size()==1?rows.get(0):null;
    }
    // 调用方必须是已对同案正本与全域阶段验签的域 writer；此方法本身不导出、也不签整域票。
    String persistVerified(Target target,Origin expected,long broker,String prior,boolean applying) {
        return persistVerified(target,expected,broker,prior,applying,null,null);
    }
    String persistVerified(Target target,Origin expected,long broker,String prior,boolean applying,String aggregate,UserSeal activation) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                || org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                || !Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE).equals(
                       org.springframework.transaction.support.TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                || target==null || expected==null || broker<=0 || broker==expected.broker()
                || jdbc.queryForList("SELECT id FROM listing_info WHERE id=? AND deleted=0 FOR UPDATE",Long.class,expected.listing()).size()!=1) throw conflict();
        var c=chain(expected.listing(),expected.signing(),true);
        if(c!=null&&!c.head().caseRef().equals(target.source().caseRef())){
            if(!expected.equals(origin(target,expected.listing(),expected.signing(),expected.returned()))||applying!=(aggregate!=null))throw conflict();
            if(applying&&(c.pending()==null||!prior.equals(c.pending().member().prepared())))throw conflict();
            return successors.persist(target,c,UUID.fromString(expected.signing()),expected.commitment(),broker,aggregate,activation);
        }
        var h=base(expected.listing(),expected.signing(),true);
        var prep=HrHandoffCompletionEvidence.digest("listing-returned-transfer-prepare-v1\n"+target.binding()+"\n"+expected.commitment()+"\n"+broker);
        var effect=HrHandoffCompletionEvidence.digest("listing-returned-transfer-apply-v1\n"+prep);
        if (h!=null && (!h.exactFields(target,expected,broker) || !prep.equals(h.preparedId()))) throw conflict();
        if (applying && (h==null || !prep.equals(prior))) throw conflict();
        if (applying && h.effect()!=null) { if (!effect.equals(h.effect())) throw conflict(); return effect; }
        if (!expected.equals(origin(target,expected.listing(),expected.signing(),expected.returned()))) throw conflict();
        if (!applying) {
            if (h==null && jdbc.update("""
                    INSERT INTO listing_hr_transfer_handler(signing_id,listing_id,case_ref,version_no,target_digest,source_digest,prepared_id,company_id,
                      original_store_id,original_actor,original_broker,next_actor,next_broker,approval_id,hold_id,registration_revision,return_id,
                      prior_submission_id,prior_evidence_revision,prior_material_digest) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,expected.signing(),expected.listing(),target.source().caseRef().toString(),target.version(),target.binding(),expected.commitment(),prep,
                    target.source().company(),target.originalStore(),expected.actor(),expected.broker(),target.source().receiver(),broker,expected.approval(),expected.hold(),
                    expected.signingRevision(),expected.returned(),expected.submission(),expected.evidenceRevision(),expected.material())!=1) throw conflict();
            return prep;
        }
        if (jdbc.update("UPDATE listing_hr_transfer_handler SET effect_id=? WHERE signing_id=? AND case_ref=? AND version_no=? AND prepared_id=? AND effect_id IS NULL",
                effect,expected.signing(),target.source().caseRef().toString(),target.version(),prep)!=1) throw conflict();
        return effect;
    }
    private static boolean hash(String s) { return s!=null && s.matches("[0-9a-f]{64}"); }
    record Handler(long listing,String signing,UUID caseRef,long version,String target,String effect,long company,long store,
                   long originalActor,long originalBroker,long actor,long broker,String approval,String hold,long registrationRevision,
                   String returned,String submission,long evidenceRevision,String content,String sourceDigest,String preparedId) {
        boolean exactFields(Target t,Origin o,long b){return caseRef.equals(t.source().caseRef()) && version==t.version() && target.equals(t.binding())
                && sourceDigest.equals(o.commitment()) && actor==t.source().receiver() && broker==b;}
    }
    String preparedId(Target t,Origin o){
        var c=chain(o.listing(),o.signing(),true);
        if(c!=null){
            successors.predecessor(t,c);var p=c.pending();
            if(p==null||!p.member().source().equals(o.commitment()))throw conflict();
            return p.member().prepared();
        }
        var h=base(o.listing(),o.signing(),true);if(h==null)throw conflict();return h.preparedId();
    }
    private HrHandoffLocalPartialPreparation partial;
    void bindPartial(HrHandoffLocalPartialPreparation value){if(partial!=null)throw conflict();partial=Objects.requireNonNull(value);}
    Handler lookup(long listing,String signing,boolean lock){
        if(lock&&partial!=null)partial.allowResource(new HrHandoffLocalPartialPreparation.Resource("RETURNED_TRANSFER",listing+":"+signing));
        var first=base(listing,signing,lock);if(first==null||first.effect()==null)return first;
        var c=chain(listing,signing,lock);if(c==null)return first;
        if(lock)successors.fence(c,true); // 普通续办不能在新案准备时写。
        else successors.fence(c,false);
        var h=c.head();
        return new Handler(listing,signing,h.caseRef(),h.version(),h.target(),h.effect(),first.company(),h.store(),h.original(),
                h.originalBroker(),h.current(),h.broker(),first.approval(),first.hold(),first.registrationRevision(),first.returned(),
                first.submission(),first.evidenceRevision(),first.content(),h.source(),h.prepared());
    }
    private ListingHrSuccessorHandler.Chain chain(long listing,String signing,boolean lock){
        if(!nativeDay)return null;
        var h=base(listing,signing,lock);if(h==null||h.effect()==null)return null;
        var root=new ListingHrSuccessorHandler.Member(ListingHrEffectMembership.Kind.RETURNED_TRANSFER,signing,listing,h.caseRef(),h.version(),h.target(),
            UUID.fromString(signing),h.originalActor(),h.originalBroker(),h.store(),h.actor(),h.broker(),h.sourceDigest(),h.preparedId(),h.effect());
        return successors.chain(root,lock);
    }
    ListingHrSuccessorHandler.Member inherited(long listing,String signing,long company,String approval,String hold,long revision){
        var original=base(listing,signing,false);if(original==null)return null;
        if(original.company()!=company||original.effect()==null||!original.approval().equals(approval)||!original.hold().equals(hold)
           ||original.registrationRevision()!=revision)throw conflict();
        var c=chain(listing,signing,false);if(c==null||c.pending()!=null)throw conflict();
        successors.requireComplete(c.head());return c.head();
    }
    private Handler base(long listing,String signing,boolean lock) {
        var found=jdbc.query("""
                SELECT listing_id,signing_id,case_ref,version_no,target_digest,effect_id,company_id,original_store_id,original_actor,original_broker,
                  next_actor,next_broker,approval_id,hold_id,registration_revision,return_id,prior_submission_id,prior_evidence_revision,prior_material_digest,source_digest,prepared_id
                FROM listing_hr_transfer_handler WHERE listing_id=? AND signing_id=?
                """+(lock?" FOR UPDATE":""),(r,n)->new Handler(r.getLong(1),r.getString(2),UUID.fromString(r.getString(3)),r.getLong(4),r.getString(5),r.getString(6),
                r.getLong(7),r.getLong(8),r.getLong(9),r.getLong(10),r.getLong(11),r.getLong(12),r.getString(13),r.getString(14),r.getLong(15),r.getString(16),
                r.getString(17),r.getLong(18),r.getString(19),r.getString(20),r.getString(21)),listing,signing);
        if (found.size()>1) throw conflict(); return found.isEmpty()?null:found.get(0);
    }
    void requireAssigned(Handler h,long actualActor,long actualBroker) {
        if (h.effect()==null) throw conflict();
        if (h.actor()!=actualActor || h.broker()!=actualBroker
                || !Long.valueOf(h.company()).equals(AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY))
                || !Long.valueOf(h.store()).equals(AuthzRequestScope.businessIdentity(AuthzContract.ORG_STORE_IDENTITY))) throw denied();
        var aggregate=new ListingHrEffectMembership(jdbc).require(h.caseRef(),h.version(),h.target(),
                new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.RETURNED_TRANSFER,h.listing(),UUID.fromString(h.signing()),h.effect()));
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.LISTING,h.caseRef(),h.version(),h.target(),aggregate,clock.instant(),keyId,key);
        var proof=central.check(q); if(proof==null) throw conflict(); proof.verify(q,marketing,clock.instant());
    }
    void requireIndependentMutationOpen(long listing,String signing){
        if(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                ||org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly())throw conflict();
        if(partial!=null)partial.allowResource(new HrHandoffLocalPartialPreparation.Resource("RETURNED_TRANSFER",listing+":"+signing));
        var c=chain(listing,signing,true);
        if(c!=null){successors.fence(c,true);return;}
        var h=base(listing,signing,true);if(h==null)return;
        var members=new ListingHrEffectMembership(jdbc);
        var m=new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.RETURNED_TRANSFER,listing,UUID.fromString(signing),
                h.effect()==null?h.preparedId():h.effect());
        var r=h.effect()==null?members.requirePrepared(h.caseRef(),h.version(),h.target(),m):members.require(h.caseRef(),h.version(),h.target(),m);
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(h.effect()==null?HrHandoffEffectiveVisibilityRpc.Purpose.RELEASE_PREPARED:
               HrHandoffEffectiveVisibilityRpc.Purpose.VISIBLE_AFTER_COMPLETE,Domain.LISTING,h.caseRef(),h.version(),h.target(),r,clock.instant(),keyId,key);
        var proof=central.check(q);
        if(proof==null)throw conflict();
        proof.verify(q,marketing,clock.instant());
        if(h.effect()==null&&jdbc.update("""
              DELETE FROM listing_hr_transfer_handler WHERE signing_id=? AND listing_id=? AND case_ref=? AND version_no=?
               AND target_digest=? AND prepared_id=? AND effect_id IS NULL
              """,signing,listing,h.caseRef().toString(),h.version(),h.target(),h.preparedId())!=1)throw conflict();
    }
    void excludeActualReviewer(long listing,String signing,long reviewer) {
        var h=lookup(listing,signing,false);
        // 尚未完事也不让明确指定的接手者以专项身份审核这笔工作；原参与人门槛由调用方保留。
        if (h!=null && (reviewer==h.originalActor() || reviewer==h.actor())) throw denied();
    }
    void recordActualCorrection(Handler h,String submission,String returned,String priorSubmission,long priorRevision,String priorDigest) {
        // 事务中只引用实际 2350 通过的补正：原办件和新提交保持两条事实，不用旧 Auth 票替代。
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) throw denied();
        var exact=jdbc.query("""
                SELECT n.submission_id,n.content_digest,p.material_digest FROM listing_transfer_submission n JOIN listing_transfer_correction_day_store_origin p ON p.submission_id=n.submission_id
                  AND p.listing_id=n.listing_id AND p.signing_id=n.signing_id AND p.approval_id=n.approval_id AND p.hold_id=n.hold_id
                  AND p.signing_revision=n.signing_revision AND p.evidence_revision=n.evidence_revision AND p.actor_user_id=n.actor_user_id
                  AND p.broker_id=n.broker_id AND p.command_id=n.request_id
                WHERE n.submission_id=? AND n.listing_id=? AND n.signing_id=? AND n.actor_user_id=? AND n.broker_id=?
                  AND p.company_id=? AND p.current_store_org_id=? AND p.return_id=? AND p.returned_submission_id=?
                  AND p.returned_evidence_revision=? AND p.returned_material_digest=? AND p.verified_at_epoch>0
                """,(r,i)->{ var sha=r.getBytes(2); return sha!=null && sha.length==32 && HexFormat.of().formatHex(sha).equals(r.getString(3)) ? r.getString(1):""; },
                submission,h.listing(),h.signing(),h.actor(),h.broker(),h.company(),h.store(),returned,priorSubmission,priorRevision,priorDigest);
        if (!exact.equals(List.of(submission)) || jdbc.update("INSERT INTO listing_hr_transfer_continuation(submission_id,signing_id,case_ref,version_no,effect_id,actual_actor,actual_broker) VALUES(?,?,?,?,?,?,?)",
                submission,h.signing(),h.caseRef().toString(),h.version(),h.effect(),h.actor(),h.broker())!=1) throw conflict();
    }
    boolean isVerifiedContinuation(Handler h,String submission,long actor,long broker) {
        if (h==null || h.effect()==null || h.actor()!=actor || h.broker()!=broker) return false;
        var exact=jdbc.queryForList("""
                SELECT submission_id FROM listing_hr_transfer_continuation WHERE submission_id=? AND signing_id=? AND case_ref=? AND version_no=?
                  AND effect_id=? AND actual_actor=? AND actual_broker=?
                """,String.class,submission,h.signing(),h.caseRef().toString(),h.version(),h.effect(),actor,broker);
        return exact.equals(List.of(submission));
    }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
}
