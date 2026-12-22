package com.elegantgeek.mihomemcp.system;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.elegantgeek.mihomemcp.core.log.EgLc;

/**
 * 安装替换 / 开机广播接收器：仅用于拉起模块进程，解除新安装包的 stopped 状态。
 * 否则米家进程通过 ContentResolver 访问模块 Provider 时会拿到 Unknown authority。
 */
public class InstallReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (context != null) {
            try { EgLc.init(context.getApplicationContext()); } catch (Throwable ignored) {}
        }
    }
}
