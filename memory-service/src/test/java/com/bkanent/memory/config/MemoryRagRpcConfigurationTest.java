package com.bkanent.memory.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MemoryRagRpcConfigurationTest {
    @Test
    void onlySignedPrincipalUsesConstructorSerialization() {
        var configuration = new MemoryRagRpcConfiguration();
        assertEquals("fastjson2ctor", configuration.memoryPrincipalReference().getParameters().get("serialization"));
        assertEquals("hessian2", configuration.memoryAuthPermissionReference().getParameters().get("serialization"));
        assertEquals("hessian2", configuration.memoryRetrievalReference().getParameters().get("serialization"));
        assertEquals("hessian2", configuration.memoryDomainRetrievalReference().getParameters().get("serialization"));
        assertEquals("hessian2", configuration.memoryIndexReference().getParameters().get("serialization"));
    }
}
