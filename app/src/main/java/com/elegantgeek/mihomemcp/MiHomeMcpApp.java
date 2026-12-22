package com.elegantgeek.mihomemcp;

import android.app.Application;

import com.elegantgeek.mihomemcp.core.log.EgLc;

/** 模块 App 进程仅作为 LSPosed 模块 APK 载体与旧版 Provider 兼容，不启动 MCP 服务、不发保活通知。 */
public class MiHomeMcpApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        EgLc.init(this);
    }
}
