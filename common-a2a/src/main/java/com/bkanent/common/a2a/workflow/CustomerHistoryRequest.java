package com.bkanent.common.a2a.workflow;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.memory.CustomerHistorySources;
import com.fasterxml.jackson.databind.JsonNode;

/** 仅识别原已批准的固定历史业务引用；无历史新指令走现有入口。 */
public final class CustomerHistoryRequest {
    private CustomerHistoryRequest(){}
    public static CustomerHistorySources.Query from(JsonNode request,AuthorizationContext context,AuthzFreshness freshness){
        var marker=MatchingDemandRuntime.reopenReference(request);
        if(marker==null||!marker.value().startsWith("history-demand:"))return null;
        var prior=MatchingDemandRuntime.previousReference(request);
        return new CustomerHistorySources.Query(Long.parseLong(request.path("customerId").textValue()),
                request.at("/runtime/previousRunId").textValue(),prior.value(),"match-"+marker.closureId(),marker.formalVersion(),context,freshness);
    }
}
