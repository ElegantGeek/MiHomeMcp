package com.elegantgeek.mihomemcp;

import android.content.pm.ApplicationInfo;
import android.util.Log;

import com.elegantgeek.mihomemcp.hooks.Bridge;
import com.elegantgeek.mihomemcp.hooks.EgkBridge;
import com.elegantgeek.mihomemcp.hooks.MiHomeBackendHook;
import com.elegantgeek.mihomemcp.core.NativeLib;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam;

/**
 * 米家 MCP / EG-MiHomeMcp
 * libxposed API 102 独立模块入口：只注入米家 App（com.xiaomi.smarthome）。
 */
public class XposedEntry extends XposedModule {
    public static final String TAG = "EgMiMcp";
    public static final String PKG_MIHOME = "com.xiaomi.smarthome";

    private String mProcessName;

    private static final ExecutorService LOG_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "EgMiMcpLog");
        t.setDaemon(true);
        return t;
    });

    public static void logi(String tag, String msg) {
        try {
            Log.i(TAG, "[" + tag + "] " + msg);
        } catch (Throwable ignored) {
        }
    }

    public static void logAsync(android.content.Context ctx, String tag, String msg) {
        logi(tag, msg);
        if (ctx == null) return;
        try {
            LOG_EXEC.execute(() -> Bridge.log(ctx, tag, msg));
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        try {
            mProcessName = param.getProcessName();
            try {
                java.net.URL url = XposedEntry.class.getProtectionDomain().getCodeSource().getLocation();
                if (url != null) {
                    String p = new java.io.File(url.toURI()).getAbsolutePath();
                    NativeLib.setModuleApk(p);
                    logi("module", "apk=" + p);
                }
            } catch (Throwable t) { logi("module", "apk path: " + t); }
            logi("module", "loaded framework=" + getFrameworkName() + " " + getFrameworkVersion()
                    + " api=" + getApiVersion() + " process=" + mProcessName);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        String pkg = param.getPackageName();
        if (pkg == null) return;
        ClassLoader cl = param.getClassLoader();
        ApplicationInfo ai = param.getApplicationInfo();
        logi("entry", "onPackageReady pkg=" + pkg + " first=" + param.isFirstPackage());
        try {
            if (PKG_MIHOME.equals(pkg)) {
                boolean mainProc = mProcessName == null || mProcessName.isEmpty() || PKG_MIHOME.equals(mProcessName);
                if (mainProc) {
                    try { EgkBridge.install(this, cl); } catch (Throwable t) { logi("egk", "bridge install: " + t); }
                }
                new MiHomeBackendHook(this, cl, pkg, ai, mainProc).install();
            }
        } catch (Throwable t) {
            logi("entry", "install failed pkg=" + pkg + " err=" + t);
        }
    }
}