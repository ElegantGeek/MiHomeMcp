package com.elegantgeek.mihomemcp.core;

import android.content.Context;
import android.content.pm.PackageManager;
import android.content.pm.ApplicationInfo;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipFile;

/** 原生库加载器：模块进程直接 loadLibrary；米家宿主进程从模块 APK 提取到宿主 files/native 后加载。 */
public final class NativeLib {
    private static final Set<String> LOADED = new HashSet<>();
    private static volatile Context sCtx;
    private static volatile String sModuleApk = "";

    private NativeLib() {}

    public static void setContext(Context ctx) {
        if (ctx != null) sCtx = ctx.getApplicationContext();
    }

    public static void setModuleApk(String path) {
        if (path != null && !path.isEmpty()) sModuleApk = path;
    }

    public static synchronized void ensureLoaded(String name) {
        if (LOADED.contains(name)) return;
        Throwable first;
        try {
            System.loadLibrary(name);
            LOADED.add(name);
            return;
        } catch (Throwable t) {
            first = t;
        }
        try {
            Context ctx = sCtx;
            if (ctx == null) throw new IllegalStateException("no context");
            String apk = locateModuleApk(ctx);
            if (apk.isEmpty()) throw new IllegalStateException("no module apk");
            File dir = new File(ctx.getFilesDir(), "native");
            if (!dir.exists() && !dir.mkdirs()) throw new IllegalStateException("mkdir failed");
            File out = new File(dir, "lib" + name + ".so");
            String entry = "lib/arm64-v8a/lib" + name + ".so";
            try (ZipFile zf = new ZipFile(apk)) {
                java.util.zip.ZipEntry ze = zf.getEntry(entry);
                if (ze == null) throw new IllegalStateException("missing " + entry + " in " + apk);
                try (InputStream in = zf.getInputStream(ze); FileOutputStream fos = new FileOutputStream(out)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
                }
            }
            out.setReadable(true, true);
            System.load(out.getAbsolutePath());
            LOADED.add(name);
        } catch (Throwable second) {
            UnsatisfiedLinkError err = new UnsatisfiedLinkError("load " + name + " failed: direct="
                    + first + " extract=" + second);
            err.initCause(second);
            throw err;
        }
    }

    private static String locateModuleApk(Context ctx) {
        if (!sModuleApk.isEmpty() && new File(sModuleApk).exists()) return sModuleApk;
        try {
            ApplicationInfo ai = ctx.getPackageManager().getApplicationInfo("com.elegantgeek.mihomemcp", 0);
            if (ai != null && ai.sourceDir != null) return ai.sourceDir;
        } catch (Throwable ignored) {}
        return sModuleApk;
    }
}
