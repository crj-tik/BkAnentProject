package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.purposeToken;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

/** 只有本域真业务/API 验证，另三域的审批前提为合成，不宣称四域已生效。 */
public final class MarketingHrDirectSourceEffectFixture {
    private final Clock clock=Clock.fixed(Instant.now(),ZoneOffset.UTC);
    private final KeyPair market,auth;
    private final Pin authPin,marketingPin;
    private final MarketingHrCaseLedger ledger;
    private final MarketingHrDirectSourceEffect effect;
    private final UUID image;
    private final Target target;
    private final MarketingHrCaseLedger.ActorAction review;
    private final UserSeal reviewed;
    private final long broker;
    private final String scope;
    private final boolean privateOnly;
    private final MarketingHrCaseWorkflow.DomainPort nativePort;
    private final Pin nativePin;
    private final String fullManifest;
    private UserSeal accepted;
    private final EnumMap<Domain,String> nativeParents=new EnumMap<>(Domain.class);
    private String applicationAuthorization;
    private String prepared;
    private UserSeal activation;

    public MarketingHrDirectSourceEffectFixture(JdbcTemplate jdbc,UUID image,long outgoing,long receiver,long broker) throws Exception {
        this(jdbc,image,outgoing,receiver,broker,false);
    }
    public MarketingHrDirectSourceEffectFixture(JdbcTemplate jdbc,UUID image,long outgoing,long receiver,long broker,boolean privateOnly) throws Exception {
        this(jdbc,image,outgoing,receiver,broker,privateOnly,false);
    }
    public MarketingHrDirectSourceEffectFixture(JdbcTemplate jdbc,UUID image,long outgoing,long receiver,long broker,boolean privateOnly,
            boolean nativeGuard) throws Exception {
        this(jdbc,image,outgoing,receiver,broker,privateOnly,nativeGuard,null);
    }
    public MarketingHrDirectSourceEffectFixture(JdbcTemplate jdbc,UUID image,long outgoing,long receiver,long broker,boolean privateOnly,
            boolean nativeGuard,MarketingHrDirectSourceEffectFixture predecessor) throws Exception {
        this.image=image;this.broker=broker;this.privateOnly=privateOnly;
        var keys=KeyPairGenerator.getInstance("Ed25519");market=predecessor==null?keys.generateKeyPair():predecessor.market;
        auth=predecessor==null?keys.generateKeyPair():predecessor.auth;
        authPin=new Pin("fixture-auth",auth.getPublic());marketingPin=new Pin("fixture-market",market.getPublic());
        ledger=new MarketingHrCaseLedger(jdbc,11);
        effect=new MarketingHrDirectSourceEffect(jdbc,11,marketingPin,authPin,clock);
        if(predecessor!=null)effect.bindSuccessor(new MarketingHrSuccessorResponsibility(jdbc));
        var root=MarketingHrNativeLibraryFixture.caseFixture(jdbc,outgoing,receiver);
        var item=privateOnly?effect.inspectPrivate(root,image).item():effect.inspect(root,image).item();
        var src=new EnumMap<Domain,String>(Domain.class);
        var local=keys.generateKeyPair();
        nativePin=new Pin("fixture-source-marketing",local.getPublic());
        var realScope=nativeGuard?new MarketingHrPrivateOnlyScope(jdbc,11,new MarketingHrNativeLibraryCoverage(jdbc,11),effect):null;
        nativePort=realScope==null?null:MarketingHrPrivateOnlyDomainBinding.port(realScope,effect,nativePin,marketingPin,authPin,local.getPrivate(),clock);
        final List<FamilyCut> cuts;
        if(nativePort!=null){
            var nonce=UUID.randomUUID();var real=nativePort.read(root.source(),111,nonce);
            real.verify(Domain.MARKETING,HrHandoffCompletionEvidence.caseKey(root.source(),111),nonce,nativePin,clock.instant());
            assertEquals(List.of(item),real.cuts().get(0).items());
            assertEquals(7,real.cuts().size());assertTrue(real.cuts().subList(1,7).stream().allMatch(c->c.items().isEmpty()));
            var actualSnapshot=new com.bkanent.common.authz.HrHandoffReadSnapshot(jdbc.getDataSource(),4);
            var captured=realScope.captureSnapshot(root,actualSnapshot,()->{});
            assertEquals(real.cuts(),captured.families());
            assertEquals(real.stableDigest(),captured.digest());
            assertEquals(List.of(image),captured.images());
            System.out.println("HR_MARKETING_SNAPSHOT_EXACT_PRIVATE_IMAGE_SEVEN_FAMILY_SOURCE_OK");
            // 这段仍只在原已配置实际MySQL隔离守卫中执行；H2不假冒真实盘点。
            for(var sql:java.nio.file.Files.readString(java.nio.file.Path.of("../sql/migrations/20261225_hr_local_source_index.sql")).split(";\\s*\\n"))
                if(!sql.isBlank())jdbc.execute(sql);
            var holder=com.bkanent.common.authz.ControlledHrDomainSourceFixture.create(root,Domain.MARKETING,marketingPin,market.getPrivate(),
                    nativePin,local.getPrivate(),authPin,auth.getPrivate(),clock,real.cuts());
            var index=new HrHandoffLocalSourceIndex(jdbc,Domain.MARKETING,nativePin,clock);
            var publication=new HrHandoffLocalSourcePublication(Domain.MARKETING,index,nativePin,local.getPrivate(),clock);
            var actual=new MarketingHrBackgroundSource(realScope,actualSnapshot,publication);
            var published=actual.captureAndPublish(holder.observation());
            assertEquals(real.stableDigest(),published.root());assertEquals(7,published.pages());assertEquals(7,holder.pages().size());
            var stored=index.page(root,published.capture(),published.root(),Family.MARKETING_MATERIALS,0,()->{});
            assertEquals(List.of(image.toString()),stored.members().get(0).locators());
            assertEquals(1,stored.total());
            System.out.println("HR_MARKETING_BACKGROUND_TWO_ACTUAL_PRIVATE_SOURCES_SEVEN_EXPLICIT_PAGES_ORIGINAL_IMAGE_OK");

            assertThrows(AuthzException.class,()->nativePort.read(root.source(),222,nonce));
            cuts=real.cuts();
        } else cuts=Arrays.stream(Family.values()).filter(f->f.domain()==Domain.MARKETING).map(f->new FamilyCut(f,digest("fixture-only:"+f.name()),
                    f==Family.MARKETING_MATERIALS?List.of(item):List.of())).toList();
        if(privateOnly&&nativePort==null){
            // 既有H2私图真实原件的映射检查；其余空族仍是明示受控前提，不宣称真实七族盘点。
            var localCut=new MarketingHrPrivateOnlyScope.Cut(List.of(image),List.of(),List.of(),List.of(),
                    MarketingHrSiteLoss.Cut.NONE,MarketingHrPublicationV2FollowUp.Cut.NONE,cuts,
                    HrHandoffCompletionEvidence.sourceDigest(Domain.MARKETING,HrHandoffCompletionEvidence.caseKey(root.source(),111),cuts),false,false);
            var mapped=MarketingHrBackgroundSource.local(root,localCut);
            assertEquals(1,mapped.members().size());assertEquals(item,mapped.members().get(0).item());
            assertEquals(List.of(image.toString()),mapped.members().get(0).locators());
            var tx=new org.springframework.transaction.support.TransactionTemplate(
                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()));
            tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
            var checked=tx.execute(status->effect.requirePrivatePage(root,image));
            assertNotNull(checked);assertEquals(item,checked.item());
            assertThrows(AuthzException.class,()->tx.execute(status->effect.requirePrivatePage(root,UUID.randomUUID())));
        }
        this.scope=privateOnly?HrHandoffCompletionEvidence.sourceDigest(Domain.MARKETING,
                HrHandoffCompletionEvidence.caseKey(root.source(),111),cuts):digest("synthetic-marketing-domain-cut");
        for(var d:Domain.values())src.put(d,d==Domain.MARKETING?scope:digest("fixture-no-live-source:"+d));
        // 真实素材与执行端进本域验收；另三域和非素材空族只是明示的测试对手，不是全域权威。
        String manifest="HR_CASE_SET_V1:"+HrHandoffCompletionEvidence.caseKey(root.source(),111)+"\nMARKETING:"+scope;
        if(privateOnly){
            for(var cut:cuts){
                manifest+="\n"+cut.family().name()+":"+cut.coverageRevision()+":"+cut.items().size();
                if(!cut.items().isEmpty())manifest+="\n"+item.opaqueRef()+":"+item.versionDigest();
            }
            manifest+="\nAGENT:"+src.get(Domain.AGENT);
        } else manifest+="\nMARKETING_MATERIAL_RIGHTS:"+digest("fixture-rights-lane")+":1\n"+item.opaqueRef()+":"+item.versionDigest();
        target=ledger.archive(root.source(),111,new MarketingHrCaseLedger.Cut(manifest,src)).target();
        fullManifest=manifest;
        if(nativePort!=null){
            var real=nativePort.read(root.source(),111,UUID.randomUUID());
            nativePort.verifyRecipient(target,real).verify(target,real,nativePin,clock.instant());
        }
        accepted=save(Action.RECIPIENT_ACCEPT,UUID.randomUUID(),receiver,target.manifestDigest());
        reviewed=save(Action.INDEPENDENT_REVIEW,UUID.randomUUID(),103,action(accepted));
        review=ledger.action(target,Action.INDEPENDENT_REVIEW);
        assertThrows(AuthzException.class,()->execute(order(Effect.EFFECTIVE,scope,review.digest()),reviewed,image,"4".repeat(64)));
        assertThrows(AuthzException.class,()->execute(order(Effect.PREPARED_NO_EFFECT,"2".repeat(64),review.digest()),reviewed,image,null));
        assertThrows(AuthzException.class,()->execute(order(Effect.PREPARED_NO_EFFECT,scope,review.digest()),reviewed,UUID.randomUUID(),null));
    }
    private String execute(MarketingHrCaseWorkflow.WorkOrder o,UserSeal u,UUID image,String p){
        if(nativePort==null)return privateOnly?effect.stepPrivate(o,u,image,p):effect.step(o,u,image,p);
        if(!this.image.equals(image))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        var receipt=nativePort.executeVerified(o,u,p,new MarketingHrCaseWorkflow.ExecutionEvidence(
                fullManifest,accepted,o.effect()==Effect.PREPARED_NO_EFFECT?u:reviewed,activation,nativeParents));
        receipt.verify(Domain.MARKETING,o.effect(),target,o.approvedDecision(),o.sourceDigest(),o.nonce(),nativePin,clock.instant());
        return receipt.receiptId();
    }
    public static void installNative(JdbcTemplate installer) {
        MarketingHrPrivateOnlyScope.isolatedDdl().forEach(installer::execute);
        try{
            String ddl=java.nio.file.Files.readString(java.nio.file.Path.of("../scripts/verification/fixtures/marketing-hr-bundle-claim.sql"));
            for(String sql:ddl.split(";\\s*\\n"))if(!sql.isBlank())installer.execute(sql);
        } catch(java.io.IOException missing){throw new IllegalStateException("隔离成员库未安装",missing);}
        installer.execute("GRANT EXECUTE ON PROCEDURE bk_marketing.marketing_hr_private_scope_guard_read TO 'bk_sale_app'@'127.0.0.1'");
    }
    public void requireActualNativeTriggerIntegrity(JdbcTemplate installer,JdbcTemplate app) {
        final String procedure="CALL bk_marketing.marketing_hr_private_scope_guard_read()";
        org.springframework.jdbc.core.RowMapper<java.util.List<String>> guard=(rs,n)->java.util.List.of(
                rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4));
        var root=installer.query(procedure,guard);
        assertEquals(65,root.size());
        assertEquals(new java.util.HashSet<>(root),new java.util.HashSet<>(app.query(procedure,guard)));
        assertEquals(0,app.queryForObject("""
                SELECT COUNT(*) FROM information_schema.TRIGGERS
                 WHERE TRIGGER_SCHEMA='bk_marketing' AND LEFT(TRIGGER_NAME,8)='hr_mpso_'
                """,Integer.class));
        // 安装者只在本轮无用户的试验库改变一个固定守卫；普通 app 不拥有 DDL。
        String original=MarketingHrPrivateOnlyScope.isolatedDdl().stream()
            .filter(ddl->ddl.startsWith("CREATE TRIGGER hr_mpso_i0 ")).findFirst().orElseThrow();
        installer.execute("DROP TRIGGER bk_marketing.hr_mpso_i0");
        try {
            assertEquals(64,app.query(procedure,guard).size());
            requireUnknownCurrentNativeCut();
            installer.execute("""
                CREATE TRIGGER bk_marketing.hr_mpso_i0 BEFORE INSERT ON bk_marketing.marketing_draft_image_batch
                 FOR EACH ROW SET NEW.owner_user_id=NEW.owner_user_id
                """);
            assertEquals(65,app.query(procedure,guard).size());
            requireUnknownCurrentNativeCut();
        } finally {
            installer.execute("DROP TRIGGER IF EXISTS bk_marketing.hr_mpso_i0");
            installer.execute(original);
        }
        assertEquals(new java.util.HashSet<>(root),new java.util.HashSet<>(app.query(procedure,guard)));
    }
    public void requireUnknownCurrentNativeCut() {
        assertNotNull(nativePort);
        var ex=assertThrows(AuthzException.class,()->nativePort.read(target.source(),target.originalStore(),UUID.randomUUID()));
        assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,ex.code());
    }
    public static void installFixturePrivateOwnerFence(JdbcTemplate jdbc){
        jdbc.execute(MarketingHrPrivateOnlyScope.isolatedDdl().get(0)
                .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB",""));
    }
    public String useExactPrivateV2FixtureReceipt(JdbcTemplate jdbc,String prepared,String local){
        var rows=jdbc.queryForList("SELECT source_version FROM marketing_hr_private_import_prepare WHERE image_uuid=? AND effect_receipt=?",
                String.class,image.toString(),local);
        if(rows.isEmpty())rows=jdbc.queryForList("""
            SELECT source_version FROM marketing_hr_successor_transition WHERE resource_kind='PRIVATE_PNG' AND resource_id=? AND member_effect=?
            """,String.class,image.toString(),local);
        assertEquals(1,rows.size());
        var member=new MarketingHrBundleReceipt.Member(MarketingHrBundleReceipt.Kind.PRIVATE_PNG,image.toString(),rows.get(0));
        var repo=new MarketingHrBundleReceipt(jdbc);
        var txn=new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()));
        txn.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
        return txn.execute(state->{
            // 物理 v2 回执用真实生产算法生成及核对；非 Marketing 三域仍是既有显式测试前提。
            var aggregate=repo.prepare(target,scope,review.digest(),List.of(new MarketingHrBundleReceipt.Entry(member,prepared,null)),null);
            return repo.apply(target,repo.lock(target,scope,review.digest(),aggregate),
                    List.of(new MarketingHrBundleReceipt.Entry(member,prepared,local)));
        });
    }

    public void markAllFixtureEffects(String actual){
        if(!privateOnly)throw new IllegalStateException();
        for(var d:Domain.values())ledger.recordVerifiedReceipt(target,d,Effect.EFFECTIVE,
                d==Domain.MARKETING?actual:fixtureReceipt(d,Effect.EFFECTIVE));
    }
    public boolean persistedVisible(UUID ref,long version,String binding,String receipt){
        return ledger.effectiveForDomainReceipt(ref,version,binding,Domain.MARKETING,receipt);
    }
    public void prepareDeniesChangedSnapshot(){
        assertThrows(AuthzException.class,()->execute(order(Effect.PREPARED_NO_EFFECT,scope,review.digest()),reviewed,image,null));
    }
    public String prepare(){
        var replayReview=signAttempt(Action.INDEPENDENT_REVIEW,review.request(),review.actor(),
                reviewed.previousStep(),digest("second-gateway-attempt"));
        assertNotEquals(reviewed.originalRequestDigest(),replayReview.originalRequestDigest());
        prepared=execute(order(Effect.PREPARED_NO_EFFECT,scope,review.digest()),replayReview,image,null);
        assertEquals(prepared,execute(order(Effect.PREPARED_NO_EFFECT,scope,review.digest()),reviewed,image,null));
        return prepared;
    }
    private String fixtureReceipt(Domain domain,Effect step){
        // 三域隔离对手仍按确切案版签出各自的占位收据；同案重放稳定，不同案不能碰全局唯一键。
        return digest("fixture-no-live-receipt:v1\n"+target.binding()+"\n"+domain.name()+"\n"+step.name());
    }
    public String apply(){
        var receipts=new EnumMap<Domain,String>(Domain.class);
        for(var d:Domain.values()){
            var r=d==Domain.MARKETING?prepared:fixtureReceipt(d,Effect.PREPARED_NO_EFFECT);
            receipts.put(d,r);
            nativeParents.put(d,r);
            ledger.recordVerifiedReceipt(target,d,Effect.PREPARED_NO_EFFECT,r);
        }
        String prior=digest(review.digest()+"\n"+String.join("\n",Arrays.stream(Domain.values()).map(receipts::get).toList()));
        UUID automatic=UUID.nameUUIDFromBytes(("activate:"+target.binding()+":"+review.request()).getBytes(StandardCharsets.US_ASCII));
        activation=save(Action.ACTIVATE,automatic,review.actor(),prior);
        applicationAuthorization=digest(action(activation)+"\n"+prepared);
        assertThrows(AuthzException.class,()->execute(order(Effect.EFFECTIVE,scope,applicationAuthorization),activation,image,"5".repeat(64)));
        return replay();
    }
    public String replay(){
        return execute(order(Effect.EFFECTIVE,scope,applicationAuthorization),activation,image,prepared);
    }
    public UUID caseRef(){return target.source().caseRef();}
    public String targetDigest(){return target.binding();}

    private UserSeal save(Action step,UUID request,long user,String prior){
        String body=digest(step==Action.RECIPIENT_ACCEPT?"fixture-recipient":step==Action.ACTIVATE?"second-gateway-attempt":"fixture-reviewer");
        var signed=signAttempt(step,request,user,prior,body);
        ledger.recordUser(target,step,user,request,action(signed),String.join("\n",body,Long.toString(signed.issued()),Long.toString(signed.expires()),
                prior,authPin.id(),signed.signature(),Long.toString(broker)));
        return signed;
    }
    private UserSeal signAttempt(Action step,UUID request,long user,String prior,String body){
        long now=clock.instant().getEpochSecond();
        var u=new UserSeal(step,target.binding(),request,user,broker,body,prior,now,now+10,authPin.id(),null);
        return new UserSeal(step,target.binding(),request,user,broker,u.originalRequestDigest(),prior,now,now+10,authPin.id(),
                sign("bkanent:hr-handoff:completion:v1:auth:"+purposeToken(step),u.bytes(),auth.getPrivate()));
    }
    private String action(UserSeal u){return digest(u.action().name()+"\n"+target.binding()+"\n"+u.actor()+"\n"+u.request()+"\n"+u.previousStep());}
    private MarketingHrCaseWorkflow.WorkOrder order(Effect phase,String source,String fence){
        long now=clock.instant().getEpochSecond();UUID nonce=UUID.randomUUID();
        var u=new MarketingHrCaseWorkflow.WorkOrder(Domain.MARKETING,phase,target,review.digest(),source,fence,nonce,now,now+8,marketingPin.id(),null);
        return new MarketingHrCaseWorkflow.WorkOrder(Domain.MARKETING,phase,target,review.digest(),source,fence,nonce,now,now+8,
            marketingPin.id(),sign(u.purpose(),u.bytes(),market.getPrivate()));
    }
    private static String digest(String s){return HrHandoffCompletionEvidence.digest(s);}
    private static String sign(String purpose,byte[] bytes,PrivateKey key){
        return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(purpose,AuthzContract.ALGORITHM,bytes,key));
    }
}
