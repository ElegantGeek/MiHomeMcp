package com.elegantgeek.mihomemcp.hooks;

import android.app.Application;
import android.content.Context;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;

import com.elegantgeek.mihomemcp.core.log.EgLc;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.concurrent.ConcurrentLinkedQueue;

import io.github.libxposed.api.XposedModule;

/**
 * hook 进程（mydevices / systemui / 小布）与本模块 App 进程通信的桥：
 * ContentResolver.call("content://com.elegantgeek.mihomemcp.provider")，
 * 同步拿配置/执行本地控制。无服务器、无网络中转。
 */
public class Bridge {
    public static final String PROVIDER_AUTHORITY = "com.elegantgeek.mihomemcp.provider";
    public static final Uri PROVIDER_URI = Uri.parse("content://" + PROVIDER_AUTHORITY);
    public static final String PKG = "com.elegantgeek.mihomemcp";
    public static final String TAG = "EgMiBridge";
    private static volatile Context sApp;

    public static Context ctx(Object thisObj) {
        if (thisObj instanceof Context) {
            Context c = ((Context) thisObj).getApplicationContext();
            if (c != null) {
                sApp = c;
                return c;
            }
        }
        Context c = sApp;
        if (c != null) return c;
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getDeclaredMethod("currentActivityThread").invoke(null);
            if (thread == null) {
                thread = at.getDeclaredMethod("systemMain").invoke(null);
            }
            Object app = at.getDeclaredMethod("getApplication").invoke(thread);
            if (app instanceof Context) {
                sApp = ((Context) app).getApplicationContext();
                if (sApp != null) return sApp;
                sApp = (Context) app;
                return sApp;
            }
        } catch (Throwable ignored) {
        }
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getDeclaredMethod("currentApplication").invoke(null);
            if (app instanceof Context) {
                sApp = ((Context) app).getApplicationContext();
                if (sApp != null) return sApp;
                sApp = (Context) app;
                return sApp;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static void setContext(Context c) {
        if (c != null) {
            Context app = c.getApplicationContext();
            sApp = app != null ? app : c;
            try {
                flushPending(sApp);
            } catch (Throwable ignored) {
            }
        }
    }

    public static Bundle call(Context ctx, String method, String arg, Bundle extras) {
        if (ctx == null) return null;
        Bundle b = extras == null ? new Bundle() : new Bundle(extras);
        for (int attempt = 0; attempt < 4; attempt++) {
            try {
                return ctx.getContentResolver().call(PROVIDER_URI, method, arg, b);
            } catch (IllegalArgumentException iae) {
                // 新装/更新后模块包可能处于 stopped，ContentResolver 报 Unknown authority；
                // 发显式广播拉起模块进程解除 stopped 后重试。
                try {
                    Intent wake = new Intent("com.elegantgeek.mihomemcp.action.WAKE");
                    wake.setComponent(new ComponentName(PKG, PKG + ".system.InstallReceiver"));
                    wake.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
                    ctx.getApplicationContext().sendBroadcast(wake);
                } catch (Throwable ignored) {}
                try { Thread.sleep(180); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
            } catch (Throwable t) {
                Log.w(TAG, "provider call failed " + method + ": " + t);
                return null;
            }
        }
        try {
            return ctx.getContentResolver().call(PROVIDER_URI, method, arg, b);
        } catch (Throwable t) {
            Log.w(TAG, "provider call failed after wake " + method + ": " + t);
            return null;
        }
    }

    public static JSONObject callJson(Context ctx, String method, String arg, Bundle extras) {
        try {
            Bundle b = call(ctx, method, arg, extras);
            if (b == null) return null;
            String s = b.getString("json");
            if (s == null) return null;
            return new JSONObject(s);
        } catch (Throwable t) {
            return null;
        }
    }

    public static JSONArray listDevices(Context ctx, String scope) {
        try {
            JSONObject o = callJson(ctx, "list", scope, null);
            if (o != null && o.optBoolean("ok")) return o.optJSONArray("devices");
        } catch (Throwable ignored) {
        }
        return new JSONArray();
    }

    private static final ConcurrentLinkedQueue<String> PENDING = new ConcurrentLinkedQueue<>();
    private static volatile boolean sFlushing = false;
    private static volatile boolean sAppCreateHooked = false;

    /** hook 进程里尽早拿到 Application 并 flush 早先缓冲的诊断日志（仅作用于被 lsposed 加载的宿主进程）。 */
    public static void hookAppCreate(XposedModule module) {
        if (sAppCreateHooked) return;
        sAppCreateHooked = true;
        try {
            Method m = Application.class.getDeclaredMethod("onCreate");
            module.hook(m).intercept(chain -> {
                Object r;
                try {
                    r = chain.proceed();
                } catch (Throwable t) {
                    throw t;
                }
                try {
                    Object self = chain.getThisObject();
                    if (self instanceof Application) {
                        final Application app = (Application) self;
                        // 不阻塞宿主主线程：放到后台线程设置 context 并补写缓冲日志
                        Thread t = new Thread(() -> {
                            try {
                                setContext(app);
                                Context c = ctx(null);
                                if (c != null) flushPending(c);
                            } catch (Throwable ignored) {
                            }
                        }, "EgMiBridgeFlush");
                        t.setDaemon(true);
                        t.start();
                    }
                } catch (Throwable ignored) {
                }
                return r;
            });
        } catch (Throwable ignored) {
        }
    }

    /** 诊断日志：总是写 logcat；有宿主 ctx 时写入本模块 App 的「诊断日志」，没有则先缓冲，等 ctx 可用后补写。 */
    public static void log(Context ctx, String tag, String msg) {
        try {
            Log.i(TAG, "[" + tag + "] " + msg);
        } catch (Throwable ignored) {
        }
        try {
            if (ctx == null) ctx = ctx(null);
        } catch (Throwable ignored) {
        }
        if (ctx == null) {
            enqueue(tag, msg);
            return;
        }
        try {
            flushPending(ctx);
        } catch (Throwable ignored) {
        }
        sendLog(ctx, tag, msg);
    }

    private static void enqueue(String tag, String msg) {
        try {
            PENDING.add(tag + ": " + msg);
            while (PENDING.size() > 600) PENDING.poll();
        } catch (Throwable ignored) {
        }
    }

    private static boolean sendLog(Context ctx, String tag, String msg) {
        try {
            EgLc.init(ctx);
            EgLc.diag(EgLc.INFO, tag == null ? "hook" : tag, msg == null ? "" : msg, "{\"source\":\"mihome\"}");
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void flushPending(Context ctx) {
        if (ctx == null || PENDING.isEmpty() || sFlushing) return;
        sFlushing = true;
        try {
            while (!PENDING.isEmpty()) {
                String line = PENDING.peek();
                if (line == null) break;
                int p = line.indexOf(": ");
                String tag = p > 0 ? line.substring(0, p) : "hook";
                String msg = p > 0 ? line.substring(p + 2) : line;
                if (!sendLog(ctx, tag, msg)) break;
                PENDING.poll();
            }
        } catch (Throwable ignored) {
        } finally {
            sFlushing = false;
        }
    }

    public static JSONObject control(Context ctx, String id, String action, int value) {
        Bundle ex = new Bundle();
        ex.putString("action", action);
        ex.putString("source", "provider");
        if ("brightness".equals(action) || "brightness_delta".equals(action)) {
            if ("brightness_delta".equals(action)) ex.putInt("delta", value);
            else ex.putInt("value", value);
        }
        return callJson(ctx, "control", id, ex);
    }

    public static JSONObject voice(Context ctx, String text) {
        return callJson(ctx, "voice", text, null);
    }

    public static void openControl(Context ctx, String id) {
        if (ctx == null) return;
        try {
            Intent i = new Intent();
            i.setClassName(PKG, PKG + ".ui.ControlActivity");
            if (id != null) i.putExtra("id", id);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
            ctx.startActivity(i);
        } catch (Throwable t) {
            Log.w(TAG, "openControl failed: " + t);
        }
    }

    /** v3.0.0：从设备空间卡片直接打开米家自己的设备控制面板（与米家快捷方式同一入口）。 */
    public static void openMiHomePanel(Context ctx, String id) {
        if (ctx == null) return;
        try {
            JSONObject r = callJson(ctx, "device", id, null);
            if (r == null || !r.optBoolean("ok", false)) {
                openControl(ctx, id);
                return;
            }
            JSONObject d = r.optJSONObject("device");
            if (d == null) {
                openControl(ctx, id);
                return;
            }
            String did = d.optString("id", d.optString("did", id));
            String model = d.optString("model", "");
            String mac = d.optString("mac", "");
            Intent i = new Intent("com.xiaomi.smarthome.action.viewdevice");
            i.setClassName("com.xiaomi.smarthome", "com.xiaomi.smarthome.device.utils.DeviceLauncher2");
            i.putExtra("device_id", did);
            if (!model.isEmpty()) i.putExtra("user_model", model);
            if (!mac.isEmpty()) i.putExtra("device_mac", mac);
            i.putExtra("source_tag", "short_cut");
            i.putExtra("timestamp", System.currentTimeMillis());
            i.putExtra("from_main_activity", true);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Throwable t) {
            Log.w(TAG, "openMiHomePanel failed, fallback to ControlActivity: " + t);
            openControl(ctx, id);
        }
    }

    /** 请求模块 App 进程用 root 确保米家进程存活（异步，不阻塞调用线程）。 */
    public static void ensureMiHome(Context ctx) {
        try {
            call(ctx, "ensure_mihome", null, null);
        } catch (Throwable ignored) {
        }
    }

    public static ApplicationInfo appInfo() {
        try {
            Context c = sApp;
            return c == null ? null : c.getApplicationInfo();
        } catch (Throwable t) {
            return null;
        }
    }
}