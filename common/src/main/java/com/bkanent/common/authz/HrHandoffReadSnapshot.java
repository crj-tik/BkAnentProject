package com.bkanent.common.authz;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 仅同案后台盘点专用快照；普通同步事务和写事务不使用它。未完成的快照不能恢复或当作冻结事实。 */
public final class HrHandoffReadSnapshot {
    private static final ThreadLocal<Pages> CURRENT=new ThreadLocal<>();
    private final DataSource source;
    private final JdbcTemplate queries;
    private final int pageSeconds;
    private final TransactionTemplate snapshot;
    private final AtomicBoolean active=new AtomicBoolean();

    public HrHandoffReadSnapshot(DataSource source,int originalPageQuerySeconds){
        this(source,originalPageQuerySeconds,strictReadOnly(source));
    }

    // 包内测试可提供受控事务管理器，实际构造函数始终强制数据库只读事务。
    HrHandoffReadSnapshot(DataSource source,int originalPageQuerySeconds,DataSourceTransactionManager manager){
        if(source==null||manager==null||manager.getDataSource()!=source||originalPageQuerySeconds<1||originalPageQuerySeconds>4)
            throw conflict();
        this.source=source;this.pageSeconds=originalPageQuerySeconds;
        queries=new JdbcTemplate(source);
        queries.setQueryTimeout(originalPageQuerySeconds);
        // 多一行仅用于发现违规未分页，绝不把截断结果当作成功。
        queries.setMaxRows(HrHandoffJdbcPages.PAGE_SIZE+1);
        snapshot=new TransactionTemplate(manager);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        snapshot.setReadOnly(true);
        // 新后台只读快照跨技术页；原局部 SQL 超时、原业务期限与真实授权在各页独立重核。
        // 不改变任何原同步/写事务模板，也不允许把此连接持久化后恢复。
        snapshot.setTimeout(TransactionDefinition.TIMEOUT_DEFAULT);
    }

    private static DataSourceTransactionManager strictReadOnly(DataSource source){
        var tm=new DataSourceTransactionManager(Objects.requireNonNull(source));
        tm.setEnforceReadOnly(true);
        return tm;
    }

    /** requireCurrent 必须来自原业务真源的当下核验，不代表本工具自行授权。 */
    public <T> T capture(Runnable requireCurrent,Function<Pages,T> sourceRead){
        if(requireCurrent==null||sourceRead==null||CURRENT.get()!=null||TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        if(!active.compareAndSet(false,true))throw unavailable();
        try{
            requireCurrent.run();
            return Objects.requireNonNull(snapshot.execute(status->{
                var pages=new Pages(requireCurrent);
                CURRENT.set(pages);
                try{
                    pages.checkCurrent();
                    var result=Objects.requireNonNull(sourceRead.apply(pages));
                    pages.checkCurrent();
                    return result;
                }finally{
                    pages.closed=true;CURRENT.remove();
                }
            }));
        }finally{
            active.set(false);
        }
    }

    /** 仅当前线程、同一实际数据库只读事务；不能把游标交给另一个请求/线程。 */
    public final class Pages {
        private final Runnable requireCurrent;
        private final Thread owner=Thread.currentThread();
        private boolean closed,checking;
        private Pages(Runnable requireCurrent){this.requireCurrent=requireCurrent;}
        private DataSource source(){return source;}
        private JdbcTemplate queries(){return queries;}
        public void checkCurrent(){
            if(closed||Thread.currentThread()!=owner||owner.isInterrupted()
                    ||!TransactionSynchronizationManager.isActualTransactionActive()
                    ||!TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                    ||!Integer.valueOf(java.sql.Connection.TRANSACTION_REPEATABLE_READ).equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                    ||!TransactionSynchronizationManager.hasResource(source))throw conflict();
            var holder=TransactionSynchronizationManager.getResource(source);
            if(!(holder instanceof ConnectionHolder connection)||checking)throw conflict();
            // 上一页已经超时则丢弃整个未封快照；不是把过期工作或授权延长。
            if(connection.hasTimeout())connection.getTimeToLiveInMillis();
            checking=true;
            try{requireCurrent.run();}finally{checking=false;}
            // 只给已重核的下一技术页配置原 SQL 期限。同库原模板的直接标量查询亦受 Spring 事务资源期限约束。
            connection.setTimeoutInSeconds(pageSeconds);
        }
        public <T> List<T> query(String sql,RowMapper<T> mapper,Object... args){
            checkCurrent();
            var rows=queries.query(sql,mapper,args);
            if(rows.size()>HrHandoffJdbcPages.PAGE_SIZE)throw conflict();
            checkCurrent();
            return List.copyOf(rows);
        }
    }
    // 现有可信盘点分页只在此任务线程启用专用查询超时及实时核验，普通同步路径字节/参数不变。
    static JdbcTemplate scopedJdbc(JdbcTemplate original){
        var current=CURRENT.get();
        if(current==null)return original;
        if(original.getDataSource()!=current.source())throw conflict();
        current.checkCurrent();
        return current.queries();
    }
    static void checkPage(JdbcTemplate jdbc){
        var current=CURRENT.get();
        if(current!=null){
            if(jdbc.getDataSource()!=current.source())throw conflict();
            current.checkCurrent();
        }
    }

    /** 只用于既有源校验明确区分后台只读快照与普通事务，不能用一般 REPEATABLE_READ 替代。 */
    public static boolean isActiveReadOnly(JdbcTemplate sameDatabase){
        var current=CURRENT.get();
        if(current==null)return false;
        if(sameDatabase==null||sameDatabase.getDataSource()!=current.source())throw conflict();
        current.checkCurrent();
        return true;
    }
    /** 已有源的纯内存分批/单项复杂验证也应在页边界调用；普通同步路径保持无操作。 */
    public static void checkpoint(JdbcTemplate sameDatabase){isActiveReadOnly(sameDatabase);}

    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
