package com.elegantgeek.mihomemcp.core;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * v3.3.4 跨进程每设备序号存储 + 每设备执行锁（纯 Java，仅 java.io/nio/concurrent）。
 *
 * <p>米家包多个进程（main / :camera / :plugin0 / :plugin1）都会收到同一条控制广播。
 * 本类在 {@code dir}（hook 侧 {@code ctx.getFilesDir()/relay_seq}）下为每个设备维护：
 * <ul>
 *   <li>{@code lock_&lt;did&gt;.txt}：FileChannel 排他锁，保证同一设备在所有进程间串行执行；</li>
 *   <li>{@code seq_&lt;did&gt;.txt}：该设备已执行的最新序号，跨进程持久化。</li>
 * </ul>
 *
 * <p>调用方抢到 {@link Handle} 后：先 {@link #readLatest()} 比对请求 seq，过期则放弃；
 * 否则 {@link #commitSeq(long)} 写入最新序号再执行，最后在 finally 中 {@link #close()}。</p>
 */
public final class DeviceSeqStore {

    /** 同 JVM 内在飞的设备 did 集合，防止同进程重复收到广播二次执行。 */
    private static final Map<String, Object> JVM_LOCAL = new ConcurrentHashMap<>();

    private DeviceSeqStore() {}

    /**
     * 尝试按设备抢跨进程独占执行锁。非阻塞：抢不到立即返回 null，调用方应静默放弃。
     *
     * @param dir  存储目录（如 ctx.getFilesDir()/relay_seq），可为 null
     * @param did  设备稳定标识（内部 did 字符串），为空则不加锁返回 null
     * @return 锁句柄（必须在 finally 中 close）；抢不到 / 参数非法返回 null
     */
    public static Handle tryAcquire(File dir, String did) {
        if (dir == null || did == null || did.isEmpty()) return null;
        if (!dir.exists() && !dir.mkdirs()) return null;
        if (JVM_LOCAL.putIfAbsent(did, Boolean.TRUE) != null) return null;

        File lockFile = new File(dir, "lock_" + sanitize(did) + ".txt");
        File seqFile = new File(dir, "seq_" + sanitize(did) + ".txt");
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
                lock = null;
            }
            if (lock == null) {
                closeQuietly(raf, channel, null);
                JVM_LOCAL.remove(did);
                return null;
            }
            acquired = true;
            return new Handle(lockFile, seqFile, raf, channel, lock, did);
        } catch (IOException e) {
            closeQuietly(raf, channel, lock);
            JVM_LOCAL.remove(did);
            return null;
        } finally {
            if (!acquired) JVM_LOCAL.remove(did);
        }
    }

    /** 把 did 规范化为安全文件名片段：保留字母数字，其余替换为 '_'。 */
    public static String sanitize(String did) {
        StringBuilder sb = new StringBuilder(did.length());
        for (int i = 0; i < did.length(); i++) {
            char c = did.charAt(i);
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

    /** 锁句柄：持有设备排他锁，读写最新序号；执行完在 finally 中 close 释放。 */
    public static final class Handle implements AutoCloseable {
        private final File lockFile;
        private final File seqFile;
        private final RandomAccessFile raf;
        private final FileChannel channel;
        private final FileLock lock;
        private final String did;
        private boolean closed;

        Handle(File lockFile, File seqFile, RandomAccessFile raf, FileChannel channel,
               FileLock lock, String did) {
            this.lockFile = lockFile;
            this.seqFile = seqFile;
            this.raf = raf;
            this.channel = channel;
            this.lock = lock;
            this.did = did;
        }

        /** 读取该设备已执行的最新序号；文件缺失 / 解析失败返回 0。 */
        public synchronized long readLatest() {
            if (closed) return 0;
            try {
                if (!seqFile.exists()) return 0;
                RandomAccessFile s = new RandomAccessFile(seqFile, "r");
                try {
                    String line = s.readLine();
                    if (line == null || line.trim().isEmpty()) return 0;
                    return Long.parseLong(line.trim());
                } finally {
                    s.close();
                }
            } catch (Throwable ignored) {
                return 0;
            }
        }

        /** 写入最新执行序号（覆盖）。 */
        public synchronized void commitSeq(long seq) {
            if (closed) return;
            try {
                RandomAccessFile s = new RandomAccessFile(seqFile, "rw");
                try {
                    s.setLength(0);
                    s.writeBytes(String.valueOf(seq));
                } finally {
                    s.close();
                }
            } catch (Throwable ignored) {
            }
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
            JVM_LOCAL.remove(did);
        }
    }
}
