package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.RagIndexRpcService;
import com.bkanent.common.rpc.RagPrincipalRpcService;
import com.bkanent.common.rpc.RagRetrievalRpcService;
import com.bkanent.rag.evaluation.RagBaselineFlow.Step;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** 必须单独指定步骤和本次授权。普通构建不创建连接，不使用应用配置中的网络目标。 */
@EnabledIfSystemProperty(named = "rag.t05.step", matches = ".+")
class RagBaselineIT {
    private final List<ReferenceConfig<?>> references = new ArrayList<>();
    private final Map<String, String> env = System.getenv();

    static void permit(Step step, Map<String, String> env) {
        if (!"RAG-T05-001".equals(env.get("T05_ISOLATED"))
                || !RagBaselineFlow.BASE.equals(env.get("T05_BASE_SHA"))
                || !step.name().equals(env.get("T05_APPROVED_STEP"))) {
            throw new IllegalArgumentException("缺少隔离环境、原版或本步骤许可");
        }
        if (step == Step.VERIFY) return;
        if (!"true".equals(env.get("T05_FREE_QUOTA_CONFIRMED"))) throw new IllegalArgumentException("额度未确认");
        if (step != Step.RETURN && !"true".equals(env.get("T05_ALLOW_INDEX"))) {
            throw new IllegalArgumentException("未授权写入");
        }
        if ((step == Step.LAG || step == Step.STALE) && !"true".equals(env.get("T05_FAULT_WINDOW"))) {
            throw new IllegalArgumentException("未开放异常样本窗口");
        }
        if (step == Step.RETURN && (!"true".equals(env.get("T05_ALLOW_SEARCH"))
                || !"versioned".equals(env.getOrDefault("T05_AUTH_MODE", ""))
                || !env.getOrDefault("T05_CONDITIONS", "").matches("[0-9a-f]{64}"))) {
            throw new IllegalArgumentException("缺少检索许可、授权模式或运行摘要");
        }
    }

    private String required(String name) {
        String value = env.get(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("缺少 " + name);
        return value;
    }

    private int port(String name) {
        int value = Integer.parseInt(required(name));
        if (value < 1 || value > 65535) throw new IllegalArgumentException("端口不合法");
        return value;
    }

    private byte[] secret(String name) {
        byte[] bytes = required(name).getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) throw new IllegalArgumentException("无效的测试密钥");
        return bytes;
    }

    private <T> T connect(Class<T> type, int port, ApplicationConfig app) {
        var reference = new ReferenceConfig<T>();
        reference.setInterface(type);
        reference.setApplication(app);
        reference.setRegistry(new RegistryConfig("N/A"));
        reference.setUrl("dubbo://127.0.0.1:" + port + "?serialization=fastjson2ctor");
        reference.setRetries(0);
        reference.setCluster("failfast");
        reference.setTimeout(20_000);
        reference.setInjvm(false);
        reference.setCheck(false);
        references.add(reference);
        return reference.get();
    }

    private RagBaselineClient client(Step step) {
        int rag = port("T05_RAG_PORT");
        var app = new ApplicationConfig("t05-isolated-client");
        app.setQosEnable(false);
        var index = connect(RagIndexRpcService.class, rag, app);
        RagBaselineClient.Reader reader = null;
        if (step == Step.RETURN) {
            long actor = Long.parseLong(required("T05_BROKER_ID"));
            if (actor <= 0) throw new IllegalArgumentException("无效测试身份");
            var authKey = new RagSigningKey(required("AUTH_RAG_RPC_RESPONSE_KEY_ID"), "auth-service", null,
                    Set.of(RagOperation.RESOLVE_PRINCIPAL_RESPONSE), secret("AUTH_RAG_RPC_RESPONSE_SECRET"));
            if (!"versioned".equals(env.get("T05_AUTH_MODE"))) throw new IllegalArgumentException("RAG requires versioned authorization");
            reader = new RagBaselineClient.Reader(connect(RagPrincipalRpcService.class, port("T05_AUTH_PORT"), app),
                    connect(RagRetrievalRpcService.class, rag, app), authKey,
                    new RagCredentialContext(required("T05_BROKER_TOKEN")), actor, "versioned".equals(env.get("T05_AUTH_MODE")));
        }
        return new RagBaselineClient(index, "listing-current", secret("LISTING_RAG_RPC_SECRET"), reader);
    }

    @Test
    void execute() throws Exception {
        Step step = Step.valueOf(System.getProperty("rag.t05.step"));
        permit(step, env);
        Path root = Path.of(required("T05_DATA"));
        RagBaselineFlow.audit(root);
        String runId = required("T05_RUN_ID");
        if (!runId.matches("RAG-T05-001-[A-Za-z0-9_-]{1,64}")) throw new IllegalArgumentException("无效运行编号");
        Path output = Path.of("target", "rag-t05");
        Files.createDirectories(output);
        Path dir = Files.createDirectory(output.resolve(runId));
        // 输入、授权、输出路径全部通过才允许连接。失败时保留运行目录防止同号重发。
        try (var stores = new RagBaselineStores(port("T05_ES_PORT"), port("T05_MILVUS_PORT"),
                required("T05_MILVUS_TOKEN"))) {
            var flow = new RagBaselineFlow(root, client(step), stores);
            if (step == Step.RETURN) {
                var result = flow.replay(runId, required("T05_CONDITIONS"), required("T05_AUTH_MODE"));
                RagDataset.write(dir.resolve("traces.json"), result.traces());
                RagDataset.write(dir.resolve("watermarks.json"), List.of(result.before(), result.after()));
                RagDataset.write(dir.resolve("RETURN.json"), result.run());
                var report = new RagOfflineScore(root).report(result.run());
                RagDataset.write(dir.resolve("scores.json"), report);
                var all = report.groups().get("all");
                if (all.failed() > 0 || all.violations() > 0) throw new IllegalStateException("正常回放含失败或违规");
            } else if (step == Step.VERIFY) {
                RagDataset.write(dir.resolve("watermarks.json"), flow.inspect(step));
            } else {
                int count = flow.submit(step);
                RagDataset.write(dir.resolve("accepted.json"), Map.of("step", step, "accepted", count));
            }
            System.out.println("T05 " + runId + " step=" + step + " completed");
        } catch (Exception e) {
            String reason = e instanceof RagException failure ? failure.code().name() : e.getClass().getSimpleName();
            throw new AssertionError("T05 " + runId + " step=" + step + " failed=" + reason);
        } finally {
            for (var reference : references) reference.destroy();
        }
    }
}
