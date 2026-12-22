package com.elegantgeek.mihomemcp.core;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * v3.3.3 日志规范化与崩溃采集过滤（纯 Java，不依赖 Android / org.json，便于 JVM 样本测试）。
 *
 * <p>职责：
 * <ul>
 *   <li>给缺少时间戳前缀的日志行补 {@code MM-dd HH:mm:ss}（与历史 {@code now()} 格式一致），
 *       并保证每条拼接后以 {@code \n} 结尾，避免 {@code OK12-19} 这种行内粘连；</li>
 *   <li>按时间窗、相关包名 / 关键字对崩溃块做分块过滤，块保留完整（FATAL EXCEPTION /
 *       Fatal signal 起始及其 {@code Process:} 行），无关历史崩溃（init/libc、联系人、
 *       NightModeUtils 等）整段剔除。</li>
 * </ul>
 */
public final class LogSanitizer {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss");
    private static final Pattern LINE_TIME = Pattern.compile(
            "(\\d{2})-(\\d{2})\\s+(\\d{2}):(\\d{2}):(\\d{2})(?:\\.(\\d{3}))?");
    private static final Pattern STAMPED = Pattern.compile("^\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}.*");

    /** 崩溃块起始特征（E/AndroidRuntime 帧行归当前块，不另起块；Process: 为块内归属行）。 */
    private static final Pattern BLOCK_START = Pattern.compile(
            "FATAL EXCEPTION|Fatal signal|^\\*\\*\\*");
    private static final Pattern PROCESS_LINE = Pattern.compile("Process:\\s+([\\w.]+)");

    /** 明确排除的无关包 / 进程关键字（整段剔除，不截半）。 */
    private static final Set<String> EXCLUDED = new HashSet<>(Arrays.asList(
            "com.android.contacts", "NightModeUtils"));

    private LogSanitizer() {}

    /** 相关包名白名单（crash buffer 过滤用；systemui 可选保留）。 */
    public static final Set<String> DEFAULT_PACKAGES = new HashSet<>(Arrays.asList(
            "com.elegantgeek.mihomemcp",
            "com.xiaomi.smarthome",
            "com.heytap.mydevices",
            "speechassist",
            "voiceassist",
            "com.android.systemui",
            "systemui"));

    /** 相关关键字（且需进程相关，避免把无关 FATAL 历史块误收）。 */
    public static final Set<String> DEFAULT_KEYWORDS = new HashSet<>(Arrays.asList(
            "EG-MiHomeBridge", "EgMiBridge", "LSPosed", "Xposed", "FATAL", "AndroidRuntime"));

    /**
     * 防御性规范化：若传入内容不以 {@code \n} 结尾则补一个；空内容返回空串。
     * 多行块保留块内原有换行。
     */
    public static String normalizeAppend(String lines) {
        if (lines == null || lines.isEmpty()) return "";
        return lines.endsWith("\n") ? lines : lines + "\n";
    }

    /** 单行补时间戳 + 换行（已有前缀的行不重复加）。 */
    public static String stampLine(String line, long nowMs) {
        if (line == null) line = "";
        String body = line.endsWith("\n") ? line.substring(0, line.length() - 1) : line;
        return stampBody(body, nowMs) + "\n";
    }

    /**
     * 多行块逐行补时间戳：已带 {@code MM-dd HH:mm:ss} 前缀的行保持原样，其余补前缀；
     * 块内换行保留，整体以 {@code \n} 结尾。
     */
    public static String stampBlock(String lines, long nowMs) {
        if (lines == null || lines.isEmpty()) return "";
        String[] raw = lines.split("\\r?\\n", -1);
        StringBuilder sb = new StringBuilder();
        for (String body : raw) {
            if (body.isEmpty()) continue;
            sb.append(stampBody(body, nowMs)).append('\n');
        }
        return sb.toString();
    }

    private static String stampBody(String body, long nowMs) {
        if (body.matches(STAMPED.pattern())) return body;
        String prefix = LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), ZoneId.systemDefault()).format(TS);
        return prefix + " " + body;
    }

    /**
     * 崩溃块分块过滤。
     *
     * @param lines    logcat 原始行（已按行拆分）
     * @param nowMs    当前时间戳（毫秒）
     * @param windowMs 时间窗（毫秒，如 24h = 86_400_000）
     * @param packages 相关包名白名单
     * @param keywords 相关关键字
     * @return 保留的崩溃块（块内多行用 {@code \n} 连接），顺序与输入一致
     */
    public static List<String> filterCrashBlocks(List<String> lines, long nowMs, long windowMs,
                                                 Set<String> packages, Set<String> keywords) {
        List<String> kept = new ArrayList<>();
        if (lines == null || lines.isEmpty()) return kept;
        Set<String> pkgs = packages == null ? DEFAULT_PACKAGES : packages;
        Set<String> kws = keywords == null ? DEFAULT_KEYWORDS : keywords;

        List<List<String>> blocks = splitBlocks(lines);
        for (List<String> block : blocks) {
            String pkg = blockPackage(block);
            if (isExcluded(block, pkg)) continue;
            boolean whitelisted = pkg != null && pkgs.contains(pkg);
            if (pkg == null) {
                // 无 Process: 归属的残块：仅当行内显式命中白名单包才保留，否则整段丢弃，不半保留
                if (!containsWhitelisted(block, pkgs)) continue;
            }
            if (!withinWindow(block, nowMs, windowMs)) continue;
            if (!whitelisted && !matchesKeyword(block, kws)) continue;
            kept.add(String.join("\n", block));
        }
        return kept;
    }

    /** 提取块内 {@code Process: <pkg>} 归属包；无则返回 null。 */
    private static String blockPackage(List<String> block) {
        for (String line : block) {
            Matcher m = PROCESS_LINE.matcher(line);
            if (m.find()) return m.group(1);
        }
        return null;
    }

    /** 按空行 / 块起始特征把原始行切成块，块内不截半。 */
    private static List<List<String>> splitBlocks(List<String> lines) {
        List<List<String>> blocks = new ArrayList<>();
        List<String> cur = new ArrayList<>();
        for (String raw : lines) {
            String line = raw == null ? "" : raw;
            if (line.trim().isEmpty()) {
                if (!cur.isEmpty()) { blocks.add(cur); cur = new ArrayList<>(); }
                continue;
            }
            if (!cur.isEmpty() && BLOCK_START.matcher(line).find()) {
                blocks.add(cur);
                cur = new ArrayList<>();
            }
            cur.add(line);
        }
        if (!cur.isEmpty()) blocks.add(cur);
        return blocks;
    }

    private static boolean isExcluded(List<String> block, String pkg) {
        if (pkg != null) {
            for (String ex : EXCLUDED) {
                if (pkg.equals(ex) || pkg.startsWith(ex + ".")) return true;
            }
        }
        for (String line : block) {
            for (String ex : EXCLUDED) {
                if (line.contains(ex)) return true;
            }
            // init / libc 进程内的早期无关崩溃（如 init: ... SIGABRT / libc ...）
            if (line.matches("^\\s*(init|libc)\\b.*")) return true;
        }
        return false;
    }

    /** 块内是否显式命中任一白名单包名（残块归属判定用）。 */
    private static boolean containsWhitelisted(List<String> block, Set<String> pkgs) {
        for (String line : block) {
            for (String pkg : pkgs) {
                if (pkg != null && !pkg.isEmpty() && line.contains(pkg)) return true;
            }
        }
        return false;
    }

    private static boolean matchesKeyword(List<String> block, Set<String> kws) {
        for (String line : block) {
            for (String kw : kws) {
                if (kw != null && !kw.isEmpty() && line.contains(kw)) return true;
            }
        }
        return false;
    }

    /**
     * 时间窗判定：块内任一可解析时间落在窗口内即保留；全部可解析且都在窗口外则剔除；
     * 完全无时间戳的块交给包名 / 关键字相关性判定，不擅自丢弃。
     */
    private static boolean withinWindow(List<String> block, long nowMs, long windowMs) {
        boolean anyParsed = false;
        for (String line : block) {
            Long t = parseLineTime(line, nowMs);
            if (t == null) continue;
            anyParsed = true;
            if (t >= nowMs - windowMs && t <= nowMs + 120_000L) return true;
        }
        return !anyParsed;
    }

    /**
     * 解析行首 {@code MM-dd HH:mm:ss[.SSS]} 时间戳；年份按当前年补全，
     * 若解析结果比当前晚 2 天以上（跨年回绕）则回退一年。解析失败返回 null。
     */
    public static Long parseLineTime(String line, long nowMs) {
        if (line == null) return null;
        Matcher m = LINE_TIME.matcher(line);
        if (!m.find()) return null;
        try {
            int month = Integer.parseInt(m.group(1));
            int day = Integer.parseInt(m.group(2));
            int hour = Integer.parseInt(m.group(3));
            int minute = Integer.parseInt(m.group(4));
            int second = Integer.parseInt(m.group(5));
            LocalDateTime now = LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), ZoneId.systemDefault());
            LocalDateTime t = now.withMonth(month).withDayOfMonth(day).withHour(hour)
                    .withMinute(minute).withSecond(second).withNano(0);
            if (t.isAfter(now.plusDays(2))) t = t.minusYears(1);
            return t.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        } catch (Throwable ignored) {
            return null;
        }
    }
}
