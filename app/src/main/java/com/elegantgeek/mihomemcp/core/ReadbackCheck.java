package com.elegantgeek.mihomemcp.core;

/**
 * v3.3.3 控制后回读判定（纯 Java，不依赖 Android / org.json，便于 JVM 全分支测试）。
 *
 * <p>本类只负责"期望值 vs 回读值"的类型归一化与比较；实际读数、重试节奏、
 * 日志与回包组装由 Hook 层完成。支持布尔、数值、字符串三类目标值，
 * 数值可带容差（温度等），布尔/开关按 1/0、true/false、on/off 归一化。</p>
 */
public final class ReadbackCheck {

    private ReadbackCheck() {}

    /** 比较结果。 */
    public static final class Result {
        /** 实际值是否达到期望值。 */
        public boolean match;
        /** 回读值是否可读（非 null、非数值解析失败之外的正常读数）。 */
        public boolean readable;
        public String expectedText = "";
        public String actualText = "";
        /** 未达标原因（可读）。 */
        public String reason = "";
    }

    /**
     * 比较期望值与实际值。
     *
     * @param expected  写入目标：Boolean / Number / String
     * @param actual    回读值（controller.getPropertyValue 返回）
     * @param tolerance 数值容差（布尔/字符串传 0；温度可传 0.5）
     */
    public static Result compare(Object expected, Object actual, double tolerance) {
        Result r = new Result();
        r.expectedText = describe(expected);
        r.actualText = describe(actual);
        if (actual == null) {
            r.readable = false;
            r.match = false;
            r.reason = "回读值为空";
            return r;
        }
        r.readable = true;

        if (expected instanceof Boolean) {
            boolean t = (Boolean) expected;
            boolean a = truthy(actual);
            r.match = (a == t);
            if (!r.match) r.reason = "布尔状态不符";
            return r;
        }

        if (expected instanceof Number) {
            double e = ((Number) expected).doubleValue();
            double a = asDouble(actual, Double.NaN);
            if (Double.isNaN(a)) {
                r.match = false;
                r.reason = "回读值非数值";
                return r;
            }
            r.match = Math.abs(e - a) <= tolerance + 1e-9;
            if (!r.match) r.reason = "数值不符(expect=" + e + ", actual=" + a + ")";
            return r;
        }

        String e = normalize(String.valueOf(expected));
        String a = normalize(String.valueOf(actual));
        r.match = e.equals(a);
        if (!r.match) r.reason = "文本不符";
        return r;
    }

    /** 布尔归一化：Boolean / Number 非零 / "true"/"on"/"1" 视为 true。 */
    public static boolean truthy(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof Number) return ((Number) v).doubleValue() != 0;
        String s = normalize(String.valueOf(v));
        return "true".equals(s) || "on".equals(s) || "1".equals(s);
    }

    /** 数值归一化；无法解析返回 NaN。 */
    public static double asDouble(Object v, double def) {
        if (v == null) return def;
        if (v instanceof Number) return ((Number) v).doubleValue();
        try {
            return Double.parseDouble(String.valueOf(v).trim());
        } catch (Throwable ignored) {
            return def;
        }
    }

    /** 文本归一化：去空白、小写、布尔/开关别名统一。 */
    public static String normalize(String s) {
        if (s == null) return "";
        return s.trim().toLowerCase(java.util.Locale.ROOT);
    }

    /** 供日志/回包展示的简短文本。 */
    public static String describe(Object v) {
        if (v == null) return "null";
        if (v instanceof Boolean) return Boolean.toString((Boolean) v);
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (d == Math.rint(d)) return String.valueOf((long) d);
            return String.valueOf(d);
        }
        return String.valueOf(v);
    }
}
