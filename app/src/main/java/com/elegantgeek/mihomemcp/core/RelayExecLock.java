package com.elegantgeek.mihomemcp.core;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * v3.3.3 跨进程单执行锁（纯 Java，不依赖 Android，便于 JVM 多线程/多进程测试）。
 *
 * <p>MiHomeRelay 发出的每条中继请求带一个唯一 requestId（UUID）。米家包有多个进程
 * （com.xiaomi.smarthome / :camera / :plugin0）都会注册本 Hook 并收到同一条广播。
 * 本类按 requestId 做跨进程互斥：只有抢到锁的进程执行并回包，抢不到的进程静默放弃，
 * 保证每条请求全局只执行一次、只回一个包、只写一条日志。</p>
 *
 * <p>互斥分两层：</p>
 * <ul>
 *   <li>跨进程：{@link FileChannel#tryLock()} 对锁文件加排他锁；其它进程 tryLock 返回 null
 *       或抛 {@link OverlappingFileLockException}。</li>
 *   <li>同 JVM：{@link #JVM_LOCAL} 记录在飞的 requestId，防止同一进程内重复收到广播二次执行。</li>
 * </ul>
 *
 * <p>锁在 {@link Handle#close()} 中释放并删除锁文件；进程异常退出后残留的锁文件由
 * {@link #cleanupStale(File, long)} 按时间窗清理，避免无限堆积。</p>
 */
public final class RelayExecLock {

    /** 残留锁文件超过该时长（ms）视为僵尸锁，下次抢锁前清理。默认 10 分钟。 */
    static final long STALE_AGE_MS = TimeUnit.MINUTES.toMillis(10);

    /** 同 JVM 内在飞的 requestId 集合（value 无实际含义）。 */
    private static final Map<String, Object> JVM_LOCAL = new ConcurrentHashMap<>();

    private RelayExecLock() {}

    /**
     * 尝试按 requestId 抢跨进程独占锁。非阻塞：抢不到立即返回 null，调用方应静默丢弃
     * （不回包、不记日志）。
     *
     * @param lockDir  锁文件目录（如 ctx.getFilesDir()/relay_locks），可为 null
     * @param requestId 中继请求唯一标识；为空则不加锁直接返回 null 由调用方决定
     * @return 抢到的锁句柄（必须在 finally 中 close）；抢不到 / 参数非法返回 null
     */
    public static Handle tryAcquire(File lockDir, String requestId) {
        if (lockDir == null || requestId == null || requestId.isEmpty()) return null;
        if (!lockDir.exists() && !lockDir.mkdirs()) return null;
        // 同 JVM 内重复广播：在飞的 requestId 不再二次执行。
        if (JVM_LOCAL.putIfAbsent(requestId, Boolean.TRUE) != null) return null;
        cleanupStale(lockDir, STALE_AGE_MS);

        File lockFile = new File(lockDir, "req_" + sanitize(requestId) + ".lock");
        RandomAccessFile raf = null;
        FileChannel channel = null;
        FileLock lock = null;
        boolean acquired = false;
        try {
            raf = new RandomAccessFile(lockFile, "rw");
            channel = raf.getChannel();
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException e) {
                // 同一 JVM 内已被占用：当作抢不到。
                lock = null;
            }
            if (lock == null) {
                closeQuietly(raf, channel, null);
                JVM_LOCAL.remove(requestId);
                return null;
            }
            acquired = true;
            return new Handle(lockFile, raf, channel, lock, requestId);
        } catch (IOException e) {
            closeQuietly(raf, channel, lock);
            JVM_LOCAL.remove(requestId);
            return null;
        } finally {
            if (!acquired) {
                // 兜底：任何未成功返回句柄的路径都不能把 JVM_LOCAL 残留。
                JVM_LOCAL.remove(requestId);
            }
        }
    }

    /**
     * 清理目录下超过 ageMs 未修改的僵尸锁文件（进程崩溃/被杀后残留的锁）。
     * 仅删除文件，不触碰仍被持有有效锁的文件；调用时机为抢锁前。
     */
    public static void cleanupStale(File dir, long ageMs) {
        if (dir == null || !dir.isDirectory()) return;
        long now = System.currentTimeMillis();
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            try {
                if (f.isFile() && f.getName().startsWith("req_") && f.getName().endsWith(".lock")
                        && now - f.lastModified() > ageMs) {
                    f.delete();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /** 把 requestId 规范化为安全文件名片段：保留字母数字，其余替换为 '_'。 */
    static String sanitize(String requestId) {
        StringBuilder sb = new StringBuilder(requestId.length());
        for (int i = 0; i < requestId.length(); i++) {
            char c = requestId.charAt(i);
            if (Character.isLetterOrDigit(c)) sb.append(c);
            else sb.append('_');
        }
        return sb.toString();
    }

    private static void closeQuietly(RandomAccessFile raf, FileChannel channel, FileLock lock) {
        try {
            if (lock != null && lock.isValid()) lock.release();
        } catch (Throwable ignored) {
        }
        try {
            if (channel != null) channel.close();
        } catch (Throwable ignored) {
        }
        try {
            if (raf != null) raf.close();
        } catch (Throwable ignored) {
        }
    }

    /** 锁句柄：持有排他锁与文件句柄，执行完在 finally 中 close 释放并删除锁文件。 */
    public static final class Handle implements AutoCloseable {
        private final File lockFile;
        private final RandomAccessFile raf;
        private final FileChannel channel;
        private final FileLock lock;
        private final String requestId;
        private boolean closed;

        Handle(File lockFile, RandomAccessFile raf, FileChannel channel, FileLock lock, String requestId) {
            this.lockFile = lockFile;
            this.raf = raf;
            this.channel = channel;
            this.lock = lock;
            this.requestId = requestId;
        }

        @Override
        public synchronized void close() {
            if (closed) return;
            closed = true;
            closeQuietly(raf, channel, lock);
            try {
                if (lockFile != null) lockFile.delete();
            } catch (Throwable ignored) {
            }
            JVM_LOCAL.remove(requestId);
        }
    }
}
