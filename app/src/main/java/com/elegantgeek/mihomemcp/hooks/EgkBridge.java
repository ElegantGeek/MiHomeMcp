package com.elegantgeek.mihomemcp.hooks;

import android.content.Context;
import android.content.Intent;

import com.elegantgeek.mihomemcp.XposedEntry;
import com.elegantgeek.mihomemcp.core.KeepAliveSync;
import com.elegantgeek.mihomemcp.core.mcp.McpServerConfig;
import com.elegantgeek.mihomemcp.core.mcp.McpServerManager;

import io.github.elegantgeek.egk.Egk;
import io.github.elegantgeek.egk.EgkConfig;
import io.github.elegantgeek.egk.xposed.EgkXposed;
import io.github.libxposed.api.XposedModule;

/**
 * 米家宿主进程内的 EGK（LSPosed 模式）接入：复用米家已有前台服务保活，
 * 不向米家 Manifest 新增任何组件或权限，也不自写保活 Hook。
 * 系统白名单（SYS）三步引导由设置面板经 Egk.powerGuideSteps()/openPowerGuideStep() 展示。
 */
public final class EgkBridge {
    private static volatile boolean sEnabled = false;
    private static volatile boolean sInstalled = false;
    private static volatile Context sApp;

    private EgkBridge() {}

    public static boolean isInstalled() {
        return sInstalled;
    }

    /** 仅在米家主进程调用。 */
    public static void install(XposedModule module, ClassLoader cl) {
        if (sInstalled) return;
        synchronized (EgkBridge.class) {
            if (sInstalled) return;
            sInstalled = true;
            try {
                // EGK 4.0.1 固定通知模板：标题「米家 服务」、正文「后台保活运行中」、按钮「停止保活」；
                // 旧的自定义文案 API（notificationTitle / notificationActionLabel / contentProvider）已废弃被忽略，不再调用。
                EgkConfig cfg = new EgkConfig.Builder()
                        .autoServiceClass()
                        .projectName("米家")
                        .enabledController(new EgkConfig.EnabledController() {
                            @Override
                            public boolean isEnabled() {
                                Context app = sApp;
                                if (app != null) {
                                    try {
                                        return McpServerConfig.isEnabled(app);
                                    } catch (Throwable ignored) {
                                    }
                                }
                                return sEnabled;
                            }

                            @Override
                            public void setEnabled(boolean enabled) {
                                applyHostState(sApp, enabled);
                            }
                        })
                        .enabledCallback(new EgkConfig.EnabledCallback() {
                            @Override
                            public void onChanged(boolean enabled) {
                                // 通知栏「停止保活」触发（EGK 内部先回调 controller.setEnabled(false)，再走到这里）：
                                // 持久化为 false、同步内存状态并停止 MCP 服务。
                                Context app = sApp;
                                sEnabled = enabled;
                                if (app != null) {
                                    try {
                                        McpServerConfig.setEnabled(app, enabled);
                                    } catch (Throwable ignored) {
                                    }
                                    try {
                                        if (enabled) McpServerManager.ensureStarted(app);
                                        else McpServerManager.stop(app);
                                    } catch (Throwable ignored) {
                                    }
                                }
                            }
                        })
                        .build();
                Egk.init(cfg);
                EgkXposed.InstallResult r = EgkXposed.installUniversal(module, cl);
                XposedEntry.logi("egk", "xposed installed count=" + r.count()
                        + " service=" + (r.resolvedServiceClass == null ? "?" : r.resolvedServiceClass));
            } catch (Throwable t) {
                XposedEntry.logi("egk", "install failed: " + t);
            }
        }
    }

    /**
     * 宿主主动切换开关（HostApi 调用）：先落宿主持久化偏好与 MCP 服务，再经
     * {@link Egk#setEnabled(boolean)} 立即切换 EGK 保活并同步通知。
     */
    public static void setEnabled(boolean enabled) {
        applyHostState(sApp, enabled);
        try {
            Egk.setEnabled(enabled);
        } catch (Throwable t) {
            XposedEntry.logi("egk", "setEnabled failed: " + t);
        }
    }

    /** 从模块 Provider 读取当前开关并同步（后台线程调用；宿主自改持久化值后的同步路径，不触发 EGK 主动切换）。 */
    public static void syncFromProvider(Context ctx) {
        if (ctx == null) return;
        sApp = ctx.getApplicationContext();
        try {
            boolean enabled = McpServerConfig.isEnabled(sApp);
            if (enabled != sEnabled) syncExternal(enabled);
        } catch (Throwable ignored) {
        }
    }

    public static void handleSyncIntent(Intent intent) {
        if (intent == null) return;
        if (KeepAliveSync.ACTION_SYNC.equals(intent.getAction())) {
            syncExternal(intent.getBooleanExtra("enabled", true));
        }
    }

    /**
     * 宿主/模块侧自改持久化值后的同步路径：对齐偏好、内存状态与 MCP 服务，再用
     * {@link Egk#onEnabledChanged(boolean)} 同步 EGK 保活状态（不反向触发主动切换）。
     */
    private static void syncExternal(boolean enabled) {
        Context app = sApp;
        if (app != null) {
            try {
                McpServerConfig.setEnabled(app, enabled);
            } catch (Throwable ignored) {
            }
        }
        sEnabled = enabled;
        if (app != null) {
            try {
                if (enabled) McpServerManager.ensureStarted(app);
                else McpServerManager.stop(app);
            } catch (Throwable ignored) {
            }
        }
        try {
            Egk.onEnabledChanged(enabled);
        } catch (Throwable t) {
            XposedEntry.logi("egk", "onEnabledChanged failed: " + t);
        }
    }

    /** 把开关落到宿主持久化偏好、内存状态与 MCP 服务启停。 */
    private static void applyHostState(Context app, boolean enabled) {
        sEnabled = enabled;
        if (app != null) {
            try {
                McpServerConfig.setEnabled(app, enabled);
            } catch (Throwable ignored) {
            }
            try {
                if (enabled) McpServerManager.ensureStarted(app);
                else McpServerManager.stop(app);
            } catch (Throwable ignored) {
            }
        }
    }
}
