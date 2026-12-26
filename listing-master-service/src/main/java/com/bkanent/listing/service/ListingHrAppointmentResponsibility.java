package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 支持确切的正式预约运行责任；不把原预约人、房源内容归属和自动取消历史解释成当前办理。 */
final class ListingHrAppointmentResponsibility {
    private final JdbcTemplate jdbc;
    private final Pin marketing,auth;
    private final long company;
    private final String listingId;
    private final PrivateKey listingKey;
    private final HrHandoffEffectiveVisibilityRpc visibility;
    private final Clock clock;
    private final ListingHrSuccessorHandler successors;
    private final boolean nativeSuccessor;
    private final TransactionTemplate tx;
    private ListingHrTemporaryAppointmentOrigin temporary;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindHrTemporaryAppointmentOrigin(ListingHrTemporaryAppointmentOrigin origin){ this.temporary=origin; }
    ListingHrAppointmentResponsibility(JdbcTemplate jdbc,Pin marketing,Pin auth,long company,String listingId,PrivateKey listingKey,
            HrHandoffEffectiveVisibilityRpc visibility,Clock clock) {
        this(jdbc,marketing,auth,company,listingId,listingKey,visibility,clock,false);
    }
    ListingHrAppointmentResponsibility(JdbcTemplate jdbc,Pin marketing,Pin auth,long company,String listingId,PrivateKey listingKey,
            HrHandoffEffectiveVisibilityRpc visibility,Clock clock,boolean nativeSuccessor) {
        this.jdbc=jdbc;this.marketing=marketing;this.auth=auth;this.company=company;this.listingId=listingId;this.listingKey=listingKey;
        this.visibility=visibility;this.clock=clock;this.nativeSuccessor=nativeSuccessor;
        successors=new ListingHrSuccessorHandler(jdbc,visibility,listingId,marketing,listingKey,clock);
        tx=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);tx.setTimeout(4);
    }
    /** 只接受真正 Listing 域执行集内部的命令；正式预约本身不签 Listing 整域完成。 */
    record Order(Target t,long listing,UUID appointment,String source,String prepared,UserSeal auth,UUID nonce,long issued,long expires,String keyId,String signature,
                 ListingAppointmentLifecycleService.Source kind) {
        Order(Target t,long listing,UUID appointment,String source,String prepared,UserSeal auth,UUID nonce,long issued,long expires,String keyId,String signature){
            this(t,listing,appointment,source,prepared,auth,nonce,issued,expires,keyId,signature,ListingAppointmentLifecycleService.Source.FORMAL);
        }
        Order {
            if(t==null || listing<=0 || appointment==null || !digest(source) || (prepared!=null && !digest(prepared)) || auth==null || nonce==null || kind==null) throw fail();
        }
        String purpose() { return "bkanent:marketing-to-listing:hr-"+kind.name().toLowerCase(java.util.Locale.ROOT)+"-appointment-v1:"+(prepared==null?"prepare":"apply"); }
        byte[] bytes() { return (t.binding()+"\n"+listing+"\n"+appointment+"\n"+source+"\n"+(prepared==null?"-":prepared)+"\n"+nonce+"\n"
                +issued+"\n"+expires+"\n"+keyId+"\n"+new String(auth.bytes(),StandardCharsets.US_ASCII)+"\n"+auth.signature()).getBytes(StandardCharsets.US_ASCII); }
        void verify(Pin marketing,Pin authPin,Instant now) {
            try {
                if (marketing.key().equals(authPin.key()) || !marketing.id().equals(keyId) || signature==null || issued<=0 || issued>now.getEpochSecond()
                        || expires<=now.getEpochSecond() || expires-issued>8 || auth.actor()==t.source().receiver() || auth.actor()==t.source().outgoing()
                        || !ServiceIdentityCrypto.verify(purpose(),AuthzContract.ALGORITHM,bytes(),ServiceIdentityCrypto.decodeSignature(signature),marketing.key())) throw deny();
                auth.verify(prepared==null?Action.INDEPENDENT_REVIEW:Action.ACTIVATE,t,auth.request(),auth.actor(),auth.originalRequestDigest(),auth.previousStep(),
                        authPin,prepared==null?now:Instant.ofEpochSecond(auth.issued()));
                if (auth.issued()>issued || auth.recipientBroker()<=0) throw deny();
            } catch(IllegalArgumentException bad) { throw deny(); }
        }
    }
    record SourceFact(long originalActor,long originalBroker,String version) { }
    private record Handler(long listing,UUID exact,long version,String target,String source,long originalActor,long originalBroker,
                           long nextActor,long nextBroker,long store,String prepared,String effect) { }
    String execute(Order o) {
        if (o==null || company!=o.t().source().company() || TransactionSynchronizationManager.isActualTransactionActive()) throw deny();
        o.verify(marketing,auth,clock.instant());
        return Objects.requireNonNull(tx.execute(txState->persistVerified(o)));
    }
    static String formalItem(Target t,long listing,UUID appointment){
        return HrHandoffCompletionEvidence.digest("listing-hr-item:v1\n"+HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore())
            +"\n"+Family.LISTING_APPOINTMENTS_AND_OTHER_WORK.name()+"\n"+listing+"\n"+appointment);
    }
    // 总域订单已带本人、独审和实际四域准备原件；不在 Listing 复制 Marketing 的签名私钥。
    String persistFormalMember(HrHandoffListingVacantRpc.Order o,long listing,UUID appointment,String source,String prepared,long observed){
        return persistFormalMember(o,listing,appointment,source,prepared,observed,null);
    }
    String persistFormalMember(HrHandoffListingVacantRpc.Order o,long listing,UUID appointment,String source,String prepared,long observed,String aggregate){
        var t=o.target();var at=clock.instant();long broker=o.verify(marketing,auth,at);
        var member=formalItem(t,listing,appointment)+":"+source;
        if(o.manifest().lines().filter(member::equals).count()!=1
                ||(o.effect()==Effect.EFFECTIVE)!=(prepared!=null))throw fail();
        return persistFormalPage(t,listing,appointment,source,prepared,observed,aggregate,broker,o.activation(),false,()->o.verify(marketing,auth,clock.instant()));
    }
    String persistFormalPage(Target t,long listing,UUID appointment,String source,String prepared,long observed,String aggregate,
                             long broker,UserSeal activation,boolean originalCommittedObservation,Runnable verify){
        if((prepared!=null)!=(activation!=null)||observed<=0||observed>clock.millis())throw fail();
        verify.run();var c=chain(listing,appointment,false);
        if(c!=null&&!c.head().caseRef().equals(t.source().caseRef())){
            ListingHrEffectMembership.writable();
            if(!jdbc.queryForList("SELECT id FROM listing_info WHERE id=? AND deleted=0 FOR UPDATE",Long.class,listing).equals(List.of(listing))
               ||jdbc.queryForList("SELECT appointment_id FROM listing_viewing_appointment WHERE appointment_id=? AND listing_id=? FOR UPDATE",String.class,appointment.toString(),listing).size()!=1)throw fail();
            var locked=chain(listing,appointment,true);
            if(locked==null||!c.equals(locked)||((prepared!=null)!=(aggregate!=null)))throw fail();
            var fact=sourceFromCurrentShop(t,listing,appointment,observed);
            if(fact==null||!source.equals(fact.version())||prepared!=null&&(locked.pending()==null||!prepared.equals(locked.pending().member().prepared())))throw fail();
            var effect=successors.persist(t,locked,appointment,source,broker,aggregate,activation);
            verify.run();return effect;
        }
        return persistMember(t,listing,appointment,source,prepared,broker,
            activation, ListingAppointmentLifecycleService.Source.FORMAL,observed,true,originalCommittedObservation,
            verify);
    }
    String persistVerified(Order o) {
        if(o==null || company!=o.t().source().company())throw deny();
        o.verify(marketing,auth,clock.instant());
        return persistMember(o.t(),o.listing(),o.appointment(),o.source(),o.prepared(),o.auth().recipientBroker(),
                o.auth(),o.kind(),clock.millis(),false,false,()->o.verify(marketing,auth,clock.instant()));
    }
    private String persistMember(Target t,long listing,UUID appointment,String source,String prepared,long broker,UserSeal seal,
            ListingAppointmentLifecycleService.Source kind,long observed,boolean currentListingOrigin,boolean originalCommittedObservation,Runnable verify){
        ListingHrEffectMembership.writable();
        if(company!=t.source().company())throw deny();
        // 正常预约写入和变更同用：先锁挂牌，再锁预约，再处理本案办理指针。
        if(jdbc.queryForList("SELECT id FROM listing_info WHERE id=? AND deleted=0 FOR UPDATE",Long.class,listing).size()!=1
                ||jdbc.queryForList("SELECT appointment_id FROM "+kind.table()+" WHERE appointment_id=? AND listing_id=? FOR UPDATE",
                    String.class,appointment.toString(),listing).size()!=1)throw fail();
        var h=handler(kind,appointment,listing,true);
        var prefix="listing-"+kind.name().toLowerCase(Locale.ROOT)+"-appointment-";
        var prep=HrHandoffCompletionEvidence.digest(prefix+"prepare:v1\n"+t.binding()+"\n"+appointment+"\n"+source+"\n"+broker);
        if(h!=null&&(h.listing()!=listing||!h.exact().equals(t.source().caseRef())||h.version()!=t.version()||!h.target().equals(t.binding())
                ||!h.source().equals(source)||h.nextActor()!=t.source().receiver()||h.nextBroker()!=broker||!prep.equals(h.prepared())))throw fail();
        if(prepared!=null&&(h==null||!prepared.equals(h.prepared())))throw fail();
        if(prepared!=null&&h.effect()!=null){verify.run();return h.effect();}
        var captured=kind==ListingAppointmentLifecycleService.Source.FORMAL?source(t,listing,appointment,prepared==null&&!originalCommittedObservation?clock.millis():observed,currentListingOrigin):source(t,kind,listing,appointment);
        if(captured==null||!source.equals(captured.version())||captured.originalBroker()==broker)throw fail();
        if(prepared==null){
            if(h==null&&jdbc.update("""
                    INSERT INTO %s(appointment_id,listing_id,case_ref,version_no,target_digest,source_digest,
                    original_actor,original_broker,next_actor,next_broker,original_store,prepared_id) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                    """.formatted(table(kind)),appointment.toString(),listing,t.source().caseRef().toString(),t.version(),t.binding(),source,captured.originalActor(),
                    captured.originalBroker(),t.source().receiver(),broker,t.originalStore(),prep)!=1)throw fail();
            verify.run();return prep;
        }
        var effective=HrHandoffCompletionEvidence.digest(prefix+"effective:v1\n"+prep+"\n"+seal.previousStep());
        if(jdbc.update("UPDATE "+table(kind)+" SET effect_id=? WHERE appointment_id=? AND prepared_id=? AND effect_id IS NULL",
                effective,appointment.toString(),prep)!=1)throw fail();
        verify.run();return effective;
    }
    SourceFact source(Target t,ListingAppointmentLifecycleService.Source kind,long listing,UUID appointment){
        return kind==ListingAppointmentLifecycleService.Source.FORMAL ? source(t,listing,appointment)
                : temporary==null ? null : temporary.source(t,listing,appointment,clock);
    }
    SourceFact source(Target t,long listing,UUID appointment) { return source(t,listing,appointment,clock.millis(),false); }
    SourceFact sourceFromCurrentShop(Target t,long listing,UUID appointment,long observed) {
        var c=chain(listing,appointment,false);
        if(c==null)return source(t,listing,appointment,observed,true);
        var old=c.head();
        var raw=source(t,listing,appointment,observed,true,old.original());
        if(raw==null||raw.originalBroker()!=old.originalBroker())throw fail();
        return new SourceFact(raw.originalActor(),raw.originalBroker(),HrHandoffCompletionEvidence.digest(raw.version()+"\n"+successors.predecessor(t,c)));
    }
    private SourceFact source(Target t,long listing,UUID appointment,long observed,boolean currentListingOrigin) {
        return source(t,listing,appointment,observed,currentListingOrigin,t.source().outgoing());
    }
    private SourceFact source(Target t,long listing,UUID appointment,long observed,boolean currentListingOrigin,long originalActor) {
        // 只读取挂牌时签名的即时办理门店；归属日店不产生新权限，缺原件绝不回填。
        String parent=currentListingOrigin?"""
                JOIN listing_registration_day_store_origin p ON p.listing_id=a.listing_id AND p.company_id=o.company_id
                  AND p.current_store_org_id=o.current_store_org_id AND p.current_store_business_id=o.current_store_business_id
                  AND p.actor_user_id=l.owner_user_id AND p.broker_id=l.broker_id AND p.listing_version=0
                  AND p.current_membership_id>0 AND p.current_mapping_version>0 AND p.verified_at_epoch>0
                """:"""
                JOIN listing_registration_store_origin p ON p.listing_id=a.listing_id AND p.company_id=o.company_id AND p.store_org_id=o.current_store_org_id
                  AND p.store_business_id=o.current_store_business_id AND p.listing_version=0 AND p.verified_at_epoch>0
                """;
        var rows=jdbc.query("""
                SELECT a.actor_user_id,a.broker_id,a.listing_version,a.inquiry_id,a.buyer_id,a.created_ms,a.planned_ms,
                       a.request_hash,o.command_digest,o.customer_evidence_digest,o.operation_digest,o.receipt_digest,p.receipt_digest
                FROM listing_viewing_appointment a JOIN listing_info l ON l.id=a.listing_id AND l.deleted=0 AND l.status='ON_SALE' AND l.version=a.listing_version
                JOIN listing_viewing_appointment_day_store_origin o ON o.appointment_id=a.appointment_id AND o.actor_user_id=a.actor_user_id
                  AND o.broker_id=a.broker_id AND o.listing_id=a.listing_id AND o.listing_version=a.listing_version AND o.inquiry_id=a.inquiry_id
                  AND o.planned_ms=a.planned_ms AND o.command_id=a.request_id AND o.current_store_org_id=? AND o.company_id=? AND o.verified_at_epoch>0
                %s
                WHERE a.appointment_id=? AND a.listing_id=? AND a.actor_user_id=? AND a.status='SCHEDULED' AND a.planned_ms>? AND a.planned_ms>a.created_ms
                  AND NOT EXISTS (SELECT 1 FROM listing_viewing_appointment_cancellation x WHERE x.source_type='FORMAL' AND x.appointment_id=a.appointment_id)
                  AND NOT EXISTS (SELECT 1 FROM listing_signing_appointment_cancellation y WHERE y.source_type='FORMAL' AND y.appointment_id=a.appointment_id)
                  AND NOT EXISTS (SELECT 1 FROM listing_signing_primary_hold h
                    JOIN listing_signing_registration sr ON sr.signing_id=h.signing_id AND sr.initial_hold_id=h.hold_id
                    WHERE h.listing_id=a.listing_id AND sr.status='APPROVED')
                LIMIT 2
                """.formatted(parent),(r,n)->{
            var values=new ArrayList<String>(); values.add(appointment.toString());values.add(Long.toString(listing));
            for(int i=1;i<=7;i++) values.add(Long.toString(r.getLong(i)));
            var request=r.getBytes(8);
            if(request==null || request.length!=32 || !HexFormat.of().formatHex(request).equals(r.getString(9))) throw fail();
            for(int i=9;i<=13;i++) { String v=r.getString(i); if(!digest(v)) throw fail(); values.add(v); }
            return new SourceFact(r.getLong(1),r.getLong(2),HrHandoffCompletionEvidence.digest(String.join("\n",values)));
        },t.originalStore(),company,appointment.toString(),listing,originalActor,observed);
        return rows.size()==1?rows.get(0):null;
    }
    record Access(boolean adopted,boolean narrowListingRead) {}
    boolean overrideActive(ListingAppointmentLifecycleService.Source kind,long listing,UUID appointment,long actor,long broker,boolean write) {
        return access(kind,listing,appointment,actor,broker,write).adopted();
    }
    Access access(ListingAppointmentLifecycleService.Source kind,long listing,UUID appointment,long actor,long broker,boolean write) {
        if(kind==ListingAppointmentLifecycleService.Source.FORMAL&&nativeSuccessor){
            var first=handler(kind,appointment,listing,write);
            var c=chain(listing,appointment,write);
            if(c!=null){
                var h=c.head();
                if(h.current()!=actor||h.broker()!=broker||!Long.valueOf(h.store()).equals(AuthzRequestScope.businessIdentity(AuthzContract.ORG_STORE_IDENTITY))
                    ||!Long.valueOf(company).equals(AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY)))throw deny();
                if(!jdbc.queryForList("""
                     SELECT a.appointment_id FROM listing_viewing_appointment a JOIN listing_info l ON l.id=a.listing_id AND l.deleted=0
                      WHERE a.appointment_id=? AND a.listing_id=? AND a.actor_user_id=? AND a.broker_id=?
                    """,String.class,appointment.toString(),listing,h.original(),h.originalBroker()).equals(List.of(appointment.toString())))throw deny();
                // 仅本次预约域已真实生效的第二及后续案可替代本预约附带的挂牌本人读取，不授普通挂牌访问。
                successors.fence(c,write);
                return new Access(true,!h.caseRef().equals(first.exact()));
            }
        }
        return new Access(originalAccess(kind,listing,appointment,actor,broker,write),false);
    }
    private boolean originalAccess(ListingAppointmentLifecycleService.Source kind,long listing,UUID appointment,long actor,long broker,boolean write) {
        if(kind==ListingAppointmentLifecycleService.Source.TEMPORARY&&temporary==null)return false;
        var row=handler(kind,appointment,listing,write);
        if (row==null) return false;
        if (row.listing()!=listing) throw deny();
        if (row.effect()==null) {
            if(write)checkOrRelease(kind,listing,appointment,row); // 本案仍有效准备时不允许普通改动。
            return false;
        }
        if (row.nextActor()!=actor || row.nextBroker()!=broker || !Long.valueOf(row.store()).equals(AuthzRequestScope.businessIdentity(AuthzContract.ORG_STORE_IDENTITY))
                || !Long.valueOf(company).equals(AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY))) throw deny();
        var aggregate=new ListingHrEffectMembership(jdbc).require(row.exact(),row.version(),row.target(),
                new ListingHrEffectMembership.Member(kind==ListingAppointmentLifecycleService.Source.FORMAL?ListingHrEffectMembership.Kind.APPOINTMENT:ListingHrEffectMembership.Kind.TEMP_APPOINTMENT,listing,appointment,row.effect()));
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.LISTING,row.exact(),row.version(),row.target(),aggregate,clock.instant(),listingId,listingKey);
        var proof=visibility.check(q); if (proof==null) throw fail(); proof.verify(q,marketing,clock.instant());
        return true;
    }
    ListingHrSuccessorHandler.Chain chain(long listing,UUID appointment,boolean lock){
        if(!nativeSuccessor)return null;
        var h=handler(ListingAppointmentLifecycleService.Source.FORMAL,appointment,listing,lock);
        if(h==null||h.effect()==null)return null;
        return successors.chain(new ListingHrSuccessorHandler.Member(ListingHrEffectMembership.Kind.APPOINTMENT,appointment.toString(),listing,
                h.exact(),h.version(),h.target(),appointment,h.originalActor(),h.originalBroker(),h.store(),h.nextActor(),h.nextBroker(),
                h.source(),h.prepared(),h.effect()),lock);
    }
    void requireHistoricalCurrent(ListingHrSuccessorHandler.Chain c){successors.requireComplete(c.head());}
    String prepareOf(Target t,long listing,UUID appointment){
        var c=chain(listing,appointment,true);
        if(c!=null&&!c.head().caseRef().equals(t.source().caseRef())){
            successors.predecessor(t,c);var p=c.pending();if(p==null)throw fail();return p.member().prepared();
        }
        var h=handler(ListingAppointmentLifecycleService.Source.FORMAL,appointment,listing,true);
        if(h==null||!h.exact().equals(t.source().caseRef())||h.version()!=t.version()||!h.target().equals(t.binding()))throw fail();
        return h.prepared();
    }
    void requirePriorCoverage(Target t,List<UUID> enumerated){
        if(!nativeSuccessor)return;
        var prior=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
            SELECT DISTINCT listing_id,appointment_id FROM listing_hr_appointment_handler WHERE next_actor=?
            UNION SELECT DISTINCT listing_id,stable_id FROM listing_hr_successor_handler WHERE member_kind='APPOINTMENT' AND next_actor=? ORDER BY listing_id,appointment_id /* HR_PAGE */
            """,(r,n)->new String[]{r.getString(1),r.getString(2)},t.source().outgoing(),t.source().outgoing());
        for(var x:prior){
            var id=UUID.fromString(x[1]);var c=chain(Long.parseLong(x[0]),id,false);if(c==null)throw fail();
            successors.requireComplete(c.head());
            if(c.head().current()==t.source().outgoing()&&c.head().store()==t.originalStore()&&!enumerated.contains(id))throw fail();
        }
    }
    private HrHandoffLocalPartialPreparation partial;
    void bindPartial(HrHandoffLocalPartialPreparation value){if(partial!=null)throw fail();partial=Objects.requireNonNull(value);}
    void requirePartialFormalWrite(ListingAppointmentLifecycleService.Source source,long listing,UUID appointment){
        if(source==ListingAppointmentLifecycleService.Source.FORMAL&&partial!=null)
            partial.allowResource(new HrHandoffLocalPartialPreparation.Resource("APPOINTMENT",listing+":"+appointment));
    }
    void requireOldFormalMutationOpen(long listing,UUID id){
        if(!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly())throw fail();
        requirePartialFormalWrite(ListingAppointmentLifecycleService.Source.FORMAL,listing,id);
        var chain=chain(listing,id,true);
        if(chain!=null){successors.fence(chain,true);return;}
        var h=handler(ListingAppointmentLifecycleService.Source.FORMAL,id,listing,true);
        if(h!=null)checkOrRelease(ListingAppointmentLifecycleService.Source.FORMAL,listing,id,h);
    }
    private void requirePartialParent(long listing,Long cutoff){
        if(partial==null)return;
        // 当前具体真实预约才参与父件保护，不按挂牌一刀切拦其它经纪人的原预约。
        var args=new ArrayList<Object>(List.of(Long.toString(listing),listing));
        var deadline=cutoff==null?"":" AND a.status='SCHEDULED' AND a.planned_ms>=?";
        if(cutoff!=null)args.add(cutoff);
        var ids=HrHandoffJdbcPages.list(jdbc,"""
            SELECT a.appointment_id FROM listing_viewing_appointment a JOIN hr_local_partial_resource h
             ON h.resource_kind='APPOINTMENT' AND h.resource_key=CONCAT(?,':',a.appointment_id) AND h.active_slot=1
            WHERE a.listing_id=?
            """+deadline+" ORDER BY a.appointment_id /* HR_PAGE */ FOR UPDATE",String.class,args.toArray());
        for(String raw:ids)requirePartialFormalWrite(ListingAppointmentLifecycleService.Source.FORMAL,listing,UUID.fromString(raw));
    }
    void requireSigningDispositionOpen(ListingAppointmentLifecycleService.Source source,long listing,long cutoff){
        if(source==ListingAppointmentLifecycleService.Source.TEMPORARY&&temporary==null)return;
        if(!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly())throw fail();
        if(source==ListingAppointmentLifecycleService.Source.FORMAL)requirePartialParent(listing,cutoff);
        // 只核本次批准真正会取消的预约。保留批准当天、不相关房源和已取消事项的原逻辑。
        var due=jdbc.queryForList("""
            SELECT a.appointment_id FROM %s a JOIN %s h ON h.appointment_id=a.appointment_id AND h.listing_id=a.listing_id
             WHERE a.listing_id=? AND a.status='SCHEDULED' AND a.planned_ms>=?
             ORDER BY a.appointment_id LIMIT 65 FOR UPDATE
            """.formatted(source.table(),table(source)),String.class,listing,cutoff);
        if(due.size()>64)throw fail();
        for(var value:due){
            var id=UUID.fromString(value);
            var c=source==ListingAppointmentLifecycleService.Source.FORMAL?chain(listing,id,true):null;
            if(c!=null){successors.fence(c,true);continue;}
            var h=handler(source,id,listing,true);
            if(h==null)throw fail();
            var members=new ListingHrEffectMembership(jdbc);
            var m=new ListingHrEffectMembership.Member(source==ListingAppointmentLifecycleService.Source.FORMAL?
                    ListingHrEffectMembership.Kind.APPOINTMENT:ListingHrEffectMembership.Kind.TEMP_APPOINTMENT,listing,id,h.effect()==null?h.prepared():h.effect());
            String r=h.effect()==null?members.requirePrepared(h.exact(),h.version(),h.target(),m):members.require(h.exact(),h.version(),h.target(),m);
            var q=HrHandoffEffectiveVisibilityRpc.Query.sign(h.effect()==null?HrHandoffEffectiveVisibilityRpc.Purpose.RELEASE_PREPARED:
                    HrHandoffEffectiveVisibilityRpc.Purpose.VISIBLE_AFTER_COMPLETE,Domain.LISTING,h.exact(),h.version(),h.target(),r,clock.instant(),listingId,listingKey);
            var signed=visibility.check(q);
            if(signed==null)throw fail();
            signed.verify(q,marketing,clock.instant());
            if(h.effect()==null&&jdbc.update("DELETE FROM "+table(source)+" WHERE appointment_id=? AND listing_id=? AND case_ref=? AND version_no=?"
                    +" AND target_digest=? AND prepared_id=? AND effect_id IS NULL",value,listing,h.exact().toString(),h.version(),h.target(),h.prepared())!=1)throw fail();
        }
    }
    void requireParentChange(long listing){
        // 与预约准备持有同一挂牌行锁；父件变更只挡本案受保护的精确预约。
        if(!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly())throw fail();
        if(jdbc.queryForList("SELECT id FROM listing_info WHERE id=? AND deleted=0 FOR UPDATE",Long.class,listing).size()!=1)throw fail();
        requirePartialParent(listing,null);
        var rows=jdbc.queryForList("""
             SELECT appointment_id FROM listing_hr_appointment_handler WHERE listing_id=? ORDER BY appointment_id LIMIT 65 FOR UPDATE
             """,String.class,listing);
        if(rows.size()>64)throw fail();
        for(String raw:rows){
            var id=UUID.fromString(raw);var c=chain(listing,id,true);
            if(c!=null){successors.fence(c,true);continue;}
            var h=handler(ListingAppointmentLifecycleService.Source.FORMAL,id,listing,true);
            if(h==null)throw fail();
            checkOrRelease(ListingAppointmentLifecycleService.Source.FORMAL,listing,id,h);
        }
    }
    private void checkOrRelease(ListingAppointmentLifecycleService.Source kind,long listing,UUID id,Handler h){
        var members=new ListingHrEffectMembership(jdbc);
        var m=new ListingHrEffectMembership.Member(kind==ListingAppointmentLifecycleService.Source.FORMAL?
                ListingHrEffectMembership.Kind.APPOINTMENT:ListingHrEffectMembership.Kind.TEMP_APPOINTMENT,listing,id,
                h.effect()==null?h.prepared():h.effect());
        String r=h.effect()==null?members.requirePrepared(h.exact(),h.version(),h.target(),m):members.require(h.exact(),h.version(),h.target(),m);
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(h.effect()==null?HrHandoffEffectiveVisibilityRpc.Purpose.RELEASE_PREPARED:
                HrHandoffEffectiveVisibilityRpc.Purpose.VISIBLE_AFTER_COMPLETE,Domain.LISTING,h.exact(),h.version(),h.target(),r,clock.instant(),listingId,listingKey);
        var signed=visibility.check(q);
        if(signed==null)throw fail();signed.verify(q,marketing,clock.instant());
        if(h.effect()==null&&jdbc.update("DELETE FROM "+table(kind)+" WHERE appointment_id=? AND listing_id=? AND case_ref=? AND version_no=?"
                +" AND target_digest=? AND prepared_id=? AND effect_id IS NULL",id.toString(),listing,h.exact().toString(),h.version(),h.target(),h.prepared())!=1)throw fail();
    }
    private static String table(ListingAppointmentLifecycleService.Source source){
        return source==ListingAppointmentLifecycleService.Source.FORMAL?"listing_hr_appointment_handler":"listing_hr_temporary_appointment_handler";
    }
    private Handler handler(ListingAppointmentLifecycleService.Source source,UUID ap,long listing,boolean lock) {
        var rows=jdbc.query("""
                SELECT listing_id,case_ref,version_no,target_digest,source_digest,original_actor,original_broker,next_actor,next_broker,original_store,
                  prepared_id,effect_id FROM %s WHERE appointment_id=? AND listing_id=?
                """.formatted(table(source))+(lock?" FOR UPDATE":""),(r,n)->new Handler(r.getLong(1),UUID.fromString(r.getString(2)),r.getLong(3),r.getString(4),r.getString(5),
                r.getLong(6),r.getLong(7),r.getLong(8),r.getLong(9),r.getLong(10),r.getString(11),r.getString(12)),ap.toString(),listing);
        if (rows.size()>1) throw fail(); return rows.isEmpty()?null:rows.get(0);
    }
    private static boolean digest(String value) { return value!=null && value.matches("[0-9a-f]{64}"); }
    private static AuthzException deny() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException fail() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
}
