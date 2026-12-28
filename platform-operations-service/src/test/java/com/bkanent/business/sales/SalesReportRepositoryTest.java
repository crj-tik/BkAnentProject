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
        var old=new Calculated(new Metrics(1L,"3000000.00",0L,"0.00"),null,null,List.of(),
                List.of(new SourceRef("deal","a".repeat(64),"NONE",null,null,1,1,List.of())));
        var latest=new Calculated(new Metrics(0L,"0.00",0L,"0.00"),null,null,List.of(),
                List.of(new SourceRef("deal","b".repeat(64),"CANCELLED","cancel",null,2,1,List.of())));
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
}
