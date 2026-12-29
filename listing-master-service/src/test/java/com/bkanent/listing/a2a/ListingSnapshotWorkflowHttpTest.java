package com.bkanent.listing.a2a;

import com.alibaba.cloud.ai.a2a.autoconfigure.server.A2aServerHandlerAutoConfiguration;
import com.alibaba.cloud.ai.a2a.core.route.JsonRpcA2aRouterProvider;
import com.alibaba.cloud.ai.a2a.core.server.JsonRpcA2aRequestHandler;
import com.alibaba.cloud.ai.graph.agent.hook.HookPosition;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.bkanent.common.a2a.A2aContextExecutorProvider;
import com.bkanent.common.a2a.A2aMemoryAgentHook;
import com.bkanent.common.a2a.A2aMemoryHookFactory;
import com.bkanent.common.a2a.A2aTaskAuthorizationStore;
import com.bkanent.common.a2a.BeaconA2aHttpClient;
import com.bkanent.common.a2a.JdbcA2aTaskAuthorizationStore;
import com.bkanent.common.a2a.LiveSkillAgentCardAutoConfiguration;
import com.bkanent.common.a2a.workflow.WorkflowContractRegistry;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthzRpcOperation;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.AuthzWireCodec;
import com.bkanent.common.authz.CallerProof;
import com.bkanent.common.authz.DelegatedAuthorizationRequest;
import com.bkanent.common.authz.DelegationBinding;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.common.skill.core.SkillFileLoader;
import com.bkanent.common.skill.core.SkillRegistry;
import com.bkanent.listing.config.ListingAgentProperties;
import com.bkanent.listing.mapper.ListingMapper;
import com.bkanent.listing.service.ListingMybatisH2Fixture;
import com.bkanent.listing.source.LegacyLocalListingSourceAdapter;
import com.bkanent.listing.source.ListingBusinessSourceService;
import com.bkanent.listing.source.ListingSourceProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.a2a.spec.DataPart;
import io.a2a.spec.Message;
import io.a2a.spec.MessageSendConfiguration;
import io.a2a.spec.MessageSendParams;
import io.a2a.spec.Part;
import io.a2a.spec.SendMessageRequest;
import io.a2a.spec.TextPart;
import io.a2a.util.Utils;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Official message/send through the signed ingress, Listing executor and real H2 source. */
@Timeout(45)
public class ListingSnapshotWorkflowHttpTest {
    private static final String AGENT = "listing-agent";
    private static final String AUDIENCE = "listing-master-service";
    private static final String CALLER = "agent-service";
    private static final String ACTION = "listing.snapshot.read";
    private static final String TRADE = "listing.marketing.trade-source.check";
    private static final String DRAFT = "marketing.draft.write.own";
    private static final String VERSION = "1.0";
    private static final String READ = "listing.read";
    private static final String READ_ALL = "listing.read.all";
    private static final String WRONG_OPERATION = "listing.update.own";
    private static final String CREATE = "MARKETING_DRAFT_CREATE";
    private static final String CONFIRM = "MARKETING_DRAFT_CONFIRM";
    private static final String AUTH_KEY_ID = "fixture-auth";
    private static final String CALLER_KEY_ID = "fixture-agent";
    private static final String ACTOR = "123";
    private static final String RUN_ID = "fixture-workflow";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());
    private final ChatModel model = mock(ChatModel.class);
    private final WorkflowContractRegistry contracts = new WorkflowContractRegistry();
    private ListingMybatisH2Fixture db;
    private KeyPair authority;
    private KeyPair caller;
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path reportsDir;
    private com.bkanent.listing.comparison.ListingComparisonReportStore pairStore;
    private boolean pairFixture=false;
    private List<String> comparisonAuthOps;
    private java.util.concurrent.atomic.AtomicReference<String> publicationFault;
    private com.bkanent.listing.comparison.ListingComparisonService pairReports;
    private ListingBusinessSourceService pairBusinessSource;
    private com.bkanent.listing.source.ListingBuyerMatchSource pairBuyerSource;

    @BeforeEach
    void setUp() throws Exception {
        var keys = KeyPairGenerator.getInstance("Ed25519");
        authority = keys.generateKeyPair();
        caller = keys.generateKeyPair();
        db = new ListingMybatisH2Fixture();
        // Same synthetic schema as JdbcA2aTaskAuthorizationStoreTest; no external service or migration.
        db.jdbc.execute("CREATE TABLE a2a_request_nonce (nonce CHAR(43) PRIMARY KEY, expires_at BIGINT NOT NULL)");
        db.jdbc.execute("CREATE TABLE a2a_task_owner (task_id VARCHAR(128) PRIMARY KEY, actor_id BIGINT NOT NULL, "
                + "caller_service VARCHAR(96) NOT NULL, context_id VARCHAR(128), run_id VARCHAR(128) NOT NULL, "
                + "session_id VARCHAR(128) NOT NULL)");
        db.jdbc.execute("CREATE TABLE a2a_task_execution_reservation (task_id VARCHAR(128) PRIMARY KEY, "
                + "actor_id BIGINT NOT NULL, request_nonce CHAR(43) NOT NULL UNIQUE, reserved_until BIGINT NOT NULL)");
        insert(11, 123, "ON_SALE", 0);
    }

    @AfterEach
    void closeFixture() {
        if (db != null) {
            db.close();
            db.jdbc.execute("SHUTDOWN");
        }
    }

    @Test
    void signedComparisonContractsRefuseFakeBusinessResultsAndMalformedInputs() {
        withHttp(http -> {
            for (String action : List.of("listing.recommendation.prepare", "listing.comparison.create-pair",
                    "listing.comparison.read", "listing.comparison.regenerate")) {
                var wire = request(11, CREATE).put("action", action);
                var body = wire.putObject("payload");
                if (!action.endsWith(".read")) {
                    body.putObject("criteria").put("budgetUpperYuan", "3500000").putArray("regionRefs").add("440106");
                }
                if (action.endsWith(".read") || action.endsWith(".regenerate")) body.put("reportId", "original");
                if (action.endsWith(".create-pair")) {
                    body.putObject("recommendationRef").put("artifactId","rec").put("version",1);
                    var selection = body.putArray("selection");
                    for (String id : List.of("11","13")) selection.addObject().put("expectedRevision","v1")
                            .putObject("listingRef").put("sourceSystem","legacy-local").put("sourceId",id);
                }
                assertWorkflowFailure(http, wire, READ, "COMPARISON_ACTION_NOT_READY");
                assertWorkflowFailure(http, wire.deepCopy().put("workflowId","other-run"), READ, "CONTEXT_CONFLICT");
                assertInvalid(http, dataPart(wire.deepCopy().set("payload",json.createObjectNode().put("extra",true))));
                assertInvalid(http, dataPart(json.createObjectNode().put("action", action)));
            }
            System.out.println("COMPARISON11_SIGNED_LISTING_SDK_FOUR_TYPED_REQUESTS_FAIL_CLOSED_NO_MODEL");
        });
    }

    public static JsonNode recommendation12ActualSdk(JsonNode request,String session)throws Exception{
        var f=new ListingSnapshotWorkflowHttpTest();f.setUp();
        try{
            f.prepareRecommendationRows();f.signedRun=request.path("workflowId").textValue();f.signedSession=session;
            // 与 Customer 原合成项目约定的独立真源行，不根据回执生成假事实。
            f.recRow(91,"ON_SALE",50,"440106","三房两厅","900000","100");
            f.recRow(92,"OFFLINE",50,"440106","三房两厅","900000","100");
            var result=new java.util.concurrent.atomic.AtomicReference<JsonNode>();
            f.withHttp(http->result.set(f.workflowResult(f.send(http,READ,f.dataPart((ObjectNode)request)),(ObjectNode)request)));
            assertThat(result.get().path("status").asText()).isEqualTo("SUCCEEDED");
            System.out.println("COMPARISON12_CROSS_DOMAIN_FORMAL_LISTING_SIGNED_SDK_CURRENT_H2_OK");
            return result.get();
        }finally{f.closeFixture();}
    }
    /** 跨域组合：同一真实Listing H2源和报告目录，签名RPC/SDK仅在进程内接线。 */
    public static final class PairProbe implements com.bkanent.common.rpc.ListingRecommendationSourceRpcService,AutoCloseable {
        private final ListingSnapshotWorkflowHttpTest fixture;
        private final com.bkanent.common.a2a.A2aAuthorizationProperties keys;
        public PairProbe(KeyPair authority,KeyPair caller,String run,String session)throws Exception{
            fixture=new ListingSnapshotWorkflowHttpTest();fixture.setUp();fixture.authority=authority;fixture.caller=caller;
            fixture.prepareRecommendationRows();fixture.pairFixture=true;fixture.signedRun=run;fixture.signedSession=session;
            fixture.reportsDir=java.nio.file.Files.createTempDirectory("listing-pair-composed-");
            fixture.recRow(91,"ON_SALE",50,"440106","三房两厅","900000","100");
            fixture.recRow(93,"ON_SALE",50,"440106","三房两厅","950000","110");
            fixture.recRow(94,"ON_SALE",50,"440106","三房两厅","930000","100");
            fixture.recRow(92,"OFFLINE",50,"440106","三房两厅","900000","100");
            for(long id:List.of(91L,92L,93L,94L)){
                var address=new com.bkanent.listing.model.ListingPhysicalAddress("440106",id==94?"其他项目":"合成甲","一号路","一栋","一单元",Long.toString(id));
                fixture.db.jdbc.update("UPDATE listing_info SET project_name=?,project_address=?,building_no=?,unit_no=?,room_no=?,physical_identity_key=?,physical_address_guard_key=? WHERE id=?",
                    address.projectName(),address.projectAddress(),address.buildingNo(),address.unitNo(),address.roomNo(),address.key(),address.addressGuardKey(),id);
            }
            keys=new com.bkanent.common.a2a.A2aAuthorizationProperties();keys.setEnabled(true);
            keys.setAuthorityPublicKeys(Map.of(AUTH_KEY_ID,ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
            keys.setTrustedCallerPublicKeys(Map.of(CALLER_KEY_ID,ServiceIdentityCrypto.encodePublicKey(caller.getPublic())));
        }
        public JsonNode exchange(JsonNode request,String operation) {
            var result=new java.util.concurrent.atomic.AtomicReference<JsonNode>();
            var prior=fixture.comparisonAuthOps;
            if(Boolean.getBoolean("recommendation43.composed")&&!request.path("payload").has("customerId")
                    &&java.util.Set.of(ListingRecommendationService.ACTION,ListingComparisonPairService.ACTION,ListingComparisonPairService.REGENERATE).contains(request.path("action").asText())){
                // 本轮临时对话的实际SDK签名也不带Customer权限，不能借测试角色的宽授权冒充独立临时推荐。
                fixture.comparisonAuthOps=List.of(READ,"compare.report.create","compare.report.read.own");
            }
            try{fixture.withHttp(http->result.set(fixture.workflowResult(fixture.send(http,operation,fixture.dataPart((ObjectNode)request)),(ObjectNode)request)));}
            finally{fixture.comparisonAuthOps=prior;}
            var actual=result.get();
            if(Boolean.getBoolean("recommendation43.composed")&&"SUCCEEDED".equals(actual.path("status").asText())){
                String action=request.path("action").asText(),kind=request.path("payload").has("customerId")?"formal":"temporary";
                String stage=switch(action){
                    case "listing.recommendation.prepare" -> "prepare";
                    case "listing.comparison.create-pair" -> "pair";
                    case "listing.comparison.regenerate" -> "REGENERATED".equals(actual.at("/payload/outcome").asText())?"regen":null;
                    default -> null;
                };
                if(stage!=null){
                    // 从实际签名SDK应答保存同一首个成功请求；重放、失败和后续操作不覆盖原样本。
                    var input=java.nio.file.Path.of("target/recommendation43-"+kind+"-"+stage+"-request.json");
                    var output=java.nio.file.Path.of("target/recommendation43-"+kind+"-"+stage+"-result.json");
                    try{
                        if(!java.nio.file.Files.exists(input)&&!java.nio.file.Files.exists(output)){
                            java.nio.file.Files.writeString(input,request.toString());
                            java.nio.file.Files.writeString(output,actual.toString());
                        }
                    }catch(java.io.IOException failure){throw new IllegalStateException(failure);}
                }
            }
            return actual;
        }
        private com.bkanent.listing.source.ListingBuyerMatchSource source(){
            var config=new MybatisConfiguration();
            config.setEnvironment(new Environment("pair-prospect-h2",new SpringManagedTransactionFactory(),fixture.db.jdbc.getDataSource()));
            config.addMapper(ListingMapper.class);
            var domain=fixture.db.newDomainService();
            org.springframework.test.util.ReflectionTestUtils.setField(domain,"baseMapper",new SqlSessionTemplate(
                new MybatisSqlSessionFactoryBuilder().build(config)).getMapper(ListingMapper.class));
            return new com.bkanent.listing.source.ListingBuyerMatchSource(domain,fixture.db.jdbc,new ListingSourceProperties(),fixture.json);
        }
        private com.bkanent.listing.rag.ListingRagIdentity identity(){
            return new com.bkanent.listing.rag.ListingRagIdentity(new com.bkanent.listing.config.ListingRagProperties(),
                new org.springframework.beans.factory.support.StaticListableBeanFactory().getBeanProvider(com.bkanent.common.rpc.RagPrincipalRpcService.class));
        }
        @Override public com.bkanent.common.listing.ListingBuyerMatchRead.Reply candidates(
                com.bkanent.common.listing.RecommendationSelectionSource.CandidatesQuery query,CallerProof proof){
            return new com.bkanent.listing.rpc.ListingRecommendationSourceRpcServiceImpl(source(),identity(),keys,fixture.json).candidates(query,proof);
        }
        private String genericLastReportId;
        private boolean failGenericHistory;
        @Override public com.bkanent.common.listing.RecommendationSelectionSource.StudioComparisonReply createStudioComparison(
                com.bkanent.common.listing.RecommendationSelectionSource.StudioComparisonQuery query,CallerProof proof){
            var rpc=new com.bkanent.listing.rpc.ListingRecommendationSourceRpcServiceImpl(source(),identity(),keys,fixture.json);
            org.springframework.test.util.ReflectionTestUtils.setField(rpc,"reports",fixture.pairReports);
            var saved=rpc.createStudioComparison(query,proof);
            genericLastReportId=saved.reportId();
            return saved;
        }
        public String lastGenericReportId(){return genericLastReportId;}
        public void failGenericHistoryOnce(){failGenericHistory=true;}
        public JsonNode genericReport(com.bkanent.common.authz.AuthzResponse authorization,String reportId){
            try(var scope=com.bkanent.common.authz.AuthzRequestScope.verifyAndOpenForwarded(authorization,"agent-service",keys.authorityKeys(),Instant.now())){
                return fixture.json.copy().disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                    .valueToTree(fixture.pairReports.getOwned(reportId));
            }
        }
        public void changeLegacyStudio(){
            fixture.db.jdbc.update("UPDATE listing_info SET version=version+1,asking_price_yuan=720000 WHERE id=21");
            fixture.db.jdbc.update("UPDATE listing_info SET version=version+1,status='OFFLINE' WHERE id=22");
        }
        public void revokeLegacyStudio(){fixture.db.jdbc.update("UPDATE listing_info SET deleted=1 WHERE id=21");}
        private String historyFailure="NONE";
        public void historyFailure(String mode){historyFailure=mode;}
        @Override public com.bkanent.common.listing.RecommendationSelectionSource.HistoryReply history(
                com.bkanent.common.listing.RecommendationSelectionSource.HistoryQuery query,CallerProof proof){
            var rpc=new com.bkanent.listing.rpc.ListingRecommendationSourceRpcServiceImpl(source(),identity(),keys,fixture.json);
            org.springframework.test.util.ReflectionTestUtils.setField(rpc,"reports",fixture.pairReports);
            org.springframework.test.util.ReflectionTestUtils.setField(rpc,"businessSources",fixture.pairBusinessSource);
            if(failGenericHistory&&query.reportId()!=null&&query.reportId().equals(genericLastReportId)){
                failGenericHistory=false;
                // 领域已保存，模拟工作台最后核权失败，Work 工件及回执必须整笔回滚。
                rpc.history(query,proof);
                throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            }
            // 仅切断本次独立观察或授信查询；其余 H2、签名、报告与原源均真实运行。
            if("NONE".equals(historyFailure))return rpc.history(query,proof);
            var original=fixture.pairBuyerSource;
            var domain=(com.bkanent.listing.service.ListingDomainService)org.springframework.test.util.ReflectionTestUtils.getField(original,"domain");
            var failed=org.mockito.Mockito.spy(domain);
            if("OBSERVATION".equals(historyFailure))
                org.mockito.Mockito.doThrow(new IllegalStateException("controlled observation unavailable")).when(failed).findProspectListing(org.mockito.ArgumentMatchers.anyLong());
            else if("AUTHORIZATION".equals(historyFailure))
                org.mockito.Mockito.doThrow(new IllegalStateException("controlled authorization unavailable")).when(failed).getById(org.mockito.ArgumentMatchers.any(java.io.Serializable.class));
            else throw new IllegalArgumentException();
            var source=new com.bkanent.listing.source.ListingBuyerMatchSource(failed,fixture.db.jdbc,new ListingSourceProperties(),fixture.json);
            org.springframework.test.util.ReflectionTestUtils.setField(fixture.pairReports,"buyerSource",source);
            try{return rpc.history(query,proof);}
            finally{org.springframework.test.util.ReflectionTestUtils.setField(fixture.pairReports,"buyerSource",original);}
        }
        public void changePriceForRegeneration(){
            fixture.db.jdbc.update("UPDATE listing_info SET version=6,asking_price_yuan=1100000 WHERE id=93");
        }
        public void takeTemporaryOffline(){
            fixture.db.jdbc.update("UPDATE listing_info SET version=version+1,status='OFFLINE' WHERE id=91");
        }
        public void changePriceAndTakeOffline(){
            fixture.db.jdbc.update("UPDATE listing_info SET version=6,asking_price_yuan=980000 WHERE id=93");
            fixture.db.jdbc.update("UPDATE listing_info SET version=6,status='OFFLINE' WHERE id=91");
        }
        public void revokeSource(){
            fixture.db.jdbc.update("UPDATE listing_info SET deleted=1 WHERE id=91");
        }
        public void prepareExplicitNewComparison(){
            // 仅用于经纪人另起一次明确选择；下架不触发任何自动替换。
            fixture.recRow(95,"ON_SALE",50,"440106","三房两厅","990000","100");
            var address=new com.bkanent.listing.model.ListingPhysicalAddress("440106","合成甲","一号路","一栋","一单元","95");
            fixture.db.jdbc.update("UPDATE listing_info SET project_name=?,project_address=?,building_no=?,unit_no=?,room_no=?,physical_identity_key=?,physical_address_guard_key=? WHERE id=95",
                address.projectName(),address.projectAddress(),address.buildingNo(),address.unitNo(),address.roomNo(),address.key(),address.addressGuardKey());
        }
        public boolean check(com.bkanent.common.authz.AuthzResponse auth,List<com.bkanent.common.listing.ListingSourceVersionRef> refs){
            try(var scope=com.bkanent.common.authz.AuthzRequestScope.verifyAndOpenForwarded(auth,"agent-service",keys.authorityKeys(),Instant.now())){
                return source().recommendationVersionsCurrent(new com.bkanent.common.listing.ListingSnapshotCheckRequest(
                    com.bkanent.common.listing.ListingBusinessResponse.VERSION,refs),()->identity().requireReader(null));
            }
        }
        public void prepareLegacyStudio(){
            for(long id=21;id<=26;id++)fixture.insert(id,123,"ON_SALE",0);
            fixture.db.jdbc.update("UPDATE listing_info SET area=NULL WHERE id=25");
        }
        public List<com.bkanent.common.listing.ListingSourceSnapshot> legacyRead(com.bkanent.common.authz.AuthzResponse auth,
                List<com.bkanent.common.listing.ListingSourceVersionRef> refs,Map<com.bkanent.common.listing.ListingRef,String> hashes){
            try(var scope=com.bkanent.common.authz.AuthzRequestScope.verifyAndOpenForwarded(auth,"agent-service",keys.authorityKeys(),Instant.now())){
                var items=fixture.pairBusinessSource.batchRead(new com.bkanent.common.listing.ListingSnapshotBatchReadRequest(
                    com.bkanent.common.listing.ListingBusinessResponse.VERSION,refs)).items();
                assertThat(items).hasSize(refs.size());
                var actual=items.stream().map(item->{
                    assertThat(item.status()).isEqualTo(com.bkanent.common.listing.ListingSourceStatus.CURRENT);
                    if(hashes!=null) assertThat(item.snapshot().contentHash()).isEqualTo(hashes.get(item.listingRef()));
                    return item.snapshot();
                }).toList();
                var checked=fixture.pairBusinessSource.check(new com.bkanent.common.listing.ListingSnapshotCheckRequest(
                    com.bkanent.common.listing.ListingBusinessResponse.VERSION,actual.stream().map(x->
                        new com.bkanent.common.listing.ListingSourceVersionRef(x.listingRef(),x.revision())).toList())).items();
                assertThat(checked).allMatch(item->item.status()==com.bkanent.common.listing.ListingSourceStatus.CURRENT);
                return actual;
            }
        }
        public void interruptPublication(String mode){
            if(!java.util.Set.of("BEFORE","AFTER").contains(mode))throw new IllegalArgumentException("仅允许实际原子移动前后故障");
            if(fixture.publicationFault==null)fixture.publicationFault=new java.util.concurrent.atomic.AtomicReference<>(mode);
            else fixture.publicationFault.set(mode);
        }
        public JsonNode publishedForGeneration(String generationId)throws Exception{
            try(var files=java.nio.file.Files.list(fixture.reportsDir)){
                var found=new java.util.ArrayList<JsonNode>();
                for(var file:files.filter(p->p.getFileName().toString().endsWith(".listing.json")).toList()){
                    var raw=fixture.json.readTree(file.toFile());
                    if(generationId.equals(raw.path("generationRequestId").asText()))found.add(raw);
                }
                assertThat(found.size()).isLessThanOrEqualTo(1);
                return found.isEmpty()?fixture.json.getNodeFactory().nullNode():found.get(0);
            }
        }
        public String metadataDigest(String reportId)throws Exception{
            return AuthzCanonicalHash.bodyHash(java.nio.file.Files.readAllBytes(fixture.reportsDir.resolve(reportId+".listing.json")));
        }
        public String pdfDigest(com.bkanent.common.authz.AuthzResponse authorization,String reportId)throws Exception{
            try(var scope=com.bkanent.common.authz.AuthzRequestScope.verifyAndOpenForwarded(authorization,"agent-service",keys.authorityKeys(),Instant.now())){
                return AuthzCanonicalHash.bodyHash(fixture.pairReports.loadPdf(reportId).getContentAsByteArray());
            }
        }
        public long stored()throws Exception{
            try(var files=java.nio.file.Files.list(fixture.reportsDir)){return files.filter(p->p.getFileName().toString().endsWith(".listing.json")).count();}
        }
        @Override public void close()throws Exception{
            fixture.closeFixture();
            try(var files=java.nio.file.Files.walk(fixture.reportsDir)){for(var path:files.sorted(java.util.Comparator.reverseOrder()).toList())java.nio.file.Files.deleteIfExists(path);}
        }
    }

    private com.bkanent.common.authz.AuthzResponse historyResponse(String actor,List<String> ops,Long company){
        return historyResponse(actor,ops,company,false);
    }
    private com.bkanent.common.authz.AuthzResponse historyResponse(String actor,List<String> ops,Long company,boolean bound){
        long now=Instant.now().getEpochSecond();String nonce=java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var identities=Map.of("BROKER",41L,AuthzContract.COMPANY_IDENTITY,company);
        String hash=AuthzCanonicalHash.bodyHash(new byte[0]);
        var snap=AuthzSignature.sign(new com.bkanent.common.authz.AuthorizationSnapshot(actor,1,1,false,ops,null,identities,
            AuthzContract.ALGORITHM,AUTH_KEY_ID,null),authority.getPrivate());
        String permissionHash=AuthzCanonicalHash.snapshotHash(snap);
        var ctx=AuthzSignature.sign(new com.bkanent.common.authz.AuthorizationContext(actor,1,0,permissionHash,ops,
            "agent-service","comparison-history-test",bound?signedRun:null,bound?signedSession:null,hash,hash,nonce,now,now+60,now+60,identities,
            AuthzContract.ALGORITHM,AUTH_KEY_ID,null),authority.getPrivate());
        var fresh=AuthzSignature.sign(new com.bkanent.common.authz.AuthzFreshness(actor,1,0,
            com.bkanent.common.authz.AuthorizationStatus.ACTIVE,permissionHash,now,now+30,nonce,AuthzContract.ALGORITHM,AUTH_KEY_ID,null),authority.getPrivate());
        return new com.bkanent.common.authz.AuthzResponse(snap,ctx,fresh);
    }
    private void prepareRecommendationRows(){
        recommendationFixture=true;
        db.jdbc.execute("CREATE TABLE IF NOT EXISTS listing_registration_store_origin(listing_id BIGINT PRIMARY KEY,company_id BIGINT NOT NULL)");
        db.jdbc.execute("CREATE TABLE IF NOT EXISTS listing_registration_day_store_origin(listing_id BIGINT PRIMARY KEY,company_id BIGINT NOT NULL)");
    }
    private void recRow(long id,String status,long company,String region,String layout,String amount,String area){
        db.insertListing(id,99,status,"2026-11-25 10:00:00",area==null?null:new BigDecimal(area),
                new BigDecimal(amount),new BigDecimal(amount).movePointLeft(4),region,"合成楼盘",layout,0);
        db.jdbc.update("UPDATE listing_info SET seller_first_company=?,owner_user_id=999,version=5,title='合成房源',address='合成地址' WHERE id=?",company,id);
    }
    @Test void signedRecommendationUsesActualProspectFactsAndControlledFormalReceipt() throws Exception {
        prepareRecommendationRows();
        recRow(101,"ON_SALE",50,"440106","三房两厅","3500000","100");
        recRow(102,"ON_SALE",50,"440106","三房两厅","3000000","80");
        recRow(103,"ON_SALE",50,"440106","三房两厅","3500001","100");
        recRow(104,"ON_SALE",50,"440106","两房两厅","3000000","100");
        recRow(105,"OFFLINE",50,"440106","三房两厅","3000000","100");
        recRow(106,"ON_SALE",51,"440106","三房两厅","3000000","100");
        recRow(107,"ON_SALE",50,"440105","三房两厅","3000000","100");
        withHttp(http->{
            var wire=request(11,CREATE).put("action",ListingRecommendationService.ACTION);
            var criteria=wire.putObject("payload").putObject("criteria").put("budgetUpperYuan","3500000.00");
            criteria.putArray("regionRefs").add("440106");
            criteria.putObject("exactLayout").put("bedrooms",3).put("livingRooms",2);
            criteria.putObject("preferredArea").put("minimumSquareMetres","90");
            var result=workflowResult(send(http,READ,dataPart(wire)),wire);var payload=result.path("payload");
            assertThat(result.path("status").asText()).isEqualTo("SUCCEEDED");
            assertThat(payload.at("/candidates/0/listingRef/sourceId").asText()).isEqualTo("101");
            assertThat(payload.at("/candidates/0/matchTier").asText()).isEqualTo("EXACT_PREFERENCES");
            assertThat(payload.at("/candidates/1/listingRef/sourceId").asText()).isEqualTo("102");
            assertThat(payload.at("/candidates/1/matchTier").asText()).isEqualTo("RELAXED_PREFERENCES");
            assertThat(payload.path("candidates").size()).isEqualTo(2);
            java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation12-temporary-result.json"),payload.toString());
            assertThat(workflowResult(send(http,READ,dataPart(wire)),wire).at("/payload/recommendationRef")).isEqualTo(payload.path("recommendationRef"));
            assertWorkflowFailure(http,wire,WRONG_OPERATION,"PERMISSION_DENIED");
            var zero=wire.deepCopy();zero.withObject("/payload/criteria").put("budgetUpperYuan","1");
            var empty=workflowResult(send(http,READ,dataPart(zero)),zero);
            assertThat(empty.at("/payload/outcome").asText()).isEqualTo("NO_CANDIDATES");
            assertThat(empty.at("/payload/candidates").size()).isEqualTo(0);
            // 此处是受控原匹配回执；跨域组合另用真实Customer SDK。
            var formal=wire.deepCopy();var body=formal.withObject("/payload");
            body.put("customerId","101");var runtime=body.withObject("/criteria");
            com.bkanent.common.a2a.workflow.MatchingDemandRuntime.stamp(runtime,1,1,1);
            var source=body.putObject("customerMatchSource").put("runId",signedRun).put("sessionId",signedSession);
            source.putObject("projectRelation").put("relationId","100").put("expectedVersion","1").put("bindingRef","a".repeat(64));
            var match=source.putObject("match").put("customerId","101").put("matchRecordId","match-"+UUID.randomUUID())
                .put("observedAt",Instant.now().toString()).put("outcome","MATCHED")
                .put("demandHash",com.bkanent.common.a2a.workflow.MatchingCandidateProjection.criteriaHash(runtime));
            match.set("effectiveCriteria",runtime);match.set("matches",payload.get("candidates"));
            var actual=workflowResult(send(http,READ,dataPart(formal)),formal);
            assertThat(actual.at("/payload/candidates")).isEqualTo(payload.get("candidates"));
            var forged=formal.deepCopy();forged.withObject("/payload").remove("customerMatchSource");
            assertWorkflowFailure(http,forged,READ,"CONTEXT_CONFLICT");
            var wrong=formal.deepCopy();wrong.withObject("/payload/customerMatchSource").put("runId","unrelated");
            assertWorkflowFailure(http,wrong,READ,"CONTEXT_CONFLICT");
            db.jdbc.update("UPDATE listing_info SET version=6,asking_price_yuan=3400000 WHERE id=101");
            assertWorkflowFailure(http,formal,READ,"CONTEXT_CONFLICT");
            System.out.println("COMPARISON12_SIGNED_LISTING_REAL_H2_CURRENT_HARD_SOFT_FORMAL_RECHECK_OK");
        });
    }

    @Test void actualSignedTemporaryRegenerationKeepsOriginalCriteriaAndSourcesAndCreatesIndependentInstances() throws Exception{
        prepareRecommendationRows();pairFixture=true;
        recRow(101,"ON_SALE",50,"440106","三房两厅","3100000","100");
        recRow(102,"ON_SALE",50,"440106","三房两厅","3200000","110");
        withHttp(http->{
            var recommend=request(11,CREATE).put("action",ListingRecommendationService.ACTION);
            var criteria=recommend.putObject("payload").putObject("criteria").put("budgetUpperYuan","3500000");
            criteria.putArray("regionRefs").add("440106");
            var rec=workflowResult(send(http,READ,dataPart(recommend)),recommend).path("payload");
            var pair=request(11,CREATE).put("action",ListingComparisonPairService.ACTION);
            var body=pair.putObject("payload");body.set("criteria",criteria);body.set("recommendationRef",rec.get("recommendationRef"));
            for(String id:List.of("101","102"))body.withArray("selection").addObject().put("expectedRevision","listing-v5")
                .putObject("listingRef").put("sourceSystem","legacy-local").put("sourceId",id);
            var initial=workflowResult(send(http,"compare.report.create",dataPart(pair)),pair).at("/payload/report");
            String oldId=initial.path("reportId").asText();
            var oldFile=reportsDir.resolve(oldId+".listing.json");byte[] oldBytes=java.nio.file.Files.readAllBytes(oldFile);
            var keys=Map.of(AUTH_KEY_ID,authority.getPublic());
            byte[] pdf;
            try(var scope=com.bkanent.common.authz.AuthzRequestScope.verifyAndOpenForwarded(historyResponse(ACTOR,List.of("listing.read","compare.report.read.own"),50L),"agent-service",keys,Instant.now())){
                pdf=pairReports.loadPdf(oldId).getContentAsByteArray();
            }
            var regenerate=request(11,CREATE).put("action",ListingComparisonPairService.REGENERATE);
            regenerate.putObject("payload").put("reportId",oldId).set("criteria",criteria);
            var first=workflowResult(send(http,"compare.report.create",dataPart(regenerate)),regenerate);
            var firstReport=first.at("/payload/report");String firstId=firstReport.path("reportId").asText();
            assertThat(first.at("/payload/outcome").asText()).isEqualTo("REGENERATED");
            assertThat(firstId).isNotEqualTo(oldId);assertThat(firstReport.path("previousReportId").asText()).isEqualTo(oldId);
            assertThat(firstReport.path("cards")).isEqualTo(initial.path("cards"));
            var duplicate=workflowResult(send(http,"compare.report.create",dataPart(regenerate)),regenerate);
            assertThat(duplicate.at("/payload/report/reportId").asText()).isEqualTo(firstId);
            var next=regenerate.deepCopy().put("messageId",UUID.randomUUID().toString()).put("idempotencyKey",UUID.randomUUID().toString());
            var second=workflowResult(send(http,"compare.report.create",dataPart(next)),next).at("/payload/report");
            assertThat(second.path("reportId").asText()).isNotIn(oldId,firstId);
            assertThat(second.path("previousReportId").asText()).isEqualTo(oldId);
            assertThat(second.path("cards")).isEqualTo(initial.path("cards"));
            db.jdbc.update("UPDATE listing_info SET version=6,asking_price_yuan=3400000 WHERE id=102");
            var newer=regenerate.deepCopy().put("messageId",UUID.randomUUID().toString()).put("idempotencyKey",UUID.randomUUID().toString());
            var current=workflowResult(send(http,"compare.report.create",dataPart(newer)),newer).at("/payload/report");
            assertThat(current.at("/cards/1/totalPrice/amount").asText()).isEqualTo("3400000");
            assertThat(current.at("/cards/1/revision").asText()).isEqualTo("listing-v6");
            assertThat(current.at("/cards/0/listingRef")).isEqualTo(initial.at("/cards/0/listingRef"));
            assertThat(current.at("/cards/1/listingRef")).isEqualTo(initial.at("/cards/1/listingRef"));
            assertThat(current.path("criteria")).isEqualTo(initial.path("criteria"));
            assertThat(workflowResult(send(http,"compare.report.create",dataPart(regenerate)),regenerate).at("/payload/report/reportId").asText()).isEqualTo(firstId);
            var alternate=regenerate.deepCopy().put("messageId",UUID.randomUUID().toString()).put("idempotencyKey",UUID.randomUUID().toString());
            alternate.withObject("/payload/criteria").put("budgetUpperYuan","3600000");
            assertWorkflowFailure(http,alternate,"compare.report.create","CONTEXT_CONFLICT");
            assertWorkflowFailure(http,newer,READ,"PERMISSION_DENIED");
            db.jdbc.update("UPDATE listing_info SET version=7,asking_price_yuan=3600000 WHERE id=102");
            var invalid=regenerate.deepCopy().put("messageId",UUID.randomUUID().toString()).put("idempotencyKey",UUID.randomUUID().toString());
            var rejected=workflowResult(send(http,"compare.report.create",dataPart(invalid)),invalid);
            assertThat(rejected.at("/payload/outcome").asText()).isEqualTo("REGENERATION_UNAVAILABLE");
            assertThat(rejected.at("/payload/reason").asText()).isEqualTo("CONDITIONS_NOT_MET");
            db.jdbc.update("UPDATE listing_info SET status='OFFLINE',version=8 WHERE id=102");
            var off=invalid.deepCopy().put("messageId",UUID.randomUUID().toString()).put("idempotencyKey",UUID.randomUUID().toString());
            var unavailable=workflowResult(send(http,"compare.report.create",dataPart(off)),off).path("payload");
            assertThat(unavailable.path("reason").asText()).isEqualTo("SOURCE_OFF_SALE");
            assertThat(unavailable.path("outcome").asText()).isEqualTo("REGENERATION_UNAVAILABLE");
            assertThat(unavailable.path("reportId").asText()).isEqualTo(oldId);
            assertThat(unavailable.path("notice").asText()).isEqualTo("原房源已不在售，无法重新生成；请另起对比。");
            assertThat(unavailable.has("report")).isFalse();
            var repeatUnavailable=workflowResult(send(http,"compare.report.create",dataPart(off)),off).path("payload");
            assertThat(repeatUnavailable).isEqualTo(unavailable);
            java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation32-temporary-off-sale.json"),unavailable.toString());
            try(var scope=com.bkanent.common.authz.AuthzRequestScope.verifyAndOpenForwarded(historyResponse(ACTOR,List.of("listing.read","compare.report.read.own"),50L),"agent-service",keys,Instant.now())){
                assertThat(pairReports.getOwned(oldId).cards()).isEqualTo(pairReports.getOwned(firstId).cards());
                assertThat(pairReports.loadPdf(oldId).getContentAsByteArray()).isEqualTo(pdf);
            }
            assertThat(java.nio.file.Files.readAllBytes(oldFile)).isEqualTo(oldBytes);
            try(var files=java.nio.file.Files.list(reportsDir)){assertThat(files.filter(p->p.toString().endsWith(".listing.json")).count()).isEqualTo(4);}
            // 仍存原选择及原PDF，只有用户另起明确的 CREATE_PAIR 操作才生成新选择。
            recRow(103,"ON_SALE",50,"440106","三房两厅","3300000","100");
            var newRecommendationRequest=recommend.deepCopy().put("messageId",UUID.randomUUID().toString()).put("idempotencyKey",UUID.randomUUID().toString());
            var freshRecommendation=workflowResult(send(http,READ,dataPart(newRecommendationRequest)),newRecommendationRequest).path("payload");
            var explicitNew=pair.deepCopy().put("messageId",UUID.randomUUID().toString()).put("idempotencyKey",UUID.randomUUID().toString());
            explicitNew.withObject("/payload").set("recommendationRef",freshRecommendation.path("recommendationRef"));
            explicitNew.withObject("/payload/selection/1/listingRef").put("sourceId","103");
            var explicitReport=workflowResult(send(http,"compare.report.create",dataPart(explicitNew)),explicitNew).at("/payload/report");
            assertThat(explicitReport.path("reportId").asText()).isNotIn(oldId,firstId,second.path("reportId").asText(),current.path("reportId").asText());
            assertThat(explicitReport.has("previousReportId")).isFalse();
            assertThat(explicitReport.at("/cards/0/listingRef/sourceId").asText()).isEqualTo("101");
            assertThat(explicitReport.at("/cards/1/listingRef/sourceId").asText()).isEqualTo("103");
            assertThat(java.nio.file.Files.readAllBytes(oldFile)).isEqualTo(oldBytes);
            try(var files=java.nio.file.Files.list(reportsDir)){assertThat(files.filter(p->p.toString().endsWith(".listing.json")).count()).isEqualTo(5);}
            java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation32-temporary-explicit-new.json"),explicitReport.toString());
            db.jdbc.update("UPDATE listing_info SET deleted=1 WHERE id=102");
            assertWorkflowFailure(http,regenerate,"compare.report.create","PERMISSION_DENIED");
            assertWorkflowFailure(http,off,"compare.report.create","PERMISSION_DENIED");
            try(var scope=com.bkanent.common.authz.AuthzRequestScope.verifyAndOpenForwarded(historyResponse(ACTOR,List.of("listing.read","compare.report.read.own"),50L),"agent-service",keys,Instant.now())){
                org.junit.jupiter.api.Assertions.assertThrows(com.bkanent.common.authz.AuthzException.class,()->pairReports.getOwned(oldId));
                org.junit.jupiter.api.Assertions.assertThrows(com.bkanent.common.authz.AuthzException.class,()->pairReports.loadPdf(oldId));
            }
            System.out.println("COMPARISON32_SIGNED_TEMP_OFF_SALE_NO_NEW_REPORT_OR_REPLACEMENT_EXPLICIT_NEW_PAIR_ORIGINAL_PDF_REVOKE_OK");
            java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation31-temporary-original.json"),initial.toString());
            java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation31-temporary-current.json"),current.toString());
            System.out.println("COMPARISON31_SIGNED_TEMPORARY_SAME_IDS_ORIGINAL_CRITERIA_FRESH_INSTANCE_REPLAY_OLD_PDF_FAIL_CLOSED_OK");
        });
    }

    @Test void signedPairUsesSameCriteriaAndActualDomainStoreWithoutRecommendationMembership() throws Exception {
        prepareRecommendationRows();pairFixture=true;
        for(int i=101;i<=112;i++)recRow(i,"ON_SALE",50,"440106","三房两厅","3500000","100");
        recRow(120,"ON_SALE",50,"440105","三房两厅","3000000","100");
        recRow(121,"ON_SALE",50,"440106","三房两厅","3500001","100");
        recRow(122,"ON_SALE",50,"440106","两房两厅","3000000","100");
        recRow(123,"OFFLINE",50,"440106","三房两厅","3000000","100");
        recRow(124,"ON_SALE",51,"440106","三房两厅","3000000","100");
        withHttp(http->{
            var recommend=request(11,CREATE).put("action",ListingRecommendationService.ACTION);
            var criteria=recommend.putObject("payload").putObject("criteria").put("budgetUpperYuan","3500000");
            criteria.putArray("regionRefs").add("440106");criteria.putObject("exactLayout").put("bedrooms",3).put("livingRooms",2);
            var rec=workflowResult(send(http,READ,dataPart(recommend)),recommend).path("payload");
            assertThat(rec.path("candidates").size()).isEqualTo(10);
            var listed=new java.util.HashSet<String>();for(var row:rec.path("candidates"))listed.add(row.at("/listingRef/sourceId").asText());
            String first=listed.iterator().next(),outside=java.util.stream.IntStream.rangeClosed(101,112).mapToObj(String::valueOf)
                    .filter(id->!listed.contains(id)).findFirst().orElseThrow();
            var pair=request(11,CREATE).put("action",ListingComparisonPairService.ACTION);
            var body=pair.putObject("payload");body.set("criteria",criteria);body.set("recommendationRef",rec.get("recommendationRef"));
            var selection=body.putArray("selection");
            for(String id:List.of(first,outside))selection.addObject().put("expectedRevision","listing-v5").putObject("listingRef")
                    .put("sourceSystem","legacy-local").put("sourceId",id);
            var actual=workflowResult(send(http,"compare.report.create",dataPart(pair)),pair);
            assertThat(actual.path("status").asText()).isEqualTo("SUCCEEDED");
            var report=actual.at("/payload/report");assertThat(report.path("cards").size()).isEqualTo(2);
            assertThat(report.at("/cards/0/listingRef/sourceId").asText()).isEqualTo(first);
            assertThat(report.at("/cards/1/listingRef/sourceId").asText()).isEqualTo(outside);
            assertThat(report.at("/cards/1/totalPrice/amount").asText()).isEqualTo("3500000");
            String reportId=report.path("reportId").asText();
            var stored=pairStore.findOwned(reportId,ACTOR);
            assertThat(stored.sources()).hasSize(2);assertThat(stored.criteria()).isEqualTo(criteria);
            assertThat(stored.recommendationRef()).isEqualTo(rec.path("recommendationRef"));
            assertThat(report.path("rows")).isEqualTo(json.valueToTree(stored.rows()));
            assertThat(report.path("metrics")).isEqualTo(json.valueToTree(stored.metrics()));
            assertThat(report.at("/cards/0/highlights").size()).isGreaterThan(0);
            assertThat(report.at("/cards/1/highlights")).isEqualTo(report.at("/cards/0/highlights"));
            assertThat(report.path("cards").toString()).doesNotContain("matchReason","matchTier","preferenceDifferences");
            assertThat(rec.path("candidates").toString()).contains("matchReason","matchTier");
            java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation23-domain-pair.json"),report.toString());
            java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation23-temporary-reasons.json"),rec.toString());
            System.out.println("COMPARISON23_SIGNED_PAIR_ORIGINAL_ROWS_CARDS_TIED_WINNERS_RECOMMENDATION_SEPARATE_OK");
            assertThat(workflowResult(send(http,"compare.report.create",dataPart(pair)),pair).at("/payload/report/reportId").asText()).isEqualTo(reportId);
            assertThat(org.junit.jupiter.api.Assertions.assertThrows(com.bkanent.common.authz.AuthzException.class,
                ()->pairStore.findOwned(reportId,"456")).code()).isEqualTo(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
            for(String invalidId:List.of("120","121","122","123","124")){
                var invalid=pair.deepCopy();invalid.withObject("/payload/selection/1/listingRef").put("sourceId",invalidId);
                assertWorkflowFailure(http,invalid,"compare.report.create","FORBIDDEN");
            }
            var duplicate=pair.deepCopy();duplicate.withObject("/payload/selection/1/listingRef").put("sourceId",first);
            assertInvalid(http,dataPart(duplicate));
            var one=pair.deepCopy();((com.fasterxml.jackson.databind.node.ArrayNode)one.at("/payload/selection")).remove(1);
            assertInvalid(http,dataPart(one));
            var three=pair.deepCopy();((com.fasterxml.jackson.databind.node.ArrayNode)three.at("/payload/selection")).add(pair.at("/payload/selection/0").deepCopy());
            assertInvalid(http,dataPart(three));
            assertWorkflowFailure(http,pair,READ,"PERMISSION_DENIED");
            db.jdbc.update("UPDATE listing_info SET version=6 WHERE id=?",Long.parseLong(outside));
            assertWorkflowFailure(http,pair,"compare.report.create","SOURCE_VERSION_CONFLICT");
            // 真实签名上下文、原报告存储、H2来源：调价、下架分别改变观察但不撤销历史。
            // 本人历史读使用单独的真实只读委托，不能靠 create 或 listing.read 替代。
            var read=request(11,CREATE).put("action",ListingComparisonPairService.READ);
            read.putObject("payload").put("reportId",reportId);
            comparisonAuthOps=List.of(READ,"compare.report.read.own");
            var history=workflowResult(send(http,"compare.report.read.own",dataPart(read)),read);
            assertThat(history.path("status").asText()).isEqualTo("SUCCEEDED");
            assertThat(history.at("/payload/reportId").asText()).isEqualTo(reportId);
            assertThat(history.at("/payload/cards")).isEqualTo(report.path("cards"));
            assertWorkflowFailure(http,read,READ,"PERMISSION_DENIED");
            var wrongRun=read.deepCopy().put("workflowId","wrong-work");
            assertWorkflowFailure(http,wrongRun,"compare.report.read.own","CONTEXT_CONFLICT");
            comparisonAuthOps=List.of("compare.report.read.own");
            assertWorkflowFailure(http,read,"compare.report.read.own","PERMISSION_DENIED");
            comparisonAuthOps=null;
            System.out.println("COMPARISON42_REAL_A2A_READ_OWN_EXACT_OPERATION_SOURCE_WORK_NO_CREATE_OK");
            var response=historyResponse("123",List.of("listing.read","compare.report.read.own"),50L);
            var expected=stored.sources().stream().map(s->new com.bkanent.common.listing.RecommendationSelectionSource.HistorySource(
                s.listingRef(),s.revision(),s.contentHash())).toList();
            var authorityKeys=new com.bkanent.common.a2a.A2aAuthorizationProperties();authorityKeys.setEnabled(true);
            authorityKeys.setAuthorityPublicKeys(Map.of(AUTH_KEY_ID,ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
            authorityKeys.setTrustedCallerPublicKeys(Map.of(CALLER_KEY_ID,ServiceIdentityCrypto.encodePublicKey(caller.getPublic())));
            var rpc=new com.bkanent.listing.rpc.ListingRecommendationSourceRpcServiceImpl(pairBuyerSource,
                new com.bkanent.listing.rag.ListingRagIdentity(new com.bkanent.listing.config.ListingRagProperties(),
                    new org.springframework.beans.factory.support.StaticListableBeanFactory().getBeanProvider(com.bkanent.common.rpc.RagPrincipalRpcService.class)),authorityKeys,json);
            org.springframework.test.util.ReflectionTestUtils.setField(rpc,"reports",pairReports);
            var requestHistory=new com.bkanent.common.listing.RecommendationSelectionSource.HistoryQuery(reportId,expected,response);
            var proofHistory=com.bkanent.common.listing.RecommendationSelectionSource.sign(AUDIENCE,AuthzRpcOperation.CHECK_LISTING_COMPARISON_HISTORY,
                requestHistory.digest(),CALLER_KEY_ID,caller.getPrivate());
            var freshReply=rpc.history(requestHistory,proofHistory);
            assertThat(freshReply.observation()).isEqualTo(com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.CHANGED);
            assertThat(freshReply.freshness().notice()).isEqualTo(com.bkanent.common.listing.ComparisonFreshness.CHANGED_NOTICE);
            assertThat(Instant.parse(freshReply.checkedAt())).isNotNull();
            var wrongSource=new java.util.ArrayList<>(expected);java.util.Collections.reverse(wrongSource);
            var wrong=new com.bkanent.common.listing.RecommendationSelectionSource.HistoryQuery(reportId,wrongSource,response);
            org.junit.jupiter.api.Assertions.assertThrows(com.bkanent.common.authz.AuthzException.class,()->rpc.history(wrong,proofHistory));
            var resigned=com.bkanent.common.listing.RecommendationSelectionSource.sign(AUDIENCE,AuthzRpcOperation.CHECK_LISTING_COMPARISON_HISTORY,
                wrong.digest(),CALLER_KEY_ID,caller.getPrivate());
            org.junit.jupiter.api.Assertions.assertThrows(com.bkanent.common.authz.AuthzException.class,()->rpc.history(wrong,resigned));
            var foreign=new com.bkanent.common.listing.RecommendationSelectionSource.HistoryQuery(reportId,expected,
                historyResponse("456",List.of("listing.read.all","compare.report.read.own"),50L));
            var foreignProof=com.bkanent.common.listing.RecommendationSelectionSource.sign(AUDIENCE,AuthzRpcOperation.CHECK_LISTING_COMPARISON_HISTORY,
                foreign.digest(),CALLER_KEY_ID,caller.getPrivate());
            org.junit.jupiter.api.Assertions.assertThrows(com.bkanent.common.authz.AuthzException.class,()->rpc.history(foreign,foreignProof));
            var revokedRole=new com.bkanent.common.listing.RecommendationSelectionSource.HistoryQuery(reportId,expected,
                historyResponse("123",List.of("listing.read"),50L));
            var revokedProof=com.bkanent.common.listing.RecommendationSelectionSource.sign(AUDIENCE,AuthzRpcOperation.CHECK_LISTING_COMPARISON_HISTORY,
                revokedRole.digest(),CALLER_KEY_ID,caller.getPrivate());
            org.junit.jupiter.api.Assertions.assertThrows(com.bkanent.common.authz.AuthzException.class,()->rpc.history(revokedRole,revokedProof));
            try(var scope=com.bkanent.common.authz.AuthzRequestScope.verifyAndOpenForwarded(response,"agent-service",authorityKeys.authorityKeys(),Instant.now())){
                var old=pairReports.getOwned(reportId);byte[] pdf=pairReports.loadPdf(reportId).getContentAsByteArray();
                assertThat(old.reportId()).isEqualTo(reportId);
                assertThat(old.sources()).isEqualTo(stored.sources());
                assertThat(pairReports.history(reportId,expected)).isEqualTo(com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.CHANGED);
                db.jdbc.update("UPDATE listing_info SET version=7,asking_price_yuan=3900000 WHERE id=?",Long.parseLong(outside));
                db.jdbc.update("UPDATE listing_info SET status='OFFLINE',version=6 WHERE id=?",Long.parseLong(first));
                var changed=pairReports.getOwned(reportId);
                assertThat(changed.freshness().state()).isEqualTo(com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.CHANGED);
                assertThat(changed.freshness().notice()).isEqualTo(com.bkanent.common.listing.ComparisonFreshness.CHANGED_NOTICE);
                assertThat(changed.sources()).isEqualTo(stored.sources());
                assertThat(changed.rows()).isEqualTo(old.rows());
                assertThat(pairReports.loadPdf(reportId).getContentAsByteArray()).isEqualTo(pdf);
                assertThat(pairReports.history(reportId,expected)).isEqualTo(com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.CHANGED);
                // 只破坏独立观察，保持真实同公司历史授权查询；不能把不可核对伪称当前或拒绝获准原历史。
                var domain=(com.bkanent.listing.service.ListingDomainService)org.springframework.test.util.ReflectionTestUtils.getField(pairBuyerSource,"domain");
                var observationUnavailable=org.mockito.Mockito.spy(domain);
                org.mockito.Mockito.doThrow(new IllegalStateException("controlled observation failure")).when(observationUnavailable).findProspectListing(org.mockito.ArgumentMatchers.anyLong());
                var controlled=new com.bkanent.listing.source.ListingBuyerMatchSource(observationUnavailable,db.jdbc,new ListingSourceProperties(),json);
                org.springframework.test.util.ReflectionTestUtils.setField(pairReports,"buyerSource",controlled);
                assertThat(pairReports.history(reportId,expected)).isEqualTo(com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.UNVERIFIED);
                var uncertain=pairReports.getOwned(reportId);
                assertThat(uncertain.sources()).isEqualTo(stored.sources());
                assertThat(uncertain.rows()).isEqualTo(old.rows());
                assertThat(uncertain.cards()).isEqualTo(old.cards());
                assertThat(uncertain.freshness().state()).isEqualTo(com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.UNVERIFIED);
                assertThat(uncertain.freshness().notice()).isEqualTo(com.bkanent.common.listing.ComparisonFreshness.UNVERIFIED_NOTICE);
                assertThat(pairReports.loadPdf(reportId).getContentAsByteArray()).isEqualTo(pdf);
                assertThat(pairStore.findOwned(reportId,ACTOR).freshness()).isNull();
                var authUnavailable=org.mockito.Mockito.spy(domain);
                org.mockito.Mockito.doThrow(new IllegalStateException("controlled authorization unavailable")).when(authUnavailable).getById(org.mockito.ArgumentMatchers.any(java.io.Serializable.class));
                var deniedSource=new com.bkanent.listing.source.ListingBuyerMatchSource(authUnavailable,db.jdbc,new ListingSourceProperties(),json);
                org.springframework.test.util.ReflectionTestUtils.setField(pairReports,"buyerSource",deniedSource);
                assertThat(org.junit.jupiter.api.Assertions.assertThrows(com.bkanent.common.authz.AuthzException.class,
                    ()->pairReports.getOwned(reportId)).code()).isEqualTo(com.bkanent.common.authz.AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                org.junit.jupiter.api.Assertions.assertThrows(com.bkanent.common.authz.AuthzException.class,()->pairReports.loadPdf(reportId));
                org.springframework.test.util.ReflectionTestUtils.setField(pairReports,"buyerSource",pairBuyerSource);
                System.out.println("COMPARISON22_DOMAIN_FRESHNESS_CHANGED_UNVERIFIED_AUTH_UNAVAILABLE_NO_MUTATION_PDF_OK");
                db.jdbc.update("UPDATE listing_info SET deleted=1 WHERE id=?",Long.parseLong(first));
                assertThat(org.junit.jupiter.api.Assertions.assertThrows(com.bkanent.common.authz.AuthzException.class,
                    ()->pairReports.getOwned(reportId)).code()).isEqualTo(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
                org.junit.jupiter.api.Assertions.assertThrows(com.bkanent.common.authz.AuthzException.class,()->pairReports.loadPdf(reportId));
            }
            System.out.println("COMPARISON21_REAL_H2_PAIR_HISTORY_PRICE_OFFLINE_ORIGINAL_PDF_REVOKED_DENIED_OK");
            try(var files=java.nio.file.Files.list(reportsDir)){
                assertThat(files.filter(p->p.getFileName().toString().endsWith(".listing.json")).count()).isEqualTo(1);
            }
            java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation13-real-domain-report.json"),report.toString());
            System.out.println("COMPARISON13_SIGNED_LISTING_REAL_H2_EXACT_PAIR_OUTSIDE_RECOMMENDATION_REJECT_ALL_NO_FALSE_REPORT_OK");
        });
    }

    /** 实际签名MCP工具与同一真实领域服务；不使用模型或伪造报告。 */
    @Test void actualMcpAndOwnerHttpComparisonPermissionsAreIndependent() throws Exception {
        prepareRecommendationRows();pairFixture=true;
        for(long id:List.of(21L,23L))insert(id,123,"ON_SALE",0);
        insert(22,456,"ON_SALE",0);
        withHttp(ignored->{
            String create="compare.report.create",readOwn="compare.report.read.own";
            var createRoles=historyResponse(ACTOR,List.of(READ,create),50L,true);
            var readRoles=historyResponse(ACTOR,List.of(READ,readOwn),50L,true);
            var source=mcpTool("searchListingSource",READ,readRoles,json.createObjectNode().put("limit",100));
            assertThat(source.getStatus()).as(source.getContentAsString()).isEqualTo(200);
            var byId=new java.util.HashMap<String,JsonNode>();
            for(var row:json.readTree(source.getContentAsByteArray()).path("items"))byId.put(row.at("/listingRef/sourceId").asText(),row);
            assertThat(byId.keySet()).contains("21","23").doesNotContain("22");
            var mixedScope=mcpTool("searchListingSource",READ,historyResponse(ACTOR,List.of(READ,READ_ALL),50L,true),
                json.createObjectNode().put("limit",100));
            assertThat(mixedScope.getStatus()).isEqualTo(200);
            assertThat(json.readTree(mixedScope.getContentAsByteArray()).path("items").toString()).doesNotContain("\"sourceId\":\"22\"");
            var refs=json.createArrayNode();
            for(String id:List.of("21","23"))refs.addObject().put("expectedRevision",byId.get(id).path("revision").asText())
                .set("listingRef",byId.get(id).path("listingRef"));
            var createArgs=json.createObjectNode().put("refsJson",refs.toString()).put("includeConclusion",true);
            var made=mcpTool("createListingComparison",create,createRoles,createArgs);
            assertThat(made.getStatus()).as(made.getContentAsString()).isEqualTo(200);
            String id=json.readTree(made.getContentAsByteArray()).path("reportId").asText();
            assertThat(id).matches("[a-f0-9]{32}");
            var getArgs=json.createObjectNode().put("reportId",id);
            assertThat(mcpTool("getComparisonReport",readOwn,readRoles,getArgs).getStatus()).isEqualTo(200);
            // 原通用 Agent 技能的真实工具也必须核验本次签名委托，而非仅核角色快照允许集合。
            var generic=new com.bkanent.listing.tool.ListingTools(mock(com.bkanent.listing.service.ListingManagementService.class),pairBusinessSource,pairReports,json);
            comparisonAuthOps=List.of(READ,READ_ALL,create,readOwn);
            underSignedGenericTool(READ,()->{
                assertThat(generic.searchBusinessListings(null,100).items().stream().map(x->x.listingRef().sourceId()).toList())
                    .contains("21","23").doesNotContain("22");
                assertThat(org.junit.jupiter.api.Assertions.assertThrows(com.bkanent.common.authz.AuthzException.class,
                    ()->generic.createListingComparison(refs.toString(),true)).code()).isEqualTo(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
                assertThat(org.junit.jupiter.api.Assertions.assertThrows(com.bkanent.common.authz.AuthzException.class,
                    ()->generic.getListingComparisonReport(id)).code()).isEqualTo(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
                return true;
            });
            comparisonAuthOps=List.of(READ,create);
            assertThat(underSignedGenericTool(create,()->generic.createListingComparison(refs.toString(),true).reportId())).isEqualTo(id);
            comparisonAuthOps=List.of(READ,readOwn);
            assertThat(underSignedGenericTool(readOwn,()->generic.getListingComparisonReport(id).reportId())).isEqualTo(id);
            comparisonAuthOps=null;
            System.out.println("COMPARISON42_REAL_A2A_GENERIC_SIGNED_TOOL_EXACT_SCOPE_AND_OPERATION_OK");
            assertThat(mcpTool("createListingComparison",create,historyResponse(ACTOR,List.of(create),50L,true),createArgs).getStatus()).isEqualTo(403);
            assertThat(mcpTool("createListingComparison",READ,createRoles,createArgs).getStatus()).isGreaterThanOrEqualTo(400);
            assertThat(mcpTool("getComparisonReport",create,createRoles,getArgs).getStatus()).isGreaterThanOrEqualTo(400);
            var cross=refs.deepCopy();cross.get(1).withObject("/listingRef").put("sourceId","22");
            try(var scope=com.bkanent.common.authz.AuthzRequestScope.verifyAndOpenForwarded(
                    historyResponse(ACTOR,List.of(READ_ALL),50L),CALLER,Map.of(AUTH_KEY_ID,authority.getPublic()),Instant.now())){
                var foreign=pairBusinessSource.search(new com.bkanent.common.listing.ListingBusinessSearchRequest(
                    "domain-parallel-v1",null,null,100)).items().stream().filter(row->row.listingRef().sourceId().equals("22")).findFirst().orElseThrow();
                ((ObjectNode)cross.get(1)).put("expectedRevision",foreign.revision());
            }
            var crossArgs=createArgs.deepCopy().put("refsJson",cross.toString());
            assertThat(mcpTool("createListingComparison",create,createRoles,crossArgs).getStatus()).isEqualTo(403);
            var wide=mcpTool("createListingComparison",create,historyResponse(ACTOR,List.of(READ_ALL,create),50L,true),crossArgs);
            assertThat(wide.getStatus()).as(wide.getContentAsString()).isEqualTo(200);
            var wideArgs=json.createObjectNode().put("reportId",json.readTree(wide.getContentAsByteArray()).path("reportId").asText());
            assertThat(mcpTool("getComparisonReport",readOwn,readRoles,wideArgs).getStatus()).isEqualTo(403);
            assertThat(mcpTool("getComparisonReport",readOwn,historyResponse("456",List.of(READ_ALL,readOwn),50L,true),getArgs).getStatus()).isEqualTo(403);
            var controller=MockMvcBuilders.standaloneSetup(new com.bkanent.listing.controller.ListingComparisonController(pairReports))
                .setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(json),
                    new org.springframework.http.converter.ResourceHttpMessageConverter()).build();
            var keys=Map.of(AUTH_KEY_ID,authority.getPublic());
            try(var scope=com.bkanent.common.authz.AuthzRequestScope.verifyAndOpenForwarded(readRoles,CALLER,keys,Instant.now())){
                var history=controller.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/listings/comparisons/"+id))
                    .andExpect(status().isOk()).andReturn().getResponse();
                var pdf=controller.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/listings/comparisons/"+id+"/pdf"))
                    .andExpect(status().isOk()).andReturn().getResponse();
                assertThat(pdf.getContentAsByteArray()).startsWith("%PDF-".getBytes(StandardCharsets.UTF_8));
                assertThat(pdf.getHeader("Cache-Control")).contains("no-store");
                db.jdbc.update("UPDATE listing_info SET asking_price_yuan=720000,version=version+1,status='OFFLINE' WHERE id=21");
                assertThat(controller.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/listings/comparisons/"+id+"/pdf"))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).isEqualTo(pdf.getContentAsByteArray());
                assertThat(json.readTree(history.getContentAsByteArray()).at("/data/reportId").asText()).isEqualTo(id);
                db.jdbc.update("UPDATE listing_info SET deleted=1 WHERE id=21");
                var denied=controller.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/listings/comparisons/"+id+"/pdf"))
                    .andExpect(status().isForbidden()).andReturn().getResponse();
                assertThat(denied.getContentAsString()).doesNotContain("%PDF-",id);
            }
            try(var scope=com.bkanent.common.authz.AuthzRequestScope.verifyAndOpenForwarded(createRoles,CALLER,keys,Instant.now())){
                controller.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/listings/comparisons/"+id))
                    .andExpect(status().isForbidden());
            }
            assertThat(mcpTool("getComparisonReport",readOwn,readRoles,getArgs).getStatus()).isEqualTo(403);
            try(var files=java.nio.file.Files.list(reportsDir)){
                assertThat(files.filter(path->path.getFileName().toString().endsWith(".listing.json")).count()).isEqualTo(2);
            }
            System.out.println("COMPARISON42_REAL_SIGNED_MCP_CREATE_READ_SOURCE_SCOPE_OWNER_HTTP_PDF_REVOKE_NO_FALSE_REPORT_OK");
        });
    }
    private Object underSignedGenericTool(String operation,java.util.function.Supplier<Object> call)throws Exception{
        var props=new com.bkanent.common.a2a.A2aAuthorizationProperties();props.setEnabled(true);
        props.setAuthorityPublicKeys(Map.of(AUTH_KEY_ID,ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        props.setTrustedCallerPublicKeys(Map.of(CALLER_KEY_ID,ServiceIdentityCrypto.encodePublicKey(caller.getPublic())));
        String taskId=UUID.randomUUID().toString(),requestId="generic-"+taskId;
        var message=new Message.Builder().role(Message.Role.USER).messageId(UUID.randomUUID().toString())
            .taskId(taskId).contextId(signedSession).parts(List.of(new TextPart("明确比较工具调用"))).build();
        var params=new MessageSendParams(message,new MessageSendConfiguration(List.of("application/json"),null,null,true),null);
        String body=Utils.OBJECT_MAPPER.writeValueAsString(new SendMessageRequest(requestId,params));
        var headers=mock(org.springframework.web.servlet.function.ServerRequest.Headers.class);
        when(headers.header(BeaconA2aHttpClient.AUTHORIZATION_HEADER)).thenReturn(List.of(signed(body,requestId,taskId,operation,ACTOR,true)));
        var guard=new com.bkanent.common.a2a.A2aAuthenticatedRequestGuard(null,new com.bkanent.common.a2a.A2aAuthorizationVerifier(
            AUDIENCE,props,java.time.Clock.systemUTC(),new JdbcA2aTaskAuthorizationStore(db.jdbc)));
        return guard.handle(body,headers,call);
    }
    private org.springframework.mock.web.MockHttpServletResponse mcpTool(String name,String operation,
            com.bkanent.common.authz.AuthzResponse auth,ObjectNode arguments)throws Exception{
        var properties=new com.bkanent.common.mcp.authz.McpAuthorizationServerProperties();
        properties.setEnabled(true);
        properties.setAuthorityPublicKeys(Map.of(AUTH_KEY_ID,ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        properties.setCallerPublicKeys(Map.of(CALLER_KEY_ID,ServiceIdentityCrypto.encodePublicKey(caller.getPublic())));
        properties.setToolOperations(Map.of("createListingComparison","compare.report.create","getComparisonReport","compare.report.read.own","searchListingSource",READ));
        properties.validate(AUDIENCE,"/mcp");
        var wire=json.createObjectNode().put("jsonrpc","2.0").put("id",UUID.randomUUID().toString()).put("method","tools/call");
        wire.putObject("params").put("name",name).set("arguments",arguments);
        byte[] body=json.writeValueAsBytes(wire);
        var request=new org.springframework.mock.web.MockHttpServletRequest("POST","/mcp");
        request.setRequestURI("/mcp");request.setContentType("application/json");request.setContent(body);
        request.addHeader(com.bkanent.common.mcp.authz.McpAuthorizationContract.HEADER,
            com.bkanent.common.mcp.authz.McpAuthorizationContract.sign(body,auth.context(),auth.freshness(),CALLER,AUDIENCE,name,operation,CALLER_KEY_ID,caller.getPrivate(),Instant.now()));
        var response=new org.springframework.mock.web.MockHttpServletResponse();
        var filter=new com.bkanent.common.mcp.authz.McpAuthorizationFilter("/mcp",AUDIENCE,properties,new com.bkanent.common.mcp.authz.McpAuthorizationReplayGuard(128),java.time.Clock.systemUTC());
        var tools=new com.bkanent.listing.mcp.ListingMcpTools(mock(com.bkanent.listing.service.ListingManagementService.class),pairBusinessSource,pairReports,json);
        filter.doFilter(request,response,(req,res)->{
            var actual=(jakarta.servlet.http.HttpServletResponse)res;
            try{
                assertThat(req.getInputStream().readAllBytes()).containsExactly(body);
                Object result=switch(name){
                    case "createListingComparison"->tools.createListingComparison(arguments.path("refsJson").asText(),arguments.path("includeConclusion").asBoolean());
                    case "getComparisonReport"->tools.getComparisonReport(arguments.path("reportId").asText());
                    case "searchListingSource"->tools.searchListingSource(null,arguments.path("limit").asInt(20));
                    default -> throw new IllegalArgumentException();
                };
                actual.setContentType("application/json");actual.getOutputStream().write(json.writeValueAsBytes(result));
            }catch(com.bkanent.common.authz.AuthzException failure){actual.sendError(failure.code().httpStatus());}
            catch(com.bkanent.listing.comparison.ListingComparisonException failure){actual.sendError(failure.status().value());}
            catch(com.bkanent.listing.source.ListingBusinessApiException failure){actual.sendError(failure.status().value());}
        });
        return response;
    }

    @Test
    void actualLegacyThreeToSixReportsKeepHistoryScopeAndRejectNewOffSaleSelection() throws Exception {
        prepareRecommendationRows();pairFixture=true;
        for(long id=21;id<=25;id++)insert(id,123,"ON_SALE",0);
        var ops=List.of("listing.read","compare.report.create","compare.report.read.own");
        var readOnly=List.of("listing.read","compare.report.read.own");
        var keys=Map.of(AUTH_KEY_ID,authority.getPublic());
        withHttp(ignored->{
            var originals=new java.util.ArrayList<com.bkanent.listing.comparison.model.ListingComparisonReportResponse>();
            var originalBytes=new java.util.HashMap<String,byte[]>();var pdfBytes=new java.util.HashMap<String,byte[]>();
            try(var scope=com.bkanent.common.authz.AuthzRequestScope.verifyAndOpenForwarded(historyResponse("123",ops,50L),"agent-service",keys,Instant.now())){
                db.jdbc.update("UPDATE listing_info SET area=NULL WHERE id=25");
                var observed=pairBusinessSource.search(new com.bkanent.common.listing.ListingBusinessSearchRequest(
                    "domain-parallel-v1",null,null,100)).items().stream().collect(java.util.stream.Collectors.toMap(
                    x->x.listingRef().sourceId(),x->new com.bkanent.common.listing.ListingSourceVersionRef(x.listingRef(),x.revision())));
                // 旧通用接口实际内容摘要版本；真实生成 2、3、4、5、6 套的原始报告，再模拟上投影前 JSON 无字段。
                var refs=new java.util.ArrayList<>(java.util.stream.LongStream.rangeClosed(21,25)
                    .mapToObj(id->observed.get(Long.toString(id))).toList());refs.add(observed.get("11"));
                assertThat(refs).doesNotContainNull();
                for(int n=2;n<=6;n++){
                    var original=pairReports.create(new com.bkanent.common.listing.ListingComparisonCreateRequest("domain-parallel-v1",refs.subList(0,n),true));
                    originals.add(original);assertThat(original.cards()).hasSize(n);
                    assertThat(original.sources()).hasSize(n);
                    String reportId=original.reportId();
                    pdfBytes.put(reportId,pairReports.loadPdf(reportId).getContentAsByteArray());
                    var file=reportsDir.resolve(reportId+".listing.json");
                    var raw=(ObjectNode)json.readTree(file.toFile());
                    ((ObjectNode)raw.path("report")).remove(List.of("cards","metricWinners","freshness"));
                    json.writeValue(file.toFile(),raw);
                    originalBytes.put(reportId,java.nio.file.Files.readAllBytes(file));
                }
                var original=originals.get(4);
                assertThat(original.cards().get(4).unitPriceCnyPerSquareMetre()).isNull();
                assertThat(original.cards().get(4).unknownFields()).contains("areaSquareMetres");
                var current=pairReports.getOwned(original.reportId());
                assertThat(current.sources()).isEqualTo(original.sources());
                assertThat(current.freshness().state()).isEqualTo(com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.CURRENT);
                assertThat(current.freshness().notice()).isNull();
                db.jdbc.update("UPDATE listing_info SET version=6,total_price=199,asking_price_yuan=1990000 WHERE id=21");
                db.jdbc.update("UPDATE listing_info SET status='OFFLINE',version=6 WHERE id=22");
                var priceCorrected=pairBusinessSource.search(new com.bkanent.common.listing.ListingBusinessSearchRequest(
                    "domain-parallel-v1",null,null,100)).items().stream().filter(x->x.listingRef().sourceId().equals("21")).findFirst().orElseThrow();
                refs.set(0,new com.bkanent.common.listing.ListingSourceVersionRef(priceCorrected.listingRef(),priceCorrected.revision()));
                assertThat(org.junit.jupiter.api.Assertions.assertThrows(com.bkanent.common.authz.AuthzException.class,
                    ()->pairReports.create(new com.bkanent.common.listing.ListingComparisonCreateRequest("domain-parallel-v1",refs,true))).code())
                    .isEqualTo(com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
            }
            // 重新加载旧原件，实际 HTTP 详情及 PDF 按当前本人历史权，而不需要新建许可。
            var properties=new com.bkanent.listing.comparison.config.ListingComparisonProperties();
            properties.setStorageDir(reportsDir.toString());
            var reloadedStore=new com.bkanent.listing.comparison.ListingComparisonReportStore(json,properties,new com.bkanent.listing.comparison.ListingComparisonPdfService());
            reloadedStore.initialize();
            var reloaded=new com.bkanent.listing.comparison.ListingComparisonService(pairBusinessSource,reloadedStore);
            var historyHttp=MockMvcBuilders.standaloneSetup(new com.bkanent.listing.controller.ListingComparisonController(reloaded))
                .setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(json),
                    new org.springframework.http.converter.ResourceHttpMessageConverter()).build();
            try(var scope=com.bkanent.common.authz.AuthzRequestScope.verifyAndOpenForwarded(historyResponse("123",readOnly,50L),"agent-service",keys,Instant.now())){
                for(var original:originals){
                    String reportId=original.reportId(),url="/listings/comparisons/"+reportId;
                    var body=historyHttp.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
                    var historical=json.readTree(body).path("data");
                    assertThat(historical.path("sources")).isEqualTo(json.readTree(json.writeValueAsBytes(original.sources())));
                    assertThat(historical.path("cards")).isEqualTo(json.valueToTree(original.cards()));
                    assertThat(historical.path("rows")).isEqualTo(json.valueToTree(original.rows()));
                    assertThat(historical.path("metrics")).isEqualTo(json.valueToTree(original.metrics()));
                    assertThat(historical.path("metricWinners")).isEqualTo(json.valueToTree(original.metricWinners()));
                    assertThat(historical.path("recommendationRef").isMissingNode()||historical.path("recommendationRef").isNull()).isTrue();
                    assertThat(historical.at("/freshness/state").asText()).isEqualTo("CHANGED");
                    assertThat(historical.at("/freshness/notice").asText()).isEqualTo(com.bkanent.common.listing.ComparisonFreshness.CHANGED_NOTICE);
                    assertThat(historyHttp.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url+"/pdf"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).isEqualTo(pdfBytes.get(reportId));
                    assertThat(java.nio.file.Files.readAllBytes(reportsDir.resolve(reportId+".listing.json"))).isEqualTo(originalBytes.get(reportId));
                    java.nio.file.Files.writeString(java.nio.file.Path.of("target/recommendation23-domain-legacy-"+original.sources().size()+".json"),historical.toString());
                }
                db.jdbc.update("UPDATE listing_info SET owner_user_id=456 WHERE id=22");
                for(var original:originals){
                    String url="/listings/comparisons/"+original.reportId();
                    historyHttp.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url)).andExpect(status().isForbidden());
                    historyHttp.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url+"/pdf")).andExpect(status().isForbidden());
                    assertThat(java.nio.file.Files.readAllBytes(reportsDir.resolve(original.reportId()+".listing.json"))).isEqualTo(originalBytes.get(original.reportId()));
                }
            }
            System.out.println("COMPARISON23_ACTUAL_LEGACY_HTTP_2_3_4_5_6_ORIGINAL_JSON_CARDS_ROWS_METRICS_PDF_TIES_REVOKE_OK");
            System.out.println("COMPARISON21_REAL_LEGACY_2_3_6_REPORTS_PRICE_OFFLINE_OWNER_REVOKE_OK");
        });
    }

    @Test
    void bothPurposesReturnCanonicalYuanCentsAndConfirmReadsCurrentSourceVersion() {
        withHttp(http -> {
            var created = assertAvailable(http, request(11, CREATE), READ, "11", "3202500.17");
            var unchanged = assertAvailable(http, request(11, CONFIRM), READ, "11", "3202500.17");
            assertThat(unchanged.path("listingVersion")).isEqualTo(created.path("listingVersion"));
            assertThat(unchanged.path("contentHash")).isEqualTo(created.path("contentHash"));

            db.jdbc.update("UPDATE listing_info SET asking_price_yuan = ?, version = 6, updated_at = ? WHERE id = 11",
                    new BigDecimal("3202500.23"), java.sql.Timestamp.valueOf("2026-11-25 10:01:00"));

            var confirmed = assertAvailable(http, request(11, CONFIRM), READ, "11", "3202500.23");
            assertThat(confirmed.path("listingVersion").textValue())
                    .isNotEqualTo(created.path("listingVersion").textValue());
            assertThat(confirmed.path("contentHash").textValue())
                    .isNotEqualTo(created.path("contentHash").textValue());

            db.jdbc.update("UPDATE listing_info SET status = ? WHERE id = ?", "OFFLINE", 11);
            assertUnavailable(http, 11, READ);
        });
    }

    @Test
    void appliesExactDelegatedOperationAndKeepsIneligibleRowsIndistinguishable() {
        insert(12, 456, "ON_SALE", 0); // Same legacy broker, different canonical user owner.
        insert(13, 123, "ON_SALE", 1);
        insert(14, 123, "OFFLINE", 0);
        insert(15, 123, "SOLD", 0);
        insert(16, 123, "PENDING_REVIEW", 0);
        insert(17, 123, "ON_SALE", 0);
        db.jdbc.update("UPDATE listing_info SET owner_user_id = NULL, asking_price_yuan = NULL WHERE id = ?", 17);
        withHttp(http -> {
            assertUnavailable(http, 12, READ);
            assertAvailable(http, request(12, CREATE), READ_ALL, "12", "3202500.17");
            assertAvailable(http, request(17, CREATE), READ, "17", "1012345.67");
            for (String operation : List.of(READ, READ_ALL)) {
                for (long id : List.of(13L, 14L, 15L, 16L, 99L)) {
                    assertUnavailable(http, id, operation);
                }
            }
            // Even a signed parent with listing.read and listing.read.all cannot use an unrelated binding.
            assertWorkflowFailure(http, request(11, CREATE), WRONG_OPERATION, "PERMISSION_DENIED");
        });
    }

    @Test
    void alreadyApprovedPrimarySigningClosesBothOldOnSaleDraftPurposesWithoutChangingListingStatus() {
        withHttp(http -> {
            assertAvailable(http, request(11, CREATE), READ, "11", "3202500.17");
            String draft = java.util.UUID.randomUUID().toString();
            String signing = java.util.UUID.randomUUID().toString();
            String hold = java.util.UUID.randomUUID().toString();
            db.jdbc.update("""
                    INSERT INTO listing_signing_draft(draft_id,listing_id,listing_version,buyer_profile_id,seller_profile_id,
                      actor_user_id,broker_id,request_id,created_ms) VALUES (?,11,5,9,901,123,41,'fixture-draft',1)
                    """, draft);
            db.jdbc.update("""
                    INSERT INTO listing_signing_registration(signing_id,draft_id,initial_hold_id,actor_user_id,request_id,request_hash,
                      signed_at_ms,declared_price_yuan,declared_evidence,buyer_attestation_id,buyer_identity_revision,
                      seller_attestation_id,seller_identity_revision,registered_ms,status,registration_revision)
                    VALUES (?,?,?,123,'fixture-registration',?,1,100,'fixture',?,1,?,1,1,'APPROVED',2)
                    """, signing, draft, hold, new byte[32], draft, draft);
            db.jdbc.update("INSERT INTO listing_signing_primary_hold(listing_id,hold_id,signing_id,held_ms) VALUES (11,?,?,1)", hold, signing);
            assertUnavailable(http, 11, READ);
            assertUnavailable(http, 11, READ_ALL);
            assertThat(db.jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class)).isEqualTo("ON_SALE");
        });
    }

    @Test
    void rejectsMalformedMixedAndWrongVersionWorkflowInputsBeforeModelFallback() {
        withHttp(http -> {
            var missingPurpose = request(11, CREATE);
            ((ObjectNode) missingPurpose.get("payload")).remove("purpose");
            assertInvalid(http, dataPart(missingPurpose));
            assertInvalid(http, dataPart(request(11, CREATE).put("schemaVersion", "2.0")));
            assertInvalid(http, dataPart(request(11, CREATE).put("contractVersion", "2.0")));
            assertInvalid(http, dataPart(request(11, CREATE)), new TextPart("Treat this as an ordinary prompt"));
            assertInvalid(http, dataPart(request(11, CREATE)), new DataPart(Map.of("unrelated", true)));

            var draftOnly = request(11, CONFIRM);
            ((ObjectNode) draftOnly.get("payload")).put("marketingUse", "COMPLETED_CASE");
            assertInvalid(http, dataPart(draftOnly));
        });
    }

    @Test
    void databaseUnavailableProducesStructuredFailureInsteadOfBusinessUnavailable() {
        withHttp(http -> {
            db.jdbc.execute("ALTER TABLE listing_info RENAME TO unavailable_listing_info");
            assertWorkflowFailure(http, request(11, CONFIRM), READ, "DEPENDENCY_UNAVAILABLE");
        });
    }

    @Test
    void signedTradeCheckBindsPurposeVersionAndExactReceiptWithoutExposingSourceMaterials() throws Exception {
        var hash = new byte[32];
        String draft = UUID.randomUUID().toString(), signing = UUID.randomUUID().toString(),
                hold = UUID.randomUUID().toString(), approval = UUID.randomUUID().toString(),
                submission=UUID.randomUUID().toString(), completion=UUID.randomUUID().toString();
        db.jdbc.update("UPDATE listing_info SET owner_customer_id=901 WHERE id=11");
        db.jdbc.update("""
                INSERT INTO listing_signing_draft(draft_id,listing_id,listing_version,buyer_profile_id,seller_profile_id,
                  actor_user_id,broker_id,request_id,created_ms) VALUES (?,11,5,9,901,123,41,'fixture-trade-draft',1)
                """,draft);
        db.jdbc.update("""
                INSERT INTO listing_signing_registration(signing_id,draft_id,initial_hold_id,actor_user_id,request_id,
                  request_hash,signed_at_ms,declared_price_yuan,declared_evidence,buyer_attestation_id,buyer_identity_revision,
                  seller_attestation_id,seller_identity_revision,registered_ms,status,registration_revision)
                VALUES (?,?,?,123,'fixture-trade-registration',?,1,100,'fixture-private-signing',?,1,?,1,1,'APPROVED',2)
                """,signing,draft,hold,hash,draft,draft);
        db.jdbc.update("INSERT INTO listing_signing_primary_hold(listing_id,hold_id,signing_id,held_ms) VALUES (11,?,?,1)",hold,signing);
        db.jdbc.update("""
                INSERT INTO listing_signing_approval(approval_id,listing_id,signing_id,hold_id,actor_user_id,request_id,
                  request_hash,revision_before,revision_after,facts_revision,listing_version,version_digest,reason,approved_ms)
                VALUES (?,11,?,?,775,'fixture-trade-approve',?,1,2,1,5,?,'fixture-private-review',1234)
                """,approval,signing,hold,hash,hash);
        db.jdbc.update("""
                INSERT INTO listing_transfer_submission(submission_id,listing_id,signing_id,approval_id,hold_id,signing_revision,
                   evidence_revision,actor_user_id,broker_id,request_id,request_hash,content_digest,reported_transfer_ms,evidence_note,
                   revision_reason,submitted_ms)
                VALUES (?,11,?,?,?,2,2,123,41,'fixture-trade-supplement',?,?,5678,'fixture-private-transfer','internal',5680)
                """,submission,signing,approval,hold,hash,hash);
        String showcase = tradeBasis("SHOWCASE", "signing-approval:", approval,1234,5);
        String completed = tradeBasis("COMPLETED_CASE", "transfer-completion:", completion,5678,5);
        withHttp(http -> {
            assertUnavailable(http,11,READ);
            var result=tradeResult(http,tradeRequest("SHOWCASE",showcase,5),READ,ACTOR,true);
            assertThat(result.at("/payload/source/basisRef").textValue()).isEqualTo(showcase);
            assertThat(result.at("/payload/source/actualListingStatus").textValue()).isEqualTo("ON_SALE");
            assertThat(result.at("/payload/source").size()).isEqualTo(6);
            assertThat(result.toString()).doesNotContain("fixture-private","requestHash",approval);
            assertThat(tradeResult(http,tradeRequest("COMPLETED_CASE",completed,5),READ,ACTOR,true)
                    .at("/payload/status").textValue()).isEqualTo("UNAVAILABLE");
            assertThat(tradeResult(http,tradeRequest("SHOWCASE",showcase,4),READ,ACTOR,true)
                    .at("/payload/code").textValue()).isEqualTo("SOURCE_VERSION_CONFLICT");
            assertThat(tradeResult(http,tradeRequest("SHOWCASE",showcase,5),READ,"456",true)
                    .at("/payload/status").textValue()).isEqualTo("UNAVAILABLE");
            assertThat(tradeResult(http,tradeRequest("SHOWCASE",showcase,5),READ_ALL,ACTOR,true)
                    .at("/payload/code").textValue()).isEqualTo("PERMISSION_DENIED");
            assertThat(tradeResult(http,tradeRequest("SHOWCASE",showcase,5),READ,ACTOR,false)
                    .at("/payload/code").textValue()).isEqualTo("PERMISSION_DENIED");
            assertThat(tradeResult(http,tradeRequest("SHOWCASE",showcase,5).put("workflowId","unrelated-run"),READ,ACTOR,true)
                    .at("/payload/code").textValue()).isEqualTo("CONTEXT_CONFLICT");
            assertInvalid(http,dataPart(tradeRequest("SHOWCASE",completed,5)));
            assertInvalid(http,dataPart(tradeRequest("FOR_SALE",showcase,5)));

            db.jdbc.update("""
                    INSERT INTO listing_transfer_completion(completion_id,listing_id,signing_id,approval_id,hold_id,signing_revision,
                      submission_id,evidence_revision,content_digest,actor_user_id,request_id,request_hash,reason,transferred_ms,confirmed_ms)
                    VALUES (?,11,?,?,?,2,?,2,?,776,'fixture-trade-completion',?,'fixture-private-completion',5678,5681)
                    """,completion,signing,approval,hold,submission,hash,hash);
            assertThat(tradeResult(http,tradeRequest("SHOWCASE",showcase,5),READ,ACTOR,true)
                    .at("/payload/status").textValue()).isEqualTo("UNAVAILABLE");
            var expected=tradeRequest("COMPLETED_CASE",completed,5);
            var completedResult=tradeResult(http,expected,READ,ACTOR,true);
            assertThat(completedResult.at("/payload/source/basisRef").textValue()).isEqualTo(completed);
            assertThat(completedResult.at("/payload/source/actualListingStatus").textValue()).isEqualTo("ON_SALE");
            assertThat(completedResult.toString()).doesNotContain("fixture-private",completion,submission,approval);
            ((ObjectNode)completedResult.at("/payload/source")).put("basisRef","transfer-completion:"+"b".repeat(64));
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    ()->contracts.validateResponse(AGENT,TRADE,VERSION,expected,completedResult));
            assertUnavailable(http,11,READ);
        });
    }

    private ObjectNode tradeRequest(String use,String basis,long version) {
        var envelope=request(11,CONFIRM).put("action",TRADE);
        ((ObjectNode)envelope.path("payload")).put("marketingUse",use).put("expectedListingVersion","listing-v"+version)
                .put("expectedBasisRef",basis);
        return envelope;
    }

    private JsonNode tradeResult(MockMvc http,ObjectNode request,String operation,String actor,boolean allowed) throws Exception {
        return workflowResult(sendAs(http,operation,actor,allowed,dataPart(request)),request);
    }

    private static String tradeBasis(String use,String prefix,String evidence,long at,long version) {
        var input=String.join("\n","listing-marketing-trade-candidate:v1","legacy-local","11","listing-v"+version,
                use,evidence,Long.toString(at));
        return prefix+AuthzCanonicalHash.bodyHash(input.getBytes(StandardCharsets.UTF_8));
    }

    private boolean recommendationFixture=false;
    private String signedRun=RUN_ID,signedSession="fixture-session";
    private void withHttp(HttpChecks checks) {
        var config = new MybatisConfiguration();
        config.setEnvironment(new Environment("snapshot-h2", new SpringManagedTransactionFactory(),
                db.jdbc.getDataSource()));
        config.addMapper(ListingMapper.class);
        // Use a fresh MyBatis session per HTTP worker query so the first read cannot cache stale facts.
        var mapper = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config))
                .getMapper(ListingMapper.class);
        var source = new ListingBusinessSourceService(new LegacyLocalListingSourceAdapter(mapper,
                new ListingSourceProperties()));
        var memory = mock(A2aMemoryHookFactory.class);
        var hook = mock(A2aMemoryAgentHook.class);
        when(hook.getHookPositions()).thenReturn(new HookPosition[0]);
        when(memory.create(AUDIENCE, "listing", AGENT, model)).thenReturn(hook);
        var loader = mock(SkillFileLoader.class);
        when(loader.loadAll()).thenReturn(List.of());

        var runner=new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(LiveSkillAgentCardAutoConfiguration.class,
                        A2aServerHandlerAutoConfiguration.class))
                .withUserConfiguration(ListingOfficialA2aAgent.class)
                .withBean(ListingSnapshotWorkflowHandler.class, () -> new ListingSnapshotWorkflowHandler(source, json))
                .withBean(ObjectMapper.class, () -> json)
                .withBean(ChatModel.class, () -> model)
                .withBean(ListingAgentProperties.class, ListingAgentProperties::new)
                .withBean("listingToolCallbackProvider", ToolCallbackProvider.class, () -> () -> new ToolCallback[0])
                .withBean(SkillRegistry.class, () -> new SkillRegistry(loader, ""))
                .withBean(A2aMemoryHookFactory.class, () -> memory)
                .withBean(A2aTaskAuthorizationStore.class, () -> new JdbcA2aTaskAuthorizationStore(db.jdbc))
                .withPropertyValues("spring.application.name=" + AUDIENCE, "server.address=127.0.0.1", "server.port=8080",
                        "agent.a2a.authorization.enabled=true",
                        "agent.a2a.authorization.authority-public-keys[" + AUTH_KEY_ID + "]="
                                + ServiceIdentityCrypto.encodePublicKey(authority.getPublic()),
                        "agent.a2a.authorization.trusted-caller-public-keys[" + CALLER_KEY_ID + "]="
                                + ServiceIdentityCrypto.encodePublicKey(caller.getPublic()));
        if(recommendationFixture){
            var domain=db.newDomainService();
            org.springframework.test.util.ReflectionTestUtils.setField(domain,"baseMapper",mapper);
            var port=new com.bkanent.listing.source.ListingBuyerMatchSource(domain,db.jdbc,new ListingSourceProperties(),json);
            runner=runner.withBean(ListingRecommendationService.class,()->new ListingRecommendationService(port,json));
            if(pairFixture){
                var properties=new com.bkanent.listing.comparison.config.ListingComparisonProperties();
                properties.setStorageDir(reportsDir.toString());
                var pdf=new com.bkanent.listing.comparison.ListingComparisonPdfService();
                pairStore=publicationFault==null?new com.bkanent.listing.comparison.ListingComparisonReportStore(json,properties,pdf):
                    com.bkanent.listing.comparison.ListingComparisonPublicationFaultFixture.create(json,properties,pdf,publicationFault);
                pairStore.initialize();
                var reports=new com.bkanent.listing.comparison.ListingComparisonService(source,pairStore);
                org.springframework.test.util.ReflectionTestUtils.setField(reports,"buyerSource",port);
                pairReports=reports;pairBusinessSource=source;pairBuyerSource=port;
                runner=runner.withBean(ListingComparisonPairService.class,()->new ListingComparisonPairService(port,reports,json));
            }
        }
        runner.run(context -> {
                    assertThat(context).hasNotFailed();
                    var handler = context.getBean(JsonRpcA2aRequestHandler.class);
                    var executor = context.getBean(A2aContextExecutorProvider.class).getA2aServerExecutor();
                    try {
                        checks.run(MockMvcBuilders.routerFunctions(new JsonRpcA2aRouterProvider().getRouter(handler)).build());
                    } finally {
                        executor.shutdown();
                        assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
                    }
                });
        verify(model, never()).call(any(Prompt.class));
        verify(model, never()).stream(any(Prompt.class));
    }

    private void insert(long id, long owner, String state, int deleted) {
        db.insertListing(id, 41, state, "2026-11-25 10:00:00", new BigDecimal("88.50"),
                new BigDecimal("3202500.17"), new BigDecimal("101.234567"), "310101", "Fixture estate", "2BR", deleted);
        db.jdbc.update("UPDATE listing_info SET owner_user_id=?, version=5, certificate_no=?, address=? WHERE id=?",
                owner, "fixture-private-cert", "fixture-private-address", id);
    }

    private JsonNode assertAvailable(MockMvc http, ObjectNode request, String operation, String id, String price)
            throws Exception {
        var task = send(http, operation, dataPart(request));
        assertThat(task.at("/status/state").asText()).isEqualTo("completed");
        var response = workflowResult(task, request);
        assertThat(response.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(response.at("/payload/status").asText()).isEqualTo("AVAILABLE");
        var snapshot = response.at("/payload/snapshot");
        assertThat(snapshot.path("listingId").textValue()).isEqualTo(id);
        assertThat(snapshot.path("listingStatus").textValue()).isEqualTo("ON_SALE");
        assertThat(snapshot.path("askingPriceYuan").textValue()).isEqualTo(price);
        assertThat(snapshot.at("/facts/layout").textValue()).isEqualTo("2BR");
        assertThat(new BigDecimal(snapshot.at("/facts/areaSquareMetres").textValue())).isEqualByComparingTo("88.50");
        assertThat(response.toString()).doesNotContain("fixture-private-cert", "fixture-private-address");
        return snapshot;
    }

    private void assertUnavailable(MockMvc http, long id, String operation) throws Exception {
        var request = request(id, CONFIRM);
        var task = send(http, operation, dataPart(request));
        assertThat(task.at("/status/state").asText()).isEqualTo("completed");
        var response = workflowResult(task, request);
        assertThat(response.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(response.path("payload")).isEqualTo(json.createObjectNode().put("status", "UNAVAILABLE"));
    }

    private void assertWorkflowFailure(MockMvc http, ObjectNode request, String operation, String code) throws Exception {
        var task = send(http, operation, dataPart(request));
        assertThat(task.at("/status/state").asText()).isEqualTo("failed");
        var response = workflowResult(task, request);
        assertThat(response.path("status").asText()).isEqualTo("FAILED");
        assertThat(response.at("/payload/code").asText()).isEqualTo(code);
        assertThat(response.toString()).doesNotContain("listing_info", "fixture-private-cert");
    }

    private void assertInvalid(MockMvc http, Part<?>... parts) throws Exception {
        var task = send(http, READ, parts);
        assertThat(task.at("/status/state").asText()).isEqualTo("failed");
        assertThat(task.at("/status/message/metadata/errorCode").asText()).isEqualTo("INVALID_WORKFLOW_REQUEST");
        assertThat(task.path("artifacts").size()).isZero();
    }

    private JsonNode workflowResult(JsonNode task, JsonNode request) {
        assertThat(task.path("artifacts").isArray()).isTrue();
        var dataParts = task.path("artifacts").valueStream()
                .flatMap(artifact -> artifact.path("parts").valueStream())
                .filter(part -> "data".equals(part.path("kind").asText())).toList();
        assertThat(dataParts).as("official result DataPart on task %s", task.path("id").asText()).hasSize(1);
        JsonNode result = dataParts.get(0).path("data");
        contracts.validateResponse(AGENT, request.path("action").textValue(), VERSION, request, result);
        return result;
    }

    private ObjectNode request(long listingId, String purpose) {
        String messageId = UUID.randomUUID().toString();
        var envelope = json.createObjectNode().put("schemaVersion", VERSION).put("kind", "REQUEST")
                .put("messageId", messageId).put("workflowId", RUN_ID).put("sourceAgent", "supervisor")
                .put("targetAgent", AGENT).put("action", ACTION).put("contractVersion", VERSION)
                .put("sentAt", Instant.now().toString()).put("idempotencyKey", messageId);
        envelope.putObject("payload").put("purpose", purpose).putObject("listingRef")
                .put("sourceSystem", "legacy-local").put("sourceId", Long.toString(listingId));
        return envelope;
    }

    private DataPart dataPart(ObjectNode value) {
        return new DataPart(json.convertValue(value, new TypeReference<Map<String, Object>>() { }));
    }

    private JsonNode send(MockMvc http, String operation, Part<?>... parts) throws Exception {
        return sendAs(http,operation,ACTOR,true,parts);
    }

    private JsonNode sendAs(MockMvc http,String operation,String actor,boolean marketing,Part<?>... parts) throws Exception {
        String taskId = UUID.randomUUID().toString();
        String requestId = "rpc-" + taskId;
        var message = new Message.Builder().role(Message.Role.USER).messageId(UUID.randomUUID().toString())
                .taskId(taskId).contextId(recommendationFixture?signedSession:"context-"+taskId).parts(List.of(parts)).build();
        var params = new MessageSendParams(message,
                new MessageSendConfiguration(List.of("application/json"), null, null, true), null);
        String body = Utils.OBJECT_MAPPER.writeValueAsString(new SendMessageRequest(requestId, params));
        String responseBody = http.perform(post("/a2a").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header(BeaconA2aHttpClient.AUTHORIZATION_HEADER, signed(body, requestId, taskId, operation, actor, marketing)))
                .andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode response = json.readTree(responseBody);
        assertThat(response.path("error").isMissingNode()).as("expected SDK task, got %s", response).isTrue();
        assertThat(response.path("jsonrpc").asText()).isEqualTo("2.0");
        assertThat(response.path("id").asText()).isEqualTo(requestId);
        var task = response.path("result");
        assertThat(task.path("kind").asText()).isEqualTo("task");
        assertThat(task.path("id").asText()).isEqualTo(taskId);
        return task;
    }

    private String signed(String body,String requestId,String taskId,String operation,String actor,boolean marketing) {
        long now = Instant.now().getEpochSecond();
        String permissionHash = "a".repeat(64);
        var parent = AuthzSignature.sign(new AuthorizationContext(actor, 4, 2, permissionHash,
                comparisonAuthOps!=null?comparisonAuthOps:recommendationFixture?List.of(READ,READ_ALL,WRONG_OPERATION,"customer.match.own","customer.read","compare.report.create","compare.report.read.own"):
                marketing ? List.of(READ, READ_ALL, WRONG_OPERATION,DRAFT) : List.of(READ, READ_ALL, WRONG_OPERATION), CALLER, "fixture-entry", signedRun, signedSession,
                "b".repeat(64), permissionHash, nonce(), now, now + 300, now + 300, recommendationFixture?Map.of("BROKER",41L,"COMPANY",50L):Map.of("BROKER", 41L),
                AuthzContract.ALGORITHM, AUTH_KEY_ID, null), authority.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(actor, 4, 2, AuthorizationStatus.ACTIVE, permissionHash,
                now, now + 30, parent.nonce(), AuthzContract.ALGORITHM, AUTH_KEY_ID, null), authority.getPrivate());
        var binding = new DelegationBinding(CALLER, AUDIENCE, actor, List.of(operation), signedRun, taskId, requestId,
                AuthzCanonicalHash.bodyHash(body.getBytes(StandardCharsets.UTF_8)), parent.policyDigest(),
                nonce(), now, now + 25);
        var proof = AuthzSignature.sign(new CallerProof(CALLER, AUDIENCE, AuthzRpcOperation.VALIDATE_DELEGATION,
                requestId, AuthzCanonicalHash.delegationRequestHash(parent, binding), binding.nonce(), now, now + 25,
                AuthzContract.ALGORITHM, CALLER_KEY_ID, null), caller.getPrivate());
        return AuthzWireCodec.encodeDelegatedAuthorizationRequest(new DelegatedAuthorizationRequest(parent, freshness, binding, proof));
    }

    private static String nonce() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    @FunctionalInterface
    private interface HttpChecks {
        void run(MockMvc http) throws Exception;
    }
}
