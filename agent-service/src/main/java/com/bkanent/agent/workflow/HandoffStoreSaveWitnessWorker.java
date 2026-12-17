package com.bkanent.agent.workflow;

import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.HandoffStoreSaveWitnessRpc;
import com.fasterxml.jackson.databind.JsonNode;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 保存返回完全独立于可选的隔离核实；最多一条异步短请求，无队列、无重跑。 */
final class HandoffStoreSaveWitnessWorker implements AutoCloseable {
    private final HandoffStoreSaveWitnessRpc target;
    private final Clock clock;
    private final PrivateKey key;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new SynchronousQueue<>(),r->{
        var thread=new Thread(r,"isolated-store-save-witness");
        thread.setDaemon(true);
        return thread;
    });

    HandoffStoreSaveWitnessWorker(HandoffStoreSaveWitnessRpc target,Clock clock,PrivateKey key) {
        this.target=target; this.clock=clock; this.key=key;
    }

    void afterCommit(String run,String request,JsonNode root,SupervisedDraftStore.Exchange exchange,
            JsonNode local,AuthzResponse origin) {
        // 不允许未来重构把这次调用移回包住事务的线程；原命令正本未独立提交就宁可缺证。
        if (origin==null || TransactionSynchronizationManager.isActualTransactionActive()) return;
        try {
            var sent=exchange.request(); var reply=exchange.result();
            var draft=reply.at("/payload/ref");
            if (!"SAVED".equals(local.path("status").textValue()) || !"ON_SALE".equals(reply.at("/payload/listingSnapshot/status").textValue())
                    || !SupervisedDraftCoordinator.SAVE.equals(root.path("action").textValue())
                    || !SupervisedDraftCoordinator.SAVE.equals(sent.path("action").textValue())
                    || !SupervisedDraftCoordinator.SAVE.equals(reply.path("action").textValue())
                    || !SupervisedDraftCoordinator.MARKETING.equals(reply.path("sourceAgent").textValue())
                    || !"RESUME_DOMAIN".equals(sent.path("kind").textValue()) || !"SUCCEEDED".equals(reply.path("status").textValue())
                    || !run.equals(root.path("workflowId").textValue()) || !run.equals(sent.path("workflowId").textValue())
                    || !run.equals(reply.path("workflowId").textValue()) || !request.equals(root.path("idempotencyKey").textValue())
                    || !root.path("messageId").equals(sent.at("/payload/agentTaskId"))
                    || !sent.path("messageId").equals(reply.path("inReplyTo")) || !draft.equals(local.at("/draft/ref"))
                    || !draft.path("revision").isIntegralNumber() || !draft.path("revision").canConvertToLong()) return;
            var save=new HandoffStoreSaveWitnessRpc.Save(run,request,root.path("messageId").textValue(),sent.path("messageId").textValue(),
                    reply.path("messageId").textValue(),draft.path("contentId").textValue(),draft.path("revision").longValue(),
                    draft.path("contentHash").textValue());
            var proof=HandoffStoreSaveWitnessRpc.Proof.issue(save,origin,clock.instant(),key);
            worker.execute(()->{
                try { target.record(proof); }
                catch (RuntimeException unavailable) { /* 核实不可用只会缺证，不重放原业务。 */ }
            });
        } catch (RuntimeException rejected) { /* 格式、短票或提交槽不可用不影响原 SAVE。 */ }
    }

    @Override public void close() { worker.shutdownNow(); }
}
