package com.bkanent.rag.security.http;

import com.bkanent.common.rag.RagException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class RagModelBudgetTest {
    @TempDir Path dir;

    @Test
    void neverCreatesRepairsTruncatesOrAcceptsNonPrefixLedger() throws IOException {
        Path file = dir.resolve("slots");
        for (String data : new String[]{null, "", "0".repeat(131), "0".repeat(133), "0".repeat(131) + "\n",
                "01" + "0".repeat(130), "1".repeat(131) + "x", "\uFEFF" + "0".repeat(129)}) {
            if (data != null) Files.writeString(file, data);
            assertThrows(RagException.class, () -> RagModelBudget.consumed(file));
            assertThrows(RagException.class, () -> RagModelBudget.reserve(file));
            if (data == null) assertTrue(Files.notExists(file));
            else assertEquals(data, Files.readString(file));
        }
        assertThrows(RagException.class, () -> RagModelBudget.reserve(dir));
        assertThrows(RagException.class, () -> RagModelBudget.reserve(Path.of("relative")));
    }

    @Test
    void rejectsLedgerAndParentLinks() throws Exception {
        Path ledger = Files.writeString(dir.resolve("slots"), "0".repeat(132));
        Path link;
        try {
            link = Files.createSymbolicLink(dir.resolve("alias"), ledger);
        } catch (IOException | UnsupportedOperationException unavailable) {
            // 常规 Windows 用户可能无创建符号链接的权限；目录联接同样不能重定向账本。
            if (!System.getProperty("os.name").startsWith("Windows")) throw unavailable;
            Path alias = dir.resolve("junction");
            Path target = Files.createDirectory(dir.resolve("target"));
            Path data = Files.move(ledger, target.resolve("slots"));
            var process = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J", "junction", "target")
                    .directory(dir.toFile()).redirectErrorStream(true).start();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
            try {
                assertThrows(RagException.class, () -> RagModelBudget.reserve(alias.resolve("slots")));
                assertEquals(0, RagModelBudget.consumed(data));
            } finally { Files.delete(alias); }
            return;
        }
        assertThrows(RagException.class, () -> RagModelBudget.reserve(link));
        Path aliasDir = Files.createSymbolicLink(dir.resolve("parent"), dir);
        assertThrows(RagException.class, () -> RagModelBudget.reserve(aliasDir.resolve("slots")));
        assertEquals(0, RagModelBudget.consumed(ledger));
    }

    @Test
    void cancellationAndExpiredDeadlineCannotSpendOrLeaveTheLedgerLocked() throws IOException {
        Path file = Files.writeString(dir.resolve("slots"), "0".repeat(132));
        Thread.currentThread().interrupt();
        try {
            assertThrows(RagException.class, () -> RagModelBudget.reserve(file));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally { Thread.interrupted(); }
        try (var ignored = RagHttpDeadline.until(System.nanoTime() - 1)) {
            assertThrows(RagException.class, () -> RagModelBudget.reserve(file));
        }
        assertEquals(0, RagModelBudget.consumed(file));
        RagModelBudget.reserve(file);
        assertEquals(1, RagModelBudget.consumed(file));
    }

    @Test
    void concurrentThreadsCannotLoseOrDuplicateSlots() throws Exception {
        Path ledger = Files.writeString(dir.resolve("slots"), "1".repeat(120) + "0".repeat(12));
        var pool = Executors.newFixedThreadPool(12);
        try {
            var results = pool.invokeAll(java.util.Collections.nCopies(40, (Callable<Integer>) () -> attempt(ledger)));
            int successes = 0;
            for (var result : results) successes += result.get();
            assertEquals(12, successes);
            assertEquals(132, RagModelBudget.consumed(ledger));
        } finally { pool.shutdownNow(); }
    }

    @Test
    void separateJvmsShareOneCapAndRestartCannotReinitializeIt() throws Exception {
        Path ledger = Files.writeString(dir.resolve("slots"), "0".repeat(132));
        var children = new ArrayList<Process>();
        try {
            for (int i = 0; i < 3; i++) children.add(worker(ledger));
            int total = 0;
            for (Process child : children) total += result(child);
            assertEquals(132, total);
            Process restarted = worker(ledger);
            children.add(restarted);
            assertEquals(0, result(restarted));
            assertEquals("1".repeat(132), Files.readString(ledger));
        } finally { children.forEach(Process::destroyForcibly); }
    }

    private static Process worker(Path file) throws IOException, java.net.URISyntaxException {
        var locations = List.of(Worker.class, RagModelBudget.class, RagException.class);
        var paths = new ArrayList<String>();
        for (Class<?> type : locations) paths.add(Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                String.join(File.pathSeparator, paths), Worker.class.getName(), file.toString()).redirectErrorStream(true).start();
    }

    private static int result(Process process) throws Exception {
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertEquals(0, process.exitValue(), output);
        return Integer.parseInt(output);
    }

    public static class Worker {
        public static void main(String[] args) {
            int successes = 0;
            for (int i = 0; i < 96; i++) successes += attempt(Path.of(args[0]));
            System.out.println(successes);
        }
    }

    private static int attempt(Path file) {
        try {
            RagModelBudget.reserve(file);
            return 1;
        } catch (RagException failure) {
            if (!"modelBudgetExhausted".equals(failure.field())) throw failure;
            return 0;
        }
    }
}
