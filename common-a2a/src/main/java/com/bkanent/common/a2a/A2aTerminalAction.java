package com.bkanent.common.a2a;

import com.fasterxml.jackson.databind.JsonNode;
import io.a2a.server.agentexecution.RequestContext;

/** Deterministic domain dispatch before prompt conversion. */
@FunctionalInterface
public interface A2aTerminalAction {
    String RESULT_ARTIFACT = "result";
    String BUSINESS_WAIT_ARTIFACT = "business-wait";

    /** Returns a validated workflow result (including a business wait), or null for an ordinary invocation. */
    JsonNode handle(RequestContext context);
}
