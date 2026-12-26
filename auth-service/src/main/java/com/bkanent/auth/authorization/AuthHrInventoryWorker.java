package com.bkanent.auth.authorization;

import com.bkanent.common.authz.AuthzException;
import java.util.Objects;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** 仅后台核已有本库READY来源证；实际批准、准备和业务生效都不在此线程办理。 */
final class AuthHrInventoryWorker implements AutoCloseable {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(AuthHrInventoryWorker.class);
    private final AuthHrInventoryEvidenceStore inventory;
    private final AtomicBoolean running=new AtomicBoolean();
    private final ScheduledThreadPoolExecutor executor=new ScheduledThreadPoolExecutor(1,r->new Thread(r,"auth-hr-inventory-read"));
    AuthHrInventoryWorker(AuthHrInventoryEvidenceStore inventory){
        this.inventory=Objects.requireNonNull(inventory);
        executor.setRemoveOnCancelPolicy(true);
        executor.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }
    void start(){
        if(!running.compareAndSet(false,true))throw new IllegalStateException("原案只读核验工作线程已启用");
        // 每个实例仅一个固定延迟工作槽，无每案无界内存队列；原有业务/RPC安全期限仍分别核验。
        executor.scheduleWithFixedDelay(this::runSafely,1000,1000,TimeUnit.MILLISECONDS);
    }
    boolean runOne(){
        var next=inventory.nextReady();
        if(next==null)return false;
        try{
            inventory.verifyWhole(next.target(),next.id(),next.request(),next.command(),next.purpose());
        }catch(AuthzException actual){
            // 中断只停止本地任务，原事实留待下一次合法读取，不伪报真实失败或成功。
            if(!Thread.currentThread().isInterrupted())inventory.recordReadyFailure(next,actual.code());
        }
        return true;
    }
    private void runSafely(){
        try{runOne();}
        catch(RuntimeException failure){LOG.warn("HR_ISOLATED_INVENTORY_READ_BLOCKED category={}",failure.getClass().getSimpleName());}
    }
    @Override public void close(){
        executor.shutdownNow();
        try{
            if(!executor.awaitTermination(5,TimeUnit.SECONDS))throw new IllegalStateException("原案只读核验线程尚未停止");
        }catch(InterruptedException interrupted){
            Thread.currentThread().interrupt();throw new IllegalStateException("原案只读核验线程停止未确认",interrupted);
        }
    }
}
