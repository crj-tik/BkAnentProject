package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** 后续正常交接证据独立追加，首案物理证和旧业务事实保持原样。仅供已签全域办理者调用。 */
final class ListingHrSuccessorHandler {
    static final String TABLE="listing_hr_successor_handler";
    private final JdbcTemplate jdbc;
    private final HrHandoffEffectiveVisibilityRpc visibility;
    private final String listingId;
    private final Pin marketing;
    private final PrivateKey key;
    private final Clock clock;
    private record VisibilityKey(UUID ref,long version,String target,String aggregate,String caller,Pin pin){}
    private record CheckedVisibility(HrHandoffEffectiveVisibilityRpc.Query query,HrHandoffEffectiveVisibilityRpc.Proof proof){}
    private record VisibilityScope(Object connection,UUID applyingCase,Map<VisibilityKey,CheckedVisibility> proofs){}
    private static final ThreadLocal<VisibilityScope> VISIBILITY_SCOPE=new ThreadLocal<>();

    static <T> T withinSourceRead(JdbcTemplate jdbc,java.util.function.Supplier<T> body){
        return withinProofScope(jdbc,null,true,body);
    }
    static <T> T withinCaseApply(JdbcTemplate jdbc,Target target,java.util.function.Supplier<T> body){
        if(target==null)throw fail();
        return withinProofScope(jdbc,target.source().caseRef(),false,body);
    }
    private static Object connection(JdbcTemplate jdbc){
        return org.springframework.transaction.support.TransactionSynchronizationManager.getResource(
                Objects.requireNonNull(jdbc.getDataSource()));
    }
    private static <T> T withinProofScope(JdbcTemplate jdbc,UUID applyingCase,boolean readOnly,java.util.function.Supplier<T> body){
        // 仅本次可串行化真实连接内共享已完成旧案短证；准备与生效分别新建，不缓存本案或释放证。
        Object conn=connection(jdbc);
        if(conn==null||!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                ||org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly()!=readOnly
                ||(!Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE)
                   .equals(org.springframework.transaction.support.TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                   &&(!readOnly||!com.bkanent.common.authz.HrHandoffReadSnapshot.isActiveReadOnly(jdbc)))
                ||VISIBILITY_SCOPE.get()!=null)throw fail();
        VISIBILITY_SCOPE.set(new VisibilityScope(conn,applyingCase,new HashMap<>()));
        try{return body.get();}finally{VISIBILITY_SCOPE.remove();}
    }

    record Member(ListingHrEffectMembership.Kind kind,String stable,long listing,UUID caseRef,long version,String target,
                  UUID item,long original,long originalBroker,long store,long current,long broker,String source,
                  String prepared,String effect) {
        Member {
            if(kind==null||stable==null||!stable.matches("[a-z0-9-]{1,40}")||listing<1||caseRef==null||version<1
                    ||item==null||original<1||originalBroker<1||store<1||current<1||broker<1||!hash(target)||!hash(source)
                    ||!hash(prepared)||(effect!=null&&!hash(effect)))throw fail();
        }
        ListingHrEffectMembership.Member receipt(String value){return new ListingHrEffectMembership.Member(kind,listing,item,value);}
    }
    record Edge(Member member,String previous,long previousActor,long previousBroker) {}
    record Chain(Member head,Edge pending) {}
    ListingHrSuccessorHandler(JdbcTemplate jdbc,HrHandoffEffectiveVisibilityRpc visibility,String listingId,Pin marketing,PrivateKey key,Clock clock){
        this.jdbc=jdbc;this.visibility=visibility;this.listingId=listingId;this.marketing=marketing;this.key=key;this.clock=clock;
    }
    Chain chain(Member first,boolean lock){
        if(first==null||first.effect()==null)throw fail();
        var rows=jdbc.query("""
            SELECT case_ref,version_no,target_digest,member_id,source_digest,prepared_id,effect_id,
                   previous_effect,previous_actor,previous_broker,original_actor,original_broker,original_store,next_actor,next_broker,listing_id
              FROM listing_hr_successor_handler WHERE member_kind=? AND stable_id=? ORDER BY case_ref,version_no LIMIT 65
            """+(lock?" FOR UPDATE":""),(r,n)->new Edge(new Member(first.kind(),first.stable(),r.getLong(16),
                UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3),UUID.fromString(r.getString(4)),r.getLong(11),r.getLong(12),
                r.getLong(13),r.getLong(14),r.getLong(15),r.getString(5),r.getString(6),r.getString(7)),
                r.getString(8),r.getLong(9),r.getLong(10)),first.kind().name(),first.stable());
        if(rows.size()>64)throw fail();
        var remaining=new HashMap<String,Edge>();
        for(var e:rows)if(!hash(e.previous())||remaining.put(e.previous(),e)!=null)throw fail();
        var current=first;
        Edge pending=null; var used=new HashSet<String>();
        while(true){
            if(!used.add(current.effect()))throw fail(); // 重叠或循环来源不能算有效经办。
            var e=remaining.remove(current.effect());if(e==null)break;
            requireComplete(current);
            var next=e.member();
            if(next.caseRef().equals(current.caseRef())||next.original()!=first.original()||next.originalBroker()!=first.originalBroker()
                    ||next.store()!=first.store()||next.listing()!=first.listing()||e.previousActor()!=current.current()||e.previousBroker()!=current.broker()
                    ||e.previousActor()==next.current()||e.previousBroker()==next.broker())throw fail();
            if(next.effect()==null){pending=e;break;}
            current=next;
        }
        if(!remaining.isEmpty())throw fail();
        return new Chain(current,pending);
    }
    String requireComplete(Member row){
        if(row==null||row.effect()==null)throw fail();
        var aggregate=new ListingHrEffectMembership(jdbc).require(row.caseRef(),row.version(),row.target(),row.receipt(row.effect()));
        var local=VISIBILITY_SCOPE.get();
        // 每一资源仍查询本域确切成员；挂起原连接或核本次写入案时不复用历史证。
        var evidence=local!=null&&local.connection()==connection(jdbc)&&!row.caseRef().equals(local.applyingCase())?local.proofs():null;
        var scope=new VisibilityKey(row.caseRef(),row.version(),row.target(),aggregate,listingId,marketing);
        var cached=evidence==null?null:evidence.get(scope);
        var now=clock.instant();
        // 每项的本域成员与签名有效期仍重验，过期或任何案、版本、域回执不同都重新问权威端。
        if(cached!=null&&cached.proof().expires()>now.getEpochSecond()){
            cached.proof().verify(cached.query(),marketing,now);
            return aggregate;
        }
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.LISTING,row.caseRef(),row.version(),row.target(),aggregate,now,listingId,key);
        var p=visibility.check(q);if(p==null)throw fail();p.verify(q,marketing,clock.instant());
        if(evidence!=null&&evidence.size()<64)evidence.put(scope,new CheckedVisibility(q,p));
        return aggregate;
    }
    String predecessor(Target target,Chain chain){
        var h=chain.head();
        if(h.current()!=target.source().outgoing()||h.store()!=target.originalStore()
                ||h.caseRef().equals(target.source().caseRef()))throw fail();
        if(chain.pending()!=null&&(!chain.pending().member().caseRef().equals(target.source().caseRef())
                ||chain.pending().member().version()!=target.version()))requireRelease(chain.pending().member());
        var aggregate=requireComplete(h);
        return HrHandoffCompletionEvidence.digest("listing-hr-current-predecessor:v1\n"+h.kind()+"\n"+h.stable()+"\n"+h.caseRef()+"\n"
                +h.version()+"\n"+h.target()+"\n"+h.effect()+"\n"+aggregate+"\n"+h.current()+"\n"+h.broker()+"\n"+h.store());
    }
    String persist(Target t,Chain chain,UUID item,String source,long broker,String aggregate,UserSeal activation){
        ListingHrEffectMembership.writable();
        predecessor(t,chain);var h=chain.head();var pending=chain.pending();
        if(pending!=null&&(!pending.member().caseRef().equals(t.source().caseRef())||pending.member().version()!=t.version())){
            fence(chain,true);pending=null; // 前案失效准备须由中央签名释放，保持此前生效头。
        }
        if(h.broker()==broker||t.source().receiver()==h.current())throw fail();
        String prep=HrHandoffCompletionEvidence.digest("listing-hr-successor-prepared:v1\n"+t.binding()+"\n"+item+"\n"+source+"\n"+h.effect()+"\n"+broker);
        var m=new Member(h.kind(),h.stable(),h.listing(),t.source().caseRef(),t.version(),t.binding(),item,h.original(),h.originalBroker(),
                h.store(),t.source().receiver(),broker,source,prep,null);
        if(pending!=null&&!m.equals(pending.member()))throw fail();
        if(aggregate==null){
            if(pending==null&&jdbc.update("""
                 INSERT INTO listing_hr_successor_handler(member_kind,stable_id,case_ref,version_no,target_digest,member_id,listing_id,
                   original_actor,original_broker,original_store,previous_effect,previous_actor,previous_broker,next_actor,next_broker,source_digest,prepared_id)
                  VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,m.kind().name(),m.stable(),m.caseRef().toString(),m.version(),m.target(),m.item().toString(),m.listing(),m.original(),
                    m.originalBroker(),m.store(),h.effect(),h.current(),h.broker(),m.current(),m.broker(),m.source(),m.prepared())!=1)throw fail();
            return prep;
        }
        if(pending==null||activation==null||!aggregate.equals(new ListingHrEffectMembership(jdbc).requirePrepared(m.caseRef(),m.version(),m.target(),m.receipt(prep))))throw fail();
        var effect=HrHandoffCompletionEvidence.digest("listing-hr-successor-effective:v1\n"+prep+"\n"+activation.request()+"\n"+activation.previousStep());
        if(jdbc.update("""
            UPDATE listing_hr_successor_handler SET effect_id=? WHERE member_kind=? AND stable_id=? AND case_ref=? AND version_no=?
             AND target_digest=? AND prepared_id=? AND previous_effect=? AND effect_id IS NULL
            """,effect,m.kind().name(),m.stable(),m.caseRef().toString(),m.version(),m.target(),prep,h.effect())!=1)throw fail();
        return effect;
    }
    void fence(Chain chain,boolean lock){
        requireComplete(chain.head());
        if(chain.pending()==null)return;
        if(!lock)return; // 新案准备不使原已生效经办的只读权提前失效；写仍须等释放。
        var p=chain.pending().member();
        requireRelease(p);
        if(jdbc.update("""
             DELETE FROM listing_hr_successor_handler WHERE member_kind=? AND stable_id=? AND case_ref=? AND version_no=?
               AND target_digest=? AND prepared_id=? AND effect_id IS NULL
            """,p.kind().name(),p.stable(),p.caseRef().toString(),p.version(),p.target(),p.prepared())!=1)throw fail();
    }
    private void requireRelease(Member p){
        var aggregate=new ListingHrEffectMembership(jdbc).requirePrepared(p.caseRef(),p.version(),p.target(),p.receipt(p.prepared()));
        var req=HrHandoffEffectiveVisibilityRpc.Query.sign(HrHandoffEffectiveVisibilityRpc.Purpose.RELEASE_PREPARED,
                Domain.LISTING,p.caseRef(),p.version(),p.target(),aggregate,clock.instant(),listingId,key);
        var checked=visibility.check(req);if(checked==null)throw fail();checked.verify(req,marketing,clock.instant());
    }
    private static boolean hash(String v){return ListingHrEffectMembership.hash(v);}
    private static AuthzException fail(){return ListingHrEffectMembership.conflict();}
}
