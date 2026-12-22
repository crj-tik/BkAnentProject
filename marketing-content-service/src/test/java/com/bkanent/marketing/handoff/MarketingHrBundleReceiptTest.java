package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Target;
import com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.*;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

class MarketingHrBundleReceiptTest {
    @Test void checksEveryPersistedMemberWithoutPromotingOnePreparedReceipt() throws Exception {
        var db=new EmbeddedDatabaseBuilder().setName("hr-multi-rights-"+UUID.randomUUID()+";MODE=MySQL")
                .setType(EmbeddedDatabaseType.H2).build();
        try {
            var jdbc=new JdbcTemplate(db);
            jdbc.execute("CREATE TABLE marketing_hr_case_version(case_ref CHAR(36),version_no BIGINT,PRIMARY KEY(case_ref,version_no))");
            jdbc.execute("CREATE TABLE marketing_hr_case_domain_receipt(case_ref CHAR(36),version_no BIGINT,domain_name VARCHAR(16),effect_name VARCHAR(24),receipt_id CHAR(64))");
            var ddl=Files.readString(Path.of("../scripts/verification/fixtures/marketing-hr-bundle-claim.sql"))
                        .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB","");
            for(var sql:ddl.split(";\\s*\\n"))if(!sql.isBlank())jdbc.execute(sql);
            var ref=UUID.randomUUID();var scope=new CaseSource(ref,50,103,105,hex(1));var t=new Target(scope,881,1,hex(2));
            jdbc.update("INSERT INTO marketing_hr_case_version VALUES(?,1)",ref.toString());
            var tx=new TransactionTemplate(new DataSourceTransactionManager(db));
            tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
            var repo=new MarketingHrBundleReceipt(jdbc);
            var a=new MarketingHrBundleReceipt.Member(MarketingHrBundleReceipt.Kind.DIRECT_SOURCE,UUID.randomUUID().toString(),hex(3));
            var b=new MarketingHrBundleReceipt.Member(MarketingHrBundleReceipt.Kind.PRIVATE_PNG,UUID.randomUUID().toString(),hex(4));
            var c=new MarketingHrBundleReceipt.Member(MarketingHrBundleReceipt.Kind.STORE_DRAFT,"exact-origin-draft",hex(5));
            assertEquals(List.of(a,b,c),MarketingHrBundleReceipt.sorted(List.of(c,b,a)));
            assertThrows(AuthzException.class,()->MarketingHrBundleReceipt.sorted(List.of(a,b,a)));
            var cut=List.of(entry(a,6),entry(b,7),entry(c,8));
            assertThrows(AuthzException.class,()->tx.execute(x->repo.prepare(t,hex(9),hex(10),List.of(cut.get(1),cut.get(0)),null)));
            String prepared=tx.execute(x->repo.prepare(t,hex(9),hex(10),cut,null));
            assertEquals(prepared,tx.execute(x->repo.prepare(t,hex(9),hex(10),cut,repo.lock(t,hex(9),hex(10),prepared))));
            assertThrows(AuthzException.class,()->repo.aggregate(ref,1,t.binding(),a.kind(),a.id(),hex(11)));
            assertThrows(AuthzException.class,()->tx.execute(x->repo.lock(t,hex(12),hex(10),prepared)));
            var effected=List.of(effect(cut.get(0),11),effect(cut.get(1),12),effect(cut.get(2),13));
            assertThrows(AuthzException.class,()->tx.execute(x->repo.apply(t,repo.lock(t,hex(9),hex(10),prepared),effected.subList(0,2))));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_bundle_member WHERE member_effect IS NOT NULL",Integer.class));
            assertThrows(IllegalStateException.class,()->tx.execute(x->{
                repo.apply(t,repo.lock(t,hex(9),hex(10),prepared),effected);
                throw new IllegalStateException("隔离验证整笔回滚");
            }));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_bundle_member WHERE member_effect IS NOT NULL",Integer.class));
            String done=tx.execute(x->repo.apply(t,repo.lock(t,hex(9),hex(10),prepared),effected));
            assertEquals(done,tx.execute(x->repo.apply(t,repo.lock(t,hex(9),hex(10),prepared),effected)));
            assertThrows(AuthzException.class,()->repo.aggregate(ref,1,t.binding(),a.kind(),a.id(),hex(11)));
            jdbc.update("INSERT INTO marketing_hr_case_domain_receipt VALUES(?,1,'MARKETING','EFFECTIVE',?)",ref.toString(),done);
            assertEquals(done,repo.aggregate(ref,1,t.binding(),a.kind(),a.id(),hex(11)));
            assertEquals(done,repo.aggregate(ref,1,t.binding(),b.kind(),b.id(),hex(12)));
            assertThrows(AuthzException.class,()->repo.aggregate(ref,1,t.binding(),a.kind(),b.id(),hex(11)));
            assertThrows(AuthzException.class,()->repo.aggregate(ref,1,hex(0),a.kind(),a.id(),hex(11)));
            assertNull(repo.aggregate(ref,2,t.binding(),a.kind(),a.id(),hex(11))); // 无 v2 才可让旧 v1 调用者核真实旧票。
        }finally{db.shutdown();}
    }
    @Test void realStoreHandlerSchemaAllowsDifferentMembersOfSameCaseButStillRejectsDuplicateAndForeignParents() throws Exception {
        var db=new EmbeddedDatabaseBuilder().setName("hr-store-handler-schema-"+UUID.randomUUID()+";MODE=MySQL")
                .setType(EmbeddedDatabaseType.H2).build();
        try {
            var jdbc=new JdbcTemplate(db);
            jdbc.execute("CREATE TABLE marketing_hr_case_version(case_ref CHAR(36),version_no BIGINT,PRIMARY KEY(case_ref,version_no))");
            jdbc.execute("CREATE TABLE marketing_workflow_draft_revision(content_id VARCHAR(40),revision_no BIGINT,PRIMARY KEY(content_id,revision_no))");
            // 从真实隔离建表读主键及唯一约束；转换的只有 H2 不识别的 MySQL 语法，并非删掉约束。
            var ddl=Files.readString(Path.of("../scripts/verification/fixtures/marketing-hr-workflow-save-handler.sql"))
                    .replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                    .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin","")
                    .replaceAll("\\bUNIQUE KEY ([A-Za-z0-9_]+)\\(","CONSTRAINT $1 UNIQUE(");
            jdbc.execute(ddl);
            String ref=UUID.randomUUID().toString();
            jdbc.update("INSERT INTO marketing_hr_case_version VALUES(?,1),(?,2)",ref,ref);
            jdbc.update("INSERT INTO marketing_workflow_draft_revision VALUES('store-one',1),('store-two',1),('store-three',1)");
            assertEquals(1,insertHandler(jdbc,"store-one",ref,1,17));
            assertEquals(1,insertHandler(jdbc,"store-two",ref,1,18));
            assertEquals(List.of("store-one","store-two"),jdbc.queryForList("""
                SELECT content_id FROM marketing_hr_workflow_save_handler
                 WHERE case_ref=? AND case_version=1 ORDER BY content_id
                """,String.class,ref));
            assertThrows(org.springframework.dao.DuplicateKeyException.class,()->insertHandler(jdbc,"store-one",ref,1,17));
            assertThrows(org.springframework.dao.DuplicateKeyException.class,()->insertHandler(jdbc,"store-one",ref,2,19));
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->insertHandler(jdbc,"not-a-real-draft",ref,1,20));
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->insertHandler(jdbc,"store-three",ref,3,21));
            assertEquals(List.of(hex(17),hex(18)),jdbc.queryForList("""
                SELECT prepared_receipt FROM marketing_hr_workflow_save_handler ORDER BY content_id
                """,String.class));
            System.out.println("HR_STORE_HANDLER_DDL_SAME_CASE_TWO_DRAFTS_AND_EXACT_DUPLICATE_REJECTED");
        }finally{db.shutdown();}
    }
    private static int insertHandler(JdbcTemplate jdbc,String draft,String ref,long version,int marker){
        return jdbc.update("""
            INSERT INTO marketing_hr_workflow_save_handler(content_id,revision_no,case_ref,case_version,target_digest,
               source_version,author_user_id,receiver_user_id,receiver_broker_id,original_store,prepared_receipt)
            VALUES(?,1,?,?,?,?,103,105,405,881,?)
            """,draft,ref,version,hex(6),hex(marker+20),hex(marker));
    }
    private static MarketingHrBundleReceipt.Entry entry(MarketingHrBundleReceipt.Member m,int n){
        return new MarketingHrBundleReceipt.Entry(m,hex(n),null);
    }
    private static MarketingHrBundleReceipt.Entry effect(MarketingHrBundleReceipt.Entry e,int n){
        return new MarketingHrBundleReceipt.Entry(e.member(),e.prepared(),hex(n));
    }
    private static String hex(int n){return String.format("%064x",n);}
}
