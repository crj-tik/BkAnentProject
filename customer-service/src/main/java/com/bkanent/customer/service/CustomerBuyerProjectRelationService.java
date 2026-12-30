package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.customer.StudioCustomerRef;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** 只处理实际人+楼盘的当前经办关系，不修改 Person、原CUSTOMER源、首咨或合法交易。 */
@Service
public class CustomerBuyerProjectRelationService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate write;
    private CustomerBuyerProjectTransferAuthority authority;
    private CustomerHrCaseBusinessFence caseFence;
    public CustomerBuyerProjectRelationService(JdbcTemplate jdbc,PlatformTransactionManager tx){
        this.jdbc=jdbc;this.write=new TransactionTemplate(tx);
    }
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindTransferAuthority(CustomerBuyerProjectTransferAuthority actual){authority=actual;}
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void bindCaseFence(CustomerHrCaseBusinessFence actual){caseFence=actual;}

    public record View(String relationId,String projectKey,String firstListingId,String firstActor,String firstBroker,
                       String firstStore,String currentActor,String currentBroker,String relationVersion,String bindingRef,boolean canTransfer){}
    public record Command(String requestId,long expectedRelationVersion,String bindingRef,long targetUserId){}
    public record Receipt(String relationId,String requestId,String bindingRef,String resultingBindingRef,
                          String priorRelationVersion,String relationVersion,String previousActor,String previousBroker,
                          String newActor,String newBroker,String recordedAt){}
    record Original(long relation,String person,String project,long source,long listing,long firstActor,long firstBroker,
                            long company,long store,long sourceActor,long sourceBroker,long sourceVersion,Long inquiryActor,Long inquiryBroker,
                            Long assignedActor,Long assignedBroker,Long assignedVersion){}
    record Current(Original original,long actor,long broker,long version,String binding){}
    private record Source(long actor,long broker,long company){}
    private record Old(long relation,String digest,String binding,long prior,long version,long previousActor,long previousBroker,
                       long nextActor,long nextBroker,long recorded){}

    private static final String ORIGINAL="""
        SELECT f.first_inquiry_id,f.person_id,f.project_key,f.first_source_profile_id,f.first_listing_id,
               f.first_actor,f.first_broker,f.first_company,f.first_store,p.owner_user_id,p.broker_id,r.role_version,
               q.owner_user_id,q.broker_id,x.current_actor,x.current_broker,x.relation_version
        FROM customer_buyer_project_relationship f
        JOIN customer_buyer_project_inquiry c ON c.inquiry_id=f.first_inquiry_id
            AND c.person_id=f.person_id AND c.project_key=f.project_key AND c.address_guard_key=f.address_guard_key
            AND c.source_profile_id=f.first_source_profile_id AND c.source_revision=f.first_source_revision
            AND c.attestation_id=f.first_attestation_id AND c.actor_user_id=f.first_actor AND c.broker_id=f.first_broker
            AND c.company_id=f.first_company AND c.attributed_store=f.first_store AND c.listing_id=f.first_listing_id
            AND c.final_listing_version=f.first_listing_version AND c.final_project_proof=f.first_project_proof
            AND c.effective_ms=f.first_effective_ms AND c.attribution_state='FIRST_CONFIRMED'
        JOIN customer_listing_inquiry q ON q.id=f.first_inquiry_id AND q.customer_id=f.first_source_profile_id
            AND q.listing_id=f.first_listing_id
        JOIN customer_profile p ON p.id=f.first_source_profile_id AND p.profile_type='CUSTOMER'
        JOIN customer_person_source s ON s.profile_id=p.id AND s.person_id=f.person_id AND s.role_code='CUSTOMER'
        LEFT JOIN customer_profile_role r ON r.profile_id=p.id AND r.role_code='CUSTOMER'
            AND r.owner_user_id=p.owner_user_id AND r.broker_id=p.broker_id AND r.role_version>=1
        LEFT JOIN customer_buyer_project_current x ON x.first_inquiry_id=f.first_inquiry_id
        WHERE f.first_inquiry_id=? AND f.first_company>0 AND f.first_store>0
          AND (x.first_inquiry_id IS NOT NULL OR (p.deleted=0 AND q.deleted=0 AND p.owner_user_id>0 AND p.broker_id>0
              AND r.role_version>=1 AND (SELECT COUNT(*) FROM customer_profile_role rr WHERE rr.profile_id=p.id)=1))
        """;

    /** 无参数只读本人当前具体项目；原源入口逐源核实际同公司和角色，读取不自动获得转交。 */
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public List<View> list(Long sourceId){
        long company=company();AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation(CustomerBuyerProjectTransferTarget.READ_ALL)?
                CustomerBuyerProjectTransferTarget.READ_ALL:"customer.read");
        long actor=AuthzRequestScope.actorId();Long broker=AuthzRequestScope.businessIdentity("BROKER");
        boolean all=AuthzRequestScope.hasOperation(CustomerBuyerProjectTransferTarget.READ_ALL);
        List<Long> ids;
        if(sourceId!=null){
            var src=source(sourceId);
            if(src.company()!=company||(!all&&(src.actor()!=actor||broker==null||src.broker()!=broker)))throw denied();
            if(all)ids=jdbc.queryForList("""
                SELECT first_inquiry_id FROM customer_buyer_project_relationship
                WHERE first_source_profile_id=? AND first_company=? ORDER BY first_inquiry_id LIMIT 201
                """,Long.class,sourceId,company);
            else ids=ownIds(actor,broker,company,sourceId);
        }else{
            if(broker==null||broker<=0)throw denied();
            ids=ownIds(actor,broker,company,null);
        }
        if(ids.size()>200)throw unavailable();
        return ids.stream().map(id->{
            var current=resolve(id,false);
            if(current.original().company()!=company||((sourceId==null||!all)&&!own(current)))throw denied();
            return view(current);
        }).toList();
    }

    private List<Long> ownIds(long actor,long broker,long company,Long sourceId){
        return jdbc.queryForList("""
            SELECT f.first_inquiry_id FROM customer_buyer_project_relationship f
            JOIN customer_listing_inquiry q ON q.id=f.first_inquiry_id
            LEFT JOIN customer_buyer_project_current x ON x.first_inquiry_id=f.first_inquiry_id
            WHERE f.first_company=? AND (? IS NULL OR f.first_source_profile_id=?)
              AND ((x.first_inquiry_id IS NULL AND q.owner_user_id=? AND q.broker_id=?)
                   OR (x.current_actor=? AND x.current_broker=?))
            ORDER BY f.first_inquiry_id LIMIT 201
            """,Long.class,company,sourceId,sourceId,actor,broker,actor,broker);
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public View get(long relation){
        var c=resolve(relation,false);requireRead(c);return view(c);
    }
    /** 原项目详情的最小只读投影：已明确转交关系可以由当前经办引用，但不可借此读取原客户档案。 */
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public StudioCustomerRef.Fact studioProjectReference(long relation){
        var c=resolve(relation,false);
        requireRead(c);
        var o=c.original();
        // 原跨经办全读权限仅能看已有的关系摘要；非当前经办不获得正式项目匹配所需的原源编号。
        Long source=own(c)?o.source():null;
        return new StudioCustomerRef.Fact(StudioCustomerRef.BUYER_PROJECT_RELATION,o.relation(),c.version(),
                null,source,o.project(),c.binding());
    }
    /** 未来具体项目需求写同一事务使用的当前关系门禁；本项不新增需求落档入口。 */
    public void requireCurrentRelationshipWrite(long relation,long expectedVersion,String expectedBinding){
        if(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                ||org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly())
            throw conflict();
        AuthzRequestScope.requireOperation(CustomerBuyerProjectTransferTarget.TARGET_OPERATION);
        var actual=lockForCurrentBusiness(jdbc,caseFence,relation,company());
        if(!own(actual))throw denied();
        if(actual.version()!=expectedVersion||!actual.binding().equals(expectedBinding))throw conflict();
    }
    /** 同一楼盘的业务写入沿用原交接预约、人员冻结与加锁顺序；不同入口只校验各自原有权限。 */
    static Current lockForCurrentBusiness(JdbcTemplate jdbc,CustomerHrCaseBusinessFence caseFence,long relation,long company){
        if(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                ||org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly())throw conflict();
        if(caseFence!=null&&caseFence.nativeAdmission()!=null){
            var preliminary=resolveForCompany(jdbc,caseFence,relation,false,company);
            caseFence.nativeAdmission().allowProject(preliminary.actor(),preliminary.actor(),company,preliminary.original().store());
            caseFence.releaseReservationIfSafe("PROJECT",relation);
        }
        return resolveForCompany(jdbc,caseFence,relation,true,company);
    }
    private void requireRead(Current c){
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation(CustomerBuyerProjectTransferTarget.READ_ALL)?
                CustomerBuyerProjectTransferTarget.READ_ALL:"customer.read");
        if(c.original().company()!=company()||(!own(c)&&!AuthzRequestScope.hasOperation(CustomerBuyerProjectTransferTarget.READ_ALL)))throw denied();
    }
    private static boolean own(Current c){
        Long broker=AuthzRequestScope.businessIdentity("BROKER");
        return broker!=null&&c.actor()==AuthzRequestScope.actorId()&&c.broker()==broker;
    }
    private View view(Current c){
        var o=c.original();
        return new View(n(o.relation()),o.project(),n(o.listing()),n(o.firstActor()),n(o.firstBroker()),
                n(o.store()),n(c.actor()),n(c.broker()),n(c.version()),c.binding(),
                authority!=null&&AuthzRequestScope.hasOperation(CustomerBuyerProjectTransferTarget.READ_ALL)
                &&AuthzRequestScope.hasOperation(CustomerBuyerProjectTransferTarget.TRANSFER));
    }

    public Receipt transfer(long relation,Command cmd){
        requireTransfer();
        if(relation<=0||cmd==null||cmd.requestId()==null||!cmd.requestId().matches("[A-Za-z0-9._:-]{1,96}")
                ||cmd.expectedRelationVersion()<1||cmd.bindingRef()==null||!cmd.bindingRef().matches("[0-9a-f]{64}")||cmd.targetUserId()<1)throw invalid();
        // 同键已受理先校验当前操作者和实际关系范围；历史回执不是再次代办。
        var preliminary=resolve(relation,false);requireRead(preliminary);
        long operator=AuthzRequestScope.actorId();String digest=commandHash(relation,cmd);
        var earlier=receipt(operator,cmd.requestId(),false);
        if(earlier!=null)return exactReceipt(preliminary,cmd,digest,earlier);
        requireExpected(preliminary,cmd);
        if(authority==null)throw unavailable();
        var target=target(preliminary,cmd);
        var prepared=authority.prepare(target);
        try{
            return Objects.requireNonNull(write.execute(tx->commit(relation,operator,cmd,digest,target,prepared)));
        }catch(DuplicateKeyException clash){
            // 并发同一原键跨关系也不得产生第二次写，唯一键失败已回滚，再对原回执精确核验。
            var existing=receipt(operator,cmd.requestId(),false);
            if(existing==null)throw conflict();
            requireTransfer();var current=resolve(relation,false);requireRead(current);
            return exactReceipt(current,cmd,digest,existing);
        }
    }

    private Receipt commit(long relation,long operator,Command cmd,String digest,CustomerBuyerProjectTransferTarget expected,
            CustomerBuyerProjectTransferAuthority.Prepared prepared){
        requireTransfer();
        if(operator!=AuthzRequestScope.actorId())throw denied();
        if(caseFence!=null&&caseFence.nativeAdmission()!=null){
            // 同原交接锁顺序：先锁双方当前范围，再锁业务原件，避免准备清单漏掉刚转入的项目。
            caseFence.nativeAdmission().allowProject(expected.previousActor(),expected.targetUserId(),expected.company(),expected.originalStore());
            caseFence.releaseReservationIfSafe("PROJECT",relation);
        }
        var current=resolve(relation,true);requireRead(current);
        var prior=receipt(operator,cmd.requestId(),true);
        if(prior!=null)return exactReceipt(current,cmd,digest,prior);
        requireExpected(current,cmd);
        var target=target(current,cmd);
        if(!target.equals(expected))throw conflict();
        var qualified=authority.verify(target,prepared);
        if(qualified.targetUserId()!=cmd.targetUserId()||qualified.broker()==current.broker())throw conflict();
        var o=current.original();long next=Math.addExact(current.version(),1),at=System.currentTimeMillis();
        // 本域项目当前经办和原键审计同一事务；绝不写原档、首咨/原始首位、其他楼盘或业主房源。
        if(o.assignedVersion()==null){
            jdbc.update("INSERT INTO customer_buyer_project_current(first_inquiry_id,current_actor,current_broker,relation_version,updated_ms) VALUES(?,?,?,?,?)",
                    relation,qualified.targetUserId(),qualified.broker(),next,at);
        }else if(jdbc.update("""
                UPDATE customer_buyer_project_current SET current_actor=?,current_broker=?,relation_version=?,updated_ms=?
                WHERE first_inquiry_id=? AND current_actor=? AND current_broker=? AND relation_version=?
                """,qualified.targetUserId(),qualified.broker(),next,at,relation,current.actor(),current.broker(),current.version())!=1)throw conflict();
        var ctx=AuthzRequestScope.requireCurrent().context();
        jdbc.update("""
                INSERT INTO customer_buyer_project_transfer(operator_user_id,request_id,first_inquiry_id,command_digest,binding_ref,
                    prior_version,resulting_version,prior_actor,prior_broker,next_actor,next_broker,company_id,original_store,
                    operator_permission_revision,target_permission_revision,recorded_ms)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,operator,cmd.requestId(),relation,digest,current.binding(),current.version(),next,current.actor(),current.broker(),
                qualified.targetUserId(),qualified.broker(),o.company(),o.store(),ctx.permissionRevision(),qualified.permissionRevision(),at);
        // 在提交前仍须同一实际签名入口及目标短时资格有效；失败回滚两行，不制造成功。
        requireTransfer();authority.verify(target,prepared);
        return result(o,cmd.requestId(),current.binding(),current.version(),next,current.actor(),current.broker(),
                qualified.targetUserId(),qualified.broker(),at);
    }
    private CustomerBuyerProjectTransferTarget target(Current c,Command cmd){
        var o=c.original();
        return new CustomerBuyerProjectTransferTarget(o.relation(),c.version(),c.binding(),c.actor(),cmd.targetUserId(),o.company(),o.store(),cmd.requestId());
    }
    private static void requireExpected(Current c,Command cmd){
        if(c.version()!=cmd.expectedRelationVersion()||!c.binding().equals(cmd.bindingRef())||c.actor()==cmd.targetUserId())throw conflict();
    }
    private Receipt exactReceipt(Current current,Command cmd,String digest,Old old){
        requireTransfer();
        if(old.relation()!=current.original().relation()||!old.digest().equals(digest)||!old.binding().equals(cmd.bindingRef())
                ||old.prior()!=cmd.expectedRelationVersion()||old.nextActor()!=cmd.targetUserId())throw conflict();
        return result(current.original(),cmd.requestId(),old.binding(),old.prior(),old.version(),old.previousActor(),old.previousBroker(),
                old.nextActor(),old.nextBroker(),old.recorded());
    }
    private Old receipt(long operator,String key,boolean lock){
        var values=jdbc.query("""
                SELECT first_inquiry_id,command_digest,binding_ref,prior_version,resulting_version,prior_actor,prior_broker,next_actor,next_broker,recorded_ms
                FROM customer_buyer_project_transfer WHERE operator_user_id=? AND request_id=?
                """+(lock?" FOR UPDATE":""),(r,n)->new Old(r.getLong(1),r.getString(2),r.getString(3),r.getLong(4),r.getLong(5),
                r.getLong(6),r.getLong(7),r.getLong(8),r.getLong(9),r.getLong(10)),operator,key);
        if(values.size()>1)throw unavailable();return values.isEmpty()?null:values.get(0);
    }
    private static Receipt result(Original o,String key,String priorBinding,long prior,long version,long oldActor,long oldBroker,
            long actor,long broker,long at){
        return new Receipt(n(o.relation()),key,priorBinding,binding(o,actor,broker,version,0),n(prior),n(version),n(oldActor),n(oldBroker),
                n(actor),n(broker),Instant.ofEpochMilli(at).toString());
    }

    private Current resolve(long relation,boolean lock){
        return resolveForCompany(jdbc,caseFence,relation,lock,company());
    }
    static Current resolveForCompany(JdbcTemplate jdbc,CustomerHrCaseBusinessFence caseFence,long relation,boolean lock,long company){
        if(relation<=0)throw invalid();
        Original o;
        if(lock){
            var ids=jdbc.queryForList("SELECT first_source_profile_id FROM customer_buyer_project_relationship WHERE first_inquiry_id=?",Long.class,relation);
            if(ids.size()!=1)throw denied();
            o=lockOriginal(jdbc,relation,ids.get(0));
        }else{
            var rows=jdbc.query(ORIGINAL,(r,j)->originalRow(r),relation);
            if(rows.size()!=1)throw denied();
            o=rows.get(0);
        }
        if(o.company()!=company)throw denied();
        return validateOriginal(o,company,sourceCompany(jdbc,o.source()),new ProjectProofs(){
            @Override public void assigned(Original row){
                if(caseFence!=null)caseFence.completedResponsibility("PROJECT",row.relation(),new java.util.HashMap<>());
            }
            @Override public boolean visible(Original row){
                return caseFence==null||(caseFence.visibleProfile(row.source(),row.sourceActor(),row.sourceBroker())
                        &&caseFence.visibleInquiry(row.relation(),row.inquiryActor(),row.inquiryBroker()));
            }
            @Override public boolean inherited(Original row,CustomerHrCompletedLineage.Party first,CustomerHrCompletedLineage.Party now){
                return caseFence!=null&&caseFence.sameCompletedHolder("PROFILE",row.source(),first,now)
                        &&caseFence.sameCompletedHolder("INQUIRY",row.relation(),first,now);
            }
        });
    }
    private static Original lockOriginal(JdbcTemplate jdbc,long relation,long source){
        // 同现行咨询原锁次序完全一致：原源、原咨询、原关系，再原来整行关系查询 FOR UPDATE。
        if(source<1||jdbc.queryForList("SELECT id FROM customer_profile WHERE id=? FOR UPDATE",Long.class,source).size()!=1
                ||jdbc.queryForList("SELECT id FROM customer_listing_inquiry WHERE id=? FOR UPDATE",Long.class,relation).size()!=1
                ||jdbc.queryForList("SELECT first_inquiry_id FROM customer_buyer_project_relationship WHERE first_inquiry_id=? FOR UPDATE",Long.class,relation).size()!=1)throw denied();
        var rows=jdbc.query(ORIGINAL+" FOR UPDATE",(r,j)->originalRow(r),relation);
        if(rows.size()!=1||rows.get(0).source()!=source)throw denied();
        return rows.get(0);
    }
    private static Original originalRow(java.sql.ResultSet r)throws java.sql.SQLException{
        return new Original(r.getLong(1),r.getString(2),r.getString(3),r.getLong(4),r.getLong(5),
                r.getLong(6),r.getLong(7),r.getLong(8),r.getLong(9),r.getLong(10),r.getLong(11),r.getLong(12),
                r.getObject(13,Long.class),r.getObject(14,Long.class),r.getObject(15,Long.class),r.getObject(16,Long.class),r.getObject(17,Long.class));
    }
    private interface ProjectProofs{
        void assigned(Original row);
        boolean visible(Original row);
        boolean inherited(Original row,CustomerHrCompletedLineage.Party first,CustomerHrCompletedLineage.Party now);
    }
    private static Current validateOriginal(Original o,long company,long provenCompany,ProjectProofs proofs){
        if(o.company()!=company||provenCompany!=o.company())throw denied();
        if(o.assignedVersion()!=null){
            // 独立已转关系不依赖旧源/首咨以后是否软删除；仍核其历史同人、首位和原公司事实。
            // 该当前关系既不是对已删除档案的读取权，也不是正式身份/签约核验，原业务硬门禁不变。
            if(o.assignedActor()==null||o.assignedBroker()==null||o.assignedActor()<=0||o.assignedBroker()<=0||o.assignedVersion()<2)throw unavailable();
            // 已接入原交接的项目在四域正式生效前不可作为任何一方的普通可操作关系。
            proofs.assigned(o);
            return new Current(o,o.assignedActor(),o.assignedBroker(),o.assignedVersion(),binding(o,o.assignedActor(),o.assignedBroker(),o.assignedVersion(),0));
        }
        // 历史没有独立转交时不回填；只以实际首咨与原档的共同当前经办及已完成的既有HR链读出原事实。
        if(o.inquiryActor()==null||o.inquiryBroker()==null||o.inquiryActor()!=o.sourceActor()||o.inquiryBroker()!=o.sourceBroker())throw denied();
        if(!proofs.visible(o))throw denied();
        if(o.sourceActor()!=o.firstActor()||o.sourceBroker()!=o.firstBroker()){
            var first=new CustomerHrCompletedLineage.Party(o.firstActor(),o.firstBroker());
            var now=new CustomerHrCompletedLineage.Party(o.sourceActor(),o.sourceBroker());
            if(!proofs.inherited(o,first,now))throw denied();
        }
        return new Current(o,o.sourceActor(),o.sourceBroker(),1,binding(o,o.sourceActor(),o.sourceBroker(),1,o.sourceVersion()));
    }
    /** 仅正式HR读取：同一已有可序列化只读快照内的确定项目页；普通查询和写锁序保持原入口。 */
    static List<Current> resolveHrReadPage(JdbcTemplate jdbc,CustomerHrCaseBusinessFence caseFence,
            List<Long> relations,long company,java.util.Map<String,Boolean> verified){
        requireHrPage(jdbc,relations,company,true);
        var rows=jdbc.query(ORIGINAL.replace("WHERE f.first_inquiry_id=?","WHERE f.first_inquiry_id IN ("+marks(relations)+")")
                +" ORDER BY f.first_inquiry_id",(r,n)->originalRow(r),relations.toArray());
        return validateHrPage(jdbc,caseFence,relations,company,verified,rows);
    }
    /** 只在原正式HR可写锁切片内预读本页源键；每项旧锁及整行 FOR UPDATE 一次且同原顺序。 */
    static List<Current> resolveHrLockedPage(JdbcTemplate jdbc,CustomerHrCaseBusinessFence caseFence,
            List<Long> relations,long company,java.util.Map<String,Boolean> verified){
        requireHrPage(jdbc,relations,company,false);
        var sourceRows=jdbc.query("SELECT first_inquiry_id,first_source_profile_id FROM customer_buyer_project_relationship WHERE first_inquiry_id IN ("
                +marks(relations)+") ORDER BY first_inquiry_id",(r,n)->new long[]{r.getLong(1),r.getLong(2)},relations.toArray());
        var sourceIds=new java.util.HashMap<Long,Long>();
        for(var row:sourceRows){
            if(!relations.contains(row[0])||row[1]<1||sourceIds.putIfAbsent(row[0],row[1])!=null)throw denied();
        }
        if(sourceIds.size()!=relations.size())throw denied();
        var locked=new java.util.ArrayList<Original>();
        // 不批合并原锁、不调整不同项的锁顺序。预读的源键在每项完整当前锁读后再次核对。
        for(long relation:relations)locked.add(lockOriginal(jdbc,relation,sourceIds.get(relation)));
        return validateHrPage(jdbc,caseFence,relations,company,verified,locked);
    }
    private static void requireHrPage(JdbcTemplate jdbc,List<Long> relations,long company,boolean readOnly){
        if(company<=0||relations.isEmpty()||relations.size()>HrHandoffJdbcPages.PAGE_SIZE
                ||relations.stream().anyMatch(i->i==null||i<=0)||java.util.Set.copyOf(relations).size()!=relations.size()
                ||!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                ||org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly()!=readOnly
                ||(!Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE).equals(
                    org.springframework.transaction.support.TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                    &&(!readOnly||!com.bkanent.common.authz.HrHandoffReadSnapshot.isActiveReadOnly(jdbc)))
                ||!org.springframework.transaction.support.TransactionSynchronizationManager.hasResource(jdbc.getDataSource()))throw denied();
    }
    private static List<Current> validateHrPage(JdbcTemplate jdbc,CustomerHrCaseBusinessFence caseFence,List<Long> relations,
            long company,java.util.Map<String,Boolean> verified,List<Original> rows){
        if(rows.size()!=relations.size())throw denied();
        var byRelation=new java.util.HashMap<Long,Original>();
        for(var row:rows){
            if(!relations.contains(row.relation())||row.company()!=company||byRelation.putIfAbsent(row.relation(),row)!=null)throw denied();
        }
        var sources=rows.stream().map(Original::source).distinct().sorted().toList();
        var args=new java.util.ArrayList<Long>(sources);args.addAll(sources);
        var companyRows=jdbc.query("SELECT profile_id,company_id FROM customer_profile_creation_origin WHERE profile_id IN ("+marks(sources)
                    +") UNION SELECT profile_id,company_id FROM customer_profile_original_store WHERE profile_id IN ("+marks(sources)+")",
                (r,n)->new long[]{r.getLong(1),r.getLong(2)},args.toArray());
        var companies=new java.util.HashMap<Long,Long>();
        for(var row:companyRows){
            if(!sources.contains(row[0])||row[1]<=0||companies.putIfAbsent(row[0],row[1])!=null)throw denied();
        }
        if(companies.size()!=sources.size())throw denied();
        var assigned=rows.stream().filter(r->r.assignedVersion()!=null).map(Original::relation).toList();
        var unassigned=rows.stream().filter(r->r.assignedVersion()==null).toList();
        var profileIds=unassigned.stream().map(Original::source).distinct().sorted().toList();
        var inquiryIds=unassigned.stream().map(Original::relation).toList();
        // 当前切片内同一原案的中央完整生效凭证只核一次；本地每个成员边、主体和现经办仍逐项核。
        var projectHops=caseFence==null||assigned.isEmpty()?java.util.Map.<Long,List<CustomerHrCompletedLineage.Hop>>of():
                caseFence.completedResponsibilityBatch("PROJECT",assigned,verified);
        var profileHops=caseFence==null||profileIds.isEmpty()?java.util.Map.<Long,List<CustomerHrCompletedLineage.Hop>>of():
                caseFence.completedResponsibilityBatch("PROFILE",profileIds,verified);
        var inquiryHops=caseFence==null||inquiryIds.isEmpty()?java.util.Map.<Long,List<CustomerHrCompletedLineage.Hop>>of():
                caseFence.completedResponsibilityBatch("INQUIRY",inquiryIds,verified);
        var proofs=new ProjectProofs(){
            @Override public void assigned(Original row){
                if(caseFence!=null&&!projectHops.containsKey(row.relation()))throw denied();
            }
            @Override public boolean visible(Original row){
                return caseFence==null||(visibleHops(profileHops.get(row.source()),row.sourceActor(),row.sourceBroker())
                        &&visibleHops(inquiryHops.get(row.relation()),row.inquiryActor(),row.inquiryBroker()));
            }
            @Override public boolean inherited(Original row,CustomerHrCompletedLineage.Party first,CustomerHrCompletedLineage.Party now){
                return caseFence!=null&&CustomerHrCompletedLineage.matches(profileHops.get(row.source()),first,now)
                        &&CustomerHrCompletedLineage.matches(inquiryHops.get(row.relation()),first,now);
            }
        };
        // 全页精确回到调用方原顺序，原档和首咨的空值/冲突判定统一使用正式原关系校验。
        return relations.stream().map(id->{var row=byRelation.get(id);if(row==null)throw denied();
            return validateOriginal(row,company,companies.get(row.source()),proofs);}).toList();
    }
    private static boolean visibleHops(List<CustomerHrCompletedLineage.Hop> hops,Long actor,Long broker){
        if(hops==null)return false;
        if(hops.isEmpty())return true;
        var last=hops.get(hops.size()-1).after();
        return actor!=null&&broker!=null&&last.user()==actor&&last.broker()==broker;
    }
    private static String marks(List<Long> ids){return String.join(",",java.util.Collections.nCopies(ids.size(),"?"));}

    private Source source(long id){
        if(id<=0)throw invalid();
        var values=jdbc.query("""
                SELECT p.owner_user_id,p.broker_id FROM customer_profile p JOIN customer_profile_role r ON r.profile_id=p.id
                AND r.role_code='CUSTOMER' AND r.owner_user_id=p.owner_user_id AND r.broker_id=p.broker_id AND r.role_version>=1
                WHERE p.id=? AND p.deleted=0 AND p.profile_type='CUSTOMER' AND p.owner_user_id>0 AND p.broker_id>0
                AND (SELECT COUNT(*) FROM customer_profile_role rr WHERE rr.profile_id=p.id)=1
                """,(r,j)->new long[]{r.getLong(1),r.getLong(2)},id);
        if(values.size()!=1)throw denied();
        var row=values.get(0);
        if(caseFence!=null&&!caseFence.visibleProfile(id,row[0],row[1]))throw denied();
        return new Source(row[0],row[1],sourceCompany(id));
    }
    private long sourceCompany(long id){return sourceCompany(jdbc,id);}
    private static long sourceCompany(JdbcTemplate jdbc,long id){
        var values=jdbc.queryForList("""
                SELECT company_id FROM customer_profile_creation_origin WHERE profile_id=?
                UNION SELECT company_id FROM customer_profile_original_store WHERE profile_id=?
                """,Long.class,id,id);
        if(values.size()!=1||values.get(0)<=0)throw denied();
        return values.get(0);
    }
    private static long company(){
        Long value=AuthzRequestScope.requireCurrent().context().companyId();
        if(value==null||value<=0)throw denied();return value;
    }
    private static void requireTransfer(){
        AuthzRequestScope.requireOperation(CustomerBuyerProjectTransferTarget.TRANSFER);
        AuthzRequestScope.requireOperation(CustomerBuyerProjectTransferTarget.READ_ALL);
    }
    private static String binding(Original o,long actor,long broker,long version,long initialSourceVersion){
        // 原始未转交关系从现行责任读取；绑定同时防止已有HR变更而仍处于初始独立版本1的旧申请。
        return hash("buyer-project-relation:v1|"+o.relation()+"|"+o.person()+"|"+o.project()+"|"+o.company()+"|"+o.store()+"|"+
                actor+"|"+broker+"|"+version+"|"+initialSourceVersion);
    }
    private static String commandHash(long relation,Command cmd){
        return hash("buyer-project-transfer:v1|"+relation+"|"+cmd.requestId()+"|"+cmd.expectedRelationVersion()+"|"+cmd.bindingRef()+"|"+cmd.targetUserId());
    }
    private static String hash(String value){return AuthzCanonicalHash.bodyHash(value.getBytes(StandardCharsets.UTF_8));}
    private static String n(long value){return Long.toString(value);}
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
