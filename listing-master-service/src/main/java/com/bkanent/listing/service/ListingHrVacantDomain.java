package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.sql.Connection;
import java.time.Clock;
import java.util.*;
import java.util.function.BooleanSupplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 只签实际物理无待办的完整分支；未挂原件的历史和非空家族不能沿此路径办理。 */
final class ListingHrVacantDomain {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(ListingHrVacantDomain.class);
    private static final List<Family> FAMILIES=Arrays.stream(Family.values()).filter(f->f.domain()==Domain.LISTING).toList();
    private record Work(String table,String id,String actor,ListingHrScopeAdmission.Kind kind) { }
    private static final List<Work> TARGETS=List.of(
            new Work("listing_info","id","owner_user_id",ListingHrScopeAdmission.Kind.LISTING),
            new Work("listing_application","application_id","actor_user_id",ListingHrScopeAdmission.Kind.APPLICATION),
            new Work("listing_application","application_id","submitted_owner_user_id",ListingHrScopeAdmission.Kind.APPLICATION),
            new Work("listing_signing_draft","draft_id","actor_user_id",ListingHrScopeAdmission.Kind.DRAFT),
            new Work("listing_signing_registration","draft_id","actor_user_id",ListingHrScopeAdmission.Kind.DRAFT),
            new Work("listing_signing_collaboration","collaboration_id","seller_user_id",ListingHrScopeAdmission.Kind.COLLAB_SELLER),
            new Work("listing_signing_collaboration","collaboration_id","buyer_user_id",ListingHrScopeAdmission.Kind.COLLAB_BUYER),
            new Work("listing_viewing_appointment","appointment_id","actor_user_id",ListingHrScopeAdmission.Kind.FORMAL),
            new Work("listing_temporary_viewing_appointment","appointment_id","actor_user_id",ListingHrScopeAdmission.Kind.TEMPORARY),
            new Work("listing_transfer_submission","submission_id","actor_user_id",ListingHrScopeAdmission.Kind.TRANSFER));
    private static final List<String> ACTIVE_PROJECTIONS=List.of("listing_hr_appointment_handler","listing_hr_temporary_appointment_handler",
            "listing_hr_collaboration_buyer_handler","listing_hr_signing_followup","listing_hr_returned_signing_handler",
            "listing_hr_unsigned_signing_handler","listing_hr_transfer_handler");
    private final JdbcTemplate jdbc;
    private final ListingHrScopeAdmission scope;
    private final ListingHrAppointmentResponsibility formal;
    private final ListingHrRegisteredProperty property;
    private final ListingHrReturnedTransfer returned;
    private final ListingHrPendingSigning pending;
    private ListingHrCompletedTradeScope completedTrade;
    private ListingHrWaitlistResponsibility waitlist;
    private ListingHrCommissionResponsibility commissions;
    void bindCommissions(ListingHrCommissionResponsibility value){commissions=Objects.requireNonNull(value);}
    void bindWaitlist(ListingHrWaitlistResponsibility candidate){waitlist=Objects.requireNonNull(candidate);}
    void bindCompletedTrade(ListingHrCompletedTradeScope source){completedTrade=Objects.requireNonNull(source);}
    record Appointment(long listing,UUID id,long planned,String version) {
        Item item(Target t){return new Item(ListingHrAppointmentResponsibility.formalItem(t,listing,id),version);}
    }
    record Cut(List<FamilyCut> families,List<Appointment> appointments,List<ListingHrRegisteredProperty.Property> properties,List<ListingHrReturnedTransfer.Admitted> transfers,List<ListingHrPendingSigning.Admitted> signings,Set<Long> signedHouses,List<ListingHrCompletedTradeScope.Closed> completed,List<ListingHrWaitlistResponsibility.Candidate> waitlist,List<ListingHrCommissionResponsibility.Candidate> commissions){ }
    // 后台物理定位仍以原域真实条目编码为准，不另外设计房源/签约身份。
    static Item returnedTransferItem(Target t,ListingHrReturnedTransfer.Admitted x){
        return new Item(ListingHrScopeAdmission.digest("listing-hr-returned-transfer:v1\n"+HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore())+"\n"+x.origin().signing()),x.origin().commitment());
    }
    static Item pendingSigningItem(Target t,ListingHrPendingSigning.Admitted x){
        return new Item(ListingHrScopeAdmission.digest("listing-hr-pending-signing:v1\n"+HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore())+"\n"+x.origin().signing()),x.origin().version());
    }
    private final long company;
    private final Pin marketing,auth;
    private final Clock clock;
    private final BooleanSupplier withoutWaitlistRoute;
    private final boolean mysql;
    private final TransactionTemplate read,write;
    ListingHrVacantDomain(JdbcTemplate j,ListingHrScopeAdmission scope,long company,Pin marketing,Pin auth,Clock clock,
                         BooleanSupplier withoutWaitlistRoute){
        this(j,scope,company,marketing,auth,clock,withoutWaitlistRoute,null);
    }
    ListingHrVacantDomain(JdbcTemplate j,ListingHrScopeAdmission scope,long company,Pin marketing,Pin auth,Clock clock,
                         BooleanSupplier withoutWaitlistRoute,ListingHrAppointmentResponsibility formal){
        this(j,scope,company,marketing,auth,clock,withoutWaitlistRoute,formal,null);
    }
    ListingHrVacantDomain(JdbcTemplate j,ListingHrScopeAdmission scope,long company,Pin marketing,Pin auth,Clock clock,
                         BooleanSupplier withoutWaitlistRoute,ListingHrAppointmentResponsibility formal,ListingHrRegisteredProperty property){
        this(j,scope,company,marketing,auth,clock,withoutWaitlistRoute,formal,property,null);
    }
    ListingHrVacantDomain(JdbcTemplate j,ListingHrScopeAdmission scope,long company,Pin marketing,Pin auth,Clock clock,
                         BooleanSupplier withoutWaitlistRoute,ListingHrAppointmentResponsibility formal,ListingHrRegisteredProperty property,
                         ListingHrReturnedTransfer returned){
        this(j,scope,company,marketing,auth,clock,withoutWaitlistRoute,formal,property,returned,null);
    }
    ListingHrVacantDomain(JdbcTemplate j,ListingHrScopeAdmission scope,long company,Pin marketing,Pin auth,Clock clock,
                         BooleanSupplier withoutWaitlistRoute,ListingHrAppointmentResponsibility formal,ListingHrRegisteredProperty property,
                         ListingHrReturnedTransfer returned,ListingHrPendingSigning pending){
        this.pending=pending;this.returned=returned;this.property=property;this.formal=formal; this.jdbc=j;this.scope=Objects.requireNonNull(scope);this.company=company;this.marketing=marketing;this.auth=auth;this.clock=clock;
        this.withoutWaitlistRoute=withoutWaitlistRoute;
        mysql=Boolean.TRUE.equals(j.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) cn->
                "MySQL".equalsIgnoreCase(cn.getMetaData().getDatabaseProductName())));
        var m=new DataSourceTransactionManager(Objects.requireNonNull(j.getDataSource()));
        read=new TransactionTemplate(m);read.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        read.setReadOnly(true);read.setTimeout(4);
        write=new TransactionTemplate(m);write.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);write.setTimeout(4);
    }
    List<FamilyCut> source(Target t){
        outside(t);
        try{return Objects.requireNonNull(read.execute(tx->ListingHrSuccessorHandler.withinSourceRead(jdbc,()->coverage(t,clock.millis(),false,true).families())));}
        catch(org.springframework.dao.DataAccessException|org.springframework.transaction.TransactionException err){throw missing();}
    }
    // 后台专用快照返回同一权威源的原族及本库实际对应关系，不签局部准备回执。
    Cut captureSnapshot(Target t,com.bkanent.common.authz.HrHandoffReadSnapshot snapshot,Runnable requireCurrent){
        outside(t);
        if(snapshot==null)throw missing();
        return snapshot.capture(requireCurrent,pages->{
            if(!com.bkanent.common.authz.HrHandoffReadSnapshot.isActiveReadOnly(jdbc))throw missing();
            return ListingHrSuccessorHandler.withinSourceRead(jdbc,()->coverage(t,clock.millis(),false,true));
        });
    }
    ListingHrCompletedTradeScope.Closed completedTrade(HrHandoffListingVacantRpc.CompletedTradeRead q){
        var t=q.target();outside(t);
        if(completedTrade==null)throw missing();
        return Objects.requireNonNull(read.execute(st->{
            var exact=jdbc.queryForList("""
                SELECT effect_digest FROM listing_hr_vacant_receipt WHERE case_ref=? AND version_no=? AND binding_digest=?
                    AND recipient_broker=? AND effect_digest=?
                """,String.class,t.source().caseRef().toString(),t.version(),t.binding(),q.broker(),q.listingEffect());
            if(!exact.equals(List.of(q.listingEffect())))throw missing();
            String pointer=HrHandoffStoreDraftJoin.completedListingPointer(t,q.listing(),q.listingVersion(),q.basis());
            var actual=completedTrade.effectiveClosed(t,q.listing());
            if(!actual.item().opaqueRef().equals(pointer))throw missing();
            completedTrade.requireEffective(t,actual,q.listingEffect());
            return actual;
        }));
    }
    private Cut coverage(Target t,long observed,boolean committed,boolean sourceRead){
        if(!withoutWaitlistRoute.getAsBoolean()||!withoutWaitlistStorage())throw missing();
        long actor=t.source().outgoing();
        // 无法确定旧经纪号或旧 owner 的任何原件不能被过滤为零。
        if(exists("SELECT 1 FROM listing_info WHERE owner_user_id IS NULL"))throw missing();
        var candidateOrders=!hasWaitlistStorage()?List.<ListingHrWaitlistResponsibility.Candidate>of():waitlist.bounded(t,sourceRead);
        var withCommission=commissions!=null&&commissions.installed();
        var consumed=withCommission?ListingCommissionClosedOrigins.read(jdbc,t,property):List.<ListingCommissionClosedOrigins.Handled>of();
        var pendingFees=!withCommission?List.<ListingHrCommissionResponsibility.Candidate>of():commissions.bounded(t,sourceRead);
        var originalSingle=waitlist==null||!hasWaitlistStorage()?List.<String>of():waitlist.retainedOrigins(t,SigningWaitlistQualification.Mode.SINGLE);
        var originalDual=waitlist==null||!hasWaitlistStorage()?List.<String>of():waitlist.retainedOrigins(t,SigningWaitlistQualification.Mode.DUAL);
        var exactClosed=consumed.stream().map(ListingCommissionClosedOrigins.Handled::signing).collect(java.util.stream.Collectors.toSet());
        var transfers=returned==null?List.<ListingHrReturnedTransfer.Admitted>of():returned.boundedExceptConsumed(t,property,
            !withCommission?Set.of():commissions.consumedHandlers(actor,exactClosed,"RETURNED_TRANSFER"));
        var signings=pending==null?List.<ListingHrPendingSigning.Admitted>of():pending.boundedExceptConsumed(t,property,
            !withCommission?Set.of():commissions.consumedHandlers(actor,exactClosed,"PENDING_SIGNING"));
        var signedHouses=new HashSet<Long>();
        var signedDrafts=new ArrayList<String>();
        // 同挂牌真实主位最多一个；重复/重叠不是两项有效授权。
        for(var item:transfers){
            if(!signedHouses.add(item.origin().listing())||signedDrafts.contains(item.draft()))throw missing();
            signedDrafts.add(item.draft());
        }
        for(var item:signings){
            if(!signedHouses.add(item.origin().listing())||signedDrafts.contains(item.draft()))throw missing();
            signedDrafts.add(item.draft());
        }
        var completed=completedTrade==null?List.<ListingHrCompletedTradeScope.Closed>of():completedTrade.closedExcludingConsumed(t,committed,consumed.stream().map(ListingCommissionClosedOrigins.Handled::completion).collect(java.util.stream.Collectors.toSet()));
        for(var item:completed){
            if(!signedHouses.add(item.listing())||signedDrafts.contains(item.draft()))throw missing();
            signedDrafts.add(item.draft());
        }
        for(var history:consumed){
            // 旧成交作废不是新的主位；草稿仍按实际签约唯一核对，同房可有后续独立周期。
            if((!history.voided()&&!signedHouses.add(history.listing()))||signedDrafts.contains(history.draft()))throw missing();
            signedDrafts.add(history.draft());
        }
        var properties=property==null?List.<ListingHrRegisteredProperty.Property>of():property.read(t,signedHouses);
        var closed=new ArrayList<String>();for(var h:properties)closed.add(h.closedApplication());
        for(var item:completed)closed.add(item.application());
        for(var item:transfers)closed.add(item.closedApplication());
        for(var item:signings)closed.add(item.closedApplication());
        for(var history:consumed)if(history.firstApplication()!=null)closed.add(history.firstApplication());
        var consumedCollab=consumed.stream().map(ListingCommissionClosedOrigins.Handled::collaboration).filter(Objects::nonNull).toList();
        var matchedSellerInvite=signings.stream().filter(x->x.origin().dual()!=null)
            .map(x->x.origin().dual().collaboration().toString()).toList();
        for(var w:TARGETS){
            if(formal!=null&&w.kind()==ListingHrScopeAdmission.Kind.FORMAL||property!=null&&w.kind()==ListingHrScopeAdmission.Kind.LISTING)continue;
            String raw="n."+w.id();
            String k=mysql?"CAST("+raw+" AS CHAR)":"CAST("+raw+" AS VARCHAR(64))";
            String binary=mysql?" AS BINARY)":" AS VARBINARY(128))";
            // 只减去本次实际核过的挂牌首审与同一退回链前件；不能按状态、房源号或旧门店把其它未办减没。
            List<String> known=switch(w.kind()){
                case APPLICATION -> closed;
                case DRAFT -> java.util.stream.Stream.concat(signedDrafts.stream(),originalSingle.stream()).distinct().toList();
                case TRANSFER -> java.util.stream.Stream.of(transfers.stream().map(x->x.origin().submission()),
                        completed.stream().map(ListingHrCompletedTradeScope.Closed::submission),consumed.stream().flatMap(x->x.submissions().stream()))
                        .flatMap(x->x).toList();
                case COLLAB_BUYER -> java.util.stream.Stream.concat(originalDual.stream(),consumedCollab.stream()).toList();
                case COLLAB_SELLER -> java.util.stream.Stream.concat(matchedSellerInvite.stream(),consumedCollab.stream()).toList(); // 只扣掉真实已经登记的本笔原卖方，买方或其它协作照旧待核。
                default -> List.of();
            };
            var args=new ArrayList<Object>();args.add(actor);
            String except=exceptKnown("n."+w.id(),known,args);
            String sql="SELECT 1 FROM "+w.table()+" n WHERE n."+w.actor()+"=?"+except+" AND NOT EXISTS(SELECT 1 "
                   +"FROM listing_hr_scope_admission a WHERE a.kind=? AND CAST(a.entry_id"+binary+"=CAST("+k+binary
                   +" AND a.actor_id=? AND a.company_id=? AND a.original_store<>? AND CHAR_LENGTH(a.authority_digest)=64)";
            args.addAll(List.of(w.kind().name(),actor,company,t.originalStore()));
            if(exists(sql,args.toArray()))throw missing();
        }
        for(var p:ACTIVE_PROJECTIONS){
            if((pending!=null&&p.equals("listing_hr_signing_followup"))||(returned!=null&&p.equals("listing_hr_transfer_handler"))||(formal!=null&&p.equals("listing_hr_appointment_handler")))continue; // typed bounded() 已逐笔核前案现经办。
            if(withCommission&&(p.equals("listing_hr_returned_signing_handler")||p.equals("listing_hr_unsigned_signing_handler"))){
                boolean draft=p.equals("listing_hr_unsigned_signing_handler");
                var approved=commissions.consumedHandlers(actor,exactClosed,draft?"UNSIGNED_SIGNING":"RETURNED_SIGNING");
                var named=consumed.stream().filter(h->approved.contains(h.signing())).map(h->draft?h.draft():h.signing()).distinct().toList();
                var values=new ArrayList<Object>(List.of(actor));String tail=exceptKnown(draft?"draft_id":"signing_id",named,values);
                if(exists("SELECT 1 FROM "+p+" WHERE next_actor=?"+tail,values.toArray()))throw missing();
                continue;
            }
            if(exists("SELECT 1 FROM "+p+" WHERE next_actor=?",actor))throw missing();
        }
        var appArgs=new ArrayList<Object>();appArgs.add(actor);appArgs.add(t.originalStore());
        var extra=exceptKnown("application_id",closed,appArgs);
        var sideArgs=new ArrayList<Object>();sideArgs.add(actor);sideArgs.add(t.originalStore());
        var unmatchedSide=exceptKnown("collaboration_id",java.util.stream.Stream.of(matchedSellerInvite.stream(),originalDual.stream(),consumedCollab.stream()).flatMap(x->x).distinct().toList(),sideArgs);
        var actualSides=new ArrayList<Object>();actualSides.add(actor);
        var committedBuyers=exceptKnown("signing_id",consumed.stream().map(ListingCommissionClosedOrigins.Handled::signing).toList(),actualSides);
        if(exists("SELECT 1 FROM listing_hr_collaboration_registration_buyer WHERE actual_buyer=?"+committedBuyers,actualSides.toArray())
                ||exists("SELECT 1 FROM listing_hr_application_origin WHERE actor_user_id=? AND original_store=?"+extra,appArgs.toArray())
                ||exists("SELECT 1 FROM listing_hr_collaboration_side WHERE actor_user_id=? AND original_store=?"+unmatchedSide,sideArgs.toArray()))throw missing();
        String base=ListingHrScopeAdmission.digest("listing:physical-vacancy:scoped-admission-v1\n"
                +HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore()));
        var appointments=formal==null?List.<Appointment>of():formalCut(t,observed);
        // 真实已完成过户只作成交稿来源成员，不产生新 Listing 经办、原登记更名或主位更新。
        var members=java.util.stream.Stream.of(appointments.stream().map(a->a.item(t)),properties.stream().map(ListingHrRegisteredProperty.Property::item),
                        completed.stream().map(ListingHrCompletedTradeScope.Closed::item),candidateOrders.stream().map(ListingHrWaitlistResponsibility.Candidate::item),pendingFees.stream().map(ListingHrCommissionResponsibility.Candidate::item))
                .flatMap(x->x).sorted(Comparator.comparing(Item::opaqueRef)).toList();
        if(members.stream().map(Item::opaqueRef).distinct().count()!=members.size())throw missing();
        var transferItems=transfers.stream().map(x->returnedTransferItem(t,x)).sorted(Comparator.comparing(Item::opaqueRef)).toList();
        var signingItems=signings.stream().map(x->pendingSigningItem(t,x)).sorted(Comparator.comparing(Item::opaqueRef)).toList();
        var completedWitnesses=HrHandoffStoreDraftJoin.ordered(java.util.stream.Stream.of(completed.stream()
                .map(c->HrHandoffStoreDraftJoin.completedWitness(c.item().opaqueRef())),candidateOrders.stream()
                .map(c->HrHandoffStoreDraftJoin.signingWaitlistWitness(c.item().opaqueRef(),c.row().mode())),pendingFees.stream()
                .map(c->HrHandoffStoreDraftJoin.commissionWitness(c.item().opaqueRef()))).flatMap(x->x).toList());
        return new Cut(FAMILIES.stream().map(f->f==Family.LISTING_APPOINTMENTS_AND_OTHER_WORK&&!completedWitnesses.isEmpty()
                ?new FamilyCut(f,HrHandoffStoreDraftJoin.coverage(completedWitnesses),members,completedWitnesses)
                :new FamilyCut(f,ListingHrScopeAdmission.digest(base+"\n"+f.name()),
                f==Family.LISTING_APPOINTMENTS_AND_OTHER_WORK?members:f==Family.LISTING_RETURNED_TRANSFER?transferItems:
                f==Family.LISTING_PENDING_SIGNING?signingItems:List.of())).toList(),appointments,properties,transfers,signings,Set.copyOf(signedHouses),completed,candidateOrders,pendingFees);
    }
    private String exceptKnown(String field,List<String> known,List<Object> args){
        if(known.isEmpty())return "";
        var typ=mysql?" AS BINARY)":" AS VARBINARY(128))";
        args.addAll(known);
        return " AND ("+field+" IS NULL OR CAST("+field+typ+" NOT IN ("+String.join(",",Collections.nCopies(known.size(),"CAST(?"+typ))+"))";
    }
    private List<Appointment> formalCut(Target t,long observed){return formalCut(t,observed,null);}
    private List<Appointment> formalCut(Target t,long observed,List<String> selected){
        if(selected!=null&&(selected.isEmpty()||selected.size()>HrHandoffJdbcPages.PAGE_SIZE
                ||!selected.equals(selected.stream().distinct().sorted().toList())))throw missing();
        var actor=t.source().outgoing();var args=new ArrayList<Object>(List.of(company,actor,actor,actor));
        String pageFilter=selected==null?"":" AND a.appointment_id IN ("+String.join(",",Collections.nCopies(selected.size(),"?"))+")";
        if(selected!=null)args.addAll(selected);
        var rows=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
            SELECT a.appointment_id,a.listing_id,a.planned_ms,p.original_store,p.authority_digest,l.owner_user_id
              FROM listing_viewing_appointment a
              LEFT JOIN listing_hr_scope_admission p ON p.kind='FORMAL' AND p.entry_id=a.appointment_id
                   AND p.actor_id=a.actor_user_id AND p.company_id=?
              LEFT JOIN listing_info l ON l.id=a.listing_id AND l.deleted=0
             WHERE (a.actor_user_id=? OR EXISTS(SELECT 1 FROM listing_hr_appointment_handler h WHERE h.appointment_id=a.appointment_id AND h.next_actor=?)
                    OR EXISTS(SELECT 1 FROM listing_hr_successor_handler h WHERE h.member_kind='APPOINTMENT' AND h.stable_id=a.appointment_id AND h.next_actor=?))
            """+pageFilter+" ORDER BY a.listing_id,a.appointment_id /* HR_PAGE */",(r,n)->new AppointmentCandidate(r.getString(1),r.getLong(2),r.getLong(3),
                r.getObject(4,Long.class),r.getString(5),r.getObject(6,Long.class)),args.toArray());
        var out=new ArrayList<Appointment>();
        for(var r:rows){
            if(r.store()==null||r.store()<=0||!ListingHrEffectMembership.hash(r.authority()))throw missing();
            if(r.store()!=t.originalStore())continue; // 原创建事务证，只用来排除另一实际门店。
            if(r.listing()<=0)throw missing();
            final UUID id;try{id=UUID.fromString(r.id());}catch(RuntimeException bad){throw missing();}
            if(!id.toString().equals(r.id()))throw missing();
            var c=formal.chain(r.listing(),id,false);
            if(c!=null&&c.head().current()!=actor){
                // 已有确切生效成员且当前经办已经另转，不把旧历史视为待交接。
                formal.requireHistoricalCurrent(c);continue;
            }
            if(r.planned()<=observed)throw missing();
            // 首案继续保持原挂牌本人约束；后案只接受当前真实预约的完整来源证明。
            if(c==null&&!Long.valueOf(t.source().receiver()).equals(r.owner()))throw missing();
            var fact=formal.sourceFromCurrentShop(t,r.listing(),id,observed);
            if(fact==null||c==null&&fact.originalActor()!=actor||c!=null&&fact.originalActor()!=c.head().original())throw missing();
            out.add(new Appointment(r.listing(),id,r.planned(),fact.version()));
        }
        if(out.stream().map(Appointment::id).distinct().count()!=out.size())throw missing();
        if(selected==null)formal.requirePriorCoverage(t,out.stream().map(Appointment::id).toList());
        else if(!out.stream().map(a->a.id().toString()).sorted().toList().equals(selected))throw missing();
        return List.copyOf(out);
    }
    /** 实际选页逐项重锁原业务身份/原店及历史真源；不根据前端ID或标签授权，也不取代最终全域闭合。 */
    void validateSnapshotPage(Target t,HrHandoffLocalSourceIndex.Page page){validateSnapshotPage(t,page,clock.millis());}
    private void validateSnapshotPage(Target t,HrHandoffLocalSourceIndex.Page page,long cutoff){
        if(t==null||t.source().company()!=company||page==null||page.family().domain()!=Domain.LISTING
                ||page.members().size()>HrHandoffJdbcPages.PAGE_SIZE||!TransactionSynchronizationManager.isActualTransactionActive()
                ||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                ||!Integer.valueOf(Connection.TRANSACTION_SERIALIZABLE).equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                ||!TransactionSynchronizationManager.hasResource(jdbc.getDataSource()))throw missing();
        scope.lockHandoff(t);
        if(page.members().isEmpty()){if(page.total()!=0)throw missing();return;}
        ListingHrSuccessorHandler.withinCaseApply(jdbc,t,()->{
            var members=page.members();var actual=new ArrayList<HrHandoffLocalSourceIndex.Member>();
            if(members.stream().anyMatch(m->m.family()!=page.family()))throw missing();
            var primary=Family.LISTING_APPOINTMENTS_AND_OTHER_WORK;
            if(page.family()==primary){
                if(members.stream().anyMatch(m->!Set.of("APPOINTMENT","PROPERTY","COMPLETED_TRADE_WITNESS","WAITLIST","COMMISSION_SIDE").contains(m.kind())))throw missing();
                var appointments=keys(members,"APPOINTMENT",1);
                if(!appointments.isEmpty()){
                    if(formal==null)throw missing();
                    for(var a:formalCut(t,cutoff,appointments))actual.add(member(primary,a.item(t),null,"APPOINTMENT",a.listing(),a.id(),a.planned()));
                }
                var properties=numericKeys(members,"PROPERTY",0);
                if(!properties.isEmpty()){
                    if(property==null)throw missing();
                    for(var p:property.readPage(t,properties))actual.add(member(primary,p.item(),null,"PROPERTY",p.id(),p.link(),p.closedApplication()));
                }
                var completed=numericKeys(members,"COMPLETED_TRADE_WITNESS",0);
                if(!completed.isEmpty()){
                    if(completedTrade==null)throw missing();
                    for(var c:completedTrade.closedPageExcludingConsumed(t,completed,consumedCompletions(t)))actual.add(member(primary,c.item(),HrHandoffStoreDraftJoin.completedWitness(c.item().opaqueRef()),
                            "COMPLETED_TRADE_WITNESS",c.listing(),c.draft(),c.submission(),c.application(),c.predecessor()==null?null:c.predecessor().caseRef()));
                }
                var fees=keys(members,"COMMISSION_SIDE",1);
                if(!fees.isEmpty()){
                    if(commissions==null)throw missing();
                    for(var c:commissions.boundedPage(t,fees))actual.add(member(primary,c.item(),
                       HrHandoffStoreDraftJoin.commissionWitness(c.item().opaqueRef()),"COMMISSION_SIDE",
                       c.side().listing(),c.side().id(),c.side().t().signingId(),c.side().t().feeSide(),c.predecessor()));
                }
                var orders=keys(members,"WAITLIST",1);
                if(!orders.isEmpty()){
                    if(waitlist==null||!hasWaitlistStorage())throw missing();
                    for(var c:waitlist.boundedPage(t,orders))actual.add(member(primary,c.item(),
                        HrHandoffStoreDraftJoin.signingWaitlistWitness(c.item().opaqueRef(),c.row().mode()),"WAITLIST",
                        c.row().listing(),c.row().id(),c.row().cycle(),c.row().sequence(),c.predecessor()));
                }
            }else if(page.family()==Family.LISTING_RETURNED_TRANSFER){
                if(returned==null||members.stream().anyMatch(m->!"RETURNED_TRANSFER".equals(m.kind())))throw missing();
                for(var r:returned.boundedPage(t,property,keys(members,"RETURNED_TRANSFER",1)))actual.add(member(page.family(),returnedTransferItem(t,r),null,
                        "RETURNED_TRANSFER",r.origin().listing(),r.origin().signing(),r.draft(),r.closedApplication()));
            }else if(page.family()==Family.LISTING_PENDING_SIGNING){
                if(pending==null||members.stream().anyMatch(m->!"PENDING_SIGNING".equals(m.kind())))throw missing();
                for(var s:pending.boundedPage(t,property,keys(members,"PENDING_SIGNING",1)))actual.add(member(page.family(),pendingSigningItem(t,s),null,
                        "PENDING_SIGNING",s.origin().listing(),s.origin().signing(),s.draft(),s.closedApplication()));
            }else throw missing();
            actual.sort(Comparator.comparing(m->m.item().opaqueRef()));
            if(!actual.equals(members))throw missing();
            return Boolean.TRUE;
        });
    }
    List<HrHandoffCommittedPageJournal.ItemEffect> applyTypedPage(HrHandoffCommittedPageRpc.Command q,HrHandoffLocalSourceIndex.Page page){
        Runnable current=()->q.verify(HrHandoffCommittedPageRpc.Mode.APPLY,Domain.LISTING,marketing,auth,clock.instant());current.run();
        long cutoff=Math.multiplyExact(q.activation().issued(),1000);
        validateSnapshotPage(q.target(),page,cutoff);
        // 提交前实际原范围已全部占位、重核。旧每件准备与其真实效果在同一已提交页事务内落账，绝不残留旧半准备。
        typedPage(q.target(),page,q.activation().recipientBroker(),q.approval(),q.source(),null,null,cutoff,current);
        current.run();
        return typedPage(q.target(),page,q.activation().recipientBroker(),q.approval(),q.source(),q.prepared().get(Domain.LISTING),q.activation(),cutoff,current);
    }
    private static <T> T exactOne(List<T> values){if(values.size()!=1)throw missing();return values.get(0);}
    private List<HrHandoffCommittedPageJournal.ItemEffect> typedPage(Target t,HrHandoffLocalSourceIndex.Page page,long broker,
                String approval,String source,String aggregate,UserSeal activation,long cutoff,Runnable current){
        if((aggregate==null)!=(activation==null)||page.family().domain()!=Domain.LISTING||broker<=0)throw missing();
        boolean applying=activation!=null;var mode=applying?Effect.EFFECTIVE:Effect.PREPARED_NO_EFFECT;
        var membership=new ListingHrEffectMembership(jdbc);
        return ListingHrSuccessorHandler.withinCaseApply(jdbc,t,()->{
            var out=new ArrayList<HrHandoffCommittedPageJournal.ItemEffect>();
            // 仅使用这页已独立真实重核的当前权威资源。原有各族锁、具体来源、前驱与实际CAS全部复用。
            for(var m:page.members()){
                current.run();var ids=m.locators();var kind=m.kind();long listing=id(ids.get(0));
                ListingHrEffectMembership.Member result;
                switch(kind){
                    case "PROPERTY" -> {
                        var home=exactOne(property.readPage(t,List.of(listing)));
                        if(!m.item().equals(home.item()))throw missing();
                        result=property.applyPageMember(t,home,broker,aggregate,activation);
                    }
                    case "APPOINTMENT" -> {
                        var row=exactOne(formalCut(t,cutoff,List.of(ids.get(1))));
                        if(row.listing()!=listing||!m.item().equals(row.item(t)))throw missing();
                        String prior=applying?formal.prepareOf(t,listing,row.id()):null;
                        var k=ListingHrEffectMembership.Kind.APPOINTMENT;
                        if(applying&&(Math.multiplyExact(Math.addExact(activation.issued(),1),1000)>row.planned()
                                ||!aggregate.equals(membership.requirePrepared(t.source().caseRef(),t.version(),t.binding(),
                                   new ListingHrEffectMembership.Member(k,listing,row.id(),prior)))))throw missing();
                        String effect=formal.persistFormalPage(t,listing,row.id(),row.version(),prior,cutoff,aggregate,broker,activation,true,current);
                        result=new ListingHrEffectMembership.Member(k,listing,row.id(),effect);
                    }
                    case "COMMISSION_SIDE" -> {
                        var row=exactOne(commissions.boundedPage(t,List.of(ids.get(1))));
                        if(row.side().listing()!=listing||!m.item().equals(row.item()))throw missing();
                        result=commissions.step(t,mode,activation,row,broker,aggregate);
                    }
                    case "WAITLIST" -> {
                        var row=exactOne(waitlist.boundedPage(t,List.of(ids.get(1))));
                        if(row.row().listing()!=listing||!m.item().equals(row.item()))throw missing();
                        result=waitlist.stepPage(t,mode,activation,row,broker,aggregate);
                    }
                    case "COMPLETED_TRADE_WITNESS" -> {
                        var row=exactOne(completedTrade.closedPageExcludingConsumed(t,List.of(listing),consumedCompletions(t)));
                        if(!m.item().equals(row.item()))throw missing();
                        result=completedTrade.stepPage(t,mode,activation,approval,source,broker,row,aggregate);
                    }
                    case "PENDING_SIGNING" -> {
                        var row=exactOne(pending.boundedPage(t,property,List.of(ids.get(1))));
                        var o=row.origin();var item=o.signing();var k=ListingHrEffectMembership.Kind.PENDING_SIGNING;
                        if(o.listing()!=listing||!m.item().equals(pendingSigningItem(t,row)))throw missing();
                        String prior=applying?pending.preparedId(t,o):null;
                        if(applying&&!aggregate.equals(membership.requirePrepared(t.source().caseRef(),t.version(),t.binding(),
                               new ListingHrEffectMembership.Member(k,listing,item,prior))))throw missing();
                        String effect=pending.persistVerified(t,o,broker,prior,applying,aggregate,activation);
                        result=new ListingHrEffectMembership.Member(k,listing,item,effect);
                    }
                    case "RETURNED_TRANSFER" -> {
                        var row=exactOne(returned.boundedPage(t,property,List.of(ids.get(1))));
                        var o=row.origin();var item=UUID.fromString(o.signing());var k=ListingHrEffectMembership.Kind.RETURNED_TRANSFER;
                        if(o.listing()!=listing||!m.item().equals(returnedTransferItem(t,row)))throw missing();
                        String prior=applying?returned.preparedId(t,o):null;
                        if(applying&&!aggregate.equals(membership.requirePrepared(t.source().caseRef(),t.version(),t.binding(),
                               new ListingHrEffectMembership.Member(k,listing,item,prior))))throw missing();
                        String effect=returned.persistVerified(t,o,broker,prior,applying,aggregate,activation);
                        result=new ListingHrEffectMembership.Member(k,listing,item,effect);
                    }
                    default -> throw missing();
                }
                if(applying){membership.recordPagedEffect(t,m.item(),result);out.add(new HrHandoffCommittedPageJournal.ItemEffect(m.item(),result.effect()));}
                else membership.recordPagedPrepared(t,m.item(),result);
            }
            current.run();return List.copyOf(out);
        });
    }
    void completeTypedPage(HrHandoffCommittedPageRpc.Command q,String effect){
        // 新整域父票已在原末页同事务落账。每项必须具有实际物理效果，空族也已显式验完。
        var t=q.target();var exact=jdbc.queryForObject("""
             SELECT item_count FROM hr_committed_scope WHERE case_ref=? AND version_no=? AND target_digest=? AND effect_receipt=?
             """,Long.class,t.source().caseRef().toString(),t.version(),t.binding(),effect);
        String originals="SELECT item_ref FROM listing_hr_paged_member WHERE case_ref=? AND version_no=? AND effect_id IS NOT NULL";
        var args=new ArrayList<Object>(List.of(t.source().caseRef().toString(),t.version()));
        if(commissions!=null&&commissions.installed()){
            originals+=" UNION ALL SELECT item_ref FROM listing_hr_commission_page_member WHERE case_ref=? AND version_no=? AND effect_id IS NOT NULL";
            args.addAll(List.of(t.source().caseRef().toString(),t.version()));
        }
        // 同一个中央原件只能有一个实际效果；新增类型不能漏计，也不能与旧表重复占位。
        var counts=jdbc.queryForObject("SELECT COUNT(*),COUNT(DISTINCT item_ref) FROM ("+originals+") members",
              (r,n)->List.of(r.getLong(1),r.getLong(2)),args.toArray());
        if(exact==null||counts==null||!counts.equals(List.of(exact,exact)))throw missing();
    }
    void requireTypedComplete(Target t,String effect){scope.requireCompletedEffect(t,effect);}
    // 分页与整域使用同一个已消费旧成交真源，防止复挂牌后的独立新案因旧房号误阻断。
    private Set<String> consumedCompletions(Target t){
        return commissions==null||!commissions.installed()?Set.of():
            ListingCommissionClosedOrigins.read(jdbc,t,property).stream().map(ListingCommissionClosedOrigins.Handled::completion)
                .collect(java.util.stream.Collectors.toSet());
    }
    private static List<String> keys(List<HrHandoffLocalSourceIndex.Member> members,String kind,int offset){
        var out=new TreeSet<String>();
        for(var m:members)if(kind.equals(m.kind())){
            if(m.locators().size()<=offset||!out.add(m.locators().get(offset)))throw missing();
        }
        return List.copyOf(out);
    }
    private static List<Long> numericKeys(List<HrHandoffLocalSourceIndex.Member> members,String kind,int offset){
        var out=new ArrayList<Long>();
        for(String key:keys(members,kind,offset)){
            try{long id=Long.parseLong(key);if(id<=0||!key.equals(Long.toString(id)))throw missing();out.add(id);}
            catch(NumberFormatException invalid){throw missing();}
        }
        return out.stream().sorted().toList();
    }
    private static HrHandoffLocalSourceIndex.Member member(Family family,Item item,HrHandoffStoreDraftJoin.Link link,String kind,Object... actual){
        return new HrHandoffLocalSourceIndex.Member(family,item,link,kind,Arrays.stream(actual).filter(Objects::nonNull).map(Object::toString).toList());
    }
    void bindPartial(HrHandoffLocalPartialPreparation journal){
        scope.bindPartial(journal);if(formal!=null)formal.bindPartial(journal);if(property!=null)property.bindPartial(journal);
        if(returned!=null)returned.bindPartial(journal);if(pending!=null)pending.bindPartial(journal);if(waitlist!=null)waitlist.bindPartial(journal);if(commissions!=null)commissions.bindPartial(journal);
    }
    void requireOldScope(Target t){scope.requireOldScope(t);}
    void lockPartialScope(Target t){scope.lockHandoff(t);}
    void requireOldResource(HrHandoffLocalPartialPreparation.Resource r){
        String[] ids=r.key().split(":",-1);
        switch(r.kind()){
            case "PROPERTY" -> {if(property==null||ids.length!=1)throw missing();property.fence(id(ids[0]));}
            case "APPOINTMENT" -> {if(formal==null||ids.length!=2)throw missing();formal.requireOldFormalMutationOpen(id(ids[0]),UUID.fromString(ids[1]));}
            case "PENDING_SIGNING" -> {if(pending==null||ids.length!=2)throw missing();pending.requireMutationOpen(id(ids[0]),UUID.fromString(ids[1]));}
            case "RETURNED_TRANSFER" -> {if(returned==null||ids.length!=2)throw missing();returned.requireIndependentMutationOpen(id(ids[0]),ids[1]);}
            case "COMMISSION_SIDE" -> {if(commissions==null||ids.length!=1)throw missing();commissions.requireOldMutationOpen(ids[0]);}
            case "WAITLIST" -> {if(waitlist==null||ids.length!=1)throw missing();waitlist.requireOldMutationOpen(ids[0]);}
            case "COMPLETED_TRADE_WITNESS" -> {if(completedTrade==null||ids.length!=1)throw missing();id(ids[0]);}
            // 已完成交易是不可重办的来源见证，实际原件由当前选页和最终完整根验证；不新增交易写权。
            default -> throw missing();
        }
    }
    private static long id(String raw){try{long id=Long.parseLong(raw);if(id<=0||!raw.equals(Long.toString(id)))throw missing();return id;}
        catch(NumberFormatException bad){throw missing();}}
    private record AppointmentCandidate(String id,long listing,long planned,Long store,String authority,Long owner){ }
    private boolean withoutWaitlistStorage(){
        return Boolean.TRUE.equals(jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) c->{
            // 单列控制只适用于真实实例中未安装候补的运行版本，不用 git 文件是否存在作证。
            String catalog=mysql?c.getCatalog():null,schema=mysql?null:c.getSchema();
            try(var rs=c.getMetaData().getTables(catalog,schema,"%",new String[]{"TABLE","BASE TABLE","VIEW"})){
                int scanned=0;var known=new HashSet<String>();
                while(rs.next()){
                    if(++scanned>512)return false;
                    String name=rs.getString("TABLE_NAME").toLowerCase(Locale.ROOT);
                    if(name.contains("waitlist")||name.contains("standby_sign")||name.contains("signing_candidate")){
                        if(waitlist==null||!ListingHrWaitlistResponsibility.TABLES.contains(name)||!known.add(name))return false;
                    }
                }
                return known.isEmpty()||known.equals(ListingHrWaitlistResponsibility.TABLES);
            }
        }));
    }
    private boolean hasWaitlistStorage(){
        if(waitlist==null)return false;
        return Boolean.TRUE.equals(jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) c->{
            try(var rows=c.getMetaData().getTables(mysql?c.getCatalog():null,mysql?null:c.getSchema(),"%",new String[]{"TABLE","BASE TABLE"})){
                while(rows.next())if("listing_signing_waitlist_entry".equalsIgnoreCase(rows.getString("TABLE_NAME")))return true;
                return false;
            }
        }));
    }
    String apply(HrHandoffListingVacantRpc.Order q){
        if(q==null)throw ListingHrScopeAdmission.denied();var t=q.target();outside(t);
        long broker=q.verify(marketing,auth,clock.instant());
        try{return Objects.requireNonNull(write.execute(state->ListingHrSuccessorHandler.withinCaseApply(jdbc,t,()->{
            scope.lockHandoff(t);
            boolean prepare=q.effect()==Effect.PREPARED_NO_EFFECT;
            var rows=jdbc.query("""
                SELECT binding_digest,source_digest,approved_digest,recipient_broker,prepare_digest,effect_digest,prepared_ms
                FROM listing_hr_vacant_receipt WHERE case_ref=? AND version_no=? FOR UPDATE
                """,(r,n)->new Receipt(r.getString(1),r.getString(2),r.getString(3),r.getLong(4),r.getString(5),r.getString(6),r.getLong(7)),
                t.source().caseRef().toString(),t.version());
            if(rows.size()>1)throw ListingHrScopeAdmission.conflict();
            var stored=rows.isEmpty()?null:rows.get(0);
            if(stored!=null&&(!stored.binding().equals(t.binding())||!stored.source().equals(q.source())||!stored.approval().equals(q.approved())
                    ||stored.broker()!=broker))throw ListingHrScopeAdmission.conflict();
            if(!prepare&&(stored==null||!stored.prepared().equals(q.prepares().get(Domain.LISTING))))throw ListingHrScopeAdmission.conflict();
            if(!prepare&&stored.effect()!=null){
                // 真正已生效的同封存订单仅回老收据；日后取消预约或修改挂牌不改变它。
                q.verify(marketing,auth,clock.instant());return stored.effect();
            }
            long now=clock.millis(), observed=stored==null?now:stored.observed();
            if(observed<=0||observed>now)throw ListingHrScopeAdmission.conflict();
            var cut=coverage(t,observed,!prepare,false);String exact=HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore());
            String current=HrHandoffCompletionEvidence.sourceDigest(Domain.LISTING,exact,cut.families());
            if(!current.equals(q.source())||!manifest(q,exact,cut.families()))throw missing();
            if(!prepare)scope.requireExact(t,stored.prepared());
            var members=new ListingHrEffectMembership(jdbc);
            var local=new ArrayList<ListingHrEffectMembership.Member>();
            if(property!=null&&!cut.properties().isEmpty())
                local.addAll(property.applyAll(q,cut.properties(),prepare?null:stored.prepared(),cut.signedHouses()));
            for(var c:cut.commissions())local.add(commissions.step(t,q.effect(),q.activation(),c,broker,prepare?null:stored.prepared()));
            for(var candidate:cut.waitlist())local.add(waitlist.step(q,candidate,broker,prepare?null:stored.prepared()));
            for(var original:cut.completed())local.add(completedTrade.step(q,original,prepare?null:stored.prepared()));
            for(var a:cut.appointments()){
                String localPrepare=null;
                if(!prepare){
                    // 已提交恢复可跨预约的自然截止，但批准时必须有效；绝不续期。
                    long activationEnd=Math.multiplyExact(Math.addExact(q.activation().issued(),1),1000);
                    if(activationEnd>a.planned())throw ListingHrScopeAdmission.conflict();
                    localPrepare=formal.prepareOf(t,a.listing(),a.id());
                    if(!stored.prepared().equals(members.requirePrepared(t.source().caseRef(),t.version(),t.binding(),
                        new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.APPOINTMENT,a.listing(),a.id(),localPrepare))))
                        throw ListingHrScopeAdmission.conflict();
                }
                String applied=formal.persistFormalMember(q,a.listing(),a.id(),a.version(),localPrepare,observed,prepare?null:stored.prepared());
                local.add(new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.APPOINTMENT,a.listing(),a.id(),applied));
            }
            for(var signed:cut.signings()){
                var o=signed.origin();var kind=ListingHrEffectMembership.Kind.PENDING_SIGNING;
                String predecessor=null;
                if(!prepare){
                    predecessor=pending.preparedId(t,o);
                    if(!stored.prepared().equals(members.requirePrepared(t.source().caseRef(),t.version(),t.binding(),
                            new ListingHrEffectMembership.Member(kind,o.listing(),o.signing(),predecessor))))throw missing();
                }
                String applied=pending.persistVerified(t,o,broker,predecessor,!prepare,prepare?null:stored.prepared(),prepare?null:q.activation());
                local.add(new ListingHrEffectMembership.Member(kind,o.listing(),o.signing(),applied));
            }
            for(var handed:cut.transfers()){
                var item=handed.origin();var id=UUID.fromString(item.signing());
                var kind=ListingHrEffectMembership.Kind.RETURNED_TRANSFER;
                String checked=null;
                if(!prepare){
                    checked=returned.preparedId(t,item);
                    if(!stored.prepared().equals(members.requirePrepared(t.source().caseRef(),t.version(),t.binding(),
                            new ListingHrEffectMembership.Member(kind,item.listing(),id,checked))))throw missing();
                }
                String applied=returned.persistVerified(t,item,broker,checked,!prepare,prepare?null:stored.prepared(),prepare?null:q.activation());
                local.add(new ListingHrEffectMembership.Member(kind,item.listing(),id,applied));
            }
            if(prepare){
                String p=local.isEmpty()?ListingHrScopeAdmission.digest("listing-hr-vacant-prepared:v1\n"+t.binding()+"\n"+q.source()+"\n"+q.approved()+"\n"+broker)
                        :members.recordPrepared(t,q.source(),q.approved(),local);
                if(stored!=null&&!stored.prepared().equals(p))throw ListingHrScopeAdmission.conflict();
                if(stored==null&&jdbc.update("""
                         INSERT INTO listing_hr_vacant_receipt(case_ref,version_no,binding_digest,source_digest,approved_digest,recipient_broker,prepare_digest,prepared_ms)
                         VALUES(?,?,?,?,?,?,?,?)
                        """,t.source().caseRef().toString(),t.version(),t.binding(),q.source(),q.approved(),broker,p,observed)!=1)
                    throw ListingHrScopeAdmission.conflict();
                scope.reserve(t,p);q.verify(marketing,auth,clock.instant());return p;
            }
            String p=stored.prepared();
            String effect=local.isEmpty()?ListingHrScopeAdmission.digest("listing-hr-vacant-effective:v1\n"+p+"\n"+q.activation().request()+"\n"+q.activation().previousStep())
                    :members.record(t,q.source(),local);
            if(jdbc.update("""
                      UPDATE listing_hr_vacant_receipt SET effect_digest=? WHERE case_ref=? AND version_no=?
                        AND binding_digest=? AND prepare_digest=? AND effect_digest IS NULL
                    """,effect,t.source().caseRef().toString(),t.version(),t.binding(),p)!=1)throw ListingHrScopeAdmission.conflict();
            q.verify(marketing,auth,clock.instant());return effect;
        })));}
        catch(org.springframework.dao.DataAccessException|org.springframework.transaction.TransactionException failed){
            // 只保留底层错误类别，不写案件、操作数据、查询参数或签名。
            for(Throwable cause=failed;cause!=null;cause=cause.getCause())if(cause instanceof java.sql.SQLException sql){
                LOG.warn("隔离 Listing 同案事务未落账 sqlState={} errno={}",sql.getSQLState(),sql.getErrorCode());break;
            }
            throw missing();
        }
    }
    private boolean manifest(HrHandoffListingVacantRpc.Order q,String exact,List<FamilyCut> cuts){
        var lines=Arrays.asList(q.manifest().split("\n",-1)); String header="LISTING:"+q.source();int pos=lines.indexOf(header);
        if(lines.isEmpty()||!lines.get(0).equals("HR_CASE_SET_V1:"+exact)||pos<1||pos!=lines.lastIndexOf(header)
                ||lines.size()<pos+cuts.size()+2)return false;
        for(var f:cuts){
            if(pos+1>=lines.size()||!lines.get(++pos).equals(f.family().name()+":"+f.coverageRevision()+":"+f.items().size()))return false;
            for(var i:f.items())if(pos+1>=lines.size()||!lines.get(++pos).equals(i.opaqueRef()+":"+i.versionDigest()))return false;
        }
        return pos+1<lines.size()&&lines.get(pos+1).matches("MARKETING:[0-9a-f]{64}");
    }
    private record Receipt(String binding,String source,String approval,long broker,String prepared,String effect,long observed){}
    private boolean exists(String q,Object ...args){return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS("+q+")",Boolean.class,args));}
    private void outside(Target t){
        if(t==null||t.source().company()!=company||TransactionSynchronizationManager.isActualTransactionActive())throw ListingHrScopeAdmission.denied();
    }
    private static AuthzException missing(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
