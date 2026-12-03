package com.bkanent.common.a2a;

import com.fasterxml.jackson.databind.JsonNode;
import io.a2a.server.agentexecution.RequestContext;

/** Deterministic domain dispatch before prompt conversion. */
@FunctionalInterface
public interface A2aTerminalAction {
    /** Returns a validated terminal workflow result, or null if the request is not for this handler. */
    JsonNode handle(RequestContext context);
}
