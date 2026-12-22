package com.elegantgeek.egm;

import com.elegantgeek.mihomemcp.core.NativeLib;

/** 替换 EGM AAR 内置 EgmNative：先尝试 loadLibrary，失败则从模块 APK 提取到宿主目录加载。 */
public final class EgmNative {
    public static final EgmNative INSTANCE = new EgmNative();

    static {
        NativeLib.ensureLoaded("egm_jni");
    }

    private EgmNative() {}

    public native long create(String configJson, EgmToolCallback callback);
    public native void registerTool(long handle, String descriptorJson);
    public native void start(long handle);
    public native void stop(long handle);
    public native String status(long handle);
    public native void destroy(long handle);
}
