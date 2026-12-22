package com.elegantgeek.mihomemcp.core;

/**
 * v3.3.4 中继请求顺序/时效判定（纯 Java，不依赖 Android / org.json，便于 JVM 边界与并发测试）。
 *
 * <p>三块纯判定：
 * <ul>
 *   <li><b>TTL 过期</b>：请求发起时刻 {@code ts} + {@code ttlMs} 早于当前时刻 → 丢弃，
 *       避免广播排队到米家进程冷启动后才投递、晚到执行。</li>
 *   <li><b>序号乱序</b>：请求 seq 小于该设备已执行的 latest seq → 被更新指令取代，丢弃。</li>
 *   <li><b>就绪新鲜度</b>：最近一次中继成功回包在窗口内视为 ready。</li>
 * </ul>
 */
public final class RelayOrderGuard {

    private RelayOrderGuard() {}

    /** 请求是否已过期：now > ts + ttlMs。 */
    public static boolean isExpired(long ts, long ttlMs, long nowMs) {
        if (ts <= 0 || ttlMs <= 0) return false;
        return nowMs > ts + ttlMs;
    }

    /** 请求已等待时长（ms）；ts 缺失返回 -1。 */
    public static long ageMs(long ts, long nowMs) {
        return ts <= 0 ? -1 : Math.max(0, nowMs - ts);
    }

    /** 请求序号是否已被更新指令取代：reqSeq < latestSeq。 */
    public static boolean isStaleSeq(long reqSeq, long latestSeq) {
        return reqSeq < latestSeq;
    }

    /**
     * 生成下一个单调递增 seq：max(nowMs, lastSeq + 1)。
     * 同毫秒内连续下发靠 lastSeq+1 保证单调；跨设备独立计数。
     */
    public static long nextSeq(long nowMs, long lastSeq) {
        return Math.max(nowMs, lastSeq + 1);
    }

    /** 中继是否就绪：最近一次成功回包在 freshWindowMs 内。 */
    public static boolean isReady(long lastRelayOkAt, long nowMs, long freshWindowMs) {
        return lastRelayOkAt > 0 && nowMs - lastRelayOkAt >= 0 && nowMs - lastRelayOkAt <= freshWindowMs;
    }
}
