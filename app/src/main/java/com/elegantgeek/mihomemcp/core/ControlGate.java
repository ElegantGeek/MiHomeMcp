package com.elegantgeek.mihomemcp.core;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * v3.3.3 重复触发治理（纯 Java，不依赖 Android / org.json，便于 JVM 并发与边界测试）。
 *
 * <p>三块能力：
 * <ul>
 *   <li><b>每设备单飞锁</b>：同一设备同时只允许 1 条控制在途；后到请求在等待预算内排队，
 *       超时仍在途则返回 busy；不同设备互不阻塞；释放必须配对调用（finally）。</li>
 *   <li><b>on/off 幂等跳过</b>：v1.5.1 起已禁用（恒不跳过），避免陈旧/未知状态导致假成功。</li>
 *   <li><b>语音去重</b>：按 {@code 设备|动作|归一化文本} 在窗口内去重，归一化做
 *       trim / lower / 去空白标点。</li>
 * </ul>
 */
public final class ControlGate {

    private static final Map<String, Object> FLIGHT = new ConcurrentHashMap<>();

    private ControlGate() {}

    /** 单飞锁进入结果。token 为归属句柄，仅持 token 者可释放，避免 busy 方误删在途持有者的锁。 */
    public static final class Enter {
        public final boolean entered;
        public final boolean busy;
        public final Object token;

        private Enter(boolean entered, boolean busy, Object token) {
            this.entered = entered;
            this.busy = busy;
            this.token = token;
        }

        static Enter entered(Object token) { return new Enter(true, false, token); }
        static Enter busy() { return new Enter(false, true, null); }
    }

    /**
     * 尝试进入某设备的单飞锁。
     *
     * @param deviceId 设备 id；null/空归入匿名槽位
     * @param waitMs  等待预算（毫秒），后台线程内等待，不阻塞主线程
     * @return entered=true 已抢到（token 非空）；busy=true 等待预算内仍在途，拒绝本条（token=null）
     */
    public static Enter tryEnter(String deviceId, long waitMs) {
        String id = normalizeId(deviceId);
        Object monitor = new Object();
        Object existing = FLIGHT.putIfAbsent(id, monitor);
        if (existing == null) return Enter.entered(monitor);
        long deadline = System.currentTimeMillis() + Math.max(0, waitMs);
        synchronized (existing) {
            while (FLIGHT.get(id) == existing) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) return Enter.busy();
                try {
                    existing.wait(remain);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return Enter.busy();
                }
            }
        }
        Object m2 = FLIGHT.putIfAbsent(id, monitor);
        return m2 == null ? Enter.entered(monitor) : Enter.busy();
    }

    /**
     * 释放某设备单飞锁。仅当 map 中当前持有者与 token 一致时才删除并唤醒排队者；
     * token=null（busy 方）直接返回，不会误删在途持有者的锁。必须与 tryEnter 配对在 finally 中调用。
     */
    public static void release(String deviceId, Object token) {
        if (token == null) return;
        String id = normalizeId(deviceId);
        Object m = FLIGHT.get(id);
        if (m == token) {
            FLIGHT.remove(id);
            synchronized (m) { m.notifyAll(); }
        }
    }

    private static String normalizeId(String deviceId) {
        return (deviceId == null || deviceId.isEmpty()) ? "_" : deviceId;
    }

    /** 状态是否新鲜：时间戳有效且 now-ts 落在 [0, maxAgeMs] 内。 */
    public static boolean isFresh(long ts, long now, long maxAgeMs) {
        return ts > 0 && now - ts >= 0 && now - ts <= maxAgeMs;
    }

    /**
     * on/off 幂等跳过判定（已禁用，恒返回 false）。
     *
     * <p>v1.5.1 起移除 on/off 幂等跳过：本地缓存状态可能是陈旧/未知的，跳过下发会造成“假成功”。
     * 无论状态已知、未知还是已等于目标值，都必须真实走米家原生控制器下发并回读确认。</p>
     */
    public static boolean shouldSkipOnOff(boolean stateOn, boolean fresh, boolean targetOn) {
        return false;
    }

    /** 文本归一化：trim / lower / 去空白与标点，保留字母、数字与 CJK 汉字。 */
    public static String normalizeText(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (char c : s.toLowerCase(Locale.ROOT).toCharArray()) {
            if (Character.isLetterOrDigit(c) || (c >= 0x4E00 && c <= 0x9FFF)) sb.append(c);
        }
        return sb.toString();
    }

    /** 语音去重键：deviceId|action|归一化文本。 */
    public static String voiceKey(String deviceId, String action, String text) {
        return (deviceId == null ? "" : deviceId) + "|"
                + (action == null ? "" : action) + "|" + normalizeText(text);
    }

    /**
     * 语音指令去重器（线程安全）：窗口内同键第二次起判为重复。
     */
    public static final class Deduper {
        private final Map<String, Long> lastSeen = new ConcurrentHashMap<>();

        /**
         * @return true=窗口内重复（调用方应复用上次结果，不重复下发）；false=首次，已记录
         */
        public boolean isDuplicate(String deviceId, String action, String text, long nowMs, long windowMs) {
            String key = voiceKey(deviceId, action, text);
            Long last = lastSeen.get(key);
            if (last != null && nowMs - last < windowMs) return true;
            lastSeen.put(key, nowMs);
            return false;
        }
    }
}
