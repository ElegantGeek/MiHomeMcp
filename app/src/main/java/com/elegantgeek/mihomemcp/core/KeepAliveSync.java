package com.elegantgeek.mihomemcp.core;

import android.content.Context;
import android.content.Intent;

/** 把模块开关同步给米家进程内的 EGK LSPosed 保活控制器。 */
public final class KeepAliveSync {
    public static final String ACTION_SYNC = "com.elegantgeek.mihomemcp.action.EGK_SYNC";
    public static final String PKG_MIHOME = "com.xiaomi.smarthome";

    private KeepAliveSync() {}

    public static void send(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            Intent i = new Intent(ACTION_SYNC);
            i.setPackage(PKG_MIHOME);
            i.putExtra("enabled", enabled);
            ctx.sendBroadcast(i);
        } catch (Throwable ignored) {
        }
    }
}
