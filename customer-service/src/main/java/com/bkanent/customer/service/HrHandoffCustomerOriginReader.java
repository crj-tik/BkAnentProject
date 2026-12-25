package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.time.Instant;
import java.util.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** 同一 Customer 物理快照的原档和未结问询；局部观察，不可用作签收或业务写入。 */
public final class HrHandoffCustomerOriginReader implements HrHandoffCustomerOriginRpc {
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final TransactionTemplate cut;
    private final String marketingId,customerId;
    private final PublicKey marketing;
    private final PrivateKey customer;
    private final long company;
    private final boolean mysql;
    private final CustomerInquiryCommandReceiptStore receipts;
    private CustomerHrCaseBusinessFence completed;

    public HrHandoffCustomerOriginReader(JdbcTemplate jdbc,Clock clock,long company,String marketingId,PublicKey marketing,
            String customerId,PrivateKey customer) {
        this(jdbc,clock,company,marketingId,marketing,customerId,customer,
                new CustomerInquiryCommandReceiptStore(jdbc,new com.fasterxml.jackson.databind.ObjectMapper()));
    }
    public HrHandoffCustomerOriginReader(JdbcTemplate jdbc,Clock clock,long company,String marketingId,PublicKey marketing,
            String customerId,PrivateKey customer,CustomerInquiryCommandReceiptStore receipts) {
        if (company<1) throw new IllegalArgumentException("须配置单一公司");
        this.jdbc=jdbc; this.clock=clock; this.company=company; this.marketing=marketing; this.marketingId=marketingId;
        this.customer=customer; this.customerId=customerId; this.receipts=Objects.requireNonNull(receipts);
        var manager=new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource()));
        var dialect=jdbc.execute((ConnectionCallback<String>) c->c.getMetaData().getDatabaseProductName());
        mysql="MySQL".equals(dialect);
        if (!mysql && !"H2".equals(dialect)) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        cut=new TransactionTemplate(manager);
        cut.setReadOnly(true); cut.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        cut.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE); cut.setTimeout(3);
    }

    HrHandoffCustomerOriginReader completedResponsibility(CustomerHrCaseBusinessFence fence) {
        completed=fence;
        return this;
    }
    private CustomerHrCompletedLineage.Reader completedSources() {
        if(completed==null)return CustomerHrCompletedLineage.PRISTINE;
        java.util.Map<String,Boolean> verified=new java.util.HashMap<>();
        return (kind,id)->completed.completedResponsibility(kind,id,verified);
    }

    @Override public ChallengeResult read(Challenge request) {
        if(request==null) throw denied(); requireCompany(request.source());
        request.verify(marketingId,marketing,clock.instant());
        var found=inCut(()->fromSource(request.source(),false));
        var now=clock.instant(); request.verify(marketingId,marketing,now);
        return ChallengeResult.issue(request,found.store()==null?OriginStatus.UNKNOWN:OriginStatus.OBSERVED_SINGLE_ORIGIN,
                found.store(),found.matches(),now,customerId,customer);
    }
    @Override public VersionResult readVersions(VersionChallenge request) {
        if(request==null) throw denied(); requireCompany(request.source());
        request.verify(marketingId,marketing,clock.instant());
        var found=inCut(()->fromSource(request.source(),true));
        var now=clock.instant(); request.verify(marketingId,marketing,now);
        return VersionResult.issue(request,found.store()==null?VersionStatus.UNKNOWN:VersionStatus.OBSERVED_VERSION_SET,
                found.store(),found.items(),now,customerId,customer);
    }
    @Override public AssetResult readAssetVersions(AssetChallenge challenge) {
        if(challenge==null) throw denied(); requireCompany(challenge.source());
        challenge.verify(marketingId,marketing,clock.instant());
        var scope=challenge.source();
        var combined=inCut(()->completed==null?collectAssets(scope):nativeAssets(scope,null,false).assets());
        var now=clock.instant(); challenge.verify(marketingId,marketing,now);
        return AssetResult.issue(challenge,combined.store()==null?AssetStatus.UNKNOWN:AssetStatus.OBSERVED_PROFILE_AND_OPEN_INQUIRY,
                combined.store(),combined.profiles(),combined.inquiries(),now,customerId,customer);
    }
    private void requireCompany(CaseSource scope) { if(scope==null || scope.company()!=company) throw denied(); }

    private Assets collectAssets(CaseSource scope) { return collectAssets(scope,false,null,null); }
    private Assets collectAssets(CaseSource scope,boolean writing,Long store,CustomerHrLifecycleCut.LiveItems live) {
        if(live!=null&&live.profiles().isEmpty())return Assets.unknown();
        var profiles=fromSource(scope,true,store,live==null?null:live.profiles());
        if (profiles.store()==null) return Assets.unknown();
        var exact=caseHash(scope);
        // 查询并承诺两类原件在同一数据库事务，不拼接另一次快照。
        var inquiries=live!=null?CustomerHandoffInquiryCase.readUsingProvenLifecycle(jdbc,scope.company(),scope.outgoing(),profiles.store(),exact,receipts,writing,mysql,live.inquiries())
                :CustomerHandoffInquiryCase.readHrOpenAssets(jdbc,scope.company(),scope.outgoing(),profiles.store(),exact,receipts,mysql);
        if(inquiries==null) return Assets.unknown();
        var items=inquiries.stream().map(row->{
            var alias=inquiryAlias(exact,row.id());
            return new ItemVersion(alias,commit("bkanent:customer:hr-inquiry-version:v1",
                    (alias+"\n"+row.version()).getBytes(StandardCharsets.US_ASCII)));
        }).sorted(Comparator.comparing(ItemVersion::opaqueRef)).toList();
        return new Assets(profiles.store(),profiles.items(),items);
    }
    /** 本域真签源仅从隔离内部权威端采用；旧 readAssetVersions 不调用。 */
    SourceSeal issueNativeScope(Target target,UUID nonce) {
        if (target==null || nonce==null) throw denied();requireCompany(target.source());
        return inCut(()->nativeScope(target,nonce,false).sealed());
    }
    CustomerHrResponsibilityCas.LocalAuthority nativeOwnerCasAuthority() {
        return (target,archivedSource)->{
            if (target==null || !digest(archivedSource) || !TransactionSynchronizationManager.isActualTransactionActive()
                    || TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                    || !Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE).equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                    || !TransactionSynchronizationManager.hasResource(jdbc.getDataSource())) throw denied();
            requireCompany(target.source());
            var nativeScope=nativeScope(target,UUID.randomUUID(),true);
            if (!nativeScope.sealed().stableDigest().equals(archivedSource)) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            return new CustomerHrResponsibilityCas.LocalCut(archivedSource,nativeScope.rows());
        };
    }
    private record NativeScope(SourceSeal sealed,List<CustomerHrResponsibilityCas.LocalItem> rows) { }
    private record NativeAssets(CustomerHrLifecycleCut.Observation lifecycle,Assets assets) { }
    private NativeAssets nativeAssets(CaseSource source,Long shop,boolean writing) {
        return nativeAssets(source,shop,writing,null);
    }
    private NativeAssets nativeAssets(CaseSource source,Long shop,boolean writing,Long provenProjectStore) {
        var captured=new java.util.concurrent.atomic.AtomicReference<>(Assets.unknown());
        var lifecycle=new CustomerHrLifecycleCut(jdbc).readCurrent(source,caseHash(source),live->{
            var assets=collectAssets(source,writing,shop,live);
            captured.set(assets);
            return assets.store()==null?null:HrHandoffCompletionEvidence.digest(String.join("\n",
                    java.util.stream.Stream.concat(assets.profiles().stream(),assets.inquiries().stream())
                         .map(v->v.opaqueRef()+":"+v.commitment()).toList()));
        },shop,completedSources(),provenProjectStore);
        // 只返回全量物理核验成功的原店锚；旧案不可见或无法拼接时继续待核。
        var assets=lifecycle.exactCurrentCustomerScope()?captured.get():Assets.unknown();
        return new NativeAssets(lifecycle,assets);
    }
    private NativeScope nativeScope(Target target,UUID nonce,boolean writing) {
        var exact=target.source();
        // 当前负责人是枚举依据，既包含本人首咨，也包含此前独立转入；原历史不随本次修改。
        var projects=projectItems(exact,target.originalStore(),writing);
        var nativeAssets=nativeAssets(exact,target.originalStore(),writing,projects.isEmpty()?null:target.originalStore());
        var lifecycle=nativeAssets.lifecycle();var assets=nativeAssets.assets();
        if (!lifecycle.exactCurrentCustomerScope() || !Long.valueOf(target.originalStore()).equals(lifecycle.originalStore())) throw unavailable();
        int active=lifecycle.ongoingProfiles()+lifecycle.ongoingInquiries();
        if (active==0) {
            if ((lifecycle.provenClosed()<1&&projects.isEmpty()) || assets.store()!=null) throw unavailable();
        } else if (!Long.valueOf(target.originalStore()).equals(assets.store()) || assets.profiles().size()!=lifecycle.ongoingProfiles()
                || assets.inquiries().size()!=lifecycle.ongoingInquiries()) throw unavailable();
        var profiles=active==0?List.<ItemVersion>of():assets.profiles();
        var inquiries=active==0?List.<ItemVersion>of():assets.inquiries();
        String continuity=lifecycle.scopeDigest();
        var cuts=List.of(family(Family.CUSTOMER_PROFILES,continuity,profiles),family(Family.CUSTOMER_OPEN_INQUIRIES,continuity,inquiries),
                family(Family.CUSTOMER_SCOPE_CONTINUITY,continuity,projects.stream().map(ProjectItem::version).toList()));
        var rows=new ArrayList<CustomerHrResponsibilityCas.LocalItem>();
        if(writing){
            if(active>0)rows.addAll(lockedRows(exact,target.originalStore(),profiles,inquiries));
            for(var project:projects)rows.add(project.local());
        }
        long at=clock.instant().getEpochSecond();
        var unsigned=new SourceSeal(Domain.CUSTOMER,HrHandoffCompletionEvidence.caseKey(exact,target.originalStore()),nonce,cuts,at,at+8,customerId,null);
        return new NativeScope(new SourceSeal(unsigned.domain(),unsigned.caseKey(),nonce,cuts,at,at+8,customerId,
                ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign("bkanent:hr-handoff:completion:v1:source:customer",AuthzContract.ALGORITHM,unsigned.bytes(),customer))),rows);
    }
    private record ProjectItem(ItemVersion version,CustomerHrResponsibilityCas.LocalItem local){}
    private List<ProjectItem> projectItems(CaseSource exact,long store,boolean writing){
        var ids=jdbc.queryForList("""
                SELECT f.first_inquiry_id FROM customer_buyer_project_relationship f
                JOIN customer_listing_inquiry q ON q.id=f.first_inquiry_id
                LEFT JOIN customer_buyer_project_current x ON x.first_inquiry_id=f.first_inquiry_id
                WHERE f.first_company=? AND f.first_store=? AND
                  ((x.first_inquiry_id IS NULL AND q.owner_user_id=?) OR x.current_actor=?)
                ORDER BY f.first_inquiry_id LIMIT 65
                """,Long.class,exact.company(),store,exact.outgoing(),exact.outgoing());
        if(ids.size()>64)throw unavailable();
        var result=new ArrayList<ProjectItem>();
        for(long relation:ids){
            var c=CustomerBuyerProjectRelationService.resolveForCompany(jdbc,completed,relation,writing,exact.company());
            var o=c.original();
            if(c.actor()!=exact.outgoing()||o.store()!=store)throw unavailable();
            var alias=commit("bkanent:customer:hr-project-alias:v1",(caseHash(exact)+"\n"+relation).getBytes(StandardCharsets.US_ASCII));
            var stamp=commit("bkanent:customer:hr-project-version:v1",(alias+"\n"+c.binding()+"\n"+o.firstActor()+"\n"+o.firstBroker()
                    +"\n"+o.source()+"\n"+o.listing()).getBytes(StandardCharsets.US_ASCII));
            result.add(new ProjectItem(new ItemVersion(alias,stamp),new CustomerHrResponsibilityCas.LocalItem(
                    CustomerHrResponsibilityCas.Kind.PROJECT,relation,o.source(),c.broker(),c.version(),stamp)));
        }
        return result.stream().sorted(Comparator.comparing(p->p.version().opaqueRef())).toList();
    }
    private static FamilyCut family(Family scope,String continuity,List<ItemVersion> items) {
        return new FamilyCut(scope,HrHandoffCompletionEvidence.digest(continuity+"\n"+scope.name()),items.stream()
                .map(row->new Item(row.opaqueRef(),row.commitment())).toList());
    }
    private List<CustomerHrResponsibilityCas.LocalItem> lockedRows(CaseSource exact,long store,List<ItemVersion> profiles,List<ItemVersion> inquiries) {
        var p=commitments(profiles);var q=commitments(inquiries);var rows=new ArrayList<CustomerHrResponsibilityCas.LocalItem>();
        var main=new HashMap<Long,CustomerHrResponsibilityCas.LocalItem>();
        // 收口按旧 actor 先锁档案、再咨询，保持和真实更新/关闭一致。句柄只在本库内用，不能用字段值冒充授权。
        var sources=jdbc.query("""
                SELECT id,broker_id,identity_revision FROM customer_profile
                WHERE owner_user_id=? AND deleted=0 AND EXISTS(SELECT 1 FROM customer_profile_original_store o
                  WHERE o.profile_id=customer_profile.id AND o.store_org_id=? AND o.company_id=?)
                ORDER BY id LIMIT 65 FOR UPDATE
                """,(r,n)->new Owned(r.getLong(1),r.getLong(2),r.getLong(3)),exact.outgoing(),store,exact.company());
        for(var from:sources) {
            var alias=commit("bkanent:customer:hr-profile-alias:v1",profileIdentity(exact,from.id())); var stamp=p.remove(alias);
            if(stamp==null || from.id()<1 || from.broker()<1 || from.binding()<0) throw unavailable();
            var v=new CustomerHrResponsibilityCas.LocalItem(CustomerHrResponsibilityCas.Kind.PROFILE,from.id(),from.id(),from.broker(),from.binding(),stamp);
            if(main.put(from.id(),v)!=null) throw unavailable(); rows.add(v);
        }
        if (!p.isEmpty()) throw unavailable();
        var found=jdbc.query("""
                SELECT id,broker_id,customer_id,status FROM customer_listing_inquiry
                WHERE owner_user_id=? AND deleted=0 AND EXISTS(SELECT 1 FROM customer_profile_original_store o
                  WHERE o.profile_id=customer_listing_inquiry.customer_id AND o.store_org_id=? AND o.company_id=?)
                ORDER BY id LIMIT 129 FOR UPDATE
                """,(r,n)->new Inquired(r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4)),exact.outgoing(),store,exact.company());
        if(found.size()>128) throw unavailable();
        for(var from:found) {
            if("CLOSED".equals(from.status())) continue; // 已由生命周期逐条核 2450，不靠这个字段判已结。
            var stamp=q.remove(inquiryAlias(caseHash(exact),from.id()));var prior=main.get(from.profile());
            if(stamp==null || prior==null || prior.oldBroker()!=from.broker() || !("OPEN".equals(from.status()) || "FOLLOWING".equals(from.status()))) throw unavailable();
            rows.add(new CustomerHrResponsibilityCas.LocalItem(CustomerHrResponsibilityCas.Kind.INQUIRY,from.id(),from.profile(),from.broker(),prior.profileIdentityRevision(),stamp));
        }
        if(!q.isEmpty()) throw unavailable();
        return List.copyOf(rows);
    }
    private static Map<String,String> commitments(List<ItemVersion> versions) {
        var m=new HashMap<String,String>();for(var v:versions) if(m.put(v.opaqueRef(),v.commitment())!=null) throw unavailable();return m;
    }
    private static AuthzException unavailable(){ return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
    private record Owned(long id,long broker,long binding) { }
    private record Inquired(long id,long broker,long profile,String status) { }

    private static String caseHash(CaseSource scope) {
        return AuthzCanonicalHash.bodyHash(String.join("\n",scope.caseRef().toString(),Long.toString(scope.company()),
                Long.toString(scope.outgoing()),Long.toString(scope.receiver()),scope.registeredDigest()).getBytes(StandardCharsets.US_ASCII));
    }
    private String inquiryAlias(String caseHash,long inquiry) {
        return commit("bkanent:customer:hr-inquiry-alias:v1",(caseHash+"\n"+inquiry).getBytes(StandardCharsets.US_ASCII));
    }
    private static byte[] profileIdentity(CaseSource scope,long profile) {
        try {
            var identity=new ByteArrayOutputStream(); var prefix=new DataOutputStream(identity);
            prefix.writeLong(scope.caseRef().getMostSignificantBits()); prefix.writeLong(scope.caseRef().getLeastSignificantBits());
            prefix.writeLong(scope.company()); prefix.writeLong(scope.outgoing()); prefix.writeLong(scope.receiver());
            field(prefix,scope.registeredDigest()); prefix.writeLong(profile);
            return identity.toByteArray();
        } catch (IOException failure) { throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
    }

    private <T> T inCut(Supplier<T> action) {
        try { return Objects.requireNonNull(cut.execute(tx->{
            if (mysql && !Boolean.TRUE.equals(jdbc.queryForObject("SELECT @@session.transaction_read_only",Boolean.class)))
                throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            return action.get();
        })); }
        catch (DataAccessException | TransactionException unavailable) {
            Throwable detail=unavailable;
            while (detail!=null && !(detail instanceof SQLException)) detail=detail.getCause();
            if (detail instanceof SQLException sql)
                org.slf4j.LoggerFactory.getLogger(HrHandoffCustomerOriginReader.class).warn(
                        "隔离客户来源读取失败：类别={}，SQLState={}，错误码={}",unavailable.getClass().getSimpleName(),sql.getSQLState(),sql.getErrorCode());
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    private Candidate fromSource(CaseSource scope,boolean versions) {return fromSource(scope,versions,null,null);}
    private Candidate fromSource(CaseSource scope,boolean versions,Long oldStore,Set<Long> exactCurrent) {
        if(exactCurrent!=null&&exactCurrent.isEmpty())return new Candidate(null,0,List.of());
        var args=new ArrayList<Object>();args.add(scope.outgoing());args.add(scope.outgoing());
        if(oldStore!=null)args.add(oldStore);
        String only=exactCurrent==null?"":" AND p.id IN ("+String.join(",",Collections.nCopies(exactCurrent.size(),"?"))+") ";
        if(exactCurrent!=null)args.addAll(exactCurrent);
        var extra=versions?"""
                ,p.name,p.mobile,p.wechat_no,p.gender,p.intention,p.preferred_area,
                 p.preferred_layout,p.budget_min,p.budget_max,p.preferred_area_min,p.preferred_area_max,p.source_channel,
                 p.remark,p.created_at,p.updated_at
                """:"";
        var rows=jdbc.query("""
                SELECT p.profile_type,p.broker_id,p.identity_revision,o.profile_type,o.company_id,o.store_org_id,
                    o.initial_owner_user_id,o.initial_broker_id,o.initial_identity_revision,o.created_ms,
                    o.ingress_binding_sha256,o.signed_scope_sha256,p.id,p.owner_user_id,p.deleted
                """+extra+"""
                FROM customer_profile p LEFT JOIN customer_profile_original_store o ON o.profile_id=p.id
                WHERE (p.owner_user_id=? OR o.initial_owner_user_id=? OR p.owner_user_id IS NULL OR p.owner_user_id<=0)
                  AND (p.deleted IS NULL OR p.deleted<>1)
                """+(oldStore==null?"":" AND (o.store_org_id IS NULL OR o.store_org_id=?) ")+only+" ORDER BY p.id LIMIT 65",(r,n)->{
            String type=r.getString(1); long store=r.getLong(6),broker=r.getLong(2);
            var revision=r.getObject(3,Long.class); var original=r.getObject(9,Long.class);
            // 现与历史关系只用于枚举，原始签名才能定位原店；不滤掉旧未知和现经办漂移。
            boolean valid=Objects.equals(type,r.getString(4)) && ("CUSTOMER".equals(type) || "OWNER".equals(type))
                    && broker>0 && r.getLong(5)==scope.company() && store>0 && r.getLong(7)>0
                    && (exactCurrent==null?r.getLong(7)==scope.outgoing()&&r.getLong(8)==broker
                                           :exactCurrent.contains(r.getLong(13))&&r.getLong(8)>0)
                    && original!=null && original>=0 && revision!=null && revision>=original && r.getLong(10)>0
                    && digest(r.getString(11)) && digest(r.getString(12)) && r.getLong(13)>0
                    && r.getLong(14)==scope.outgoing() && Integer.valueOf(0).equals(r.getObject(15,Integer.class));
            return !valid?new Row(0,null):new Row(store,versions?item(scope,r):null);
        },args.toArray());
        if (rows.isEmpty() || rows.size()>64 || exactCurrent!=null&&rows.size()!=exactCurrent.size() || rows.get(0).store()==0 || rows.stream().anyMatch(row->row.store()!=rows.get(0).store()))
            return new Candidate(null,0,List.of());
        var items=versions?rows.stream().map(Row::version).sorted(Comparator.comparing(ItemVersion::opaqueRef)).toList():List.<ItemVersion>of();
        return new Candidate(rows.get(0).store(),rows.size(),items);
    }
    private ItemVersion item(CaseSource scope,ResultSet r) throws SQLException {
        try {
            byte[] identity=profileIdentity(scope,r.getLong(13));
            var fields=new ByteArrayOutputStream(); var out=new DataOutputStream(fields); out.write(identity);
            // 当前版本绑定内容但从不外传正文、原件 ID 或号码；仅用旧 identityRevision 不够。
            for(int col=1;col<=30;col++) field(out,r.getString(col));
            return new ItemVersion(commit("bkanent:customer:hr-profile-alias:v1",identity),
                    commit("bkanent:customer:hr-profile-version:v1",fields.toByteArray()));
        } catch (IOException failed) { throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
    }
    private String commit(String purpose,byte[] bytes) {
        return AuthzCanonicalHash.bodyHash(ServiceIdentityCrypto.sign(purpose,AuthzContract.ALGORITHM,bytes,customer));
    }
    private static void field(DataOutputStream out,String value) throws IOException {
        if (value==null) { out.writeInt(-1); return; }
        byte[] bytes=value.getBytes(StandardCharsets.UTF_8); out.writeInt(bytes.length); out.write(bytes);
    }
    private static boolean digest(String value) { return value!=null && value.matches("[0-9a-f]{64}"); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private record Assets(Long store,List<ItemVersion> profiles,List<ItemVersion> inquiries) {
        static Assets unknown() { return new Assets(null,List.of(),List.of()); }
    }
    private record Row(long store,ItemVersion version) { }
    private record Candidate(Long store,int matches,List<ItemVersion> items) { }
}
