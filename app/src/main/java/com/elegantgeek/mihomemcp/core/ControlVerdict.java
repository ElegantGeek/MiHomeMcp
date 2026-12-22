package com.elegantgeek.mihomemcp.core;

/**
 * 控制结果判定（纯 Java，不依赖 Android / org.json，便于 JVM 单测）。
 *
 * <p>语义约定（v1.5.1）：
 * <ul>
 *   <li>{@code dispatched}：指令已被米家原生控制器受理并下发（回调成功）；不代表设备状态已改变。</li>
 *   <li>{@code readable}：回读成功拿到了属性值。</li>
 *   <li>{@code matched}：回读值与期望值一致。</li>
 *   <li>{@code verified}：{@code readable && matched}，不再表示“只是读到了”。</li>
 *   <li>{@code confirmed}：{@code dispatched && readable && matched}，即已下发且回读确认。</li>
 *   <li>{@code status}：{@code confirmed} / {@code dispatched}（已下发未确认）/ {@code failed}。</li>
 * </ul>
 */
public final class ControlVerdict {
    public final boolean dispatched;
    public final boolean readable;
    public final boolean matched;
    public final boolean verified;
    public final boolean confirmed;
    public final boolean ok;
    public final String status;

    private ControlVerdict(boolean dispatched, boolean readable, boolean matched, boolean hasReadback) {
        this.dispatched = dispatched;
        this.readable = readable;
        this.matched = matched;
        this.verified = readable && matched;
        this.confirmed = dispatched && this.verified;
        // 有可回读属性时必须确认才算成功；无回读属性的纯动作成功只算“已下发”。
        this.ok = hasReadback ? this.confirmed : dispatched;
        this.status = this.confirmed ? "confirmed" : (dispatched ? "dispatched" : "failed");
    }

    /** 有可回读属性的写入/动作。 */
    public static ControlVerdict withReadback(boolean dispatched, boolean readable, boolean matched) {
        return new ControlVerdict(dispatched, readable, matched, true);
    }

    /** 没有可回读属性的纯动作（只能确认已下发）。 */
    public static ControlVerdict dispatchedOnly(boolean dispatched) {
        return new ControlVerdict(dispatched, false, false, false);
    }

    /** 纯语义辅助：verified 仅当回读成功且匹配。 */
    public static boolean isVerified(boolean readable, boolean matched) {
        return readable && matched;
    }
}