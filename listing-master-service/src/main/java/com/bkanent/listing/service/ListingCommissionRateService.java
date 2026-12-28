package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.ListingCommissionRateStoreReceipt.Mode;
import com.bkanent.common.authz.ListingCommissionRateStoreReceipt.Target;
import com.bkanent.common.authz.ListingCommissionRateStoreReceipt.Approval;
import com.bkanent.common.authz.ListingCommissionRateStoreReceipt.ApprovalScope;
import com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.Store;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Instant;
import java.util.*;
import java.nio.charset.StandardCharsets;

/** 本笔原未签来源按侧提报、审核，正式提交沿既有房源锁唯一冻结。旧业务事实永不回写。 */
@Service
public final class ListingCommissionRateService {
    static final int DEFAULT_RATE=150;
    public static final String READ="listing.commission.rate.read.own",REQUEST="listing.commission.rate.request.own",
            STORE_READ="listing.commission.rate.read.store",REVIEW="listing.commission.rate.review.store",
            SUPERVISOR_READ="listing.commission.rate.read.supervisor",SUPERVISOR_REVIEW="listing.commission.rate.review.supervisor";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectProvider<ListingCommissionRateAuthority> authority;
    private byte[] cursorSecret=random(32);
    @Value("${listing.commission.cursor-key:}")
    void cursorKey(String key){if(key!=null&&!key.isBlank()){byte[] bytes=Base64.getDecoder().decode(key);if(bytes.length!=32)throw new IllegalArgumentException("费率游标密钥须32字节");cursorSecret=bytes;}}
    private static byte[] random(int size){byte[] bytes=new byte[size];new java.security.SecureRandom().nextBytes(bytes);return bytes;}
    private String cursor(String value,boolean encrypt,long company,boolean supervisor){
        if(value==null)return null;
        try{
            var cipher=javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            var key=new javax.crypto.spec.SecretKeySpec(cursorSecret,"AES");
            byte[] nonce,body;
            if(encrypt){nonce=random(12);body=value.getBytes(StandardCharsets.US_ASCII);}
            else{if(value.length()>256||!value.matches("[A-Za-z0-9_-]+"))throw invalid();byte[] bytes=Base64.getUrlDecoder().decode(value);if(bytes.length!=64)throw invalid();nonce=Arrays.copyOf(bytes,12);body=Arrays.copyOfRange(bytes,12,bytes.length);}
            cipher.init(encrypt?javax.crypto.Cipher.ENCRYPT_MODE:javax.crypto.Cipher.DECRYPT_MODE,key,new javax.crypto.spec.GCMParameterSpec(128,nonce));
            cipher.updateAAD(("commission-rate-queue:v1:"+company+":"+AuthzRequestScope.actorId()+":"+supervisor).getBytes(StandardCharsets.US_ASCII));
            byte[] result=cipher.doFinal(body);
            if(encrypt)return Base64.getUrlEncoder().withoutPadding().encodeToString(java.nio.ByteBuffer.allocate(nonce.length+result.length).put(nonce).put(result).array());
            String id=new String(result,StandardCharsets.US_ASCII);uuid(id);return id;
        }catch(java.security.GeneralSecurityException|IllegalArgumentException e){throw invalid();}
    }
    @org.springframework.beans.factory.annotation.Autowired(required=false) private ListingCommissionRateHandoff handoff;
    @Value("${listing.commission.freeze-enabled:false}") private boolean enabled;
    public ListingCommissionRateService(JdbcTemplate jdbc,PlatformTransactionManager manager,ObjectProvider<ListingCommissionRateAuthority> authority){
        this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.authority=authority;
    }
    public record Selection(int buyerRateBps,int sellerRateBps,String planHash){}
    public record Qualification(boolean ready,String planHash){}
    public record Plan(String listingId,String sourceKind,String sourceId,long sourceVersion,String planHash,boolean ready,boolean frozen,String signingId,List<Side> sides){}
    public record Side(String side,long version,int rateBps,int defaultRateBps,String status,String proposalId,String proposalHash,boolean canReadOwn,boolean canRequest,List<Proposal> proposals){}
    public record Proposal(String proposalId,String listingId,String sourceKind,String sourceId,long sourceVersion,String side,long version,
                           long requestedVersion,int rateBps,int defaultRateBps,String status,String proposalHash,String requesterUserId,
                           String handlerActor,String handlerBroker,String storeOrg,String storeBusiness,String reason,Instant requestedAt,
                           String reviewerUserId,String reviewReason,Instant reviewedAt,String reviewScope,String supervisorRelationId,Long supervisorRelationVersion,boolean canReview){}
    public record Page(List<Proposal> items,String nextBefore){}
    public record Receipt(String kind,String proposalId,String side,long reviewedVersion,long resultingVersion,String proposalHash,
                          String operatorUserId,Instant decidedAt,String status){}
    public record Request(String requestId,long expectedVersion,int rateBps,String reason){}
    public record Review(String requestId,long expectedVersion,String proposalHash,boolean approved,String reason){}
    private record Party(long actor,long broker){}
    private record Source(long listing,String kind,String id,long version,long company,Party buyer,Party seller,boolean active,ListingCommissionRateHandoff.Prepared handoffProof){
        Party party(String side){return "BUYER".equals(side)?buyer:seller;}
    }
    private record Row(String id,long listing,String kind,String source,long sourceVersion,String side,long requestedVersion,long company,
                       Party party,Store store,int rate,String reason,String hash,long recorded,String requestProof,
                       Long reviewer,Long reviewed,String reviewReason,Boolean approved,String reviewProof,String reviewScope,String relationId,Long relationVersion){
        long version(){return requestedVersion+(approved==null?0:1);}
        String status(){return approved==null?"PENDING":approved?"APPROVED":"REJECTED";}
    }
    private record Frozen(String signing,String hash,String suppliedHash,int buyer,int seller){}
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    private static String hash(Object... values){return AuthzCanonicalHash.bodyHash(Arrays.stream(values).map(v->Objects.toString(v,"")).map(s->s.length()+":"+s).collect(java.util.stream.Collectors.joining()).getBytes(StandardCharsets.UTF_8));}
    private static void uuid(String id){try{if(id==null||!UUID.fromString(id).toString().equals(id))throw invalid();}catch(IllegalArgumentException e){throw invalid();}}
    private static void validate(long listing,String kind,String id){if(listing<=0||!Set.of("DRAFT","COLLABORATION").contains(kind))throw invalid();uuid(id);}
    private static String side(String side){if(!Set.of("BUYER","SELLER").contains(side))throw invalid();return side;}
    private static String reason(String reason){if(reason==null||reason.isBlank()||reason.length()>500)throw invalid();return reason;}
    private static void command(String id){if(id==null||!id.matches("[A-Za-z0-9._:-]{1,96}"))throw invalid();}
    private static void hashFormat(String value){if(value==null||!value.matches("[0-9a-f]{64}"))throw invalid();}
    private static long company(){Long c=AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);if(c==null||c<=0)throw denied();return c;}
    private void lock(long listing){ListingCommissionService.lockListingFact(jdbc,listing);}
    private boolean exists(String sql,Object... args){return Boolean.TRUE.equals(jdbc.queryForObject(sql,Boolean.class,args));}
    private Source source(long listing,String kind,String id,long company){return source(listing,kind,id,company,null);}
    private Source source(long listing,String kind,String id,long company,Source prepared){
        validate(listing,kind,id);
        // 原房源版本、正式消费以及原当前经办是计划的真实来源，不能从客户端提供的身份建立计划。
        var rows="DRAFT".equals(kind)?jdbc.query("""
            SELECT d.listing_version,d.actor_user_id,d.broker_id,d.actor_user_id,d.broker_id,
              CASE WHEN l.version=d.listing_version AND l.owner_user_id=d.actor_user_id AND l.broker_id=d.broker_id
                AND l.owner_customer_id=d.seller_profile_id AND l.status='ON_SALE' AND l.deleted=0
                AND NOT EXISTS(SELECT 1 FROM listing_signing_registration r WHERE r.draft_id=d.draft_id)
                THEN 1 ELSE 0 END
              FROM listing_signing_draft d JOIN listing_info l ON l.id=d.listing_id WHERE d.listing_id=? AND d.draft_id=?
            """,(r,n)->new Source(listing,kind,id,r.getLong(1),company,new Party(r.getLong(2),r.getLong(3)),new Party(r.getLong(4),r.getLong(5)),r.getInt(6)==1,null),listing,id):
            jdbc.query("""
            SELECT c.listing_version,c.buyer_user_id,c.buyer_broker_id,c.seller_user_id,c.seller_broker_id,
              CASE WHEN l.version=c.listing_version AND l.owner_user_id=c.seller_user_id AND l.broker_id=c.seller_broker_id
                AND l.owner_customer_id=c.seller_profile_id AND l.status='ON_SALE' AND l.deleted=0 AND c.expires_ms>?
                AND NOT EXISTS(SELECT 1 FROM listing_signing_collaboration_registration r WHERE r.collaboration_id=c.collaboration_id)
                THEN 1 ELSE 0 END
              FROM listing_signing_collaboration c JOIN listing_info l ON l.id=c.listing_id
             WHERE c.listing_id=? AND c.collaboration_id=? AND c.company_id=?
            """,(r,n)->new Source(listing,kind,id,r.getLong(1),company,new Party(r.getLong(2),r.getLong(3)),new Party(r.getLong(4),r.getLong(5)),r.getInt(6)==1,null),System.currentTimeMillis(),listing,id,company);
        if(rows.size()!=1)throw denied();
        var s=rows.get(0);
        if("DRAFT".equals(kind)&&exists("SELECT EXISTS(SELECT 1 FROM listing_signing_draft_day_store_origin WHERE draft_id=? AND (listing_id<>? OR listing_version<>? OR company_id<>? OR actor_user_id<>? OR broker_id<>?))",id,listing,s.version,company,s.buyer.actor,s.buyer.broker))throw denied();
        // 有实际交接时，只接受完整中央生效短签；无证不能退回原人。锁内不跨域调用。
        boolean edge="DRAFT".equals(kind)?exists("SELECT EXISTS(SELECT 1 FROM listing_hr_unsigned_signing_handler WHERE draft_id=? AND listing_id=?)",id,listing):
            exists("SELECT EXISTS(SELECT 1 FROM listing_hr_collaboration_buyer_handler WHERE collaboration_id=? AND listing_id=?)",id,listing);
        if(!edge){if(prepared!=null&&prepared.handoffProof!=null)throw conflict();return s;}
        if(handoff==null)throw unavailable();
        var consumed=frozen(kind,id);String consumedSigning=consumed==null?null:consumed.signing;
        var proof=prepared==null?handoff.prepare(listing,kind,id,company,s.buyer.actor,s.buyer.broker,consumedSigning):prepared.handoffProof;
        if(proof==null)throw conflict();
        handoff.check(listing,kind,id,company,s.buyer.actor,s.buyer.broker,proof,consumedSigning);
        var receiver=new Party(proof.edge().actor(),proof.edge().broker());
        return new Source(s.listing,s.kind,s.id,s.version,s.company,receiver,"DRAFT".equals(kind)?receiver:s.seller,s.active,proof);

    }
    private List<Row> rows(Source s,String side){
        return jdbc.query("""
            SELECT * FROM listing_commission_rate_proposal WHERE listing_id=? AND source_kind=? AND source_id=? AND fee_side=? ORDER BY requested_version DESC
            """,(r,n)->readRow(r),s.listing,s.kind,s.id,side);
    }
    private static Row readRow(java.sql.ResultSet r)throws java.sql.SQLException{
        var row=new Row(r.getString("proposal_id"),r.getLong("listing_id"),r.getString("source_kind"),r.getString("source_id"),
            r.getLong("source_version"),r.getString("fee_side"),r.getLong("requested_version"),r.getLong("company_id"),
            new Party(r.getLong("handler_actor"),r.getLong("handler_broker")),new Store(r.getLong("store_membership"),r.getLong("store_org"),r.getLong("store_business"),r.getLong("store_mapping")),
            r.getInt("rate_bps"),r.getString("reason"),r.getString("proposal_hash"),r.getLong("requested_ms"),r.getString("request_proof_hash"),
            r.getObject("reviewer_user_id",Long.class),r.getObject("reviewed_ms",Long.class),r.getString("review_reason"),r.getObject("approved",Boolean.class),r.getString("review_proof_hash"),r.getString("review_scope"),r.getString("supervisor_relation_id"),r.getObject("supervisor_relation_version",Long.class));
        if(!row.hash.equals(proposalHash(row))||row.approved==null&&(row.reviewer!=null||row.reviewed!=null||row.reviewReason!=null||row.reviewProof!=null||row.reviewScope!=null||row.relationId!=null||row.relationVersion!=null)
            ||row.approved!=null&&(row.reviewer==null||row.reviewed==null||row.reviewed<row.recorded||row.reviewReason==null||row.reviewProof==null||!row.reviewProof.matches("[0-9a-f]{64}")||!validReviewScope(row)))throw conflict();
        return row;
    }
    private static boolean validReviewScope(Row r){return "STORE".equals(r.reviewScope)?r.relationId==null&&r.relationVersion==null:
        "SUPERVISOR".equals(r.reviewScope)&&r.relationId!=null&&r.relationVersion!=null&&r.relationVersion>0;}
    private static String proposalHash(Row r){return hash("commission-rate:v1",r.id,r.listing,r.kind,r.source,r.sourceVersion,r.side,r.requestedVersion,r.company,
            r.party.actor,r.party.broker,r.store.membership(),r.store.organization(),r.store.business(),r.store.mappingVersion(),r.rate,r.reason,r.recorded,r.requestProof);}
    private static Row latest(List<Row> rows){return rows.isEmpty()?null:rows.get(0);}
    private Frozen frozen(String kind,String id){
        var rows=jdbc.query("SELECT signing_id,plan_hash,supplied_plan_hash,buyer_rate_bps,seller_rate_bps FROM listing_commission_rate_frozen WHERE source_kind=? AND source_id=?",
            (r,n)->new Frozen(r.getString(1),r.getString(2),r.getString(3),r.getInt(4),r.getInt(5)),kind,id);
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    private static boolean same(Source s,String side,Row row){return row==null||row.sourceVersion==s.version&&row.company==s.company&&row.party.equals(s.party(side));}
    private boolean ready(Source s,String side,Row row){return same(s,side,row)&&(row==null||Boolean.TRUE.equals(row.approved)&&approvalAction(row));}
    /** 不能把孤立的APPROVED行当作真实经理决定；原动作回执要逐字段重合。 */
    private boolean approvalAction(Row row){
        if(!Boolean.TRUE.equals(row.approved)||row.reviewer==null||row.reviewed==null)return false;
        var commandHash=hash("rate-review:v1","SUPERVISOR".equals(row.reviewScope),row.id,row.requestedVersion,row.hash,true,row.reviewReason);
        return jdbc.queryForObject("""
            SELECT COUNT(*) FROM listing_commission_rate_action
             WHERE operator_user_id=? AND proposal_id=? AND decision_kind='RATE_APPROVED' AND command_hash=?
               AND reviewed_version=? AND resulting_version=? AND proposal_hash=? AND result_status='APPROVED' AND decided_ms=?
            """,Integer.class,row.reviewer,row.id,commandHash,row.requestedVersion,row.version(),row.hash,row.reviewed)==1;
    }
    private static String planHash(Source s,Row b,Row z){
        return b==null&&z==null?null:hash("commission-plan:v1",s.listing,s.kind,s.id,s.version,s.company,s.buyer,s.seller,
                b==null?0:b.version(),b==null?DEFAULT_RATE:b.rate,b==null?"":b.hash,b==null?"DEFAULT":b.status(),b==null?"":decisionHash(b),
                z==null?0:z.version(),z==null?DEFAULT_RATE:z.rate,z==null?"":z.hash,z==null?"DEFAULT":z.status(),z==null?"":decisionHash(z));
    }
    private static String decisionHash(Row r){return hash(r.reviewer,r.reviewed,r.reviewReason,r.approved,r.reviewProof,r.reviewScope,r.relationId,r.relationVersion);}
    private static Target target(Mode mode,Source s,String side,Row r){
        var p=s.party(side);return new Target(mode,s.listing,s.kind,s.id,s.version,side,r==null?null:r.id,r==null?0:r.version(),r==null?null:r.hash,p.actor,p.broker,s.company);
    }
    private ListingCommissionRateAuthority auth(){var a=authority.getIfAvailable();if(a==null)throw unavailable();return a;}
    private ListingCommissionRateAuthority.Prepared prepare(Target t){var proof=auth().prepare(t);if(proof==null)throw denied();return proof;}
    private static boolean own(Source s,String side){return s.party(side).actor==AuthzRequestScope.actorId()
            &&Objects.equals(s.party(side).broker,AuthzRequestScope.businessIdentity("BROKER"));}
    private static String projected(Source s,String side,Row r,Store current,boolean frozen){
        if(frozen)return "FROZEN";if(r==null)return "DEFAULT";
        return !same(s,side,r)||!s.active||current!=null&&!r.store.equals(current)?"STALE":r.status();
    }
    public Plan read(long listing,String kind,String id){
        AuthzRequestScope.requireOperation(READ);var s=source(listing,kind,id,company());
        if(!own(s,"BUYER")&&!own(s,"SELLER"))throw denied();
        var b=rows(s,"BUYER");var z=rows(s,"SELLER");var f=frozen(kind,id);
        var sides=new ArrayList<Side>();boolean ready=s.active&&ready(s,"BUYER",latest(b))&&ready(s,"SELLER",latest(z));
        for(String side:List.of("BUYER","SELLER")){
            var history="BUYER".equals(side)?b:z;var current=latest(history);
            Store store=null;
            if(own(s,side)){var t=target(Mode.READ_OWN,s,side,current);var proof=prepare(t);auth().requireCurrent(proof,t);store=proof.handlerStore();}
            String status=projected(s,side,current,store,f!=null);
            if("STALE".equals(status))ready=false;
            sides.add(new Side(side,current==null?0:current.version(),current==null?DEFAULT_RATE:current.rate,DEFAULT_RATE,status,
                current==null?null:current.id,current==null?null:current.hash,own(s,side),enabled&&s.active&&f==null&&own(s,side)&&AuthzRequestScope.hasOperation(REQUEST),
                own(s,side)?history.stream().map(r->view(r,r.status(),false)).toList():List.of()));
        }
        if(!s.equals(source(listing,kind,id,s.company,s))||!b.equals(rows(s,"BUYER"))||!z.equals(rows(s,"SELLER"))||!Objects.equals(f,frozen(kind,id)))throw conflict();
        return new Plan(Long.toString(listing),kind,id,s.version,f==null?planHash(s,latest(b),latest(z)):f.hash,ready&&f==null,f!=null,f==null?null:f.signing,sides);
    }
    public Qualification qualification(long listing,String kind,String id,long version,long company,long buyer,long bb,long seller,long sb){
        validate(listing,kind,id);var s=new Source(listing,kind,id,version,company,new Party(buyer,bb),new Party(seller,sb),true,null);
        var b=latest(rows(s,"BUYER"));var z=latest(rows(s,"SELLER"));
        return new Qualification(frozen(kind,id)==null&&ready(s,"BUYER",b)&&ready(s,"SELLER",z)&&(enabled||b==null&&z==null),planHash(s,b,z));
    }
    public void requireNoPlanIfFreezeDisabled(long listing,String kind,String id,String supplied){
        validate(listing,kind,id);if(!TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        lock(listing);
        if(supplied!=null||exists("SELECT EXISTS(SELECT 1 FROM listing_commission_rate_proposal WHERE listing_id=? AND source_kind=? AND source_id=?)",listing,kind,id))throw conflict();
    }
    public void requireReplay(String signingId,String supplied){
        var found=jdbc.query("SELECT supplied_plan_hash FROM listing_commission_rate_frozen WHERE signing_id=?",(r,n)->r.getString(1),signingId);
        if(found.size()>1||!Objects.equals(supplied,found.isEmpty()?null:found.get(0)))throw conflict();
    }
    public static final class PreparedFreeze {
        private final Source source;
        private final Row buyer,seller;
        private final ListingCommissionRateAuthority.Prepared buyerProof,sellerProof;
        private PreparedFreeze(Source source,Row buyer,Row seller,ListingCommissionRateAuthority.Prepared bp,ListingCommissionRateAuthority.Prepared sp){
            this.source=source;this.buyer=buyer;this.seller=seller;this.buyerProof=bp;this.sellerProof=sp;
        }
    }
    private static Target freezeTarget(Source source,Row row){
        var p=source.party(row.side);
        return new Target(Mode.FREEZE_CHECK,source.listing,source.kind,source.id,source.version,row.side,row.id,row.version(),row.hash,
            p.actor,p.broker,source.company,new Approval(ApprovalScope.valueOf(row.reviewScope),row.reviewer,row.relationId,row.relationVersion));
    }
    /** 只在现行真实签约入口锁外核验已批准提报的目前审批范围；默认无提报不引入额外远程依赖。 */
    public PreparedFreeze prepareFreeze(long listing,String kind,String id,long version,long company,long buyer,long bb,long seller,long sb,String supplied){
        validate(listing,kind,id);if(TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        var s=new Source(listing,kind,id,version,company,new Party(buyer,bb),new Party(seller,sb),true,null);
        var b=latest(rows(s,"BUYER"));var z=latest(rows(s,"SELLER"));
        if(!Objects.equals(supplied,planHash(s,b,z))||!ready(s,"BUYER",b)||!ready(s,"SELLER",z)||frozen(kind,id)!=null)throw conflict();
        if(b==null&&z==null)return null;
        return new PreparedFreeze(s,b,z,b==null?null:prepare(freezeTarget(s,b)),z==null?null:prepare(freezeTarget(s,z)));
    }
    /** 正式签约原事务所有业务写入结束前，再校验同一请求绑定的全部短证仍有效。 */
    public void requireFreezeCurrent(PreparedFreeze prepared){
        if(prepared==null)return;
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        if(prepared.buyer!=null)auth().requireCurrent(prepared.buyerProof,freezeTarget(prepared.source,prepared.buyer));
        if(prepared.seller!=null)auth().requireCurrent(prepared.sellerProof,freezeTarget(prepared.source,prepared.seller));
    }
    private void assertFreeze(Source s,Row row,Row preparedRow,ListingCommissionRateAuthority.Prepared proof,Store current){
        if(!Objects.equals(row,preparedRow))throw conflict();
        if(row==null){if(proof!=null)throw conflict();return;}
        if(proof==null||!current.equals(proof.handlerStore())||!proof.reviewEligible())throw conflict();
        auth().requireCurrent(proof,freezeTarget(s,row));
    }
    public Selection freezeSelection(long listing,String kind,String id,long version,long company,long buyer,long bb,Store buyerStore,
                                     long seller,long sb,Store sellerStore,String supplied,String signing,PreparedFreeze prepared){
        validate(listing,kind,id);uuid(signing);if(!TransactionSynchronizationManager.isActualTransactionActive()||buyerStore==null||sellerStore==null)throw conflict();
        lock(listing);
        var s=new Source(listing,kind,id,version,company,new Party(buyer,bb),new Party(seller,sb),true,null);
        var b=latest(rows(s,"BUYER"));var z=latest(rows(s,"SELLER"));String actual=planHash(s,b,z);
        if(!enabled||frozen(kind,id)!=null||!Objects.equals(actual,supplied)||!ready(s,"BUYER",b)||!ready(s,"SELLER",z)
                ||b!=null&&!b.store.equals(buyerStore)||z!=null&&!z.store.equals(sellerStore))throw conflict();
        if(prepared==null){if(b!=null||z!=null)throw conflict();}
        else{assertFreeze(s,b,prepared.buyer,prepared.buyerProof,buyerStore);assertFreeze(s,z,prepared.seller,prepared.sellerProof,sellerStore);}
        int br=b==null?DEFAULT_RATE:b.rate,zr=z==null?DEFAULT_RATE:z.rate;
        var stored=actual==null?hash("commission-plan-default:v1",listing,kind,id,version,company,buyer,bb,seller,sb):actual;
        if(jdbc.update("""
            INSERT INTO listing_commission_rate_frozen(source_kind,source_id,listing_id,source_version,signing_id,company_id,buyer_version,seller_version,
              buyer_proposal_id,seller_proposal_id,buyer_rate_bps,seller_rate_bps,plan_hash,supplied_plan_hash,frozen_ms)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,kind,id,listing,version,signing,company,b==null?0:b.version(),z==null?0:z.version(),b==null?null:b.id,z==null?null:z.id,br,zr,stored,supplied,System.currentTimeMillis())!=1)throw conflict();
        if(prepared!=null){assertFreeze(s,b,prepared.buyer,prepared.buyerProof,buyerStore);assertFreeze(s,z,prepared.seller,prepared.sellerProof,sellerStore);}
        return new Selection(br,zr,stored);
    }
    private static Proposal view(Row r,String status,boolean canReview){
        return new Proposal(r.id,Long.toString(r.listing),r.kind,r.source,r.sourceVersion,r.side,r.version(),r.requestedVersion,
                r.rate,DEFAULT_RATE,status,r.hash,Long.toString(r.party.actor),Long.toString(r.party.actor),Long.toString(r.party.broker),
                Long.toString(r.store.organization()),Long.toString(r.store.business()),r.reason,Instant.ofEpochMilli(r.recorded),
                r.reviewer==null?null:r.reviewer.toString(),r.reviewReason,r.reviewed==null?null:Instant.ofEpochMilli(r.reviewed),r.reviewScope,r.relationId,r.relationVersion,canReview);
    }
    private Row byId(String id){
        uuid(id);var rows=jdbc.query("SELECT * FROM listing_commission_rate_proposal WHERE proposal_id=?",(r,n)->readRow(r),id);
        if(rows.size()!=1)throw denied();return rows.get(0);
    }
    private record Action(String commandHash,Receipt receipt){}
    private Action action(long actor,String command){
        var rows=jdbc.query("""
            SELECT a.command_hash,a.decision_kind,a.proposal_id,p.fee_side,a.reviewed_version,a.resulting_version,
              a.proposal_hash,a.operator_user_id,a.decided_ms,a.result_status
            FROM listing_commission_rate_action a JOIN listing_commission_rate_proposal p ON p.proposal_id=a.proposal_id
            WHERE a.operator_user_id=? AND a.request_id=?
            """,(r,n)->new Action(r.getString(1),new Receipt(r.getString(2),r.getString(3),r.getString(4),r.getLong(5),r.getLong(6),
                  r.getString(7),Long.toString(r.getLong(8)),Instant.ofEpochMilli(r.getLong(9)),r.getString(10))),actor,command);
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    private static Receipt replay(Action action,String expected,Source s,String side,String proposal){
        if(action==null)return null;
        if(!expected.equals(action.commandHash)||!side.equals(action.receipt.side)||proposal!=null&&!proposal.equals(action.receipt.proposalId))throw conflict();
        return action.receipt;
    }
    private Receipt record(Row row,String command,String commandHash,String kind,long previous,long next,String status,long actor,long at){
        if(jdbc.update("""
            INSERT INTO listing_commission_rate_action(operator_user_id,request_id,decision_kind,command_hash,proposal_id,reviewed_version,
              resulting_version,proposal_hash,result_status,decided_ms) VALUES(?,?,?,?,?,?,?,?,?,?)
            """,actor,command,kind,commandHash,row.id,previous,next,row.hash,status,at)!=1)throw conflict();
        return new Receipt(kind,row.id,row.side,previous,next,row.hash,Long.toString(actor),Instant.ofEpochMilli(at),status);
    }
    public Receipt request(long listing,String kind,String id,String side,Request in){
        AuthzRequestScope.requireOperation(REQUEST);validate(listing,kind,id);side(side);
        if(in==null||in.expectedVersion<0||in.rateBps<0||in.rateBps>10000)throw invalid();
        command(in.requestId);reason(in.reason);
        long company=company(),actor=AuthzRequestScope.actorId();var s=source(listing,kind,id,company);
        if(!own(s,side))throw denied();
        var initial=latest(rows(s,side));var t=target(Mode.REQUEST_OWN,s,side,initial);var proof=prepare(t);
        String commandHash=hash("rate-request:v1",listing,kind,id,side,in.expectedVersion,in.rateBps,in.reason);
        return tx.execute(status->{
            lock(listing);var exact=source(listing,kind,id,company,s);var current=latest(rows(exact,side));
            if(!s.equals(exact)||!Objects.equals(initial,current))throw conflict();
            AuthzRequestScope.requireOperation(REQUEST);auth().requireCurrent(proof,t);
            var old=replay(action(actor,in.requestId),commandHash,exact,side,null);if(old!=null)return old;
            if(!enabled||!exact.active||frozen(kind,id)!=null||in.expectedVersion!=(current==null?0:current.version()))throw conflict();
            // 默认值无提报时即合法；显式调回默认也留下新版本，是否免审由正式业务规则决定。
            if(current==null&&in.rateBps==DEFAULT_RATE)throw conflict();
            long now=System.currentTimeMillis(),next=in.expectedVersion+1;
            var row=new Row(UUID.randomUUID().toString(),listing,kind,id,exact.version,side,next,company,exact.party(side),proof.handlerStore(),in.rateBps,
                in.reason,"",now,proof.proofHash(),null,null,null,null,null,null,null,null);
            String digest=proposalHash(row);
            if(jdbc.update("""
                INSERT INTO listing_commission_rate_proposal(proposal_id,listing_id,source_kind,source_id,source_version,fee_side,requested_version,
                  company_id,handler_actor,handler_broker,store_membership,store_org,store_business,store_mapping,rate_bps,reason,
                  proposal_hash,requested_ms,request_proof_hash) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,row.id,listing,kind,id,row.sourceVersion,side,next,company,row.party.actor,row.party.broker,row.store.membership(),
                  row.store.organization(),row.store.business(),row.store.mappingVersion(),row.rate,row.reason,digest,now,row.requestProof)!=1)throw conflict();
            auth().requireCurrent(proof,t);row=byId(row.id);
            return record(row,in.requestId,commandHash,"RATE_REQUESTED",in.expectedVersion,next,"PENDING",actor,now);
        });
    }
    private boolean reviewable(Source s,Row r,ListingCommissionRateAuthority.Prepared proof){
        return enabled&&s.active&&frozen(s.kind,s.id)==null&&r.approved==null&&r.equals(latest(rows(s,r.side)))
                &&same(s,r.side,r)&&r.store.equals(proof.handlerStore())&&proof.reviewEligible()&&r.party.actor!=AuthzRequestScope.actorId();
    }
    public Proposal detail(String id){return detail(id,false);}
    public Proposal detail(String id,boolean supervisor){
        AuthzRequestScope.requireOperation(supervisor?SUPERVISOR_READ:STORE_READ);var r=byId(id);if(r.company!=company())throw denied();
        var s=source(r.listing,r.kind,r.source,r.company);var t=target(supervisor?Mode.READ_SUPERVISOR:Mode.READ_STORE,s,r.side,r);var proof=prepare(t);
        auth().requireCurrent(proof,t);
        String state=r.equals(latest(rows(s,r.side)))?projected(s,r.side,r,proof.handlerStore(),frozen(r.kind,r.source)!=null):r.status();
        return view(r,state,AuthzRequestScope.hasOperation(supervisor?SUPERVISOR_REVIEW:REVIEW)&&reviewable(s,r,proof));
    }
    public Page queue(int limit,String before){return queue(limit,before,false);}
    public Page queue(int limit,String before,boolean supervisor){
        AuthzRequestScope.requireOperation(supervisor?SUPERVISOR_READ:STORE_READ);if(limit<1||limit>20)throw invalid();
        long company=company();before=cursor(before,false,company,supervisor);
        // 扫描条数受限；分页游标只用于排序位置，逐项独立授权，不把候选内容泄露给无权经理。
        var ids=jdbc.queryForList("""
            SELECT p.proposal_id FROM listing_commission_rate_proposal p
            WHERE p.company_id=?
            """+(before==null?"":" AND p.proposal_id<?")+" ORDER BY p.proposal_id DESC LIMIT "+(limit+1),String.class,before==null?new Object[]{company}:new Object[]{company,before});
        var items=new ArrayList<Proposal>();String last=null;
        for(int i=0;i<Math.min(limit,ids.size());i++){last=ids.get(i);try{var p=detail(last,supervisor);items.add(p);}
            catch(AuthzException e){if(e.code()!=AuthzErrorCode.PERMISSION_DENIED)throw e;}}
        return new Page(items,ids.size()>limit?cursor(last,true,company,supervisor):null);
    }
    public Receipt review(String id,Review in){return review(id,in,false);}
    public Receipt review(String id,Review in,boolean supervisor){
        AuthzRequestScope.requireOperation(supervisor?SUPERVISOR_REVIEW:REVIEW);if(in==null||in.expectedVersion<1)throw invalid();command(in.requestId);reason(in.reason);hashFormat(in.proposalHash);
        var row=byId(id);long company=company(),actor=AuthzRequestScope.actorId();if(row.company!=company)throw denied();
        var s=source(row.listing,row.kind,row.source,company);var t=target(supervisor?Mode.REVIEW_SUPERVISOR:Mode.REVIEW_STORE,s,row.side,row);var proof=prepare(t);
        String commandHash=hash("rate-review:v1",supervisor,id,in.expectedVersion,in.proposalHash,in.approved,in.reason);
        return tx.execute(status->{
            lock(row.listing);var exact=source(row.listing,row.kind,row.source,company,s);var current=byId(id);
            if(!s.equals(exact)||!row.equals(current))throw conflict();
            AuthzRequestScope.requireOperation(supervisor?SUPERVISOR_REVIEW:REVIEW);auth().requireCurrent(proof,t);
            var old=replay(action(actor,in.requestId),commandHash,exact,row.side,id);if(old!=null)return old;
            if(!reviewable(exact,current,proof)||current.version()!=in.expectedVersion||!current.hash.equals(in.proposalHash))throw conflict();
            long now=System.currentTimeMillis();
            var relation=proof.supervisor();if(supervisor!=(relation!=null))throw denied();
            if(jdbc.update("""
                UPDATE listing_commission_rate_proposal SET reviewer_user_id=?,reviewed_ms=?,review_reason=?,approved=?,review_proof_hash=?,review_scope=?,supervisor_relation_id=?,supervisor_relation_version=?
                WHERE proposal_id=? AND approved IS NULL
                """,actor,now,in.reason,in.approved,proof.proofHash(),supervisor?"SUPERVISOR":"STORE",relation==null?null:relation.relationId(),relation==null?null:relation.relationVersion(),id)!=1)throw conflict();
            auth().requireCurrent(proof,t);
            return record(current,in.requestId,commandHash,in.approved?"RATE_APPROVED":"RATE_REJECTED",current.version(),current.version()+1,
                    in.approved?"APPROVED":"REJECTED",actor,now);
        });
    }
}
