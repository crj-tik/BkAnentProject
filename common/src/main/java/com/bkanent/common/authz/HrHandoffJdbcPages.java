package com.bkanent.common.authz;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.SingleColumnRowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 仅正式交接可信源：页大小是技术读取单位，不限制一张业务清单的项目数。 */
public final class HrHandoffJdbcPages {
    public static final int PAGE_SIZE=64;
    private static final String MARK="/* HR_PAGE */";
    private HrHandoffJdbcPages(){}
    public static <T> List<T> list(JdbcTemplate jdbc,String sql,Class<T> type,Object... args){
        return query(jdbc,sql,new SingleColumnRowMapper<>(type),args);
    }
    public static <T> List<T> query(JdbcTemplate jdbc,String sql,RowMapper<T> mapper,Object... args){
        var scoped=HrHandoffReadSnapshot.scopedJdbc(jdbc);
        var source=sql.strip();
        boolean locked=source.endsWith("FOR UPDATE");
        if(locked)source=source.substring(0,source.length()-"FOR UPDATE".length()).strip();
        if(!source.endsWith(MARK))throw conflict();
        String ordered=source.substring(0,source.length()-MARK.length()).strip();
        if(!ordered.toUpperCase(java.util.Locale.ROOT).contains("ORDER BY"))throw conflict();
        var ds=Objects.requireNonNull(jdbc.getDataSource());
        if(TransactionSynchronizationManager.isActualTransactionActive()){
            if(!TransactionSynchronizationManager.hasResource(ds))throw conflict();
            return within(scoped,ordered,locked,mapper,args);
        }
        if(locked)throw conflict();
        var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        tx.setReadOnly(true);tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);tx.setTimeout(4);
        return Objects.requireNonNull(tx.execute(status->within(jdbc,ordered,false,mapper,args)));
    }
    private static <T> List<T> within(JdbcTemplate jdbc,String sql,boolean locked,RowMapper<T> mapper,Object[] args){
        // 同一事务内精确统计同一个物理候选查询；不依赖调用方声明数量。
        // 某些原业务投影同时取两个同名字段（只按列位置映射）。派生计数表按实际列数分配独立别名，绝不改原投影。
        HrHandoffReadSnapshot.checkPage(jdbc);
        Integer columns=jdbc.execute(sql+" LIMIT 0",(org.springframework.jdbc.core.PreparedStatementCallback<Integer>) ps->{
            new org.springframework.jdbc.core.ArgumentPreparedStatementSetter(args).setValues(ps);
            try(var rs=ps.executeQuery()){return rs.getMetaData().getColumnCount();}
        });
        if(columns==null||columns<1)throw conflict();
        String aliases=java.util.stream.IntStream.range(0,columns).mapToObj(n->"hr_col_"+n).collect(java.util.stream.Collectors.joining(","));
        String countSql="SELECT COUNT(*) FROM ("+sql+") AS hr_inventory_count("+aliases+")";
        Long total=jdbc.queryForObject(countSql,Long.class,args);
        if(total==null||total<0)throw conflict();
        if(total>PAGE_SIZE){
            int isolation=jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Integer>)Connection::getTransactionIsolation);
            if(isolation!=Connection.TRANSACTION_SERIALIZABLE&&(!locked&&isolation!=Connection.TRANSACTION_REPEATABLE_READ))throw conflict();
        }
        var result=new ArrayList<T>();
        for(long offset=0;offset<total;){
            HrHandoffReadSnapshot.checkPage(jdbc);
            var page=jdbc.query(sql+" LIMIT "+PAGE_SIZE+" OFFSET "+offset+(locked?" FOR UPDATE":""),mapper,args);
            long expected=Math.min(PAGE_SIZE,total-offset);
            HrHandoffReadSnapshot.checkPage(jdbc);
            if(page.size()!=expected)throw conflict();
            result.addAll(page);offset=Math.addExact(offset,expected);
        }
        // 确切终点和总数都要再次核验。不把某一页不足或失效当作完整结果。
        if(!jdbc.query(sql+" LIMIT 1 OFFSET "+total+(locked?" FOR UPDATE":""),mapper,args).isEmpty()
                ||!Objects.equals(total,jdbc.queryForObject(countSql,Long.class,args))
                ||result.size()!=total)throw conflict();
        HrHandoffReadSnapshot.checkPage(jdbc);
        return result;
    }
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
