package com.elegantgeek.mihomemcp.core;

/**
 * v3.3.4 ④ 中继预算与就绪窗口策略（纯 Java，不依赖 Android / org.json，便于 JVM 测试）。
 *
 * <p>集中 ping / list（首/重试）/ control（含就绪等待）的超时预算与就绪新鲜度判定，
 * 保证各段时长互相自洽：control 预算扣除已等待就绪时长，list 重试不被压低到 3500ms 以下。</p>
 */
public final class RelayBudget {

    /** ping 单次超时（ms）：冷启动进程/接收器就绪需要 1~3s，旧值 1500 偏短。 */
    public static final long PING_TIMEOUT = 2500;
    /** list 首次超时（ms）。 */
    public static final long LIST_TIMEOUT = 4000;
    /** list 幂等重试超时下限（ms）：重试不得低于该值。 */
    public static final long LIST_RETRY_MIN = 3500;
    /** control 总超时预算（ms）：原生控制 + on/off 14s 回读长轮询（含回退路径）+ 余量（v1.5.1 长轮询）。 */
    public static final long CONTROL_TIMEOUT = 22000;
    /** control 就绪等待预算（ms），从 CONTROL_TIMEOUT 内扣减。 */
    public static final long READY_WAIT_CONTROL = 1500;
    /** list/state 就绪等待预算（ms）。 */
    public static final long READY_WAIT_LIST = 2500;
    /** 就绪探测单次 ping 超时与轮询间隔（ms）。 */
    public static final long READY_POLL_TIMEOUT = 1000;
    public static final long READY_POLL_INTERVAL = 500;
    /** 最近成功回包在该窗口（ms）内视为 ready，直接下发。 */
    public static final long READY_WINDOW_MS = 3000;
    /** control 预算预留余量（ms），扣就绪等待后再扣除。 */
    public static final long CONTROL_MARGIN_MS = 500;
    /** control 扣减后的超时下限（ms）：至少覆盖 12s 长轮询 + 动作/回读余量。 */
    public static final long CONTROL_TIMEOUT_MIN = 19000;

    private RelayBudget() {}

    /** 就绪新鲜度：最近成功回包在窗口内。 */
    public static boolean isReady(long lastOkAt, long nowMs, long windowMs) {
        return lastOkAt > 0 && nowMs - lastOkAt >= 0 && nowMs - lastOkAt <= windowMs;
    }

    /** list 幂等重试超时：不低于 {@link #LIST_RETRY_MIN}，且不超过首超时。 */
    public static long listRetryTimeout(long firstTimeoutMs) {
        return Math.max(LIST_RETRY_MIN, Math.min(firstTimeoutMs, LIST_TIMEOUT));
    }

    /**
     * control 扣除已等待就绪时长后的剩余控制预算，不低于 {@link #CONTROL_TIMEOUT_MIN}。
     * 避免"就绪等待 + control 超时"两段叠加把总耗时放大。
     */
    public static long controlTimeoutAfterReady(long controlTimeoutMs, long readyWaitedMs, long marginMs) {
        long waited = Math.max(0, readyWaitedMs);
        long margin = Math.max(0, marginMs);
        return Math.max(CONTROL_TIMEOUT_MIN, controlTimeoutMs - waited - margin);
    }
}
