package com.bkanent.customer.service;

import com.bkanent.common.rpc.ListingActualViewingRpcService;
import com.bkanent.common.rpc.ListingAppointmentHistoryRpcService;
import com.bkanent.common.rpc.ListingDirectActualViewingRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Starts the owning Listing module in a child JVM and performs real Dubbo calls over loopback. */
final class ActualViewingDubboRehearsal<T> implements AutoCloseable {
    private final Process process;
    private final Path log;
    private final String fence;
    private final PrintWriter console;
    private final ReferenceConfig<T> reference = new ReferenceConfig<>();

    static ActualViewingDubboRehearsal<ListingActualViewingRpcService> start(Path work, KeyPair keys, String secret) throws Exception {
        return start(work, keys, secret, ListingActualViewingRpcService.class, "inquiry");
    }

    static ActualViewingDubboRehearsal<ListingDirectActualViewingRpcService> startDirect(
            Path work, KeyPair keys, String secret) throws Exception {
        return start(work, keys, secret, ListingDirectActualViewingRpcService.class, "direct");
    }

    static ActualViewingDubboRehearsal<ListingAppointmentHistoryRpcService> startAppointment(
            Path work, KeyPair keys, String secret) throws Exception {
        return start(work, keys, secret, ListingAppointmentHistoryRpcService.class, "appointment");
    }

    private static <T> ActualViewingDubboRehearsal<T> start(Path work, KeyPair keys, String secret,
                                                           Class<T> type, String mode) throws Exception {
        Path module = Path.of("../listing-master-service").toRealPath();
        String id = System.getProperty("localDraftRehearsalId", "");
        if (!id.matches("[A-Za-z0-9_-]{1,50}")) throw new IllegalArgumentException("Missing rehearsal classpath ID");
        String classpath = Files.readString(module.resolve("target/local-draft-" + id + ".classpath")).trim();
        String agent = Arrays.stream(classpath.split(Pattern.quote(File.pathSeparator)))
                .filter(path -> Path.of(path).getFileName().toString().matches("mockito-core-[^/]+[.]jar"))
                .findFirst().orElseThrow();
        String fence = UUID.randomUUID().toString();
        Path log = work.resolve("listing-provider.log");
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-javaagent:" + agent, "-Ddubbo.service.shutdown.wait=500", "-cp", classpath,
                "com.bkanent.listing.rag.LocalActualViewingDubboAuthority",
                ServiceIdentityCrypto.encodePublicKey(keys.getPublic()), secret, fence, mode)
                .directory(module.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        // This Dubbo version rewrites 127.* consumer targets to a non-loopback host.
        // IPv6 loopback keeps both provider binding and client addressing confined to this machine.
        builder.environment().put("DUBBO_IP_TO_BIND", "::1");
        builder.environment().put("DUBBO_IP_TO_REGISTRY", "::1");
        var rehearsal = new ActualViewingDubboRehearsal<T>(builder.start(), log, fence);
        try {
            long port = rehearsal.await("ready", 35);
            var app = new ApplicationConfig("actual-viewing-customer-fixture");
            app.setQosEnable(false);
            app.setEnableFileCache(false);
            rehearsal.reference.setApplication(app);
            rehearsal.reference.setRegistry(new RegistryConfig("N/A"));
            rehearsal.reference.setInterface(type);
            rehearsal.reference.setUrl("dubbo://[::1]:" + port + "/" + type.getName());
            rehearsal.reference.setInjvm(false);
            rehearsal.reference.setRetries(0);
            rehearsal.reference.setTimeout(1500);
            rehearsal.reference.setParameters(java.util.Map.of("serialization", "fastjson2ctor"));
            return rehearsal;
        } catch (Exception | AssertionError failure) {
            rehearsal.close();
            throw failure;
        }
    }

    private ActualViewingDubboRehearsal(Process process, Path log, String fence) {
        this.process = process;
        this.log = log;
        this.fence = fence;
        this.console = new PrintWriter(process.getOutputStream(), true, StandardCharsets.UTF_8);
    }

    T rpc() { return reference.get(); }

    long step(String command, String expected) throws Exception {
        send(command);
        return await(expected, 15);
    }

    UUID receipt(String command, String expected) throws Exception {
        send(command);
        return UUID.fromString(awaitValue(expected, 15, "[0-9a-f-]{36}"));
    }

    private void send(String command) throws IOException {
        console.println(command);
        if (console.checkError()) throw new IOException("Listing rehearsal command was not received");
    }

    private long await(String event, long seconds) throws Exception {
        return Long.parseLong(awaitValue(event, seconds, "[0-9]+"));
    }

    private String awaitValue(String event, long seconds, String valuePattern) throws Exception {
        var pattern = Pattern.compile("^" + Pattern.quote(fence + ":" + event + ":") + "(" + valuePattern + ")$", Pattern.MULTILINE);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            if (Files.isRegularFile(log)) {
                var match = pattern.matcher(new String(Files.readAllBytes(log), StandardCharsets.UTF_8));
                if (match.find()) return match.group(1);
            }
            if (!process.isAlive()) break;
            Thread.sleep(50);
        }
        throw new AssertionError("Listing fixture did not reach " + event + ": " + diagnostic());
    }

    void stop() throws Exception {
        console.println("stop");
        if (!process.waitFor(18, TimeUnit.SECONDS) || process.exitValue() != 0) {
            throw new AssertionError("Listing fixture did not shut down cleanly: " + diagnostic());
        }
    }

    private String diagnostic() throws IOException {
        if (!Files.isRegularFile(log)) return "(no child output)";
        String output = Files.readString(log);
        return output.substring(Math.max(0, output.length() - 6500));
    }

    @Override
    public void close() throws Exception {
        try {
            reference.destroy();
        } finally {
            console.close();
            if (process.isAlive()) {
                process.destroy();
                if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly().waitFor(3, TimeUnit.SECONDS);
            }
        }
    }
}
