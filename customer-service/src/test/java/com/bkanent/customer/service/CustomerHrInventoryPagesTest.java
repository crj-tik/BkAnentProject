package com.bkanent.customer.service;

import com.bkanent.common.authz.HrHandoffJdbcPages;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class CustomerHrInventoryPagesTest {
    @Test void sameSnapshotReadsAll261OrderedPhysicalRowsIncludingRepeatedProjectionNames(){
        var db=new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2)
                .setName("hr-pages-"+UUID.randomUUID()+";MODE=MySQL").build();
        try{
            var jdbc=new JdbcTemplate(db);
            jdbc.execute("CREATE TABLE fixture_inventory(id INT PRIMARY KEY,owner_id INT NOT NULL)");
            var expected=IntStream.rangeClosed(1,261).boxed().toList();
            var args=new ArrayList<Object[]>();for(int id:expected)args.add(new Object[]{id,103});
            jdbc.batchUpdate("INSERT INTO fixture_inventory(id,owner_id) VALUES(?,?)",args);
            var sql="SELECT id AS source_id,id AS source_id FROM fixture_inventory WHERE owner_id=? ORDER BY id /* HR_PAGE */";
            var read=HrHandoffJdbcPages.query(jdbc,sql,(r,n)->{assertEquals(r.getInt(1),r.getInt(2));return r.getInt(1);},103);
            assertEquals(expected,read);
            var tx=new TransactionTemplate(new DataSourceTransactionManager(db));tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
            assertEquals(expected,tx.execute(state->HrHandoffJdbcPages.query(jdbc,sql+" FOR UPDATE",(r,n)->r.getInt(1),103)));
            assertEquals(List.of(),HrHandoffJdbcPages.query(jdbc,sql,(r,n)->r.getInt(1),999));
        }finally{db.shutdown();}
    }
}
