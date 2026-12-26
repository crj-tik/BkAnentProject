package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import static com.bkanent.common.authz.HrHandoffDomainSnapshotTaskRpc.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 只为同案实际业务域原源读，独立本库技术任务、唯一槽、停止即丢弃未完快照。 */
public final class HrHandoffDomainSnapshotTaskRunner implements AutoCloseable {
    interface Slot { Lease tryAcquire(); }
    interface Lease extends AutoCloseable { void requireHeld(); @Override void close(); }
    public record Captured(UUID capture,String root,int pages){public Captured{AuthzContract.require(capture!=null&&pages>0);AuthzContract.hash(root);}}
    public record Status(Key key,State state,String root,int pages,AuthzErrorCode failure){}
    private final JdbcTemplate jdbc;
    private final Domain domain;
    private final Clock clock;
    private final Slot slots;
    private final ThreadPoolExecutor worker;
    private final AtomicBoolean busy=new AtomicBoolean();
    private boolean closing;
    public HrHandoffDomainSnapshotTaskRunner(JdbcTemplate jdbc,Domain domain,Clock clock){
        this(jdbc,domain,clock,new HrHandoffMySqlSourceSlot(Objects.requireNonNull(jdbc.getDataSource()),domain));
    }
    HrHandoffDomainSnapshotTaskRunner(JdbcTemplate jdbc,Domain domain,Clock clock,Slot slots){
        this.jdbc=Objects.requireNonNull(jdbc);this.domain=Objects.requireNonNull(domain);this.clock=Objects.requireNonNull(clock);this.slots=Objects.requireNonNull(slots);
        worker=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(1),r->new Thread(r,"hr-source-"+domain.name().toLowerCase(Locale.ROOT)));
    }

    public synchronized Status start(Key key,HrHandoffDomainSourceObservation observation,Function<HrHandoffDomainSourceObservation,Captured> actual){
        outside(key);
        if(closing||observation==null||actual==null||observation.domain()!=domain||!observation.target().equals(key.target())
                ||!observation.capture().equals(key.capture()))throw unavailable();
        var existing=read(key);
        // 同capture只观察实际原任务。未完成旧快照不能偷偷重新执行。
        if(existing!=null)return status(key);
        observation.requireCurrent();
        if(!busy.compareAndSet(false,true))throw unavailable();
        Lease lease=null;boolean handed=false;
        try{
            lease=slots.tryAcquire();if(lease==null)throw unavailable();
            lease.requireHeld();recoverInterrupted(lease);
            var locked=read(key);
            if(locked!=null)return locked;
            var now=clock.instant().getEpochSecond();
            one("""
                INSERT INTO hr_local_source_task(capture_id,case_ref,version_no,target_digest,user_request,command_digest,attempt_id,domain_name,mode_name,status,
                    source_root,page_count,failure_code,created_epoch,updated_epoch)
                VALUES(?,?,?,?,?,?,?,?,?,'ACCEPTED',NULL,0,NULL,?,?)
                """,key.capture().toString(),key.target().source().caseRef().toString(),key.target().version(),key.target().binding(),
                    key.userRequest().toString(),key.command(),key.attempt().toString(),domain.name(),key.mode().name(),now,now);
            var task=new Job(key,observation,actual,lease);
            try{worker.execute(task);}
            catch(RejectedExecutionException refused){terminal(key,State.FAILED,AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,null);throw unavailable();}
            handed=true;
            return require(key);
        }finally{
            if(!handed){try{if(lease!=null)lease.close();}finally{busy.set(false);}}
        }
    }

    public Status status(Key key){
        var actual=readKnown(key);if(actual==null)throw conflict();return actual;
    }
    // 缺行与原键不符必须区分。仅正式provider再核当前Auth本域原capture后才可答未受理。
    Status readKnown(Key key){
        outside(key);var existing=read(key);
        if(existing==null)return null;
        if(existing.state()!=State.ACCEPTED&&existing.state()!=State.RUNNING)return existing;
        // 物理槽仍被占用即保持已受理/处理中；只有已取得同库真实独占槽才证明旧任务已不在合法后台运行。
        Lease lease=slots.tryAcquire();
        if(lease==null)return existing;
        try{lease.requireHeld();recoverInterrupted(lease);return require(key);}
        finally{lease.close();}
    }

    private final class Job implements Runnable{
        private final Key key;private final HrHandoffDomainSourceObservation observation;
        private final Function<HrHandoffDomainSourceObservation,Captured> actual;private final Lease lease;
        private final AtomicBoolean started=new AtomicBoolean();
        private Job(Key key,HrHandoffDomainSourceObservation observation,Function<HrHandoffDomainSourceObservation,Captured> actual,Lease lease){
            this.key=key;this.observation=observation;this.actual=actual;this.lease=lease;
        }
        @Override public void run(){
            if(!started.compareAndSet(false,true))return;
            try{
                lease.requireHeld();
                one("UPDATE hr_local_source_task SET status='RUNNING',updated_epoch=? WHERE capture_id=? AND status='ACCEPTED'",
                        clock.instant().getEpochSecond(),key.capture().toString());
                observation.bindLocalSlot(lease::requireHeld);
                observation.requireCurrent();
                var outcome=Objects.requireNonNull(actual.apply(observation));
                lease.requireHeld();
                if(!outcome.capture().equals(key.capture())||Thread.currentThread().isInterrupted())throw unavailable();
                terminal(key,State.CAPTURED,null,outcome);
            }catch(AuthzException fail){
                terminal(key,Thread.currentThread().isInterrupted()?State.INTERRUPTED:State.FAILED,
                        Thread.currentThread().isInterrupted()?AuthzErrorCode.AUTHORIZATION_UNAVAILABLE:fail.code(),null);
            }catch(RuntimeException failure){
                terminal(key,Thread.currentThread().isInterrupted()?State.INTERRUPTED:State.FAILED,AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,null);
            }finally{try{lease.close();}finally{busy.set(false);}}
        }
        void cancelledBeforeRun(){
            if(!started.compareAndSet(false,true))return;
            try{terminal(key,State.INTERRUPTED,AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,null);}
            finally{try{lease.close();}finally{busy.set(false);}}
        }
    }
    private void recoverInterrupted(Lease lease){
        lease.requireHeld();
        jdbc.update("""
                UPDATE hr_local_source_task SET status='INTERRUPTED',failure_code=?,updated_epoch=?
                WHERE domain_name=? AND status IN ('ACCEPTED','RUNNING')
                """,AuthzErrorCode.AUTHORIZATION_UNAVAILABLE.name(),clock.instant().getEpochSecond(),domain.name());
    }
    private void terminal(Key key,State state,AuthzErrorCode failure,Captured result){
        // 仅技术任务终态CAS。失去槽/旧任务迟到不得覆盖实际已完成或中断事实。
        var actual=require(key);
        if(actual.state()!=State.ACCEPTED&&actual.state()!=State.RUNNING)return;
        one("""
                UPDATE hr_local_source_task SET status=?,source_root=?,page_count=?,failure_code=?,updated_epoch=? WHERE capture_id=? AND status=?
                """,state.name(),result==null?null:result.root(),result==null?0:result.pages(),failure==null?null:failure.name(),
                    clock.instant().getEpochSecond(),key.capture().toString(),actual.state().name());
    }
    private Status require(Key key){var result=read(key);if(result==null)throw conflict();return result;}
    private Status read(Key key){
        var rows=jdbc.query("""
                SELECT case_ref,version_no,target_digest,user_request,command_digest,attempt_id,domain_name,mode_name,status,source_root,page_count,failure_code
                FROM hr_local_source_task WHERE capture_id=?
                """,(r,n)->{
            if(!key.target().source().caseRef().toString().equals(r.getString(1))||key.target().version()!=r.getLong(2)
                    ||!key.target().binding().equals(r.getString(3))||!key.userRequest().toString().equals(r.getString(4))
                    ||!key.command().equals(r.getString(5))||!key.attempt().toString().equals(r.getString(6))
                    ||!domain.name().equals(r.getString(7))||!key.mode().name().equals(r.getString(8)))throw conflict();
            var failure=r.getString(12);
            return new Status(key,State.valueOf(r.getString(9)),r.getString(10),r.getInt(11),failure==null?null:AuthzErrorCode.valueOf(failure));
        },key.capture().toString());
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    private void outside(Key key){
        if(key==null||key.domain()!=domain||TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
    }
    private void one(String statement,Object... args){if(jdbc.update(statement,args)!=1)throw conflict();}
    @Override public synchronized void close(){
        closing=true;
        for(var pending:worker.shutdownNow())if(pending instanceof Job job)job.cancelledBeforeRun();
        try{
            if(!worker.awaitTermination(5,TimeUnit.SECONDS))throw new IllegalStateException("实际域只读盘点尚未退出");
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("域盘点退出未确认",interrupted);}
    }
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
