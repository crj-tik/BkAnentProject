package com.bkanent.rag.security.http;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/** 运维预置的本地账本：固定 132 字节，已用前缀为 ASCII 1，其余为 ASCII 0。 */
public final class RagModelBudget {
    public static final String CONFIG = "RAG_MODEL_BUDGET_FILE";
    public static final int LIMIT = 132;
    // 在打开文件前串行化，避免同 JVM 的重叠锁，以及关闭另一描述符释放进程文件锁。
    private static final ReentrantLock LOCAL_LOCK = new ReentrantLock();

    private RagModelBudget() { }

    /** 只读同一份账本，在锁内校验完整格式；不可读时绝不按零次处理。 */
    public static int consumed(Path file) {
        return access(file, false);
    }

    static void reserve(Path file) {
        access(file, true);
    }

    private static int access(Path file, boolean reserve) {
        long deadline = RagHttpDeadline.capture(Duration.ofSeconds(8));
        try {
            if (!LOCAL_LOCK.tryLock(RagHttpDeadline.remainingNanos(deadline), TimeUnit.NANOSECONDS)) {
                throw RagHttpDeadline.timeout();
            }
            try {
                // 目录由运维控制，所有 JVM 必须挂载同一文件；运行中禁止替换、回滚或重建。
                if (!file.isAbsolute() || !file.equals(file.toRealPath()) || !Files.isRegularFile(file, NOFOLLOW_LINKS)) {
                    throw denied();
                }
                try (var channel = reserve ? FileChannel.open(file, READ, WRITE, NOFOLLOW_LINKS)
                        : FileChannel.open(file, READ, NOFOLLOW_LINKS);
                     var lock = lock(channel, !reserve, deadline)) {
                    if (channel.size() != LIMIT) throw denied();
                    var slots = ByteBuffer.allocate(LIMIT);
                    while (slots.hasRemaining()) {
                        if (channel.read(slots) <= 0) throw denied();
                    }
                    int count = 0;
                    while (count < LIMIT && slots.get(count) == '1') count++;
                    for (int i = count; i < LIMIT; i++) if (slots.get(i) != '0') throw denied();
                    if (!reserve) return count;
                    if (count == LIMIT) throw new RagException(RagErrorCode.ENDPOINT_POLICY_DENIED, "modelBudgetExhausted");
                    // 不截断、不换文件；持久化成功后才准发送，超时、崩溃和下游失败均不退款。
                    if (channel.write(ByteBuffer.wrap(new byte[]{'1'}), count) != 1) throw denied();
                    channel.force(true);
                    return count + 1;
                }
            } finally {
                LOCAL_LOCK.unlock();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw RagHttpDeadline.timeout();
        } catch (IOException | SecurityException | UnsupportedOperationException | OverlappingFileLockException invalid) {
            throw denied();
        }
    }

    private static FileLock lock(FileChannel channel, boolean shared, long deadline) throws IOException, InterruptedException {
        for (;;) {
            long remaining = RagHttpDeadline.remainingNanos(deadline);
            FileLock lock = channel.tryLock(0, Long.MAX_VALUE, shared);
            if (lock != null) return lock;
            TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(5)));
        }
    }

    static RagException denied() {
        return new RagException(RagErrorCode.ENDPOINT_POLICY_DENIED, "modelBudget");
    }
}
