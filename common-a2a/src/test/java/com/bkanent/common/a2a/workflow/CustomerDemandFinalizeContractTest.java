package com.bkanent.common.a2a.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CustomerDemandFinalizeContractTest {
    @Test void onlyExactCommittedClosureReferenceCanChangeBaselineOnReopening(){
        var json=new ObjectMapper();
        var old=json.createObjectNode().put("budgetUpperYuan","3000000");
        old.putArray("regionRefs").add("440106");
        old.putArray("provenanceRefs").add("request:old");
        MatchingDemandRuntime.stamp(old,1,2,3);
        var ref=MatchingDemandRuntime.reference(old);
        String marker="closure-reopen:fb9e0bc2-1f2b-4f7b-8a8f-777777777777:2";
        var request=json.createObjectNode();
        request.putObject("runtime").put("expectedRevision",3).put("previousRunId","old-run").put("previousRuntimeRef",ref.value());
        request.putObject("criteria").putArray("provenanceRefs").add(marker);
        var current=json.createObjectNode().put("budgetUpperYuan","3000000");
        current.putArray("regionRefs").add("440106");
        current.putArray("provenanceRefs").add(marker).add("runtime-parent:"+ref.value().substring("runtime:".length())).add("demand:10:2:actual");
        MatchingDemandRuntime.stamp(current,2,2,4);
        MatchingDemandRuntime.requireReturned(request,current);
        var ordinary=request.deepCopy();ordinary.remove("criteria");
        assertThrows(IllegalArgumentException.class,()->MatchingDemandRuntime.requireReturned(ordinary,current));
        var wrong=request.deepCopy();((ObjectNode)wrong.path("criteria")).putArray("provenanceRefs").add(marker.replace(":2",":3"));
        assertThrows(IllegalArgumentException.class,()->MatchingDemandRuntime.requireReturned(wrong,current));
        var bad=current.deepCopy();bad.putArray("provenanceRefs").add(marker).add("demand:10:2:actual");
        MatchingDemandRuntime.stamp(bad,2,2,4);
        assertThrows(IllegalArgumentException.class,()->MatchingDemandRuntime.requireReturned(request,bad));
    }

    @Test void exactReferenceAndOutcomesAreBoundToOriginalClosureAndFormalVersion(){
        var json=new ObjectMapper();var registry=new WorkflowContractRegistry();
        var action=WorkflowContractRegistry.CUSTOMER_FINALIZE_ACTION;
        var request=json.createObjectNode().put("kind","REQUEST").put("schemaVersion","1.0").put("contractVersion","1.0")
                .put("sourceAgent","supervisor").put("targetAgent","customer-agent").put("workflowId","source-run")
                .put("messageId","closure-1").put("idempotencyKey","closure-1").put("action",action).put("sentAt","2026-12-27T00:00:00Z");
        var payload=request.putObject("payload").put("customerId","10").put("closureId","closure-1").put("endEventRef","closure:closure-1")
                .put("sourceRunId","source-run").put("acceptedMessageSequence",2).put("baseDemandVersion",1)
                .put("expectedRoleVersion",1).put("runtimeRevision",2).put("runtimeRef","runtime:1:1:2:"+"a".repeat(64));
        registry.validateRequest("customer-agent",action,"1.0",request);
        var injected=request.deepCopy();((ObjectNode)injected.path("payload")).putObject("finalDemand");
        assertThrows(IllegalArgumentException.class,()->registry.validateRequest("customer-agent",action,"1.0",injected));
        var result=json.createObjectNode().put("kind","RESULT").put("schemaVersion","1.0").put("contractVersion","1.0")
                .put("sourceAgent","customer-agent").put("targetAgent","supervisor").put("workflowId","source-run")
                .put("messageId","reply-1").put("inReplyTo","closure-1").put("action",action).put("sentAt","2026-12-27T00:00:01Z").put("status","SUCCEEDED");
        var out=result.putObject("payload").put("customerId","10").put("closureId","closure-1")
                .put("recordedAt","2026-12-27T00:00:01Z").put("outcome","UNCHANGED").put("demandVersion",1);
        registry.validateResponse("customer-agent",action,"1.0",request,result);
        out.put("closureId","other-closure");
        assertThrows(IllegalArgumentException.class,()->registry.validateResponse("customer-agent",action,"1.0",request,result));
        out.put("closureId","closure-1").put("demandVersion",2);
        assertThrows(IllegalArgumentException.class,()->registry.validateResponse("customer-agent",action,"1.0",request,result));
        out.put("outcome","UPDATED").put("previousDemandVersion",1).put("demandRevisionId","demand:10:2");
        registry.validateResponse("customer-agent",action,"1.0",request,result);
        out.put("demandVersion",3);
        assertThrows(IllegalArgumentException.class,()->registry.validateResponse("customer-agent",action,"1.0",request,result));
        assertEquals(2,payload.path("acceptedMessageSequence").asInt());
    }
}
