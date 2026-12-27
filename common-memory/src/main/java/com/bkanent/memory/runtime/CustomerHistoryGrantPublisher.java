package com.bkanent.memory.runtime;
import com.bkanent.common.memory.*;
import java.util.List;
/** 固定已批准来源的实际持久交付；原键重试不重新申请另一份许可。 */
public final class CustomerHistoryGrantPublisher {
    private CustomerHistoryGrantPublisher(){}
    public static CustomerHistoryExport.Plan publish(MemoryRpcClient client,CustomerHistorySources.Query query,String task,List<MemorySourceRef> refs){
        var plan=CustomerHistoryExport.plan(query,task,refs);
        client.createShareGrant(plan.grant().sourceContext(),plan.grant());
        var staged=client.submitSharedExport(plan.grant().sourceContext(),plan.exportId(),plan.invocationId(),plan.association(),
            plan.grant().grant(),plan.grant().purpose(),null,plan.payload(),plan.dependencies());
        var committed=client.commitSharedExport(plan.grant().sourceContext(),staged);
        if(!plan.ref().equals(committed.committedRef()))throw new MemoryException(MemoryErrorCode.FORBIDDEN);
        return plan;
    }
}
