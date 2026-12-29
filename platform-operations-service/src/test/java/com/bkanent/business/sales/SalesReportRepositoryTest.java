package com.bkanent.business.sales;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import static com.bkanent.business.sales.SalesReportModel.*;
import static org.assertj.core.api.Assertions.*;

class SalesReportRepositoryTest {
    @Test
    void immutableVersionsSameWatermarkReplayAndIndependentScopeSurviveRestart() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:sales-report-versions;MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(ds);
        String ddl=Files.readString(Path.of("..","sql","migrations","20261228_platform_sales_report_versions.sql"))
                .replaceAll("(?i) CHARACTER SET ascii COLLATE ascii_bin","")
                .replaceAll("(?i) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","");
        for(String statement:ddl.split(";"))if(!statement.isBlank())jdbc.execute(statement);
        var json=new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        var tx=new DataSourceTransactionManager(ds);
        var repository=new SalesReportRepository(jdbc,json,tx);
        var key=new Key("1".repeat(64),"2026-11","PERSONAL",1L,101L,null,null);
        var store=new Key("2".repeat(64),"2026-11","STORE",1L,11L,11L,21L);
        var old=new Calculated(new Metrics(1L,"3000000.00",0L,"0.00","0.00","0.00","0.00"),null,null,List.of(),
                List.of(new SourceRef("deal","a".repeat(64),"NONE",null,null,1,1,List.of(),List.of())));
        var latest=new Calculated(new Metrics(0L,"0.00",0L,"0.00","0.00","0.00","0.00"),null,null,List.of(),
                List.of(new SourceRef("deal","b".repeat(64),"CANCELLED","cancel",null,2,1,List.of(),List.of())));
        Instant t1=Instant.parse("2026-11-30T16:00:00Z"),t2=Instant.parse("2026-12-01T16:00:00Z");
        Snapshot one=repository.lock(key,()->{
            var p=repository.publish(key,"11","a".repeat(64),t1,old);
            repository.recordRefresh(key,101,"old-key",p.version());return p;
        });
        assertThat(one.version()).isEqualTo(1);
        Snapshot duplicate=repository.lock(key,()->repository.publish(key,"11","a".repeat(64),t2,old));
        assertThat(duplicate).isEqualTo(one);
        Snapshot two=repository.lock(key,()->repository.publish(key,"11","b".repeat(64),t2,latest));
        assertThat(two.previousReportRef()).isEqualTo(one.reportId());
        assertThat(two.changeRefs()).hasSize(1);
        var restarted=new SalesReportRepository(jdbc,json,tx);
        assertThat(restarted.version(key,1)).isEqualTo(one);
        assertThat(restarted.priorRefresh(key,101,"old-key")).isEqualTo(one);
        assertThat(restarted.priorRefresh(key,102,"old-key")).isNull();
        assertThat(restarted.version(store,1)).isNull();
        assertThat(restarted.page(key,null,1).items()).containsExactly(two);
        assertThat(restarted.page(key,2L,1).items()).containsExactly(one);
        assertThat(restarted.lock(key,()->restarted.publish(key,"12","b".repeat(64),t2,latest)).version()).isEqualTo(3);
        assertThat(restarted.version(key,2)).isEqualTo(two);
        assertThatThrownBy(()->restarted.lock(key,()->{
            restarted.publish(key,"12","c".repeat(64),t2,latest);
            throw new IllegalStateException("expired");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(restarted.version(key,4)).isNull();
        assertThat(restarted.latest(key).snapshot().version()).isEqualTo(3);
    }
    @Test
    void actualPersistedRuleOneHistoryRemainsImmutableWhileNewRuleTwoReplacesCurrent()throws Exception{
        var ds=new DriverManagerDataSource("jdbc:h2:mem:sales-refund-history;MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(ds);SalesReportEventTestFixtures.createTables(jdbc);
        var json=new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        var tx=new DataSourceTransactionManager(ds);var repo=new SalesReportRepository(jdbc,json,tx);
        var key=new Key("3".repeat(64),"2026-12","PERSONAL",1,101,null,null);
        String reportId=java.util.UUID.randomUUID().toString();var t=Instant.parse("2027-01-01T00:00:00Z");
        var oldMetrics=json.readTree("{\"signedCount\":0,\"signedAmountYuan\":\"0.00\",\"completedCount\":1,\"confirmedCommissionYuan\":\"100.00\"}");
        var old=json.createObjectNode();old.put("reportId",reportId);old.putNull("previousReportRef");old.put("month",key.month());
        old.put("scope",key.scope());old.put("scopeRef","101");old.put("currentStoreRef","11");old.put("version",1);
        old.put("ruleVersion",1);old.put("calculatedAt",t.toString());old.put("factWatermark","a".repeat(64));
        old.set("metrics",oldMetrics);old.set("currentStoreMetrics",oldMetrics);old.putNull("otherStoreMetrics");
        old.putArray("unknownReasons");old.putArray("changeRefs");
        String oldJson=json.writeValueAsString(old);
        String oldSources="""
                [{"dealId":"original-deal","factHash":"%s","endKind":"NONE","endRef":null,"completionRef":"original-completion",
                "registrationRevision":2,"factsRevision":1,"confirmedCommissionRefs":[]}]
                """.formatted("b".repeat(64));
        jdbc.update("INSERT INTO business_sales_report_head(scope_key,business_month,scope_kind,company_id,scope_ref,store_org_id,store_business_id,latest_version) VALUES(?,?,?,?,?,?,?,?)",
                key.value(),key.month(),key.scope(),key.company(),key.ref(),key.storeOrg(),key.storeBusiness(),1);
        jdbc.update("INSERT INTO business_sales_report_version(scope_key,version_no,report_id,previous_report_id,calculated_ms,rule_version,fact_watermark,report_json,source_refs_json) VALUES(?,?,?,?,?,?,?,?,?)",
                key.value(),1,reportId,null,t.toEpochMilli(),1,"a".repeat(64),oldJson,oldSources);
        jdbc.update("INSERT INTO business_sales_report_request(scope_key,actor_id,request_id,result_version) VALUES(?,?,?,?)",key.value(),101,"old-request",1);
        var previous=repo.priorRefresh(key,101,"old-request");
        assertThat(previous.ruleVersion()).isEqualTo(1);assertThat(previous.metrics().confirmedCommissionYuan()).isEqualTo("100.00");
        assertThat(previous.metrics().grossConfirmedCommissionYuan()).isNull();assertThat(previous.metrics().confirmedRefundYuan()).isNull();
        assertThat(previous.metrics().netConfirmedCommissionYuan()).isNull();
        var nextMetrics=new Metrics(0L,"0.00",1L,"90.00","100.00","10.00","90.00");
        var reference=new ConfirmedRefundRef("BUYER","original-fee","refund-id","confirm-ref",3,t.plusSeconds(1));
        var next=repo.lock(key,()->repo.publish(key,"11","c".repeat(64),t.plusSeconds(1),
                new Calculated(nextMetrics,nextMetrics,null,List.of(),
                    List.of(new SourceRef("original-deal","d".repeat(64),"NONE",null,"original-completion",2,1,List.of(),List.of(reference))))));
        assertThat(next.ruleVersion()).isEqualTo(2);assertThat(next.metrics()).isEqualTo(nextMetrics);assertThat(next.previousReportRef()).isEqualTo(reportId);
        assertThat(next.changeRefs().get(0).confirmedRefundRefs()).containsExactly(reference);
        assertThat(repo.priorRefresh(key,101,"old-request")).isEqualTo(previous);
        assertThat(jdbc.queryForObject("SELECT report_json FROM business_sales_report_version WHERE scope_key=? AND version_no=1",String.class,key.value())).isEqualTo(oldJson);
        assertThat(jdbc.queryForObject("SELECT source_refs_json FROM business_sales_report_version WHERE scope_key=? AND version_no=1",String.class,key.value())).isEqualTo(oldSources);
    }
}
