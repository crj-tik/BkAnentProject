package com.bkanent.memory.service;

import com.bkanent.common.memory.*;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.MemoryRagRetrievalRpcService;
import com.bkanent.memory.config.MemoryRagProperties;
import org.apache.dubbo.config.*;
import java.io.*;
import java.util.*;

/** 仅在受管 Memory 容器内运行。用候选领域门面签发范围并走 Dubbo，参数仅允许本轮随机主体。 */
public final class R01MemoryClient {
    public static void main(String[] args) {
        var out = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        System.setErr(System.out);
        int rc = 1;
        try {
            String run = UUID.fromString(args[0]).toString();
            String policy = RagFailurePolicy.valueOf(System.getenv("T05_PRIVATE_PREFERENCE_POLICY")).name();
            var properties = new MemoryRagProperties();
            properties.setDomainSearchEnabled(true);
            properties.setSigningSecret(System.getenv("MEMORY_RAG_RPC_SECRET"));
            var security = new MemoryRagSecurity(properties, null);
            var app = new ApplicationConfig("memory-service");
            app.setQosEnable(false);
            var ref = new ReferenceConfig<MemoryRagRetrievalRpcService>();
            ref.setApplication(app);
            ref.setRegistry(new RegistryConfig("N/A"));
            ref.setInterface(MemoryRagRetrievalRpcService.class);
            ref.setUrl("dubbo://rag-workbench:20998?serialization=fastjson2ctor&prefer.serialization=fastjson2ctor");
            ref.setInjvm(false);
            ref.setRetries(0);
            ref.setTimeout(25000);
            try {
                var rpc = ref.get();
                MemoryRagRetrievalRpcService traced = (request, envelope, scope) -> {
                    if (!request.failurePolicy().name().equals(policy)) throw new IllegalStateException();
                    out.println("RPC " + request.requestId() + " " + policy);
                    try {
                        return rpc.search(request, envelope, scope);
                    } catch (RagException e) {
                        out.println("REJECT " + e.code());
                        throw e;
                    }
                };
                var facade = new MemoryRagSearchFacade(null, security, null, properties, null, traced);
                facade.usePreferencePolicy(new PrivatePreferencePolicy(policy));
                var context = new MemoryContextKey("t05-" + run, "marketing", "marketing-agent", "c-" + run);
                var candidates = facade.searchDomainCandidates(context, MemoryRagRecordType.PREFERENCE_HISTORY,
                        "budget", 8, null, List.of(), "preference-history-search");
                out.println("RETURN " + candidates.size());
                rc = 0;
            } catch (MemoryException e) {
                out.println("DOMAIN " + e.code());
                if (e.code() == MemoryErrorCode.MEMORY_UNAVAILABLE) rc = 0;
            } finally {
                ref.destroy();
            }
        } catch (Throwable e) {
            out.println("ERROR " + e.getClass().getSimpleName());
        }
        out.flush();
        System.exit(rc);
    }
}
