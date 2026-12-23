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
    void bindWaitlist(ListingHrWaitlistResponsibility candidate){waitlist=Objects.requireNonNull(candidate);}
    void bindCompletedTrade(ListingHrCompletedTradeScope source){completedTrade=Objects.requireNonNull(source);}
    record Appointment(long listing,UUID id,long planned,String version) {
        Item item(Target t){return new Item(ListingHrAppointmentResponsibility.formalItem(t,listing,id),version);}
    }
    record Cut(List<FamilyCut> families,List<Appointment> appointments,List<ListingHrRegisteredProperty.Property> properties,List<ListingHrReturnedTransfer.Admitted> transfers,List<ListingHrPendingSigning.Admitted> signings,Set<Long> signedHouses,List<ListingHrCompletedTradeScope.Closed> completed,List<ListingHrWaitlistResponsibility.Candidate> waitlist){ }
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
        var originalSingle=waitlist==null||!hasWaitlistStorage()?List.<String>of():waitlist.retainedOrigins(t,SigningWaitlistQualification.Mode.SINGLE);
        var originalDual=waitlist==null||!hasWaitlistStorage()?List.<String>of():waitlist.retainedOrigins(t,SigningWaitlistQualification.Mode.DUAL);
        var transfers=returned==null?List.<ListingHrReturnedTransfer.Admitted>of():returned.bounded(t,property);
        var signings=pending==null?List.<ListingHrPendingSigning.Admitted>of():pending.bounded(t,property);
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
        var completed=completedTrade==null?List.<ListingHrCompletedTradeScope.Closed>of():completedTrade.closed(t,committed);
        for(var item:completed){
            if(!signedHouses.add(item.listing())||signedDrafts.contains(item.draft()))throw missing();
            signedDrafts.add(item.draft());
        }
        var properties=property==null?List.<ListingHrRegisteredProperty.Property>of():property.read(t,signedHouses);
        var closed=new ArrayList<String>();for(var h:properties)closed.add(h.closedApplication());
        for(var item:completed)closed.add(item.application());
        for(var item:transfers)closed.add(item.closedApplication());
        for(var item:signings)closed.add(item.closedApplication());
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
                case TRANSFER -> java.util.stream.Stream.concat(transfers.stream().map(x->x.origin().submission()),
                        completed.stream().map(ListingHrCompletedTradeScope.Closed::submission)).toList();
                case COLLAB_BUYER -> originalDual;
                case COLLAB_SELLER -> matchedSellerInvite; // 只扣掉真实已经登记的本笔原卖方，买方或其它协作照旧待核。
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
            if(exists("SELECT 1 FROM "+p+" WHERE next_actor=?",actor))throw missing();
        }
        var appArgs=new ArrayList<Object>();appArgs.add(actor);appArgs.add(t.originalStore());
        var extra=exceptKnown("application_id",closed,appArgs);
        var sideArgs=new ArrayList<Object>();sideArgs.add(actor);sideArgs.add(t.originalStore());
        var unmatchedSide=exceptKnown("collaboration_id",java.util.stream.Stream.concat(matchedSellerInvite.stream(),originalDual.stream()).distinct().toList(),sideArgs);
        if(exists("SELECT 1 FROM listing_hr_collaboration_registration_buyer WHERE actual_buyer=?",actor)
                ||exists("SELECT 1 FROM listing_hr_application_origin WHERE actor_user_id=? AND original_store=?"+extra,appArgs.toArray())
                ||exists("SELECT 1 FROM listing_hr_collaboration_side WHERE actor_user_id=? AND original_store=?"+unmatchedSide,sideArgs.toArray()))throw missing();
        String base=ListingHrScopeAdmission.digest("listing:physical-vacancy:scoped-admission-v1\n"
                +HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore()));
        var appointments=formal==null?List.<Appointment>of():formalCut(t,observed);
        // 真实已完成过户只作成交稿来源成员，不产生新 Listing 经办、原登记更名或主位更新。
        var members=java.util.stream.Stream.of(appointments.stream().map(a->a.item(t)),properties.stream().map(ListingHrRegisteredProperty.Property::item),
                        completed.stream().map(ListingHrCompletedTradeScope.Closed::item),candidateOrders.stream().map(ListingHrWaitlistResponsibility.Candidate::item))
                .flatMap(x->x).sorted(Comparator.comparing(Item::opaqueRef)).toList();
        if(members.size()>64||members.stream().map(Item::opaqueRef).distinct().count()!=members.size())throw missing();
        var transferItems=transfers.stream().map(x->new Item(ListingHrScopeAdmission.digest(
                "listing-hr-returned-transfer:v1\n"+HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore())+"\n"+x.origin().signing()),
                x.origin().commitment())).sorted(Comparator.comparing(Item::opaqueRef)).toList();
        var signingItems=signings.stream().map(x->new Item(ListingHrScopeAdmission.digest(
                "listing-hr-pending-signing:v1\n"+HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore())+"\n"+x.origin().signing()),
                x.origin().version())).sorted(Comparator.comparing(Item::opaqueRef)).toList();
        var completedWitnesses=HrHandoffStoreDraftJoin.ordered(java.util.stream.Stream.concat(completed.stream()
                .map(c->HrHandoffStoreDraftJoin.completedWitness(c.item().opaqueRef())),candidateOrders.stream()
                .map(c->HrHandoffStoreDraftJoin.signingWaitlistWitness(c.item().opaqueRef(),c.row().mode()))).toList());
        return new Cut(FAMILIES.stream().map(f->f==Family.LISTING_APPOINTMENTS_AND_OTHER_WORK&&!completedWitnesses.isEmpty()
                ?new FamilyCut(f,HrHandoffStoreDraftJoin.coverage(completedWitnesses),members,completedWitnesses)
                :new FamilyCut(f,ListingHrScopeAdmission.digest(base+"\n"+f.name()),
                f==Family.LISTING_APPOINTMENTS_AND_OTHER_WORK?members:f==Family.LISTING_RETURNED_TRANSFER?transferItems:
                f==Family.LISTING_PENDING_SIGNING?signingItems:List.of())).toList(),appointments,properties,transfers,signings,Set.copyOf(signedHouses),completed,candidateOrders);
    }
    private String exceptKnown(String field,List<String> known,List<Object> args){
        if(known.isEmpty())return "";
        var typ=mysql?" AS BINARY)":" AS VARBINARY(128))";
        args.addAll(known);
        return " AND ("+field+" IS NULL OR CAST("+field+typ+" NOT IN ("+String.join(",",Collections.nCopies(known.size(),"CAST(?"+typ))+"))";
    }
    private List<Appointment> formalCut(Target t,long observed){
        var actor=t.source().outgoing();
        var rows=jdbc.query("""
            SELECT a.appointment_id,a.listing_id,a.planned_ms,p.original_store,p.authority_digest,l.owner_user_id
              FROM listing_viewing_appointment a
              LEFT JOIN listing_hr_scope_admission p ON p.kind='FORMAL' AND p.entry_id=a.appointment_id
                   AND p.actor_id=a.actor_user_id AND p.company_id=?
              LEFT JOIN listing_info l ON l.id=a.listing_id AND l.deleted=0
             WHERE a.actor_user_id=? OR EXISTS(SELECT 1 FROM listing_hr_appointment_handler h WHERE h.appointment_id=a.appointment_id AND h.next_actor=?)
                    OR EXISTS(SELECT 1 FROM listing_hr_successor_handler h WHERE h.member_kind='APPOINTMENT' AND h.stable_id=a.appointment_id AND h.next_actor=?)
             ORDER BY a.listing_id,a.appointment_id LIMIT 65
            """,(r,n)->new AppointmentCandidate(r.getString(1),r.getLong(2),r.getLong(3),
                r.getObject(4,Long.class),r.getString(5),r.getObject(6,Long.class)),company,actor,actor,actor);
        if(rows.size()>64)throw missing();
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
        formal.requirePriorCoverage(t,out.stream().map(Appointment::id).toList());
        return List.copyOf(out);
    }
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
            scope.locks(t.source().outgoing());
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
