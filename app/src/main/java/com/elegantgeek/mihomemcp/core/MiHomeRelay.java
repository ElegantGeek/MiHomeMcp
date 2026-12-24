package com.elegantgeek.mihomemcp.core;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.ResultReceiver;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * v3.0.0 米家中继客户端。
 *
 * 本类不访问任何小米云 API，也不持有 token/ip 直连设备：
 * 它只把控制请求通过广播放进米家 App 进程，由米家自己的 XmPluginHostApi / DeviceController
 * 按米家原本的局域网、蓝牙、网关、云端策略执行，再把结果带回来。
 */
public final class MiHomeRelay {
    public static final String PKG_MIHOME = "com.xiaomi.smarthome";
    public static final String ACTION_RELAY = "com.elegantgeek.mihomemcp.action.MIHOME_RELAY";
    public static final String PROVIDER_AUTHORITY = "com.elegantgeek.mihomemcp.provider";
    public static final String PREFS = "relay_auth";
    public static final String KEY_TOKEN = "token";

    // 超时预算（ms）：v1.5.1 起 on/off 回读为 12s 长轮询（提前命中即返回），
    // control 预算需覆盖 就绪等待 + 原生动作 + 长轮询 + 余量，故 20000；其余 method 按 RelayBudget 对齐。
    public static final long LIST_TIMEOUT = RelayBudget.LIST_TIMEOUT;
    public static final long CONTROL_TIMEOUT = RelayBudget.CONTROL_TIMEOUT;
    public static final long STATE_TIMEOUT = 5000;
    public static final long PING_TIMEOUT = RelayBudget.PING_TIMEOUT;

    /** TTL 余量（ms）：在超时预算外再加一段广播排队/冷启动投递窗口，供 hook 侧过期判定。 */
    private static final long TTL_MARGIN_MS = 300;
    /** 最近成功回包就绪窗口、就绪等待预算、探测单次超时/间隔（见 RelayBudget 注释）。 */
    private static final long READY_WINDOW_MS = RelayBudget.READY_WINDOW_MS;
    private static final long READY_WAIT_MS = RelayBudget.READY_WAIT_CONTROL;
    private static final long PING_READY_TIMEOUT = RelayBudget.READY_POLL_TIMEOUT;
    private static final long READY_POLL_INTERVAL = RelayBudget.READY_POLL_INTERVAL;
    /** seq 持久化 prefs（bridge 侧每设备单调序号）。 */
    private static final String SEQ_PREFS = "relay_seq";

    /** 幂等 method：超时后可安全重试 1 次；control 等非幂等动作不重试。 */
    private static final Set<String> IDEMPOTENT = new HashSet<>(Arrays.asList("ping", "list", "state", "refresh", "rooms", "caps", "props"));

    /** 米家原生房间列表 / 能力树 / 小爱音箱控制器（mico SDK 远端调用）的超时预算。 */
    public static final long ROOMS_TIMEOUT = 8000;
    public static final long CAPS_TIMEOUT = 8000;
    public static final long PROPS_TIMEOUT = 10000;
    public static final long SPEAKER_TIMEOUT = 20000;

    /** 最近一次中继成功回包时刻（epoch ms），用于就绪新鲜度判定。 */
    private static volatile long sLastRelayOkAt = 0;

    private MiHomeRelay() {}

    private static final String TOKEN_FILE = "relay_token";

    /**
     * 中继 token 使用宿主/files 下的独立文件，并通过跨进程文件锁保证同一 App 的多个进程
     * （主进程 / plugin0 等）拿到同一个值；不再依赖多进程缓存不一致的 SharedPreferences。
     */
    public static String token(Context ctx) {
        if (ctx == null) return "";
        File dir = ctx.getApplicationContext().getFilesDir();
        if (dir == null) return "";
        File file = new File(dir, TOKEN_FILE);
        String existing = readTokenFile(file);
        if (existing.length() >= 16) return existing;
        File lockFile = new File(dir, TOKEN_FILE + ".lock");
        synchronized (MiHomeRelay.class) {
            existing = readTokenFile(file);
            if (existing.length() >= 16) return existing;
            try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
                 FileChannel ch = raf.getChannel();
                 FileLock ignored = ch.lock()) {
                existing = readTokenFile(file);
                if (existing.length() >= 16) return existing;
                String t = UUID.randomUUID().toString().replace("-", "");
                File tmp = new File(dir, TOKEN_FILE + ".tmp." + UUID.randomUUID().toString().replace("-", ""));
                try (FileOutputStream fo = new FileOutputStream(tmp)) {
                    fo.write(t.getBytes(StandardCharsets.UTF_8));
                    fo.flush();
                    fo.getFD().sync();
                }
                if (!tmp.renameTo(file)) {
                    try (FileOutputStream fo = new FileOutputStream(file, false)) {
                        fo.write(t.getBytes(StandardCharsets.UTF_8));
                        fo.flush();
                        fo.getFD().sync();
                    } finally {
                        //noinspection ResultOfMethodCallIgnored
                        tmp.delete();
                    }
                }
                return t;
            } catch (Throwable ignored) {
                // 文件系统异常时退回 SharedPreferences（仅同进程兜底，不改变主路径行为）。
                SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                String v = sp.getString(KEY_TOKEN, "");
                if (v == null || v.length() < 16) {
                    v = UUID.randomUUID().toString().replace("-", "");
                    sp.edit().putString(KEY_TOKEN, v).commit();
                }
                return v;
            }
        }
    }

    private static String readTokenFile(File f) {
        try {
            if (f == null || !f.isFile() || f.length() <= 0 || f.length() > 256) return "";
            byte[] b = java.nio.file.Files.readAllBytes(f.toPath());
            return new String(b, StandardCharsets.UTF_8).trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * Hook 侧校验广播 token：优先接受宿主进程自己的中继 token（HTTP MCP 服务与 Hook 同属米家 UID），
     * 兼容外部模块经 Provider 发起时携带的模块 token；两条路径都不再强依赖 Provider 可解析。
     */
    public static boolean isTrustedToken(Context ctx, String got) {
        if (got == null || got.isEmpty()) return false;
        try {
            String own = token(ctx);
            if (!own.isEmpty() && own.equals(got)) return true;
        } catch (Throwable ignored) {
        }
        try {
            String provider = fetchTokenFromProvider(ctx);
            return provider != null && !provider.isEmpty() && provider.equals(got);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 供米家进程校验广播来源：只允许能调用本模块 Provider 的调用方拿到 token。 */
    public static String fetchTokenFromProvider(Context ctx) {
        try {
            Bundle b = ctx.getContentResolver().call(
                    Uri.parse("content://" + PROVIDER_AUTHORITY), "relay_token", null, null);
            if (b == null) return "";
            String json = b.getString("json");
            if (json == null) return "";
            JSONObject o = new JSONObject(json);
            return o.optBoolean("ok", false) ? o.optString("token", "") : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** 发送一次中继请求并同步等待结果（调用方应在后台线程调用）。 */
    public static JSONObject request(Context ctx, String method, JSONObject args, long timeoutMs) {
        try {
            if (ctx == null) throw new Exception("context == null");
            JSONObject r = sendOnce(ctx, method, args, timeoutMs);
            // 幂等 method 超时：先纳入就绪等待（拉起米家 + 轮询 ping），再安全重试 1 次；
            // 重试超时不被压低到 3500ms 以下。control 等非幂等动作不重试。
            if (r.optBoolean("timeout", false) && IDEMPOTENT.contains(method)) {
                ensureReady(ctx, RelayBudget.READY_WAIT_LIST);
                sleepQuiet(400);
                JSONObject r2 = sendOnce(ctx, method, args, RelayBudget.listRetryTimeout(timeoutMs));
                r2.put("retried", true);
                return r2;
            }
            return r;
        } catch (InterruptedException ie) {
            // 中断显式处理：恢复中断标志，返回结构化取消结果；不当超时、不重试、不暴露裸文本。
            Thread.currentThread().interrupt();
            return interruptedResult(false, method);
        } catch (Throwable t) {
            JSONObject out = new JSONObject();
            try {
                out.put("ok", false);
                out.put("channel", "mihome");
                out.put("error", t.getMessage() == null ? t.toString() : t.getMessage());
            } catch (Throwable ignored) {}
            return out;
        }
    }

    /** 构造中断/取消结构化结果：sent 表示广播是否已发出（发送前中断=false，发送后=true）。 */
    private static JSONObject interruptedResult(boolean sent, String method) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false);
            out.put("channel", "mihome");
            out.put("interrupted", true);
            out.put("cancelled", true);
            out.put("sent", sent);
            out.put("error", RelayErrorPolicy.MSG_INTERRUPTED);
            if ("control".equals(method)) {
                out.put("note", "调用线程被中断，不自动重试；指令可能已下发，由 TTL/序号机制兜底");
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** 单次广播 + 等待回包。返回结果区分：纯超时 / 失败回包 / 空返回 / 异常。 */
    private static JSONObject sendOnce(Context ctx, String method, JSONObject args, long timeoutMs) throws Exception {
        JSONObject out = new JSONObject();
        long started = System.currentTimeMillis();
        JSONObject req = new JSONObject();
        req.put("token", token(ctx));
        req.put("method", method == null ? "" : method);
        req.put("args", args == null ? new JSONObject() : args);
        req.put("requestId", UUID.randomUUID().toString());
        // 发起时刻 + 有效窗口：hook 侧收到时若已超 TTL 直接丢弃，避免晚到执行。
        req.put("ts", System.currentTimeMillis());
        req.put("ttlMs", Math.max(300, timeoutMs) + TTL_MARGIN_MS);

        final CountDownLatch latch = new CountDownLatch(1);
        final JSONObject[] holder = new JSONObject[1];
        final JSONObject[] fallbackError = new JSONObject[1];
        final int[] code = new int[1];
        ResultReceiver receiver = new ResultReceiver(null) {
            @Override
            protected void onReceiveResult(int resultCode, Bundle resultData) {
                code[0] = resultCode;
                try {
                    String s = resultData == null ? null : resultData.getString("json");
                    JSONObject r = s == null ? null : new JSONObject(s);
                    if (r == null) return;
                    // 米家一个包有多个进程，只有真正初始化了 XmPluginHostApi 的进程才会回成功；
                    // 一旦收到成功立即使用，失败响应先兜底，避免被空壳子进程抢先污染结果。
                    if (r.optBoolean("ok", false)) {
                        holder[0] = r;
                        latch.countDown();
                    } else if (fallbackError[0] == null) {
                        fallbackError[0] = r;
                    }
                } catch (Throwable ignored) {
                }
            }
        };

        // 发送前先检查中断标志：已中断则直接返回取消结果，不发广播、不执行。
        if (Thread.currentThread().isInterrupted()) {
            return interruptedResult(false, method);
        }

        Intent i = new Intent(ACTION_RELAY);
        i.setPackage(PKG_MIHOME);
        i.putExtra("request", req.toString());
        i.putExtra("reply", receiver);
        i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
        ctx.getApplicationContext().sendBroadcast(i);

        boolean got;
        try {
            got = latch.await(Math.max(300, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            // 等待回包期间被中断：广播已发出（sent=true），不重试、不当超时；恢复中断标志。
            Thread.currentThread().interrupt();
            return interruptedResult(true, method);
        }
        long elapsed = System.currentTimeMillis() - started;
        if (!got) {
            if (fallbackError[0] != null) {
                // 收到过失败回包（非纯超时）：保留首个失败响应，归类为失败回包。
                JSONObject fe = fallbackError[0];
                fe.put("relay_ms", elapsed);
                fe.put("timeout", false);
                return fe;
            }
            out.put("ok", false);
            out.put("channel", "mihome");
            out.put("timeout", true);
            out.put("timeout_ms", timeoutMs);
            out.put("relay_ms", elapsed);
            out.put("error", "米家中继超时（约 " + timeoutMs + "ms 内无进程回包），可能米家未在后台运行或中继接收器未就绪");
            if ("control".equals(method)) out.put("note", "非幂等动作未自动重试，以免重复执行");
            return out;
        }
        JSONObject r = holder[0];
        if (r == null) {
            out.put("ok", false);
            out.put("channel", "mihome");
            out.put("timeout", false);
            out.put("error", "米家中继返回为空(code=" + code[0] + ")");
            return out;
        }
        if (!r.has("channel")) r.put("channel", "mihome");
        r.put("relay_ms", elapsed);
        sLastRelayOkAt = System.currentTimeMillis();
        return r;
    }

    public static JSONObject list(Context ctx) {
        return request(ctx, "list", new JSONObject(), LIST_TIMEOUT);
    }

    public static JSONObject control(Context ctx, MiDevice d, String action, Bundle extras) {
        JSONObject out = new JSONObject();
        try {
            if (d == null) throw new Exception("设备不存在");
            // 就绪预检：中继不在新鲜窗口内先 ping / 拉起米家并短等；仍不就绪则快速失败，
            // 不发控制广播，避免旧广播在进程冷启动后晚到执行。
            long readyStart = System.currentTimeMillis();
            if (!ensureReady(ctx, READY_WAIT_MS)) {
                if (Thread.currentThread().isInterrupted()) return interruptedResult(false, "control");
                out.put("ok", false);
                out.put("channel", "mihome");
                out.put("notReady", true);
                out.put("error", "米家中继未就绪（已尝试拉起米家）");
                return out;
            }
            // control 预算扣除已等待就绪时长，避免就绪等待与控制超时两段叠加。
            long readyWaited = System.currentTimeMillis() - readyStart;
            long ctrlTimeout = RelayBudget.controlTimeoutAfterReady(CONTROL_TIMEOUT, readyWaited,
                    RelayBudget.CONTROL_MARGIN_MS);
            JSONObject dev = d.toJson();
            JSONObject args = new JSONObject();
            args.put("device", dev);
            args.put("action", action == null ? "toggle" : action);
            if (extras != null) {
                if (extras.containsKey("value")) {
                    Object v = extras.get("value");
                    if (v instanceof Integer) args.put("value", (Integer) v);
                    else if (v instanceof Long) args.put("value", (Long) v);
                    else if (v instanceof Float) args.put("value", (Float) v);
                    else if (v instanceof Double) args.put("value", (Double) v);
                    else if (v instanceof Boolean) args.put("value", (Boolean) v);
                    else args.put("value", String.valueOf(v));
                }
                if (extras.containsKey("delta")) args.put("delta", extras.get("delta"));
                if (extras.containsKey("siid")) args.put("siid", extras.get("siid"));
                if (extras.containsKey("piid")) args.put("piid", extras.get("piid"));
                if (extras.containsKey("aiid")) args.put("aiid", extras.get("aiid"));
                if (extras.containsKey("args")) args.put("args", String.valueOf(extras.get("args")));
                for (String k : new String[]{"name", "nameType", "query", "text"}) {
                    if (extras.containsKey(k)) args.put(k, extras.get(k));
                }
                if (extras.containsKey("volume")) args.put("volume", extras.get("volume"));
                if (extras.containsKey("modeStr")) args.put("mode", extras.get("modeStr"));
                if (extras.containsKey("rawValue")) args.put("value", extras.get("rawValue"));
            }
            // 每设备单调递增 seq：hook 侧据此丢弃被更新指令取代的旧请求。
            String seqKey = "seq_" + (d.id == null || d.id.isEmpty() ? String.valueOf(d.did) : d.id);
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(SEQ_PREFS, Context.MODE_PRIVATE);
            long lastSeq = sp.getLong(seqKey, 0);
            long seq = RelayOrderGuard.nextSeq(System.currentTimeMillis(), lastSeq);
            sp.edit().putLong(seqKey, seq).apply();
            args.put("seq", seq);
            return request(ctx, "control", args, ctrlTimeout);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return interruptedResult(false, "control");
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("channel", "mihome");
                out.put("error", t.getMessage() == null ? t.toString() : t.getMessage());
            } catch (Throwable ignored) {
            }
            return out;
        }
    }

    public static JSONObject state(Context ctx, MiDevice d) {
        JSONObject args = new JSONObject();
        try {
            if (d != null) args.put("device", d.toJson());
        } catch (Throwable ignored) {
        }
        return request(ctx, "state", args, STATE_TIMEOUT);
    }

    /** 米家原生房间列表：hook 侧 XmPluginHostApi.getRoomAll()（RoomStat{id,name,dids}）。 */
    public static JSONObject rooms(Context ctx) {
        return request(ctx, "rooms", new JSONObject(), ROOMS_TIMEOUT);
    }

    /** 米家原生设备控制器能力树：hook 侧 DeviceController.getServices() 枚举属性/动作。 */
    public static JSONObject caps(Context ctx, JSONObject args) {
        return request(ctx, "caps", args == null ? new JSONObject() : args, CAPS_TIMEOUT);
    }

    /** 通用设备属性实时读取：hook 侧 DeviceController.getSpecProperties 按能力树读取任意属性。 */
    public static JSONObject properties(Context ctx, JSONObject args) {
        return request(ctx, "props", args == null ? new JSONObject() : args, PROPS_TIMEOUT);
    }

    /** 小爱音箱原生控制器（米家内嵌小爱能力）：播放控制/音量/TTS。 */
    public static JSONObject speaker(Context ctx, JSONObject args) {
        return request(ctx, "speaker", args == null ? new JSONObject() : args, SPEAKER_TIMEOUT);
    }

    public static JSONObject ping(Context ctx) {
        return request(ctx, "ping", new JSONObject(), PING_TIMEOUT);
    }

    /**
     * 就绪预检：最近成功回包在新鲜窗口内直接视为 ready；否则拉起米家（Keeper 冷启动约
     * 2400ms 沉降由轮询窗口覆盖）并轮询 ping，直到收到成功回包或耗尽 maxWaitMs。后台线程调用。
     */
    private static boolean ensureReady(Context ctx, long maxWaitMs) {
        long now = System.currentTimeMillis();
        if (RelayBudget.isReady(sLastRelayOkAt, now, READY_WINDOW_MS)) return true;
        long deadline = now + Math.max(0, maxWaitMs);
        while (System.currentTimeMillis() < deadline) {
            if (Thread.currentThread().isInterrupted()) return false;
            JSONObject p;
            try {
                p = request(ctx, "ping", new JSONObject(), PING_READY_TIMEOUT);
            } catch (Throwable t) {
                p = null;
            }
            if (p != null && RelayErrorPolicy.isInterrupted(p.optBoolean("interrupted"), p.optBoolean("cancelled"))) {
                return false;
            }
            if (p != null && p.optBoolean("ok", false)) {
                sLastRelayOkAt = System.currentTimeMillis();
                return true;
            }
            sleepQuiet(READY_POLL_INTERVAL);
        }
        return RelayBudget.isReady(sLastRelayOkAt, System.currentTimeMillis(), READY_WINDOW_MS);
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
