package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import org.springframework.jdbc.core.JdbcTemplate;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;

import static com.bkanent.listing.service.ListingSigningWaitlist.stamp;

/** 佣金交接只改变该侧办理人。冻结金额、原经纪人、业绩日和已结佣金均不重写。 */
final class ListingHrCommissionResponsibility implements ListingCommissionAuthority {
    private static final ListingHrEffectMembership.Kind KIND=ListingHrEffectMembership.Kind.COMMISSION_SIDE;
    private static final String SOURCE_SKETCH=HrHandoffCompletionEvidence.digest("listing-native-vacant-source-only");
    private static final String SELECT="""
        SELECT s.commission_id,s.listing_id,s.signing_id,s.completion_id,s.fee_side,s.company_id,s.actor_user_id,s.broker_id,
               s.store_org_id,s.version_no,s.data_hash,s.status
        FROM listing_commission_side s
        """;
    private final JdbcTemplate jdbc;
    private final ListingCommissionPriorHandoff inherited;
    private final HrHandoffEffectiveVisibilityRpc central;
    private final Pin listing,market;
    private final PrivateKey signer;
    private final Clock clock;
    private final ListingHrSuccessorHandler completed;
    private HrHandoffLocalPartialPreparation partial;

    ListingHrCommissionResponsibility(JdbcTemplate jdbc,HrHandoffEffectiveVisibilityRpc central,Pin market,Pin listing,PrivateKey signer,Clock clock){
        this.jdbc=jdbc;this.central=central;this.listing=listing;this.market=market;this.signer=signer;this.clock=clock;
        this.inherited=new ListingCommissionPriorHandoff(jdbc,central,market,listing,signer,clock);
        this.completed=new ListingHrSuccessorHandler(jdbc,central,listing.id(),market,signer,clock);
    }
    void bindPartial(HrHandoffLocalPartialPreparation journal){if(partial!=null)throw reject();partial=Objects.requireNonNull(journal);}
    private ListingHrScopeAdmission scope;
    void bindScope(ListingHrScopeAdmission value){scope=Objects.requireNonNull(value);}
    public void beforeGeneration(long company,long buyer,long seller){
        if(scope==null)throw reject();
        scope.allowCommissionCreation(company,buyer,seller);
    }
    public void afterGeneration(ListingCommissionAuthority.Target t){
        if(scope==null)throw reject();
        var source=exact(t.commissionId(),true);if(!source.t().equals(t))throw reject();
        inherited.capture(t,scope);
    }
    // 旧环境未安装佣金时保留旧清单；部分迁移不是已核实的零项。
    boolean installed(){
        return Boolean.TRUE.equals(jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)c->{
            var names=new java.util.HashSet<String>();
            try(var r=c.getMetaData().getTables(c.getCatalog(),null,"%",new String[]{"TABLE","BASE TABLE"})){
                while(r.next()){
                    String name=r.getString("TABLE_NAME").toLowerCase(Locale.ROOT);
                    if(Set.of("listing_commission_side","listing_hr_commission_handler","listing_hr_commission_page_member","listing_hr_commission_origin_handler").contains(name))names.add(name);
                }
            }
            if(!names.isEmpty()&&names.size()!=4)throw reject();
            return names.size()==4;
        }));
    }
    private boolean refundStorageInstalled(){
        return Boolean.TRUE.equals(jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)c->{
            var names=new HashSet<String>();
            try(var tables=c.getMetaData().getTables(c.getCatalog(),null,"%",new String[]{"TABLE","BASE TABLE"})){
                while(tables.next()){
                    String name=tables.getString("TABLE_NAME").toLowerCase(Locale.ROOT);
                    if(Set.of("listing_commission_refund_request","listing_commission_refund_actual","listing_commission_refund_action").contains(name))names.add(name);
                }
            }
            // 尚未安装退款可保留旧已确认历史不列交接；部分安装绝不是已核实零项。
            if(!names.isEmpty()&&names.size()!=3)throw reject();
            return names.size()==3;
        }));
    }
    record Side(ListingCommissionAuthority.Target t,String state,String pendingRefundDigest){
        String id(){return t.commissionId();}
        long listing(){return t.listingId();}
        boolean refundPending(){return "CONFIRMED".equals(state)&&pendingRefundDigest!=null;}
        boolean pending(){return "PENDING_BROKER_CONFIRMATION".equals(state)||"PENDING_ISSUE_REVIEW".equals(state)||refundPending();}
        String seed(){ return stamp("佣金原侧责任",id(),t.listingId(),t.signingId(),t.completionRef(),t.feeSide(),
                t.companyId(),t.originalActor(),t.originalBroker(),t.originalStoreOrg(),t.commissionDataHash()); }
    }
    record Candidate(Side side,Item item,String predecessor,Handler holder) {}
    record Edge(UUID ref,long version,String binding,long from,long previousBroker,long next,long nextBroker,
                long store,String predecessor,String source,String prepared,String effect){}
    record Chain(Handler holder,String proof,Edge pending){}
    private static Side side(java.sql.ResultSet r,int n)throws java.sql.SQLException{
        var t=new ListingCommissionAuthority.Target(r.getString(1),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),
                r.getLong(6),r.getLong(7),r.getLong(8),r.getLong(9),r.getLong(10),r.getString(11));
        if(!Set.of("BUYER","SELLER").contains(t.feeSide()) || t.version()<=0 || t.originalStoreOrg()<=0 ||
                !ListingHrEffectMembership.hash(t.commissionDataHash()) ||
                !UUID.fromString(t.commissionId()).toString().equals(t.commissionId()))throw reject();
        return new Side(t,r.getString(12),null);
    }
    private Side exact(String id,boolean lock){
        var rows=jdbc.query(SELECT+" WHERE s.commission_id=?"+(lock?" FOR UPDATE":""),ListingHrCommissionResponsibility::side,id);
        if(rows.size()!=1)throw reject();return verified(rows.get(0));
    }
    private Side verified(Side row){
        // 复用实际佣金账的完整哈希核对；不把格式正确但已漂移的金额或冻结归属列为已核。
        if(!ListingCommissionService.verifyHandoffTarget(jdbc,UUID.fromString(row.id())).equals(row.t()))throw reject();
        return row;
    }
    private Side withRefundEvidence(Side row,boolean lock){
        verified(row);if(!"CONFIRMED".equals(row.state()))return row;
        if(!refundStorageInstalled())throw reject();
        var digest=ListingCommissionRefundService.pendingHandoffDigest(jdbc,row.id(),lock);
        if(digest!=null&&!ListingHrEffectMembership.hash(digest))throw reject();
        return new Side(row.t(),row.state(),digest);
    }
    // 与真实作废共用房源行锁，必须先锁房源、再锁佣金侧，不能以盘点时的旧快照判断仍可办。
    private void lockListing(long id){
        if(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
           ||org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly())throw reject();
        ListingCommissionService.lockListingFact(jdbc,id);
    }
    @Override public Handler currentHandler(ListingCommissionAuthority.Target t){return currentHandler(t,false);}
    public Handler currentHandler(ListingCommissionAuthority.Target t,boolean write){
        if(write)lockListing(t.listingId());
        var row=exact(t.commissionId(),write);
        if(!row.t().equals(t)||(write&&ListingCommissionService.completionVoidedLocked(jdbc,row.t().completionRef())))throw reject();
        if(write&&partial!=null)partial.allowResource(new HrHandoffLocalPartialPreparation.Resource("COMMISSION_SIDE",row.id()));
        var chain=chain(row,write);
        if(write&&chain.pending()!=null)release(row,chain.pending());
        return chain.holder();
    }
    @Override public Handler currentRefundHandler(ListingCommissionAuthority.Target t,boolean write){
        return currentRefundHandler(t,write,true);
    }
    private Handler currentRefundHandler(ListingCommissionAuthority.Target t,boolean write,boolean actualCommand){
        if(!refundStorageInstalled())throw reject();
        if(write)lockListing(t.listingId());
        var row=withRefundEvidence(exact(t.commissionId(),write),write);
        if(!row.t().equals(t)||!"CONFIRMED".equals(row.state()))throw reject();
        // 原已确认侧即使正式作废也只开放退款责任；不改变任何原确认状态/金额及原业务写门禁。
        var chain=chain(row,write);
        if(write){
            // 新退款在未结账出现之前也要受原当前经办同一交接范围围栏，不能错过正在准备的正式交接。
            if(actualCommand&&scope!=null)scope.allowCommissionCreation(t.companyId(),chain.holder().actor(),chain.holder().actor());
            if(partial!=null)partial.allowResource(new HrHandoffLocalPartialPreparation.Resource("COMMISSION_SIDE",row.id()));
            if(chain.pending()!=null)release(row,chain.pending());
            return chain(row,true).holder();
        }
        return chain.holder();
    }
    void requireOldMutationOpen(String id){
        var row=withRefundEvidence(exact(id,false),false);
        if(row.refundPending())currentRefundHandler(row.t(),true,false);
        else currentHandler(row.t(),true);
    }
    private Chain chain(Side side,boolean lock){
        var rows=jdbc.query("""
            SELECT case_ref,version_no,target_digest,previous_actor,previous_broker,next_actor,next_broker,original_store,
                predecessor,source_digest,prepared_id,effect_id FROM listing_hr_commission_handler
            WHERE commission_id=? AND listing_id=? ORDER BY case_ref,version_no
            """+(lock?" FOR UPDATE":""),(r,n)->new Edge(UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3),r.getLong(4),r.getLong(5),
                r.getLong(6),r.getLong(7),r.getLong(8),r.getString(9),r.getString(10),r.getString(11),r.getString(12)),side.id(),side.listing());
        var next=new HashMap<String,Edge>();for(var e:rows)if(next.put(e.predecessor(),e)!=null)throw reject();
        String proof=side.seed();var who=new Handler(side.t().originalActor(),side.t().originalBroker());Edge pending=null;var seen=new HashSet<UUID>();
        for(var origin:inherited.verified(side.t())){
            proof=stamp("佣金前序经办",proof,origin.digest());who=new Handler(origin.actor(),origin.broker());
        }
        for(;;){
            var e=next.remove(proof);if(e==null)break;
            if(!seen.add(e.ref())||e.from()!=who.actor()||e.previousBroker()!=who.broker()
                    ||e.next()==e.from()||e.nextBroker()==e.previousBroker()||e.store()<=0)throw reject();
            if(e.effect()==null){pending=e;break;}
            // 本地标签不等于中央已完成：每一跳核同案整域回执及此侧精确成员。
            completed.requireComplete(new ListingHrSuccessorHandler.Member(KIND,side.id(),side.listing(),e.ref(),e.version(),e.binding(),
                    UUID.fromString(side.id()),side.t().originalActor(),side.t().originalBroker(),e.store(),e.next(),e.nextBroker(),
                    e.source(),e.prepared(),e.effect()));
            proof=e.effect();who=new Handler(e.next(),e.nextBroker());
        }
        if(!next.isEmpty())throw reject();return new Chain(who,proof,pending);
    }
    private ListingHrEffectMembership.Member member(Side side,String receipt){
        return new ListingHrEffectMembership.Member(KIND,side.listing(),UUID.fromString(side.id()),receipt);
    }
    private void release(Side side,Edge p){
        var aggregate=new ListingHrEffectMembership(jdbc).requirePrepared(p.ref(),p.version(),p.binding(),member(side,p.prepared()));
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(HrHandoffEffectiveVisibilityRpc.Purpose.RELEASE_PREPARED,
                Domain.LISTING,p.ref(),p.version(),p.binding(),aggregate,clock.instant(),listing.id(),signer);
        var auth=central.check(q);if(auth==null)throw reject();auth.verify(q,market,clock.instant());
        if(jdbc.update("""
            DELETE FROM listing_hr_commission_handler WHERE commission_id=? AND case_ref=? AND version_no=?
               AND target_digest=? AND prepared_id=? AND effect_id IS NULL
            """,side.id(),p.ref().toString(),p.version(),p.binding(),p.prepared())!=1)throw reject();
    }
    List<Candidate> bounded(HrHandoffCompletionEvidence.Target t,boolean sourceRead){return bounded(t,sourceRead,null);}
    List<Candidate> boundedPage(HrHandoffCompletionEvidence.Target t,List<String> ids){
        if(ids==null||ids.isEmpty()||ids.size()>HrHandoffJdbcPages.PAGE_SIZE||!ids.equals(ids.stream().distinct().sorted().toList()))throw reject();
        return bounded(t,false,ids);
    }
    private List<Candidate> bounded(HrHandoffCompletionEvidence.Target t,boolean sourceRead,List<String> ids){
        var args=new ArrayList<Object>(List.of(t.source().outgoing(),t.source().outgoing(),t.source().outgoing()));
        var filter=ids==null?"":" AND s.commission_id IN ("+String.join(",",Collections.nCopies(ids.size(),"?"))+")";
        if(ids!=null)args.addAll(ids);
        boolean refundInstalled=refundStorageInstalled();
        if(!refundInstalled)requireNoUnverifiedRefundInventory(t);
        String refundClause=refundInstalled?"""
            OR (s.status='CONFIRMED' AND EXISTS(SELECT 1 FROM listing_commission_refund_request r
                WHERE r.commission_id=s.commission_id AND (r.status NOT IN ('CONFIRMED','REJECTED') OR r.status IS NULL)))
            """:"";
        var rows=HrHandoffJdbcPages.query(jdbc,SELECT+
            " WHERE (s.status IN ('PENDING_BROKER_CONFIRMATION','PENDING_ISSUE_REVIEW') "+refundClause+") AND "+"""
            (s.actor_user_id=? OR EXISTS(SELECT 1 FROM listing_hr_commission_handler h
              WHERE h.commission_id=s.commission_id AND h.next_actor=?) OR EXISTS(SELECT 1 FROM listing_hr_commission_origin_handler o
              WHERE o.commission_id=s.commission_id AND o.next_actor=?))
            """+filter+" ORDER BY s.commission_id /* HR_PAGE */",ListingHrCommissionResponsibility::side,args.toArray());
        var out=new ArrayList<Candidate>();
        for(var raw:rows){
            var row=withRefundEvidence(raw,false);
            if(row.t().companyId()!=t.source().company())throw reject();
            // 已作废且原未确认侧仍不纳入；已确认侧仅真实存在未结退款责任才纳入，历史本身不进入新交接。
            if("CONFIRMED".equals(row.state())?!row.refundPending():ListingCommissionService.completionVoided(jdbc,row.t().completionRef()))continue;
            var ch=chain(row,false);if(ch.holder().actor()!=t.source().outgoing())continue;
            // 责任跟随当前经办；冻结归属店只用于业绩，不能用它排除经纪人调店日的待办。
            var item=item(t,row,ch);
            var p=ch.pending();if(p!=null&&!belongs(t,p)){
                if(!sourceRead||t.version()!=1||!SOURCE_SKETCH.equals(t.manifestDigest())||!t.source().caseRef().equals(p.ref())
                        ||p.store()!=t.originalStore()||p.next()!=t.source().receiver()||!item.versionDigest().equals(p.source())
                        ||!prepared(p.binding(),item,ch.proof(),p.nextBroker()).equals(p.prepared()))throw reject();
                var agg=new ListingHrEffectMembership(jdbc).requirePrepared(p.ref(),p.version(),p.binding(),member(row,p.prepared()));
                if(!jdbc.queryForList("""
                  SELECT prepare_digest FROM listing_hr_vacant_receipt WHERE case_ref=? AND version_no=? AND binding_digest=?
                    AND recipient_broker=? AND effect_digest IS NULL
                  """,String.class,p.ref().toString(),p.version(),p.binding(),p.nextBroker()).equals(List.of(agg)))throw reject();
            }
            out.add(new Candidate(row,item,ch.proof(),ch.holder()));
        }
        if(ids!=null&&!out.stream().map(x->x.side().id()).sorted().toList().equals(ids))throw reject();
        return List.copyOf(out);
    }
    private void requireNoUnverifiedRefundInventory(HrHandoffCompletionEvidence.Target target){
        // 确认佣金存在且归当前交出经办时，缺整个退款账也无法证明未结为零；分页也必须守同一原域门禁。
        // 只核该经办可能持有的确切佣金侧，不能阻断无关经纪人或把已完成旧侧自动迁移。
        long actor=target.source().outgoing();
        var candidates=HrHandoffJdbcPages.query(jdbc,SELECT+"""
            WHERE s.status='CONFIRMED' AND
            (s.actor_user_id=? OR EXISTS(SELECT 1 FROM listing_hr_commission_handler h
              WHERE h.commission_id=s.commission_id AND h.next_actor=?) OR EXISTS(SELECT 1 FROM listing_hr_commission_origin_handler o
              WHERE o.commission_id=s.commission_id AND o.next_actor=?))
            ORDER BY s.commission_id /* HR_PAGE */
            """,ListingHrCommissionResponsibility::side,actor,actor,actor);
        for(var raw:candidates){
            var row=verified(raw);
            if(row.t().companyId()!=target.source().company()||chain(row,false).holder().actor()==actor)throw reject();
        }
    }
    Set<String> consumedHandlers(long actor,Set<String> exactClosed,String kind){
        if(exactClosed.isEmpty())return Set.of();var checked=new HashSet<String>();
        var rows=HrHandoffJdbcPages.query(jdbc,"""
           SELECT x.commission_id,x.signing_id FROM listing_hr_commission_origin_handler h
            JOIN listing_commission_side x ON x.commission_id=h.commission_id
           WHERE h.next_actor=? AND h.source_kind=? ORDER BY x.commission_id /* HR_PAGE */
           """,(r,n)->List.of(r.getString(1),r.getString(2)),actor,kind);
        for(var r:rows)if(exactClosed.contains(r.get(1))){
            var side=exact(r.get(0),false);
            if(inherited.verified(side.t()).stream().noneMatch(o->o.actor()==actor&&kind.equals(o.kind())))throw reject();
            checked.add(r.get(1));
        }
        return Set.copyOf(checked);
    }
    static Item item(HrHandoffCompletionEvidence.Target t,Side side,Chain ch){
        var ref=stamp("本案佣金侧引用",HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore()),side.id());
        if(side.refundPending())return new Item(ref,stamp("本案退款未结佣金侧清单",ref,side.seed(),side.state(),side.t().version(),
            ch.holder().actor(),ch.holder().broker(),ch.proof(),side.pendingRefundDigest()));
        // 已有待确认佣金的旧清单签名保持不变，不能让历史交接事实漂移。
        return new Item(ref,stamp("本案佣金侧清单",ref,side.seed(),side.state(),side.t().version(),ch.holder().actor(),
                ch.holder().broker(),ch.proof()));
    }
    private static boolean belongs(HrHandoffCompletionEvidence.Target t,Edge edge){
        return t.source().caseRef().equals(edge.ref())&&t.version()==edge.version()&&t.binding().equals(edge.binding());
    }
    static String prepared(String binding,Item item,String predecessor,long receiverBroker){
        return stamp("佣金交接准备",binding,item.versionDigest(),predecessor,receiverBroker);
    }
    ListingHrEffectMembership.Member step(HrHandoffCompletionEvidence.Target t,Effect mode,UserSeal activation,
                                          Candidate expected,long broker,String aggregate){
        ListingHrEffectMembership.writable();
        if((mode==Effect.EFFECTIVE)!=(activation!=null)||broker<=0)throw reject();
        lockListing(expected.side().listing());
        var row=withRefundEvidence(exact(expected.side().id(),true),true);
        if(!row.refundPending()&&ListingCommissionService.completionVoidedLocked(jdbc,row.t().completionRef()))throw reject();
        var c=chain(row,true);
        if(!row.pending()||!row.equals(expected.side())||!item(t,row,c).equals(expected.item())||!c.proof().equals(expected.predecessor())
                ||!c.holder().equals(expected.holder())||c.holder().actor()!=t.source().outgoing()||c.holder().broker()==broker)throw reject();
        String prep=prepared(t.binding(),expected.item(),c.proof(),broker);var m=member(row,prep);
        var p=c.pending();if(p!=null&&(!belongs(t,p)||p.store()!=t.originalStore()||p.nextBroker()!=broker||p.next()!=t.source().receiver()
                ||!expected.item().versionDigest().equals(p.source())||!prep.equals(p.prepared())))throw reject();
        if(mode==Effect.PREPARED_NO_EFFECT){
            if(p==null&&jdbc.update("""
                  INSERT INTO listing_hr_commission_handler(commission_id,listing_id,case_ref,version_no,target_digest,previous_actor,
                    previous_broker,next_actor,next_broker,original_store,predecessor,source_digest,prepared_id)
                  VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
                  """,row.id(),row.listing(),t.source().caseRef().toString(),t.version(),t.binding(),c.holder().actor(),c.holder().broker(),
                    t.source().receiver(),broker,t.originalStore(),c.proof(),expected.item().versionDigest(),prep)!=1)throw reject();
            return m;
        }
        if(p==null||!Objects.equals(aggregate,new ListingHrEffectMembership(jdbc).requirePrepared(p.ref(),p.version(),p.binding(),m)))throw reject();
        String effect=stamp("佣金交接生效",prep,activation.request(),activation.previousStep());
        if(jdbc.update("""
            UPDATE listing_hr_commission_handler SET effect_id=? WHERE commission_id=? AND case_ref=? AND version_no=?
               AND target_digest=? AND prepared_id=? AND predecessor=? AND effect_id IS NULL
            """,effect,row.id(),t.source().caseRef().toString(),t.version(),t.binding(),prep,c.proof())!=1)throw reject();
        return member(row,effect);
    }
    private static AuthzException reject(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
