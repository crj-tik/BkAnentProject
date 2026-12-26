package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 同案事务内核实际候选；没有封闭范围证据时，零行也不能解释为已证明空。 */
final class ListingHrFamilyInventory {
    record FamilyView(Family family,int observed,boolean truncated,int unresolved,List<Item> exact,boolean coverageUnknown){ }
    private record Raw(String id,long listing,String aux){ }
    private final JdbcTemplate jdbc;
    private final TransactionTemplate snapshot;
    private final long company;
    private final ListingHrPendingSigning signing;
    private final ListingHrAppointmentResponsibility appointment;
    private final ListingHrReturnedTransfer transfer;
    private final ListingHrExistingWorkOrigins extra;
    private final ListingHrApplicationOrigin applications;
    private final ListingHrCollaborationOrigin collaborations;
    ListingHrFamilyInventory(JdbcTemplate j,long c,ListingHrPendingSigning s,ListingHrAppointmentResponsibility a,ListingHrReturnedTransfer t){
        this(j,c,s,a,t,null);
    }
    ListingHrFamilyInventory(JdbcTemplate j,long c,ListingHrPendingSigning s,ListingHrAppointmentResponsibility a,ListingHrReturnedTransfer t,ListingHrExistingWorkOrigins extra){
        this(j,c,s,a,t,extra,null);
    }
    ListingHrFamilyInventory(JdbcTemplate j,long c,ListingHrPendingSigning s,ListingHrAppointmentResponsibility a,ListingHrReturnedTransfer t,
                             ListingHrExistingWorkOrigins extra,ListingHrApplicationOrigin applications){
        this(j,c,s,a,t,extra,applications,null);
    }
    ListingHrFamilyInventory(JdbcTemplate j,long c,ListingHrPendingSigning s,ListingHrAppointmentResponsibility a,ListingHrReturnedTransfer t,
                             ListingHrExistingWorkOrigins extra,ListingHrApplicationOrigin applications,ListingHrCollaborationOrigin collaborations){
        this.applications=applications;this.collaborations=collaborations;
        jdbc=j;company=c;signing=Objects.requireNonNull(s);appointment=Objects.requireNonNull(a);transfer=Objects.requireNonNull(t);this.extra=extra;
        snapshot=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(j.getDataSource())));
        snapshot.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);snapshot.setReadOnly(true);snapshot.setTimeout(4);
    }
    List<FamilyView> inspect(Target t){
        if(t==null||company<=0||company!=t.source().company()||TransactionSynchronizationManager.isActualTransactionActive())
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        return Objects.requireNonNull(snapshot.execute(state->List.of(
            unsignedWork(t),
            family(t,Family.LISTING_PENDING_SIGNING,"""
              SELECT r.signing_id,COALESCE(d.listing_id,0),'PENDING' FROM listing_signing_registration r LEFT JOIN listing_signing_draft d ON d.draft_id=r.draft_id
              WHERE r.actor_user_id=? AND r.status='PENDING_REVIEW' ORDER BY r.signing_id /* HR_PAGE */
              """),
            family(t,Family.LISTING_RETURNED_SIGNING,"""
              SELECT r.signing_id,COALESCE(d.listing_id,0),'RETURNED' FROM listing_signing_registration r LEFT JOIN listing_signing_draft d ON d.draft_id=r.draft_id
              WHERE r.actor_user_id=? AND r.status='CORRECTION_REQUIRED' ORDER BY r.signing_id /* HR_PAGE */
              """),
            family(t,Family.LISTING_PENDING_TRANSFER,"""
              SELECT r.signing_id,COALESCE(d.listing_id,0),'APPROVED' FROM listing_signing_registration r LEFT JOIN listing_signing_draft d ON d.draft_id=r.draft_id
              WHERE r.actor_user_id=? AND r.status='APPROVED' ORDER BY r.signing_id /* HR_PAGE */
              """),
            family(t,Family.LISTING_RETURNED_TRANSFER,"""
              SELECT s.signing_id,s.listing_id,x.return_id FROM listing_transfer_submission s JOIN listing_transfer_return x ON x.submission_id=s.submission_id
              WHERE s.actor_user_id=? AND NOT EXISTS(SELECT 1 FROM listing_transfer_submission n WHERE n.signing_id=s.signing_id AND n.evidence_revision>s.evidence_revision)
              ORDER BY s.signing_id,x.return_id /* HR_PAGE */
              """),
            otherWork(t)
        )));
    }
    private FamilyView unsignedWork(Target t){
        String base="""
            SELECT d.draft_id AS id,d.listing_id,'DRAFT' AS kind FROM listing_signing_draft d WHERE d.actor_user_id=?
              AND NOT EXISTS(SELECT 1 FROM listing_signing_registration r WHERE r.draft_id=d.draft_id)
            """;
        if(collaborations==null)return family(t,Family.LISTING_UNSIGNED,base+" ORDER BY id /* HR_PAGE */");
        return family(t,Family.LISTING_UNSIGNED,"SELECT id,listing_id,kind FROM ("+base+"""
              UNION ALL SELECT c.collaboration_id,c.listing_id,'COLLABORATION' FROM listing_signing_collaboration c
                WHERE (c.seller_user_id=? OR c.buyer_user_id=?) AND c.expires_ms>?
                  AND NOT EXISTS(SELECT 1 FROM listing_signing_collaboration_registration z WHERE z.collaboration_id=c.collaboration_id)
              ) all_unsigned ORDER BY id,kind /* HR_PAGE */
              """,t.source().outgoing(),t.source().outgoing(),collaborations.now());
    }
    private FamilyView otherWork(Target t){
        var sql="""
             SELECT id,listing_id,kind FROM (
                SELECT appointment_id AS id,listing_id,'FORMAL' AS kind FROM listing_viewing_appointment WHERE actor_user_id=? AND status='SCHEDULED'
                UNION ALL SELECT appointment_id,listing_id,'TEMPORARY' FROM listing_temporary_viewing_appointment WHERE actor_user_id=? AND status='SCHEDULED'
             """;
        if(applications==null)return family(t,Family.LISTING_APPOINTMENTS_AND_OTHER_WORK,sql+
                ") actual ORDER BY actual.id,actual.kind /* HR_PAGE */",t.source().outgoing());
        // 作者行、历史原件和本人原属三个入口都查，不能只用当前归属把旧/矛盾的申请滤掉。
        return family(t,Family.LISTING_APPOINTMENTS_AND_OTHER_WORK,sql+"""
                UNION ALL SELECT a.application_id,a.listing_id,'MARKET_APPLICATION' FROM listing_application a
                  LEFT JOIN listing_hr_application_origin o ON o.application_id=a.application_id
                 WHERE (a.actor_user_id=? OR a.submitted_owner_user_id=? OR o.actor_user_id=?) AND a.status IN ('PENDING','RETURNED')
                ) actual ORDER BY actual.id,actual.kind /* HR_PAGE */
             """,t.source().outgoing(),t.source().outgoing(),t.source().outgoing(),t.source().outgoing());
    }
    private FamilyView family(Target t,Family f,String sql,Object...arguments){
        var args=new ArrayList<Object>();args.add(t.source().outgoing());args.addAll(Arrays.asList(arguments));
        var rows=HrHandoffJdbcPages.query(jdbc,sql,(r,n)->new Raw(r.getString(1),r.getLong(2),r.getString(3)),args.toArray());
        var exact=new TreeMap<String,Item>();var seen=new HashSet<String>();int unknown=0;
        for(var raw:rows){
            String v=null;
            try{
                if(f==Family.LISTING_PENDING_SIGNING){var s=signing.origin(t,raw.listing(),UUID.fromString(raw.id()));if(s!=null)v=s.version();}
                if(f==Family.LISTING_RETURNED_TRANSFER){var r=transfer.origin(t,raw.listing(),raw.id(),raw.aux());if(r!=null)v=r.commitment();}
                if(f==Family.LISTING_APPOINTMENTS_AND_OTHER_WORK){
                    if("MARKET_APPLICATION".equals(raw.aux())){
                        if(applications!=null)v=applications.source(t,raw.listing(),UUID.fromString(raw.id()));
                    }else{
                        var a=appointment.source(t,ListingAppointmentLifecycleService.Source.valueOf(raw.aux()),raw.listing(),UUID.fromString(raw.id()));if(a!=null)v=a.version();
                    }
                }
                if(f==Family.LISTING_UNSIGNED){
                    if("COLLABORATION".equals(raw.aux())){
                        if(collaborations!=null)v=collaborations.source(t,raw.listing(),UUID.fromString(raw.id()));
                    }else if(extra!=null)v=extra.unsigned(t,raw.listing(),UUID.fromString(raw.id()));
                }
                if(extra!=null&&f==Family.LISTING_RETURNED_SIGNING)v=extra.returnedSigning(t,raw.listing(),UUID.fromString(raw.id()));
                if(extra!=null&&f==Family.LISTING_PENDING_TRANSFER)v=extra.pendingTransfer(t,raw.listing(),UUID.fromString(raw.id()));
            }catch(AuthzException|IllegalArgumentException inconsistent){ /* 错店、旧历史和漂移不被排除。 */ }
            var k=HrHandoffCompletionEvidence.digest("listing-hr-item:v1\n"+HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore())+"\n"+f.name()+"\n"+raw.listing()+"\n"+raw.id()+
                    (f==Family.LISTING_APPOINTMENTS_AND_OTHER_WORK&&!"FORMAL".equals(raw.aux())||"COLLABORATION".equals(raw.aux())?"\n"+raw.aux():""));
            if(!seen.add(k)){exact.remove(k);unknown++;continue;}
            if(v==null){unknown++;continue;} exact.put(k,new Item(k,v));
        }
        // 未证旧仅 broker、历史责任投影以及临客/候补等的完整范围；任何一族均不做全域签发。
        return new FamilyView(f,rows.size(),false,unknown,List.copyOf(exact.values()),true);
    }
}
