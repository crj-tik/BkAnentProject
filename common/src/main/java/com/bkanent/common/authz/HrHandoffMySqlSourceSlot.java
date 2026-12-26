package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.Domain;
import java.sql.*;
import java.util.Objects;
import javax.sql.DataSource;

/** 只锁该真实数据库的域盘点技术槽，不锁普通业务。物理连接断开时MySQL自行释放，未确认绝不假称释放。 */
final class HrHandoffMySqlSourceSlot implements HrHandoffDomainSnapshotTaskRunner.Slot {
    private final DataSource data;
    private final String key;
    HrHandoffMySqlSourceSlot(DataSource data,Domain domain){
        this.data=Objects.requireNonNull(data);this.key="bkanent:hr-source:"+Objects.requireNonNull(domain).name();
    }
    @Override public HrHandoffDomainSnapshotTaskRunner.Lease tryAcquire(){
        Connection c=null;
        try{
            c=data.getConnection();
            if(!"MySQL".equalsIgnoreCase(c.getMetaData().getDatabaseProductName()))throw new IllegalStateException("域盘点物理槽仅支持已受管MySQL");
            try(var s=c.prepareStatement("SELECT GET_LOCK(?,0)")){
                s.setString(1,key);s.setQueryTimeout(2);
                try(var r=s.executeQuery()){
                    if(!r.next())throw unavailable();int got=r.getInt(1);boolean missing=r.wasNull();
                    if(missing||r.next()||(got!=0&&got!=1))throw unavailable();
                    if(got==0){c.close();return null;}
                }
            }
            final Connection locked=c;
            return new HrHandoffDomainSnapshotTaskRunner.Lease(){
                @Override public void requireHeld(){checkHeld(locked);}
                @Override public void close(){release(locked);}
            };
        }catch(SQLException problem){closeUncertain(c);throw unavailable();}
        catch(RuntimeException problem){closeUncertain(c);throw problem;}
    }
    private void checkHeld(Connection c){
        try(var s=c.prepareStatement("SELECT IS_USED_LOCK(?)=CONNECTION_ID()")){
            s.setString(1,key);s.setQueryTimeout(2);
            try(var r=s.executeQuery()){
                if(!r.next()||!r.getBoolean(1)||r.wasNull()||r.next())throw unavailable();
            }
        }catch(SQLException lost){throw unavailable();}
    }
    private void release(Connection c){
        boolean released=false;
        try(var s=c.prepareStatement("SELECT RELEASE_LOCK(?)")){
            s.setString(1,key);s.setQueryTimeout(2);
            try(var r=s.executeQuery()){
                if(r.next()){int value=r.getInt(1);released=!r.wasNull()&&value==1&&!r.next();}
            }
        }catch(SQLException problem){closeUncertain(c);throw unavailable();}
        if(!released){closeUncertain(c);throw unavailable();}
        try{c.close();}catch(SQLException failed){throw unavailable();}
    }
    private static void closeUncertain(Connection c){
        if(c==null)return;
        // 池连接普通close未必物理断开；异常槽必须终止当前独占物理连接，不释放成可重用的未知锁。
        try{c.abort(Runnable::run);c.close();}
        catch(SQLException|RuntimeException failed){throw unavailable();}
    }
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
