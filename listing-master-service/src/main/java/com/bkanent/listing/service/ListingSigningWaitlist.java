package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.SigningWaitlistQualification.*;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 同一房源行锁下调度候补。递补是独立占位，不是正式签约或业绩。 */
@Service
@ConditionalOnProperty(name=ListingSigningWaitlist.SWITCH,havingValue="true")
public class ListingSigningWaitlist {
    public static final String SWITCH="listing.signing-waitlist.enabled";
    static final long CONFIRM_MS=72*60*60*1000L;
    static final int LIMIT=3;
    static final String ENTRY="""
        SELECT waitlist_id,listing_id,sale_review_id,queue_sequence,company_id,original_store,listing_version,
          buyer_profile,seller_profile,buyer_attestation,buyer_identity_version,seller_attestation,seller_identity_version,
          original_actor,original_broker,seller_actor,seller_broker,intake_origin,intake_mode,intake_digest,enqueued_ms,
          stage,version_no,promotion_id,promoted_ms,expires_ms,confirmed_ms,confirmed_by,signing_id
          FROM listing_signing_waitlist_entry
        """;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate write;
    private final Clock clock;
    private final ListingSigningWaitlistQualificationClient eligibility;
    private final ObjectProvider<ListingHrWaitlistResponsibility> handoff;
    private final ObjectProvider<ListingHrScopeAdmission> scope;

    @org.springframework.beans.factory.annotation.Autowired
    ListingSigningWaitlist(JdbcTemplate jdbc,PlatformTransactionManager tx,ListingSigningWaitlistQualificationClient eligibility,
            ObjectProvider<ListingHrWaitlistResponsibility> handoff,ObjectProvider<ListingHrScopeAdmission> scope,
            org.springframework.core.env.Environment env){
        this(jdbc,tx,eligibility,handoff,scope,isolatedClock(env));
    }
    ListingSigningWaitlist(JdbcTemplate jdbc,PlatformTransactionManager tx,ListingSigningWaitlistQualificationClient eligibility,
            ObjectProvider<ListingHrWaitlistResponsibility> handoff,ObjectProvider<ListingHrScopeAdmission> scope,Clock clock){
        this.jdbc=jdbc;this.eligibility=eligibility;this.handoff=handoff;this.scope=scope;this.clock=clock;this.write=new TransactionTemplate(tx);
        write.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
    }

    private static Clock isolatedClock(org.springframework.core.env.Environment env){
        String file=env.getProperty("listing.signing-waitlist.isolated-clock-file","");
        if(file.isBlank())return Clock.systemUTC();
        if(!env.acceptsProfiles(org.springframework.core.env.Profiles.of(HrHandoffIngress.PROFILE)))throw new IllegalStateException("候补受控时间仅允许隔离验收");
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var path=java.nio.file.Path.of(file);
        return new Clock(){
            @Override public java.time.ZoneId getZone(){return java.time.ZoneOffset.UTC;}
            @Override public Clock withZone(java.time.ZoneId zone){if(!getZone().equals(zone))throw new IllegalArgumentException();return this;}
            @Override public Instant instant(){
                try{return Instant.ofEpochMilli(Long.parseLong(java.nio.file.Files.readString(path).strip()));}
                catch(java.io.IOException|IllegalArgumentException invalid){throw unavailable();}
            }
        };
    }
    public record Admission(String requestId,Long expectedVersion){}
    public record Change(String requestId,Long expectedVersion){}
    public record Receipt(String waitlistId,String status,Long version,Integer position,boolean queueFull,Instant originalDeadline){}
    record Who(long actor,long broker,long company,long store){}
    record Intake(UUID origin,Mode mode,long listing,long listingVersion,long sellerUser,long sellerBroker,Party buyer,Party seller,
                  long expiresMs,String digest) {}
    record House(long id,long version,Long seller,Long sellerUser,Long sellerBroker,String status,int deleted){}
    record Entry(UUID id,long listing,UUID cycle,long sequence,long company,long store,long listingVersion,Party buyer,Party seller,
                 long originActor,long originBroker,long sellerActor,long sellerBroker,UUID source,Mode mode,String intakeDigest,long enqueued,
                 String stage,long version,UUID promotion,Long promoted,Long expires,Long confirmed,Long confirmer,String signing) {
        Target proof(Who handler){return new Target(id,version,listing,cycle,company,store,handler.actor(),handler.broker(),sellerActor,sellerBroker,mode,buyer,seller,intakeDigest);}
        boolean open(){return stage.equals("WAITING")||stage.equals("RESERVED")||stage.equals("CONFIRMED");}
    }
    record Stored(Receipt receipt,long listing,String action,String digest){}

    Receipt enqueue(Intake intake,String request){
        if(intake==null||intake.origin()==null||intake.mode()==null||intake.listing()<1||!validKey(request)
                ||intake.listingVersion()<0||intake.buyer()==null||intake.seller()==null||intake.expiresMs()<=System.currentTimeMillis()
                ||!ListingHrEffectMembership.hash(intake.digest()))throw invalid();
        Who actor=actor(intake.mode());
        String digest=stamp("enqueue",intake.listing(),intake.origin(),intake.listingVersion(),intake.mode(),intake.buyer(),intake.seller());
        var admit=scope.getIfAvailable();
        var opening=admit==null?null:admit.original(actor.actor());
        if(opening!=null&&(opening.shop()==null||!opening.shop().equals(actor.store())||opening.authority()==null))throw deny();
        return Objects.requireNonNull(write.execute(tx->{
            if(admit!=null)admit.allowCreation(opening);
            House house=lock(intake.listing());actor(intake.mode());
            Stored old=old(actor.actor(),request);
            if(old!=null)return replay(old,house.id(),"ENQUEUE",digest,actor);
            if(intake.expiresMs()<=System.currentTimeMillis())throw new AuthzException(AuthzErrorCode.EXPIRED);
            if(!open(house)||house.version()!=intake.listingVersion()||!Objects.equals(house.seller(),intake.seller().profileId())
                    ||!Objects.equals(house.sellerUser(),intake.sellerUser())||!Objects.equals(house.sellerBroker(),intake.sellerBroker()))
                throw conflict();
            UUID key=saleReview(house);ensureCycle(house.id(),key);
            boolean liveMain=ordinary(house.id())||active(house.id())!=null;
            if(!liveMain)throw conflict(); // 无主位仍走原真实签约，不能以入队替代持位。
            if(exists("""
                SELECT 1 FROM listing_signing_primary_hold h JOIN listing_signing_registration s ON s.signing_id=h.signing_id
                 JOIN listing_signing_draft d ON d.draft_id=s.draft_id WHERE h.listing_id=? AND d.buyer_profile_id=?
                """,house.id(),intake.buyer().profileId()))throw conflict();
            var held=active(house.id());
            if(held!=null&&held.buyer().profileId()==intake.buyer().profileId())throw conflict();
            int n=count(house.id(),key);
            if(n>=LIMIT)return remember(actor.actor(),request,house.id(),"ENQUEUE",digest,
                    new Receipt(null,"WAITLIST_FULL",null,null,true,null));
            var id=UUID.randomUUID();
            var seq=one(jdbc.queryForList("""
                SELECT next_sequence FROM listing_signing_waitlist_cycle WHERE listing_id=? AND sale_review_id=?
                 AND completion_id IS NULL FOR UPDATE
                """,Long.class,house.id(),key.toString()));
            expectOne(jdbc.update("UPDATE listing_signing_waitlist_cycle SET next_sequence=? WHERE listing_id=? AND sale_review_id=? AND next_sequence=?",
                    Math.incrementExact(seq),house.id(),key.toString(),seq));
            String sourceDigest=opening==null?intake.digest():stamp(intake.digest(),opening.authority());
            expectOne(jdbc.update("""
                INSERT INTO listing_signing_waitlist_entry(waitlist_id,listing_id,sale_review_id,queue_sequence,company_id,original_store,
                  listing_version,buyer_profile,seller_profile,buyer_attestation,buyer_identity_version,seller_attestation,seller_identity_version,
                  original_actor,original_broker,seller_actor,seller_broker,intake_origin,intake_mode,intake_digest,enqueued_ms,stage,version_no)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'WAITING',1)
                """,id.toString(),house.id(),key.toString(),seq,actor.company(),actor.store(),intake.listingVersion(),
                    intake.buyer().profileId(),intake.seller().profileId(),intake.buyer().attestationId(),intake.buyer().revision(),
                    intake.seller().attestationId(),intake.seller().revision(),actor.actor(),actor.broker(),intake.sellerUser(),intake.sellerBroker(),
                    intake.origin().toString(),intake.mode().name(),sourceDigest,clock.millis()));
            Entry row=exact(house.id(),id,false);
            requireEligible(row,actor);
            if(intake.expiresMs()<=System.currentTimeMillis())throw new AuthzException(AuthzErrorCode.EXPIRED);
            actor(intake.mode());
            return remember(actor.actor(),request,house.id(),"ENQUEUE",digest,new Receipt(id.toString(),"WAITING",1L,n+1,n+1==LIMIT,null));
        }));
    }

    public Receipt read(long listing,UUID order){
        return Objects.requireNonNull(write.execute(tx->{
            lock(listing);Entry row=exact(listing,order,false); Who actor=actorForExisting(row); requireHolder(row,actor,false);
            return view(row);
        }));
    }
    public Receipt withdraw(long listing,UUID order,Change input){return change(listing,order,input,"WITHDRAW");}
    public Receipt confirm(long listing,UUID order,Change input){return change(listing,order,input,"CONFIRM");}
    private Receipt change(long listing,UUID order,Change input,String action){
        if(input==null||input.expectedVersion()==null||input.expectedVersion()<1||!validKey(input.requestId()))throw invalid();
        String digest=stamp(action,listing,order,input.expectedVersion());
        return Objects.requireNonNull(write.execute(tx->{
            House house=lock(listing);Entry row=exact(listing,order,true);Who actor=actorForExisting(row);
            requireHolder(row,actor,false);
            var previous=old(actor.actor(),input.requestId());
            if(previous!=null)return replay(previous,listing,action,digest,actor);
            requireHolder(row,actor,true);
            if(input.expectedVersion()!=row.version())throw conflict();
            long now=clock.millis();
            if(action.equals("WITHDRAW")){
                if(!row.stage().equals("WAITING"))throw conflict();
                transition(row,"LEFT");
            } else {
                if(!row.stage().equals("RESERVED")||row.expires()==null||now>=row.expires())throw new AuthzException(AuthzErrorCode.EXPIRED);
                if(ordinary(listing)||!Objects.equals(row.promotion(),Objects.requireNonNull(active(listing)).promotion()))throw conflict();
                requireEligible(row,actor);
                now=clock.millis();
                if(now>=row.expires())throw new AuthzException(AuthzErrorCode.EXPIRED);
                if(!actorForExisting(row).equals(actor))throw deny();
                expectOne(jdbc.update("""
                    UPDATE listing_signing_waitlist_entry SET stage='CONFIRMED',version_no=version_no+1,confirmed_ms=?,confirmed_by=?
                     WHERE waitlist_id=? AND version_no=? AND promotion_id=? AND expires_ms=? AND stage='RESERVED'
                    """,now,actor.actor(),order.toString(),row.version(),row.promotion().toString(),row.expires()));
            }
            return remember(actor.actor(),input.requestId(),house.id(),action,digest,view(exact(listing,order,false)));
        }));
    }

    /** 原主位已按原单释放。同一房源锁下直接给队首，不留抢位窗口。 */
    void afterOriginalReleased(long listing,UUID release){
        requireTransaction();
        var house=lock(listing);
        if(ordinary(listing)||active(listing)!=null)throw conflict();
        promote(house,release);
    }
    void sealCompleted(long listing,UUID completion){
        requireTransaction();
        var house=lock(listing);var key=latestCycle(listing);
        if(key==null)return; // 未曾存在候补，不为旧办结补造周期。
        if(!open(house)||!key.equals(saleReview(house)))throw conflict();
        expectOne(jdbc.update("UPDATE listing_signing_waitlist_cycle SET completion_id=? WHERE listing_id=? AND sale_review_id=? AND completion_id IS NULL",
                completion.toString(),listing,key.toString()));
        for(Entry row: waiting(listing,key)){
            var broker=holder(row,true);
            transition(row,"SEALED");notice(row,"COMPLETED",broker.actor(),completion,clock.millis());
        }
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString="${listing.signing-waitlist.expire-interval-ms:30000}")
    public void expireDue(){
        record Due(long listing,UUID order,long version,UUID promotion){}
        var found=jdbc.query("""
            SELECT listing_id,waitlist_id,version_no,promotion_id FROM listing_signing_waitlist_entry
             WHERE stage='RESERVED' AND expires_ms<=? ORDER BY expires_ms,waitlist_id LIMIT 16
            """,(r,n)->new Due(r.getLong(1),uuid(r.getString(2)),r.getLong(3),uuid(r.getString(4))),clock.millis());
        for(var due:found){
            try{write.executeWithoutResult(tx->{
                var house=lock(due.listing());
                var latest=exact(due.listing(),due.order(),true);
                if(!latest.stage().equals("RESERVED")||latest.version()!=due.version()||!due.promotion().equals(latest.promotion())
                        ||latest.expires()==null||clock.millis()<latest.expires())return;
                holder(latest,true); // 已在原 HR 准备窗口则保留版本，不能抢先释放。
                if(ordinary(house.id()))throw conflict();
                transition(latest,"EXPIRED");
                promote(house,due.promotion());
            });}catch(AuthzException unavailable){/* 证据暂不可核时，只保留原状态待下次调度，不改顺位。 */}
        }
    }
    private void promote(House house,UUID originalRelease){
        if(originalRelease==null)throw invalid();
        if(!open(house))return;
        UUID key=latestCycle(house.id());if(key==null)return;
        if(!key.equals(saleReview(house)))throw conflict();
        for(Entry row:waiting(house.id(),key)){
            var broker=holder(row,true);
            if(!Objects.equals(house.seller(),row.seller().profileId()))throw conflict();
            Outcome result=eligibility.verdict(row.proof(broker));
            if(result==Outcome.UNKNOWN)throw unavailable(); // 缺证不能跳过队首，原事务回滚。
            if(result==Outcome.INELIGIBLE){transition(row,"INELIGIBLE");continue;}
            UUID promotion=UUID.randomUUID();long now=clock.millis(), due=Math.addExact(now,CONFIRM_MS);
            expectOne(jdbc.update("""
                UPDATE listing_signing_waitlist_entry SET stage='RESERVED',version_no=version_no+1,promotion_id=?,promotion_trigger_id=?,promoted_ms=?,expires_ms=?
                 WHERE waitlist_id=? AND version_no=? AND stage='WAITING'
                """,promotion.toString(),originalRelease.toString(),now,due,row.id().toString(),row.version()));
            notice(row,"PROMOTED",broker.actor(),promotion,now);
            return;
        }
    }

    /** 正式登记仍走原验真；只是将该已确认的唯一递补持位换成原事实表中的同一号。 */
    UUID registrationHold(long listing,Mode mode,long buyer,long seller,long handler,long broker,Party buyerFact,Party sellerFact) {
        requireTransaction();
        var row=active(listing);
        if(row==null)return null;
        var who=holder(row,true);
        if(!row.stage().equals("CONFIRMED")||row.mode()!=mode&&!(row.mode()==Mode.SINGLE&&mode==Mode.DUAL)||who.actor()!=handler||who.broker()!=broker
                ||row.buyer().profileId()!=buyer||row.seller().profileId()!=seller||!row.buyer().equals(buyerFact)
                ||!row.seller().equals(sellerFact)||row.promotion()==null)throw conflict();
        return row.promotion();
    }
    void registrationCommitted(long listing,UUID promotion,String signing){
        if(promotion==null)return;
        requireTransaction();
        if(!exists("SELECT 1 FROM listing_signing_primary_hold WHERE listing_id=? AND hold_id=? AND signing_id=?",
                listing,promotion.toString(),signing))throw conflict();
        expectOne(jdbc.update("""
            UPDATE listing_signing_waitlist_entry SET stage='REGISTERED',signing_id=?,version_no=version_no+1
             WHERE listing_id=? AND promotion_id=? AND stage='CONFIRMED'
            """,signing,listing,promotion.toString()));
    }

    Entry exact(long listing,UUID order,boolean locked){
        if(listing<1||order==null)throw invalid();
        var rows=jdbc.query(ENTRY+" WHERE listing_id=? AND waitlist_id=?"+(locked?" FOR UPDATE":""),ListingSigningWaitlist::row,listing,order.toString());
        if(rows.size()!=1)throw deny();return rows.get(0);
    }
    private List<Entry> waiting(long listing,UUID key){
        var rows=jdbc.query(ENTRY+" WHERE listing_id=? AND sale_review_id=? AND stage='WAITING' ORDER BY queue_sequence LIMIT 4 FOR UPDATE",
                ListingSigningWaitlist::row,listing,key.toString());
        if(rows.size()>LIMIT)throw conflict();return rows;
    }
    private Entry active(long listing){
        var rows=jdbc.query(ENTRY+" WHERE held_listing=? FOR UPDATE",ListingSigningWaitlist::row,listing);
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    private boolean ordinary(long listing){return exists("SELECT 1 FROM listing_signing_primary_hold WHERE listing_id=?",listing);}
    private boolean exists(String sql,Object...args){return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS("+sql+")",Boolean.class,args));}
    House lock(long listing){
        if(listing<1)throw invalid();
        return one(jdbc.query("SELECT id,version,owner_customer_id,owner_user_id,broker_id,status,deleted FROM listing_info WHERE id=? FOR UPDATE",
                (r,n)->new House(r.getLong(1),r.getLong(2),r.getObject(3,Long.class),r.getObject(4,Long.class),
                    r.getObject(5,Long.class),r.getString(6),r.getInt(7)),listing));
    }
    private boolean open(House row){return row.deleted()==0&&"ON_SALE".equals(row.status())&&row.seller()!=null&&row.sellerUser()!=null&&row.sellerBroker()!=null;}
    private UUID saleReview(House row){
        return uuid(one(jdbc.queryForList("""
            SELECT r.review_id FROM listing_application_review r
              JOIN listing_application a ON a.application_id=r.application_id AND a.listing_id=r.listing_id
              JOIN listing_status_record h ON h.id=r.status_record_id AND h.listing_id=r.listing_id
             WHERE r.listing_id=? AND r.decision='APPROVE' AND r.listing_status='ON_SALE' AND r.application_status='APPROVED'
               AND r.index_event_id IS NOT NULL AND h.action='LISTING_APPROVED' AND h.to_status='ON_SALE'
               AND a.owner_customer_id=? AND r.resulting_version<=?
             ORDER BY r.resulting_version DESC LIMIT 1
            """,String.class,row.id(),row.seller(),row.version())));
    }
    private UUID latestCycle(long listing){
        var rows=jdbc.queryForList("""
            SELECT sale_review_id FROM listing_signing_waitlist_cycle WHERE listing_id=? AND completion_id IS NULL LIMIT 2
            """,String.class,listing);
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:uuid(rows.get(0));
    }
    private void ensureCycle(long listing,UUID cycle){
        UUID open=latestCycle(listing);if(open!=null){if(!open.equals(cycle))throw conflict();return;}
        if(exists("SELECT 1 FROM listing_signing_waitlist_cycle WHERE listing_id=? AND sale_review_id=?",listing,cycle.toString()))
            throw conflict(); // 原完成周期不能重开。
        expectOne(jdbc.update("INSERT INTO listing_signing_waitlist_cycle(listing_id,sale_review_id,opened_ms) VALUES(?,?,?)",
                listing,cycle.toString(),clock.millis()));
    }
    private int count(long listing,UUID cycle){
        int count=jdbc.queryForObject("""
            SELECT COUNT(*) FROM listing_signing_waitlist_entry WHERE listing_id=? AND sale_review_id=? AND stage='WAITING'
            """,Integer.class,listing,cycle.toString());
        if(count>LIMIT)throw conflict();return count;
    }
    private Receipt view(Entry row){
        int size=count(row.listing(),row.cycle());
        Integer position=row.stage().equals("WAITING")?jdbc.queryForObject("""
            SELECT COUNT(*) FROM listing_signing_waitlist_entry
             WHERE listing_id=? AND sale_review_id=? AND stage='WAITING' AND queue_sequence<=?
            """,Integer.class,row.listing(),row.cycle().toString(),row.sequence()):null;
        return new Receipt(row.id().toString(),row.stage(),row.version(),position,size==LIMIT,
                row.expires()==null?null:Instant.ofEpochMilli(row.expires()));
    }
    private void transition(Entry row,String state){
        expectOne(jdbc.update("""
            UPDATE listing_signing_waitlist_entry SET stage=?,version_no=version_no+1
             WHERE waitlist_id=? AND version_no=? AND stage=?
            """,state,row.id().toString(),row.version(),row.stage()));
    }
    private void notice(Entry row,String event,long actor,UUID eventId,long now){
        expectOne(jdbc.update("""
            INSERT INTO listing_signing_waitlist_notice(notice_key,waitlist_id,listing_id,event_type,recipient_id,event_id,event_ms)
             VALUES(?,?,?,?,?,?,?)
            ""","waitlist:"+event.toLowerCase(Locale.ROOT)+":"+row.id()+":"+actor,row.id().toString(),row.listing(),event,actor,eventId.toString(),now));
    }
    private Stored old(long actor,String request){
        var rows=jdbc.query("""
            SELECT listing_id,action_kind,action_digest,waitlist_id,action_status,entry_version,position_no,queue_full,deadline_ms
              FROM listing_signing_waitlist_action WHERE actor_id=? AND request_id=?
            """,(r,n)->{
                Long deadline=r.getObject(9,Long.class);
                return new Stored(new Receipt(r.getString(4),r.getString(5),r.getObject(6,Long.class),r.getObject(7,Integer.class),
                    r.getBoolean(8),deadline==null?null:Instant.ofEpochMilli(deadline)),r.getLong(1),r.getString(2),r.getString(3));
            },actor,request);
        if(rows.size()>1)throw conflict();
        return rows.isEmpty()?null:rows.get(0);
    }
    private Receipt replay(Stored previous,long listing,String action,String digest,Who actor){
        if(previous.listing()!=listing||!previous.action().equals(action)||!previous.digest().equals(digest))throw conflict();
        if(previous.receipt().waitlistId()!=null)requireHolder(exact(listing,uuid(previous.receipt().waitlistId()),false),actor,false);
        return previous.receipt();
    }
    private Receipt remember(long actor,String request,long listing,String action,String digest,Receipt receipt){
        expectOne(jdbc.update("""
            INSERT INTO listing_signing_waitlist_action(listing_id,actor_id,request_id,action_kind,action_digest,waitlist_id,
                   action_status,entry_version,position_no,queue_full,deadline_ms,completed_ms) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
            """,listing,actor,request,action,digest,receipt.waitlistId(),receipt.status(),receipt.version(),receipt.position(),
                receipt.queueFull(),receipt.originalDeadline()==null?null:receipt.originalDeadline().toEpochMilli(),clock.millis()));
        return receipt;
    }
    boolean noticeRecipient(long listing,UUID order,long expected){
        return Boolean.TRUE.equals(write.execute(tx->{
            lock(listing);return holder(exact(listing,order,false),false).actor()==expected;
        }));
    }
    private void requireEligible(Entry row,Who holder){
        Outcome facts=eligibility.verdict(row.proof(holder));
        if(facts==Outcome.INELIGIBLE)throw deny();if(facts!=Outcome.ELIGIBLE)throw unavailable();
    }
    private void requireHolder(Entry row,Who actor,boolean write){
        if(!holder(row,write).equals(actor))throw deny();
    }
    private Who holder(Entry row,boolean write){
        var current=handoff.getIfAvailable();
        if(current!=null)return current.holder(row,write);
        if(exists("SELECT 1 FROM listing_hr_waitlist_handler WHERE waitlist_id=?",row.id().toString()))throw unavailable();
        return new Who(row.originActor(),row.originBroker(),row.company(),row.store());
    }
    private Who actorForExisting(Entry row){
        if(!AuthzRequestScope.requireCurrent().snapshot().businessAdmin())return actor(row.mode());
        var actual=actor(row.mode(),true);
        var responsibility=handoff.getIfAvailable();
        // 仅原已真实办结正式交接的当前候补；普通登记、新入队或未移交候补仍走原业务门。
        if(responsibility==null||!responsibility.isCompletedCurrentHolder(row,actual))throw deny();
        return actual;
    }
    static Who actor(Mode mode){return actor(mode,false);}
    private static Who actor(Mode mode,boolean currentHandoffOnly){
        SigningWaitlistQualification.buyerOperations(mode).forEach(AuthzRequestScope::requireOperation);
        var a=AuthzRequestScope.requireCurrent();
        var company=a.context().companyId();var shop=a.context().orgStoreId();
        var binding=AuthzRequestScope.requireOriginalIngress().binding();
        if(company==null||company<=0||shop==null||shop<=0||a.context().departmentId()!=null
                ||a.snapshot().businessAdmin()&&(!currentHandoffOnly||!com.bkanent.common.authz.HrRolePolicyEvidence.permitsVerified(a))||!"gateway".equals(binding.callerService())
                ||!"listing-master-service".equals(binding.audience())||a.context().runId()!=null||a.context().sessionId()!=null)throw deny();
        return new Who(AuthzRequestScope.actorId(),AuthzRequestScope.requireBrokerIdentity(),company,shop);
    }
    static Entry row(ResultSet r,int n)throws SQLException {
        return new Entry(uuid(r.getString(1)),r.getLong(2),uuid(r.getString(3)),r.getLong(4),r.getLong(5),r.getLong(6),r.getLong(7),
                new Party(r.getLong(8),r.getString(10),r.getLong(11)),new Party(r.getLong(9),r.getString(12),r.getLong(13)),
                r.getLong(14),r.getLong(15),r.getLong(16),r.getLong(17),uuid(r.getString(18)),Mode.valueOf(r.getString(19)),r.getString(20),r.getLong(21),
                r.getString(22),r.getLong(23),r.getString(24)==null?null:uuid(r.getString(24)),
                r.getObject(25,Long.class),r.getObject(26,Long.class),r.getObject(27,Long.class),r.getObject(28,Long.class),r.getString(29));
    }
    static void failIfDisabledWithActiveOrders(JdbcTemplate jdbc,long listing){
        // 即使关闭入口，也不能让旧候补或已确认递补被后续登记、取消或封存绕过。
        var known=jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) c->{
            boolean mysql="MySQL".equalsIgnoreCase(c.getMetaData().getDatabaseProductName());
            try(var tables=c.getMetaData().getTables(mysql?c.getCatalog():null,mysql?null:c.getSchema(),"%",new String[]{"TABLE","BASE TABLE"})){
                while(tables.next())if("listing_signing_waitlist_entry".equalsIgnoreCase(tables.getString("TABLE_NAME")))return true;
                return false;
            }
        });
        if(Boolean.TRUE.equals(known)&&Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM listing_signing_waitlist_entry WHERE listing_id=? AND stage IN ('WAITING','RESERVED','CONFIRMED'))
                """,Boolean.class,listing)))throw unavailable();
    }
    private void requireTransaction(){
        DataSource source=jdbc.getDataSource();
        if(source==null||!TransactionSynchronizationManager.isActualTransactionActive()
                ||TransactionSynchronizationManager.isCurrentTransactionReadOnly()||!TransactionSynchronizationManager.hasResource(source))
            throw unavailable();
    }
    static String stamp(Object... values){
        return HrHandoffCompletionEvidence.digest("listing-signing-waitlist:v1\n"+String.join("\n",Arrays.stream(values).map(String::valueOf).toList()));
    }
    static boolean validKey(String s){return s!=null&&s.matches("[A-Za-z0-9._:-]{1,96}");}
    static UUID uuid(String s){try{return UUID.fromString(s);}catch(RuntimeException invalid){throw unavailable();}}
    static <T> T one(List<T> rows){if(rows.size()!=1)throw conflict();return rows.get(0);}
    static void expectOne(int n){if(n!=1)throw conflict();}
    static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
    static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    static AuthzException deny(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
