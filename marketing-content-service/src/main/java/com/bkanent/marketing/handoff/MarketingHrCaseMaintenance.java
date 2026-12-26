package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.HandoffIsolatedAdminSupport;
import com.bkanent.common.authz.HrHandoffEffectiveVisibilityRpc;
import com.bkanent.common.authz.HrHandoffIngress;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/** 只推进收到的原案，不调用 HR、也不代人产生确认或审核。 */
final class MarketingHrCaseMaintenance implements SmartLifecycle {
    static final String SWITCH="handoff.hr-rehearsal.case-maintenance-enabled";
    private static final Logger LOG=LoggerFactory.getLogger(MarketingHrCaseMaintenance.class);
    private final MarketingHrCaseLedger ledger;
    private final MarketingHrCaseWorkflow workflow;
    private volatile ScheduledExecutorService executor;
    private String cursor="";

    MarketingHrCaseMaintenance(MarketingHrCaseLedger ledger,MarketingHrCaseWorkflow workflow) {
        this.ledger=ledger;this.workflow=workflow;
    }

    void tick() {
        // 未装好真正四域，不盘库、不认作空，更不自动签发任何票。
        if(!workflow.authoritativeRuntime()) return;
        try {
            var scan=ledger.nextAutomatic(cursor,workflow.pagedExecution());
            // 每次只办一案，失败也顺延水位，避免一笔未知遮住下一案。
            cursor=scan.after();
            if(scan.next()!=null) workflow.maintain(scan.next());
        } catch(AuthzException e) {
            LOG.debug("隔离交接仍未具备自动推进条件：{}",e.code());
        } catch(DataAccessException e) {
            LOG.warn("隔离交接轮询数据库暂不可用");
        } catch(RuntimeException e) {
            // 单案错误不能永久停止后续工作；不记录案件、原始载荷、签名或下游异常正文。
            LOG.warn("隔离交接自动推进未完成：{}",e.getClass().getSimpleName());
        }
    }

    @Override public synchronized void start() {
        if(executor!=null || !workflow.authoritativeRuntime()) return;
        executor=Executors.newSingleThreadScheduledExecutor(r->{
            var thread=new Thread(r,"isolated-hr-case-maintenance");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(this::tick,1,workflow.pagedExecution()?1:15,TimeUnit.SECONDS);
    }
    @Override public synchronized void stop() {
        var running=executor;
        executor=null;
        if(running!=null) running.shutdown();
    }
    @Override public boolean isRunning(){return executor!=null;}
}

@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,MarketingHrCaseWorkflow.SWITCH,MarketingHrCaseCommandsController.SWITCH,HrHandoffEffectiveVisibilityRpc.SWITCH,MarketingHrCaseMaintenance.SWITCH},havingValue="true")
class MarketingHrCaseMaintenanceConfiguration {
    @Bean MarketingHrCaseMaintenance hrCaseMaintenance(JdbcTemplate jdbc,Environment e,MarketingHrCaseWorkflow workflow) {
        HandoffIsolatedAdminSupport.requireLoopback(e);
        return new MarketingHrCaseMaintenance(new MarketingHrCaseLedger(jdbc,e.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class)),workflow);
    }
}
