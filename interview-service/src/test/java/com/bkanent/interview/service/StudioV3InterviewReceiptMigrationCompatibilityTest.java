package com.bkanent.interview.service;

import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;

/** 受管新收件表的加法迁移；不修改、重开、启动或生成任何访谈。 */
class StudioV3InterviewReceiptMigrationCompatibilityTest {
    @Test void receiptMigrationRepeatedWithOriginalCaseSessionAndImmutableKeys()throws Exception{
        Path root=Path.of(System.getProperty("maven.multiModuleProjectDirectory","..")).toAbsolutePath();
        var ds=new DriverManagerDataSource("jdbc:h2:mem:iv3-migrate-"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        var db=new JdbcTemplate(ds);
        var old=Files.readString(root.resolve("sql/migrations/20260929_interview_subagent.sql"));
        for(String name:List.of("interview_case","interview_session")){
            var m=Pattern.compile("(?s)CREATE TABLE IF NOT EXISTS "+name+" \\((.*?)\\) ENGINE=InnoDB").matcher(old);
            assertTrue(m.find());
            db.execute("CREATE TABLE "+name+" ("+m.group(1).replaceAll(",\\s*(?:UNIQUE )?KEY [^(]+\\(([^)]*)\\)","")
                .replaceAll(" CHARACTER SET ascii COLLATE ascii_bin","").replaceAll(" ON UPDATE CURRENT_TIMESTAMP","")+")");
        }
        db.update("INSERT INTO interview_case(id,scene,respondent_role,objective,creator_work_no) VALUES(1,'STORE_MANAGER','MANAGER','合成原历史访谈','old-broker')");
        db.update("INSERT INTO interview_session(id,case_id,creator_work_no) VALUES(2,1,'old-broker')");
        var cases=db.queryForList("SELECT * FROM interview_case ORDER BY id");var sessions=db.queryForList("SELECT * FROM interview_session ORDER BY id");
        String migration=Files.readString(root.resolve("sql/migrations/20261230_interview_studio_v3_receipts.sql"));
        for(int pass=0;pass<3;pass++){
            db.execute(migration);
            assertEquals(cases,db.queryForList("SELECT * FROM interview_case ORDER BY id"));
            assertEquals(sessions,db.queryForList("SELECT * FROM interview_session ORDER BY id"));
            if(pass==0){
                // 仅迁移表结构探针，收件回执完成语义由原 SDK/DomainContractTest 单独实证。
                db.update("INSERT INTO interview_studio_v3_receipt(command_key,actor_id,work_id,run_id,work_session_id,command_hash,action,case_id,session_id) VALUES('schema-probe',1,'old-work','old-run','old-session',?,'PREPARE',1,2)","a".repeat(64));
            }
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM interview_studio_v3_receipt WHERE command_key='schema-probe' AND case_id=1 AND session_id=2",Integer.class));
        }
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM interview_studio_v3_receipt",Integer.class));
        db.execute("SHUTDOWN");
        System.out.println("V3_P5_H2_INTERVIEW_MIGRATION_3_PASSES_OLD_CASE_SESSION_RECEIPT_PRESERVED_OK");
    }
}
