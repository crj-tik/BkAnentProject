package com.bkanent.common.authz;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class HrHandoffReadSnapshotTest {
    @Test void nativeMysqlReadOnlySnapshotAndIndependentOrdinaryWriter() throws Exception {
        String db=System.getenv("BK_HR_SNAPSHOT_MYSQL_DB");
        String port=System.getenv("BK_HR_SNAPSHOT_MYSQL_PORT");
        assumeTrue(db!=null && port!=null,"仅独占的实际 MySQL 验收环境");
        assertTrue(db.matches("hr_snapshot_[0-9a-f]{16}"));
        assertTrue(port.matches("[1-9][0-9]{3,4}"));
        String user=System.getenv("BK_HR_SNAPSHOT_MYSQL_USER");
        String password=System.getenv("BK_HR_SNAPSHOT_MYSQL_PASSWORD");
        assertNotNull(user);assertNotNull(password);
        var source=new DriverManagerDataSource("jdbc:mysql://127.0.0.1:"+port+"/"+db+"?connectTimeout=1500&socketTimeout=5000",user,password);
        var jdbc=new JdbcTemplate(source);
        assertEquals(db,jdbc.queryForObject("SELECT DATABASE()",String.class));
        assertEquals("127.0.0.1",jdbc.queryForObject("SELECT @@bind_address",String.class));
        assertTrue(jdbc.queryForObject("SELECT VERSION()",String.class).startsWith("8.4.11"));
        jdbc.execute("CREATE TABLE facts (id INT PRIMARY KEY,value_number INT NOT NULL) ENGINE=InnoDB");
        jdbc.update("INSERT INTO facts VALUES (1,10)");
        var snapshot=new HrHandoffReadSnapshot(source,3);
        var other=Executors.newSingleThreadExecutor();
        try{
            var observed=snapshot.capture(()->{},pages->{
                assertEquals(java.util.List.of(10),pages.query("SELECT value_number FROM facts WHERE id=1",(r,n)->r.getInt(1)));
                // 同一实际数据库只读事务，合成表不能被误写。
                assertThrows(org.springframework.dao.DataAccessException.class,()->jdbc.update("UPDATE facts SET value_number=99 WHERE id=1"));
                try{other.submit(()->{
                    jdbc.update("UPDATE facts SET value_number=20 WHERE id=1");
                    jdbc.update("INSERT INTO facts VALUES (2,30)");
                }).get(2,TimeUnit.SECONDS);}catch(Exception failed){throw new AssertionError(failed);}
                return pages.query("SELECT value_number FROM facts ORDER BY id",(r,n)->r.getInt(1));
            });
            assertEquals(java.util.List.of(10),observed);
            assertEquals(java.util.List.of(20,30),snapshot.capture(()->{},pages->pages.query("SELECT value_number FROM facts ORDER BY id",(r,n)->r.getInt(1))));
            System.out.println("HR_BACKGROUND_READ_SNAPSHOT_NATIVE_MYSQL_READ_ONLY_MVCC_ORDINARY_WRITE_NOT_FROZEN_OK");
        }finally{other.shutdownNow();}
    }

    @Test void controlledMvccPagesShareOriginalSnapshotAndWriterIsNotFrozen() throws Exception {
        // H2 不支持 MySQL 的 SET TRANSACTION READ ONLY。这里只实测 H2 MVCC/退出边界，不冒称 MySQL 只读强制已验。
        var source=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE facts (id INT PRIMARY KEY, value_number INT NOT NULL)");
        jdbc.update("INSERT INTO facts VALUES (1,10)");
        var runner=new HrHandoffReadSnapshot(source,3,new DataSourceTransactionManager(source));
        var checked=new AtomicInteger();
        var saved=new AtomicReference<HrHandoffReadSnapshot.Pages>();
        var other=Executors.newSingleThreadExecutor();
        try{
            var result=runner.capture(checked::incrementAndGet,pages->{
                saved.set(pages);
                var connection=(org.springframework.jdbc.datasource.ConnectionHolder)
                        org.springframework.transaction.support.TransactionSynchronizationManager.getResource(source);
                assertTrue(connection.hasTimeout());
                assertTrue(connection.getTimeToLiveInSeconds()<=3);
                var first=pages.query("SELECT value_number FROM facts WHERE id=1",(r,n)->r.getInt(1));
                try{
                    other.submit(()->{
                        assertThrows(AuthzException.class,()->runner.capture(()->{},p->1));
                        jdbc.update("UPDATE facts SET value_number=20 WHERE id=1");
                        jdbc.update("INSERT INTO facts VALUES (2,30)");
                    }).get(2,TimeUnit.SECONDS);
                }catch(Exception failed){throw new AssertionError(failed);}
                assertEquals(java.util.List.of(10),first);
                return pages.query("SELECT value_number FROM facts ORDER BY id",(r,n)->r.getInt(1));
            });
            assertEquals(java.util.List.of(10),result);
            assertTrue(checked.get()>=6);
            assertThrows(AuthzException.class,()->saved.get().checkCurrent());
            assertEquals(java.util.List.of(20,30),runner.capture(()->{},pages->pages.query("SELECT value_number FROM facts ORDER BY id",(r,n)->r.getInt(1))));
            var cancelled=new AtomicBoolean();
            assertThrows(AuthzException.class,()->runner.capture(()->{
                if(cancelled.get())throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            },pages->{cancelled.set(true);return pages.query("SELECT value_number FROM facts",(r,n)->r.getInt(1));}));
            assertEquals(1,runner.<Integer>capture(()->{},pages->pages.query("SELECT value_number FROM facts WHERE id=1",(r,n)->r.getInt(1)).size()));
            for(int i=3;i<=70;i++)jdbc.update("INSERT INTO facts VALUES (?,?)",i,i);
            assertThrows(AuthzException.class,()->runner.capture(()->{},pages->pages.query("SELECT value_number FROM facts ORDER BY id",(r,n)->r.getInt(1))));
            assertEquals(64,runner.<Integer>capture(()->{},pages->pages.query("SELECT value_number FROM facts ORDER BY id LIMIT 64",(r,n)->r.getInt(1)).size()));
            assertEquals(70,runner.<Integer>capture(()->{},pages->HrHandoffJdbcPages.list(jdbc,"SELECT value_number FROM facts ORDER BY id /* HR_PAGE */",Integer.class).size()));

        }finally{other.shutdownNow();}
    }
}
