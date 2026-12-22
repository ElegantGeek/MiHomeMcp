package com.elegantgeek.mihomemcp.core;

/**
 * v3.3.4 ② 中继错误/取消策略（纯 Java，不依赖 Android / org.json，便于 JVM 全分支测试）。
 *
 * <p>把"中断取消 / 超时 / 普通失败 / 成功"四类结果统一分类，给出：错误码、可读文案、
 * 是否允许重试、是否算设备执行失败、是否允许覆盖旧缓存。中断（cancelled）语义贯穿
 * Relay → DeviceController → Provider：不重试、不算设备失败、不写坏旧缓存、不暴露
 * {@code java.lang.InterruptedException} 裸文本。</p>
 */
public final class RelayErrorPolicy {

    public static final String CODE_OK = "ok";
    public static final String CODE_INTERRUPTED = "interrupted";
    public static final String CODE_TIMEOUT = "timeout";
    public static final String CODE_FAILED = "failed";

    public static final String MSG_INTERRUPTED = "请求被中断（已取消）";
    public static final String MSG_TIMEOUT = "米家中继超时";
    public static final String MSG_FAILED = "米家中继失败";

    private RelayErrorPolicy() {}

    /** 结果是否为中断/取消语义（interrupted 或 cancelled 标记任一为真）。 */
    public static boolean isInterrupted(boolean interrupted, boolean cancelled) {
        return interrupted || cancelled;
    }

    /** 是否允许重试：中断一律不重试；超时/普通失败由上层按 method 幂等性决定。 */
    public static boolean allowRetry(boolean interrupted) {
        return !interrupted;
    }

    /** 是否算设备执行失败：中断不算，其余按 ok 判定。 */
    public static boolean isDeviceFailure(boolean interrupted, boolean ok) {
        return !interrupted && !ok;
    }

    /** 是否允许覆盖/写坏旧缓存：中断不覆盖，保留旧缓存字段。 */
    public static boolean mayOverwriteCache(boolean interrupted) {
        return !interrupted;
    }

    /**
     * 全分支分类。
     *
     * @param interrupted 是否被中断
     * @param sent        广播是否已发出（中断发生在发送前 sent=false，发送后 sent=true）
     * @param timeout     是否纯超时
     * @param ok          业务是否成功
     */
    public static Decision classify(boolean interrupted, boolean sent, boolean timeout, boolean ok) {
        String code;
        String message;
        if (interrupted) {
            code = CODE_INTERRUPTED;
            message = MSG_INTERRUPTED;
        } else if (ok) {
            code = CODE_OK;
            message = "";
        } else if (timeout) {
            code = CODE_TIMEOUT;
            message = MSG_TIMEOUT;
        } else {
            code = CODE_FAILED;
            message = MSG_FAILED;
        }
        return new Decision(code, message, interrupted, interrupted, timeout, sent,
                allowRetry(interrupted), isDeviceFailure(interrupted, ok), mayOverwriteCache(interrupted));
    }

    /** 分类结果（不可变数据载体）。 */
    public static final class Decision {
        public final String code;
        public final String message;
        public final boolean interrupted;
        public final boolean cancelled;
        public final boolean timeout;
        public final boolean sent;
        public final boolean allowRetry;
        public final boolean deviceFailure;
        public final boolean overwriteCache;

        Decision(String code, String message, boolean interrupted, boolean cancelled, boolean timeout,
                 boolean sent, boolean allowRetry, boolean deviceFailure, boolean overwriteCache) {
            this.code = code;
            this.message = message;
            this.interrupted = interrupted;
            this.cancelled = cancelled;
            this.timeout = timeout;
            this.sent = sent;
            this.allowRetry = allowRetry;
            this.deviceFailure = deviceFailure;
            this.overwriteCache = overwriteCache;
        }
    }
}
