package com.bkanent.agent.workflow;

import com.bkanent.common.security.ServiceIdentityCrypto;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Owns exactly the three fixture JVMs, one keytool invocation at a time, and their private files. */
final class LocalDraftProcesses implements AutoCloseable {
    private final String tlsStoreSecret = java.util.UUID.randomUUID().toString();
    private static final Set<String> SYSTEM_ENV = Set.of("PATH", "SYSTEMROOT", "SYSTEMDRIVE", "WINDIR");
    private final List<Process> running = new ArrayList<>();
    final Path directory;
    private final Path root;

    LocalDraftProcesses() throws IOException {
        Path module = Path.of("").toAbsolutePath();
        if (!"agent-service".equals(module.getFileName().toString())) {
            throw new IllegalStateException("Start the rehearsal using Maven in agent-service");
        }
        root = module.getParent();
        directory = Files.createTempDirectory(module.resolve("target"), "local-draft-rehearsal-");
    }

    void createTls() throws Exception {
        runKeytool("-genkeypair", "-alias", "loopback", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=127.0.0.1", "-ext", "SAN=IP:127.0.0.1", "-ext", "EKU=serverAuth",
                "-validity", "2", "-storetype", "PKCS12", "-storepass:env", "LOCAL_DRAFT_TLS_SECRET", "-keystore", "server.p12");
        runKeytool("-exportcert", "-alias", "loopback", "-storetype", "PKCS12", "-storepass:env", "LOCAL_DRAFT_TLS_SECRET",
                "-keystore", "server.p12", "-file", "server.cer");
        runKeytool("-importcert", "-noprompt", "-alias", "loopback", "-storetype", "PKCS12", "-storepass:env", "LOCAL_DRAFT_TLS_SECRET",
                "-keystore", "trust.p12", "-file", "server.cer");
    }

    void provider(String name, String module, String id) throws Exception {
        Path manifest = root.resolve(module).resolve("target/local-draft-" + id + ".classpath");
        if (!Files.isRegularFile(manifest)) throw new IllegalStateException("Missing " + manifest + "; run provider exporters first");
        // Atomically claim just this opt-in run's export; never delete another test process's files.
        Path claimed = Files.move(manifest, directory.resolve(name + ".classpath"), java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        String classpath = resolvedClasspath(Files.readString(claimed));
        Path fixture = root.resolve("common-a2a/target/test-classes");
        if (!Files.isRegularFile(fixture.resolve("com/bkanent/common/a2a/LocalDraftProviderFixture.class"))) {
            throw new IllegalStateException("Compile common-a2a test classes with -am");
        }
        Path work = Files.createDirectory(directory.resolve(name));
        Process child = launchJvm(name, classpath + File.pathSeparator + fixture,
                "com.bkanent.common.a2a.LocalDraftProviderFixture", name, directory.toString(), root.toString());
        Path ready = work.resolve("ready");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        while (!Files.isRegularFile(ready)) {
            if (!child.isAlive()) throw new AssertionError(name + " exited before readiness:\n" + log(name));
            if (System.nanoTime() >= deadline) throw new AssertionError(name + " readiness timeout:\n" + log(name));
            Thread.sleep(50);
        }
        endpoint(work);
    }

    void tradeAuthority() throws Exception {
        Path port = directory.resolve("trade-rpc-port");
        String secret = java.util.UUID.randomUUID().toString();
        String fence = java.util.UUID.randomUUID().toString();
        Files.writeString(directory.resolve("trade-rpc-secret"), secret);
        Files.writeString(directory.resolve("trade-rpc-fence"), fence);
        String classpath = resolvedClasspath(Files.readString(directory.resolve("listing.classpath")));
        Process child = launchJvm("trade-rpc", root.resolve("listing-master-service"), classpath,
                "com.bkanent.listing.rag.LocalTradeMarketingAuthority",
                port.toString(), Files.readString(directory.resolve("authority.pub")), secret, fence);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        while (!Files.isRegularFile(port) || Files.size(port) == 0) {
            if (!child.isAlive() || System.nanoTime() >= deadline) {
                throw new AssertionError("Listing 交易夹具未就绪：\n" + log("trade-rpc"));
            }
            Thread.sleep(50);
        }
    }

    static String endpoint(Path providerDirectory) throws IOException {
        int port = Integer.parseInt(Files.readString(providerDirectory.resolve("ready")));
        if (port < 1 || port > 65535) throw new IllegalStateException("Invalid fixture port");
        return "https://127.0.0.1:" + port + "/a2a";
    }

    void keys(KeyPair authority, KeyPair caller) throws IOException {
        writeKey("authority", authority);
        writeKey("caller", caller);
    }

    private void writeKey(String name, KeyPair key) throws IOException {
        Files.writeString(directory.resolve(name + ".pub"), ServiceIdentityCrypto.encodePublicKey(key.getPublic()));
        String encoded = java.util.Base64.getEncoder().encodeToString(key.getPrivate().getEncoded());
        Files.writeString(directory.resolve(name + ".pem"), "-----BEGIN PRIVATE KEY-----\n" + encoded + "\n-----END PRIVATE KEY-----\n");
    }

    Process runAgent(String main, String... arguments) throws IOException {
        String classpath = System.getProperty("surefire.test.class.path");
        if (classpath == null || classpath.isBlank()) throw new IllegalStateException("Launch with Maven Surefire");
        var childArgs = new ArrayList<>(List.of(directory.toString()));
        childArgs.addAll(List.of(arguments));
        return launchJvm("agent", resolvedClasspath(classpath), main, childArgs.toArray(String[]::new));
    }

    Path migration(String name) {
        return root.resolve("sql/migrations").resolve(name);
    }

    static String resolvedClasspath(String classpath) {
        var paths = new ArrayList<String>();
        for (String entry : classpath.split(Pattern.quote(File.pathSeparator), -1)) {
            // Surefire can leave a trailing separator. Omit empty entries (implicit working directory)
            // before appending the shared fixture, and never permit real relative entries in child JVMs.
            if (entry.isEmpty()) continue;
            if (!Path.of(entry).isAbsolute()) throw new IllegalArgumentException("Expected resolved Maven test classpath");
            paths.add(entry);
        }
        if (paths.isEmpty()) throw new IllegalArgumentException("Maven test classpath has no resolved entries");
        return String.join(File.pathSeparator, paths);
    }

    private Process launchJvm(String name, String classpath, String main, String... arguments) throws IOException {
        return launchJvm(name, directory, classpath, main, arguments);
    }

    private Process launchJvm(String name, Path cwd, String classpath, String main, String... arguments) throws IOException {
        // JDK argfile avoids exceeding the Windows CreateProcess command-line limit.
        var args = new ArrayList<String>();
        args.add("-Duser.timezone=UTC");
        // Fixture Mockito is a resolved test dependency. Install it explicitly so child JVMs need no
        // dynamic attach and still cannot inherit the user's Java options.
        for (String entry : classpath.split(Pattern.quote(File.pathSeparator))) {
            if (Path.of(entry).getFileName().toString().matches("mockito-core-[0-9][A-Za-z0-9.-]*\\.jar")) {
                args.add("-javaagent:" + entry);
                break;
            }
        }
        args.add("-cp");
        args.add(classpath);
        args.add(main);
        args.addAll(List.of(arguments));
        Path argfile = directory.resolve(name + ".args");
        Files.write(argfile, args.stream().map(LocalDraftProcesses::quote).toList());
        return start(name, cwd, List.of(tool("java"), "@" + argfile));
    }

    private void runKeytool(String... args) throws Exception {
        var command = new ArrayList<>(List.of(tool("keytool")));
        command.addAll(List.of(args));
        Process process = start("keytool", directory, command);
        if (!process.waitFor(12, TimeUnit.SECONDS) || process.exitValue() != 0) {
            throw new AssertionError("Fixture keytool failed:\n" + log("keytool"));
        }
        running.remove(process);
    }

    private Process start(String name, Path cwd, List<String> args) throws IOException {
        var builder = new ProcessBuilder(args).directory(cwd.toFile()).redirectErrorStream(true)
                .redirectOutput(directory.resolve(name + ".log").toFile());
        Map<String, String> environment = builder.environment();
        // Don't pass real application settings, TLS config, proxies, keys or java-agent options to child JVMs.
        environment.keySet().removeIf(key -> !SYSTEM_ENV.contains(key.toUpperCase(java.util.Locale.ROOT)));
        environment.put("TEMP", directory.toString());
        environment.put("TMP", directory.toString());
        environment.put("TMPDIR", directory.toString());
        environment.put("LOCAL_DRAFT_TLS_SECRET", tlsStoreSecret);
        Process process = builder.start();
        running.add(process);
        return process;
    }

    String log(String name) throws IOException {
        Path path = directory.resolve(name + ".log");
        if (!Files.isRegularFile(path)) return "";
        try (var stream = Files.newInputStream(path)) {
            return new String(stream.readNBytes(48 * 1024), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private static String quote(String value) {
        return '"' + value.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    private static String tool(String name) {
        String suffix = File.separatorChar == '\\' ? ".exe" : "";
        return Path.of(System.getProperty("java.home"), "bin", name + suffix).toString();
    }

    @Override public void close() throws Exception {
        for (Process process : running) process.destroy();
        for (Process process : running) {
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                if (!process.waitFor(4, TimeUnit.SECONDS)) throw new IOException("Fixture process did not stop");
            }
        }
        List<Path> owned;
        try (var paths = Files.walk(directory)) {
            owned = paths.sorted(Comparator.reverseOrder()).toList();
        }
        // Windows can keep a fixture JVM's bootstrap archive briefly locked after process exit.
        for (Path path : owned) {
            for (int attempt = 0; ; attempt++) {
                try {
                    Files.deleteIfExists(path);
                    break;
                } catch (java.nio.file.FileSystemException locked) {
                    if (attempt == 9) throw locked;
                    Thread.sleep(200);
                }
            }
        }
    }
}
