package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthzOperationPolicy;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSnapshot;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.RequestBinding;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

class IndependentTextDepartmentApplicationControllerTest {
    private static final String SERVICE="marketing-content-service", KEY="synthetic-auth-key", TOKEN="synthetic-local-only";
    private static final String WRITE="marketing.draft.write.own", REVIEW="marketing.draft.review.own", PUBLISH="marketing.campaign.publish";
    private static final String DEPT=AuthzContract.DEPARTMENT_IDENTITY, COMPANY=AuthzContract.COMPANY_IDENTITY;
    private static final Map<String,Long> OWNER=Map.of(COMPANY,41L,DEPT,42L);
    private static final byte[] CONFIRM=bytes("{\"confirm\":true}");
    private final String target=UUID.randomUUID().toString();
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private IndependentTextDepartmentApplicationController app;
    private KeyPair key;

    @BeforeEach
    void setup() throws Exception {
        key=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc=new JdbcTemplate(ds);
        tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        for (String ddl:List.of("draft","review","department_application")) {
            var sql=Files.readString(Path.of("../sql/migrations/20261216_marketing_independent_text_"+ddl+".sql"))
                    .replaceAll("(?m)^--.*$", "").replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                    .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci","");
            for (String statement:sql.split(";")) if (!statement.isBlank()) jdbc.execute(statement);
        }
        app=new IndependentTextDepartmentApplicationController(jdbc);
    }

    @Test
    void offUnlessExplicitDedicatedToggle() {
        var ctx=new ApplicationContextRunner().withUserConfiguration(IndependentTextDepartmentApplicationController.class)
                .withBean(JdbcTemplate.class,()->mock(JdbcTemplate.class));
        ctx.withPropertyValues("marketing.independent-text-review-v1.enabled=true")
                .run(c->assertThat(c).doesNotHaveBean(IndependentTextDepartmentApplicationController.class));
        ctx.withPropertyValues("marketing.independent-text-department-application-v1.enabled=true")
                .run(c->assertThat(c).hasSingleBean(IndependentTextDepartmentApplicationController.class));
    }

    @Test
    void sameSignedApprovedDraftNeedsAnExactLiveDepartmentGrantAndReturnsOneStableReceipt() throws Exception {
        var frozen=original("APPROVE");
        var command=UUID.randomUUID().toString();
        denied(()->apply(frozen,command,7,OWNER,1,CONFIRM,PUBLISH));
        denied(()->apply(frozen,command,7,OWNER,1,CONFIRM,PUBLISH,true));
        insertGrant();
        denied(()->apply(frozen,command,7,Map.of(COMPANY,41L,"STORE",42L),1,CONFIRM,PUBLISH));
        denied(()->apply(frozen,command,7,Map.of(COMPANY,43L,DEPT,42L),1,CONFIRM,PUBLISH));
        denied(()->apply(frozen,command,8,OWNER,1,CONFIRM,PUBLISH));
        denied(()->apply(frozen,command,7,OWNER,2,CONFIRM,PUBLISH));
        denied(()->apply(frozen,command,7,OWNER,1,CONFIRM,WRITE));
        assertThat(count()).isZero();
        var first=apply(frozen,command,7,OWNER,1,CONFIRM,PUBLISH);
        assertThat(first.outcome()).isEqualTo("ACCEPTED");
        assertThat(apply(frozen,command,7,OWNER,1,CONFIRM,PUBLISH)).isEqualTo(first);
        conflict(()->apply(frozen,command,7,OWNER,1,bytes("{ \"confirm\":true}"),PUBLISH));
        conflict(()->apply(frozen,UUID.randomUUID().toString(),7,OWNER,1,CONFIRM,PUBLISH));
        jdbc.update("UPDATE marketing_independent_text_department_grant SET active=0, grant_version=2");
        denied(()->apply(frozen,command,7,OWNER,1,CONFIRM,PUBLISH));
        jdbc.update("UPDATE marketing_independent_text_department_grant SET active=1");
        conflict(()->apply(frozen,command,7,OWNER,1,CONFIRM,PUBLISH));
        assertThat(count()).isOne();
    }

    @Test
    void wrongOriginalReturnOrExplicitConfirmationCannotAccept() throws Exception {
        insertGrant();
        var returned=original("RETURN_FOR_CHANGES");
        String command=UUID.randomUUID().toString();
        denied(()->apply(returned,command,7,OWNER,1,CONFIRM,PUBLISH));
        var approved=original("APPROVE");
        denied(()->apply(new Ref(approved.work(),approved.hash(),approved.review(),returned.decision()),command,7,OWNER,1,CONFIRM,PUBLISH));
        conflict(()->apply(new Ref(approved.work(),"0".repeat(64),approved.review(),approved.decision()),command,7,OWNER,1,CONFIRM,PUBLISH));
        for (var input:List.of("{}", "{\"confirm\":false}", "{\"confirm\":true,\"target\":1}", "{\"confirm\":true,\"confirm\":true}"))
            assertThat(assertThrows(AuthzException.class,()->apply(approved,command,7,OWNER,1,bytes(input),PUBLISH)).code())
                    .isEqualTo(AuthzErrorCode.INVALID_ARGUMENT);
        jdbc.update("UPDATE marketing_independent_text_draft SET original_text='synthetic-corrupt' WHERE work_id=?",approved.work());
        conflict(()->apply(approved,command,7,OWNER,1,CONFIRM,PUBLISH));
        assertThat(count()).isZero();
    }

    private Ref original(String kind) throws Exception {
        var cmd=UUID.randomUUID().toString();
        byte[] text=bytes("{\"title\":\"合成原稿\",\"text\":\"隔离测试占位\"}");
        var draft=sign(7,OWNER,1,IndependentTextDraftController.PATH+cmd,text,WRITE,
                ()->new IndependentTextDraftController(jdbc).create(cmd,text).data());
        var controller=new IndependentTextReviewController(jdbc);
        String w=draft.workId().toString(), sha=draft.contentSha256();
        String route=IndependentTextDraftController.PATH+w+"/reviews/1/"+sha;
        String submit=UUID.randomUUID().toString();
        var pending=sign(7,OWNER,1,route+"/submissions/"+submit,bytes("{}"),WRITE,
                ()->Objects.requireNonNull(controller.submit(w,"1",sha,submit,bytes("{}")).getBody()).data());
        String review=pending.reviewId().toString(), decide=UUID.randomUUID().toString();
        byte[] answer=bytes("APPROVE".equals(kind)?"{\"decision\":\"APPROVE\"}":
                "{\"decision\":\"RETURN_FOR_CHANGES\",\"reason\":\"隔离\"}");
        var decided=sign(7,OWNER,1,route+"/packets/"+review+"/decisions/"+decide,answer,REVIEW,
                ()->Objects.requireNonNull(controller.decide(w,"1",sha,review,decide,answer).getBody()).data());
        return new Ref(w,sha,review,decided.decisionId().toString());
    }

    private IndependentTextDepartmentApplicationController.Receipt apply(Ref ref,String cmd,long actor,
            Map<String,Long> org,long epoch,byte[] body,String operation) {
        return apply(ref,cmd,actor,org,epoch,body,operation,false);
    }

    private IndependentTextDepartmentApplicationController.Receipt apply(Ref ref,String cmd,long actor,
            Map<String,Long> org,long epoch,byte[] body,String operation,boolean admin) {
        String path=IndependentTextDraftController.PATH+ref.work()+"/reviews/1/"+ref.hash()+"/packets/"+ref.review()
                +"/decisions/"+ref.decision()+"/department-applications/"+cmd;
        return sign(actor,org,epoch,path,body,operation,admin,()->Objects.requireNonNull(
                app.accept(ref.work(),"1",ref.hash(),ref.review(),ref.decision(),cmd,body).getBody()).data());
    }

    private <T>T sign(long actor,Map<String,Long> org,long epoch,String path,byte[] body,String op,Supplier<T> work) {
        return sign(actor,org,epoch,path,body,op,false,work);
    }

    private <T>T sign(long actor,Map<String,Long> org,long epoch,String path,byte[] body,String op,boolean admin,Supplier<T> work) {
        Instant now=Instant.now(); long sec=now.getEpochSecond();
        String who=Long.toString(actor),digest=AuthzCanonicalHash.bodyHash(body),nonce=java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new java.security.SecureRandom().generateSeed(32));
        var binding=new RequestBinding("gateway",SERVICE,"PUT",path,path,List.of(),"synthetic-request",
                null,null,digest,"e".repeat(64),nonce,sec,sec+30);
        var operations=List.of(op);
        var snap=AuthzSignature.sign(new AuthorizationSnapshot(who,1,1,admin,AuthzOperationPolicy.requiredPermissions(operations),
                null,org,AuthzContract.ALGORITHM,KEY,null),key.getPrivate());
        String hash=AuthzCanonicalHash.snapshotHash(snap);
        var context=AuthzSignature.sign(new AuthorizationContext(who,1,epoch,hash,AuthzOperationPolicy.contextOperations(operations),
                SERVICE,binding.requestId(),null,null,binding.policyDigest(),AuthzCanonicalHash.resolveRequestHash(TOKEN,binding),nonce,
                sec,sec+30,sec+60,org,AuthzContract.ALGORITHM,KEY,null),key.getPrivate());
        var freshness=AuthzSignature.sign(new AuthzFreshness(who,1,epoch,AuthorizationStatus.ACTIVE,hash,
                sec,sec+30,nonce,AuthzContract.ALGORITHM,KEY,null),key.getPrivate());
        // 隔离单测模拟签发侧，不冒充实际 Auth/Gateway 服务。
        try (var scope=AuthzRequestScope.verifyAndOpen(new AuthzResponse(snap,context,freshness),binding,TOKEN,SERVICE,
                "PUT",path,null,body,Map.of(KEY,key.getPublic()),now)) {
            return tx.execute(status->work.get());
        }
    }

    private void insertGrant() {
        jdbc.update("INSERT INTO marketing_independent_text_department_target VALUES (?,41,42,1,1)",target);
        jdbc.update("INSERT INTO marketing_independent_text_department_grant VALUES (?,7,1,1,1,1)",target);
    }
    private int count() { return jdbc.queryForObject("SELECT COUNT(*) FROM marketing_independent_text_department_application",Integer.class); }
    private static void denied(Runnable call) {
        assertThat(assertThrows(AuthzException.class,call::run).code()).isEqualTo(AuthzErrorCode.PERMISSION_DENIED);
    }
    private static void conflict(Runnable call) {
        assertThat(assertThrows(AuthzException.class,call::run).code()).isEqualTo(AuthzErrorCode.CONTEXT_CONFLICT);
    }
    private static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    private record Ref(String work,String hash,String review,String decision) {}
}
