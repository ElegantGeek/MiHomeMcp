package com.elegantgeek.mihomemcp.hooks;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.text.method.DigitsKeyListener;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.graphics.Insets;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.elegantgeek.egm.EgmNetworkAddress;
import com.elegantgeek.egm.EgmNetworkInterface;
import com.elegantgeek.egm.EgmNetworks;
import com.elegantgeek.egm.EgmToken;
import com.elegantgeek.mihomemcp.core.HostApi;
import com.elegantgeek.mihomemcp.core.mcp.McpServerConfig;

import io.github.elegantgeek.egk.Egk;
import io.github.elegantgeek.egk.EgkPowerGuide;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 米家 App 进程内的「米家 MCP」设置页（全屏 Dialog，进程内运行，无独立 Activity）。
 * 复刻米家「我的 → 设置 → 更多设置」二级页（HyperOS / MIUI 风格），并跟随系统深色模式：
 *  - 顶部左上返回箭头，下一行大标题（28sp），分组小标题（13sp 灰）
 *  - 无分隔线，白色/深灰圆角卡片（16dp），行内标题 17sp + 副标题 13sp + 右侧说明/开关/箭头
 *  - 夜间：纯黑底 #000000、卡片 #242424、主文字 #EDEDED、副文字 #8A8A8A、强调绿 #01BA7B
 *  - 日间：底色 #F4F6F9、卡片 #FFFFFF、主文字 #1A1A1A、副文字 #8C8C8C、强调绿 #01BA7B
 * 配置读写全部经 ContentResolver 调 {@link MiHomeMcpProvider}（模块进程持有服务与配置）。
 */
public final class McpSettingsPanel {

    private static final String TAG = "EgMiMcp-Ui";

    // 主题色（build 时按 uiMode 赋值）
    private int PAGE_BG, CARD_BG, TXT, SUB, FIELD_BG, ACCENT, SWITCH_OFF, RED, CHEV, RIPPLE;
    private boolean night;

    private final Activity act;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final android.app.Dialog dialog;
    private final Runnable onDismiss;

    private TextView tvStatus, tvUrls, tvStats, tvEngine, tvNetHint;
    private ToggleView swEnable;
    private TextView etPort, tvEndpoint, tvToken, tvTestResult, tvLog;
    private TextView btnShow, btnCopyToken, btnRegenTitle, btnSavePort;
    private JSONObject cfg = new JSONObject();
    private String cfgMode = McpServerConfig.MODE_SELECTED;
    private List<String> cfgSelected = new ArrayList<>();
    private boolean tokenVisible = false;
    private boolean busy = false;

    private McpSettingsPanel(Activity act, Runnable onDismiss) {
        this.act = act;
        this.onDismiss = onDismiss;
        this.dialog = new android.app.Dialog(act, android.R.style.Theme_DeviceDefault_Light_NoActionBar);
    }

    public static void show(Activity act) {
        show(act, null);
    }

    public static void show(Activity act, Runnable onDismiss) {
        if (act == null || act.isFinishing()) return;
        try {
            McpSettingsPanel p = new McpSettingsPanel(act, onDismiss);
            p.build();
            p.dialog.setOnDismissListener(d -> {
                if (p.onDismiss != null) {
                    try { p.onDismiss.run(); } catch (Throwable ignored) {}
                }
            });
            p.dialog.show();
            p.reload();
        } catch (Throwable t) {
            Log.w(TAG, "show failed: " + t);
        }
    }

    // ---------------- 样式工具（对齐米家二级页） ----------------

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, act.getResources().getDisplayMetrics());
    }

    private GradientDrawable round(int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private TextView tv(float sp, int color, boolean medium) {
        TextView t = new TextView(act);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        if (medium) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(act);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(round(CARD_BG, 16f));
        c.setPadding(0, dp(4), 0, dp(4));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        c.setLayoutParams(lp);
        return c;
    }

    private TextView section(String s) {
        TextView t = tv(13f, SUB, false);
        t.setText(s);
        t.setPadding(dp(6), dp(14), dp(6), dp(8));
        return t;
    }

    private LinearLayout rowBase() {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(20), dp(13), dp(20), dp(13));
        row.setMinimumHeight(dp(58));
        row.setBackgroundColor(0x00000000);
        return row;
    }

    private LinearLayout rowText(String title, String sub, int titleColor, TextView subOut) {
        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView t = tv(17f, titleColor, false);
        t.setText(title);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(t);
        if (subOut != null) {
            subOut.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            subOut.setTextColor(SUB);
            subOut.setIncludeFontPadding(false);
            subOut.setLineSpacing(dp(2), 1f);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.topMargin = dp(4);
            col.addView(subOut, slp);
        } else if (sub != null) {
            TextView s = tv(13f, SUB, false);
            s.setText(sub);
            s.setLineSpacing(dp(2), 1f);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.topMargin = dp(4);
            col.addView(s, slp);
        }
        return col;
    }

    private TextView chevron() {
        TextView a = tv(20f, CHEV, false);
        a.setText("›");
        return a;
    }

    private TextView actionText(String s, int color) {
        TextView b = tv(15f, color, true);
        b.setText(s);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(8), dp(6), dp(2), dp(6));
        b.setClickable(true);
        return b;
    }

    // ---------------- 自绘米家风格开关 ----------------

    private static final class ToggleView extends View {
        interface Listener { void onChanged(boolean checked); }
        private final int wDp = 46, hDp = 28;
        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumb = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int onColor, offColor, thumbColor;
        private final float density;
        private boolean checked;
        private Listener listener;

        ToggleView(Context c, int onColor, int offColor, int thumbColor) {
            super(c);
            this.onColor = onColor;
            this.offColor = offColor;
            this.thumbColor = thumbColor;
            density = c.getResources().getDisplayMetrics().density;
            thumb.setColor(thumbColor);
            setClickable(true);
            setFocusable(true);
        }

        void setOnChanged(Listener l) { listener = l; }

        void setChecked(boolean v) {
            if (checked == v) return;
            checked = v;
            invalidate();
        }

        boolean isChecked() { return checked; }

        @Override public boolean performClick() {
            checked = !checked;
            invalidate();
            if (listener != null) listener.onChanged(checked);
            return true;
        }

        @Override protected void onMeasure(int wSpec, int hSpec) {
            setMeasuredDimension((int) (wDp * density), (int) (hDp * density));
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            track.setColor(checked ? onColor : offColor);
            c.drawRoundRect(0, 0, w, h, h / 2f, h / 2f, track);
            float r = h / 2f - 2f * density;
            float cx = checked ? w - h / 2f : h / 2f;
            c.drawCircle(cx, h / 2f, r, thumb);
        }
    }

    private ToggleView mkToggle() {
        return new ToggleView(act, ACCENT, SWITCH_OFF, night ? 0xFFFFFFFF : 0xFFFFFFFF);
    }

    private LinearLayout switchRow(String title, String sub, ToggleView sw) {
        LinearLayout row = rowBase();
        row.addView(rowText(title, sub, TXT, null), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = dp(12);
        row.addView(sw, slp);
        row.setOnClickListener(v -> sw.performClick());
        return row;
    }

    /** 可点击行：标题+副标题+右侧说明/箭头，复刻「更多设置」列表项。 */
    private LinearLayout clickRow(String title, String sub, int titleColor, String rightHint, View.OnClickListener click) {
        LinearLayout row = rowBase();
        row.addView(rowText(title, sub, titleColor, null), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout right = new LinearLayout(act);
        right.setOrientation(LinearLayout.HORIZONTAL);
        right.setGravity(Gravity.CENTER_VERTICAL);
        if (rightHint != null && !rightHint.isEmpty()) {
            TextView hint = tv(14f, SUB, false);
            hint.setText(rightHint);
            right.addView(hint);
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hlp.leftMargin = dp(8);
            right.addView(chevron(), hlp);
        } else {
            right.addView(chevron());
        }
        row.addView(right);
        row.setOnClickListener(click);
        return row;
    }

    // ---------------- 构建界面 ----------------

    private void build() {
        night = (act.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        if (night) {
            PAGE_BG = 0xFF000000; CARD_BG = 0xFF242424; TXT = 0xFFEDEDED; SUB = 0xFF8A8A8A;
            FIELD_BG = 0xFF2E2E30; ACCENT = 0xFF01BA7B; SWITCH_OFF = 0xFF48484A; RED = 0xFFFF453A; CHEV = 0xFF6E6E73;
        } else {
            PAGE_BG = 0xFFF4F6F9; CARD_BG = 0xFFFFFFFF; TXT = 0xFF1A1A1A; SUB = 0xFF8C8C8C;
            FIELD_BG = 0xFFF2F3F5; ACCENT = 0xFF01BA7B; SWITCH_OFF = 0xFFE3E4E6; RED = 0xFFE5484D; CHEV = 0xFFB8B8B8;
        }

        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(PAGE_BG);

        // 顶栏：左上返回箭头 + 下方大标题（对齐「更多设置」页）
        TextView back = tv(26f, TXT, false);
        back.setText("←");
        back.setGravity(Gravity.CENTER_VERTICAL);
        back.setPadding(dp(18), dp(10), dp(18), dp(2));
        back.setOnClickListener(v -> dialog.dismiss());
        root.addView(back, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(46)));
        TextView title = tv(28f, TXT, false);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setText("米家 MCP");
        title.setPadding(dp(20), dp(2), dp(20), dp(2));
        root.addView(title, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView sv = new ScrollView(act);
        sv.setFillViewport(true);
        sv.setClipToPadding(false);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout content = new LinearLayout(act);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), 0, dp(16), dp(28));
        sv.addView(content, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // ---- 服务状态 ----
        content.addView(section("服务"));
        LinearLayout c1 = card();
        LinearLayout stRow = rowBase();
        LinearLayout stCol = rowText("服务状态", null, TXT, null);
        tvUrls = tv(13f, SUB, false);
        tvUrls.setText("—");
        tvUrls.setLineSpacing(dp(2), 1f);
        tvUrls.setTextIsSelectable(true);
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ulp.topMargin = dp(4);
        stCol.addView(tvUrls, ulp);
        tvStats = tv(13f, SUB, false);
        tvStats.setText("调用 0 次");
        LinearLayout.LayoutParams slp2 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp2.topMargin = dp(2);
        stCol.addView(tvStats, slp2);
        stRow.addView(stCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tvStatus = tv(14f, SUB, false);
        tvStatus.setText("未启用");
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stlp.leftMargin = dp(10);
        stRow.addView(tvStatus, stlp);
        c1.addView(stRow);
        content.addView(c1);

        // ---- 开关与端口 ----
        content.addView(section("通用"));
        LinearLayout c2 = card();
        swEnable = mkToggle();
        c2.addView(switchRow("启用 MCP 服务", "关闭后端口停止监听，重启米家/手机后按配置恢复", swEnable));
        // 网络访问：仅所选地址 / 全部网卡 两模式（EGM 0.5.3），点击进入二级页勾选
        LinearLayout netRow = rowBase();
        netRow.addView(rowText("网络访问", "选择 MCP 监听的网卡范围", TXT, null),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tvNetHint = tv(14f, SUB, false);
        tvNetHint.setSingleLine(true);
        LinearLayout.LayoutParams nhlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nhlp.leftMargin = dp(8);
        netRow.addView(tvNetHint, nhlp);
        LinearLayout.LayoutParams nclp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nclp.leftMargin = dp(4);
        netRow.addView(chevron(), nclp);
        netRow.setOnClickListener(v -> showNetworkDialog());
        c2.addView(netRow);
        swEnable.setOnChanged(checked -> {
            if (busy || !dialog.isShowing()) return;
            Bundle ex = new Bundle();
            ex.putBoolean("enabled", checked);
            ex.putInt("port", cfg.optInt("port", parsePortSafe()));
            putNetworkExtras(ex);
            applyAsync(ex, checked ? "正在启动米家 MCP…" : "米家 MCP 已停止");
        });

        LinearLayout portRow = rowBase();
        portRow.addView(rowText("监听端口", "默认 8766，修改后自动重启服务", TXT, null),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        etPort = tv(16f, TXT, false);
        etPort.setGravity(Gravity.CENTER);
        etPort.setSingleLine(true);
        etPort.setBackground(round(FIELD_BG, 8f));
        etPort.setPadding(dp(4), dp(9), dp(4), dp(9));
        etPort.setInputType(InputType.TYPE_CLASS_NUMBER);
        etPort.setKeyListener(DigitsKeyListener.getInstance("0123456789"));
        etPort.setWidth(dp(68));
        portRow.addView(etPort);
        btnSavePort = actionText("保存", ACCENT);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.leftMargin = dp(4);
        portRow.addView(btnSavePort, blp);
        btnSavePort.setOnClickListener(v -> savePort());
        c2.addView(portRow);
        content.addView(c2);

        // ---- 后台保活（EGK 系统白名单前置引导，xposed 模式同样在面板给出目标 App 三步） ----
        content.addView(section("后台保活"));
        LinearLayout cSys = card();
        LinearLayout sysHead = rowBase();
        sysHead.addView(rowText("系统白名单（保活前置）",
                        "所有系统都需先完成以下三步；未完成前后台被冻结不代表保活失效", TXT, null),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        cSys.addView(sysHead);
        try {
            List<EgkPowerGuide.Step> steps = Egk.powerGuideSteps();
            for (int i = 0; i < steps.size(); i++) {
                final int idx = i;
                final EgkPowerGuide.Step step = steps.get(i);
                final String stepTitle = step.title == null ? ("步骤 " + (i + 1)) : step.title;
                final String path = step.path == null ? "" : step.path;
                LinearLayout row = rowBase();
                row.addView(rowText(stepTitle, path, TXT, null),
                        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                row.addView(chevron());
                row.setOnClickListener(v -> openPowerGuide(idx, stepTitle, path, step.description));
                cSys.addView(row);
            }
        } catch (Throwable t) {
            LinearLayout row = rowBase();
            row.addView(rowText("系统白名单引导不可用", "请在系统设置中允许后台运行、允许自启动并锁定最近任务", TXT, null),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            cSys.addView(row);
        }
        content.addView(cSys);

        // ---- AI 接入 ----
        content.addView(section("AI 接入"));
        LinearLayout c3 = card();
        LinearLayout epRow = rowBase();
        TextView epSub = tv(13f, TXT, false);
        epSub.setTypeface(Typeface.create("monospace", Typeface.NORMAL));
        epSub.setTextIsSelectable(true);
        epSub.setText("—");
        epRow.addView(rowText("端点", null, TXT, epSub), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tvEndpoint = epSub;
        c3.addView(epRow);

        LinearLayout tkRow = rowBase();
        LinearLayout tkCol = new LinearLayout(act);
        tkCol.setOrientation(LinearLayout.VERTICAL);
        TextView tkTitle = tv(17f, TXT, false);
        tkTitle.setText("Bearer Token");
        tkCol.addView(tkTitle);
        tvToken = tv(13f, SUB, false);
        tvToken.setTypeface(Typeface.create("monospace", Typeface.NORMAL));
        tvToken.setText("••••••••••••");
        tvToken.setSingleLine(true);
        tvToken.setEllipsize(TextUtils.TruncateAt.END);
        tvToken.setTextIsSelectable(true);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(4);
        tkCol.addView(tvToken, tlp);
        tkRow.addView(tkCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        btnShow = actionText("显示", ACCENT);
        LinearLayout.LayoutParams bslp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bslp.leftMargin = dp(6);
        tkRow.addView(btnShow, bslp);
        btnCopyToken = actionText("复制", ACCENT);
        LinearLayout.LayoutParams bclp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bclp.leftMargin = dp(10);
        tkRow.addView(btnCopyToken, bclp);
        c3.addView(tkRow);
        btnShow.setOnClickListener(v -> {
            tokenVisible = !tokenVisible;
            btnShow.setText(tokenVisible ? "隐藏" : "显示");
            refreshTokenView();
        });
        btnCopyToken.setOnClickListener(v -> {
            String t = cfg.optString("token", "");
            if (!t.isEmpty()) {
                copyToClipboard("Bearer Token", "Bearer " + t, true);
                toast("Token 已复制");
            }
        });

        c3.addView(clickRow("复制 AI 客户端配置", "由 SDK 生成客户端接入配置，一键发给 AI 助手", TXT, "", v -> copyAiConfig()));

        LinearLayout resetRow = rowBase();
        LinearLayout resetCol = rowText("重置 Token", "旧 Token 立即失效，需要重新复制给客户端", RED, null);
        TextView resetTitle = (TextView) resetCol.getChildAt(0);
        resetRow.addView(resetCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        resetRow.addView(chevron());
        resetRow.setOnClickListener(v -> confirmResetToken(resetTitle));
        btnRegenTitle = resetTitle;
        c3.addView(resetRow);
        content.addView(c3);

        // ---- 设备 ----
        content.addView(section("设备"));
        LinearLayout c4 = card();
        LinearLayout devRow = rowBase();
        tvTestResult = tv(13f, SUB, false);
        tvTestResult.setText("通过米家中继读取设备列表并同步 MCP 缓存");
        devRow.addView(rowText("刷新设备", null, TXT, tvTestResult),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        devRow.addView(chevron());
        devRow.setOnClickListener(v -> testRelay());
        c4.addView(devRow);
        content.addView(c4);

        // ---- 日志 ----
        content.addView(section("日志"));
        LinearLayout c5 = card();
        LinearLayout logWrap = new LinearLayout(act);
        logWrap.setOrientation(LinearLayout.VERTICAL);
        logWrap.setPadding(dp(20), dp(14), dp(20), dp(14));
        TextView logTitle = tv(17f, TXT, false);
        logTitle.setText("最近日志");
        logWrap.addView(logTitle);
        tvLog = tv(12f, SUB, false);
        tvLog.setTypeface(Typeface.create("monospace", Typeface.NORMAL));
        tvLog.setText("—");
        tvLog.setLineSpacing(dp(2), 1f);
        tvLog.setTextIsSelectable(true);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.topMargin = dp(6);
        logWrap.addView(tvLog, llp);
        c5.addView(logWrap);
        content.addView(c5);

        dialog.setContentView(root);
        applyFullScreenWindow(dialog, root);
    }

    /** 全屏 Dialog 窗口与边到边状态栏适配（主面板与二级页共用，保持原生视觉一致）。 */
    private void applyFullScreenWindow(android.app.Dialog dlg, LinearLayout root) {
        if (dlg.getWindow() != null) {
            dlg.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            dlg.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
            dlg.getWindow().setStatusBarColor(PAGE_BG);
            dlg.getWindow().setNavigationBarColor(PAGE_BG);
            int flags = night ? 0 : (View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | (Build.VERSION.SDK_INT >= 26 ? View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0));
            dlg.getWindow().getDecorView().setSystemUiVisibility(flags);
        }
        // 适配边到边全面屏：顶部内容让出状态栏高度，避免返回键/标题与状态栏重叠
        int sbRes = act.getResources().getIdentifier("status_bar_height", "dimen", "android");
        final int fallbackTop = sbRes > 0 ? act.getResources().getDimensionPixelSize(sbRes) : dp(32);
        root.setPadding(0, fallbackTop, 0, 0);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets bars = insets.getInsets(WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout());
                top = bars.top;
            } else {
                top = insets.getSystemWindowInsetTop();
            }
            if (top <= 0) top = fallbackTop;
            v.setPadding(0, top, 0, 0);
            return insets;
        });
        root.requestApplyInsets();
        dlg.setOnShowListener(d -> {
            try { root.requestApplyInsets(); } catch (Throwable ignored) {}
        });
    }

    // ---------------- 网络访问二级页（仅所选地址 / 全部网卡） ----------------

    private static List<EgmNetworkInterface> listInterfaces() {
        try {
            return EgmNetworks.INSTANCE.list();
        } catch (Throwable t) {
            return new ArrayList<>();
        }
    }

    private static String modeSummary(String mode, int selectedCount) {
        if (McpServerConfig.MODE_ALL.equals(mode)) return "将监听全部网卡（有风险，仅限可信网络使用）";
        return selectedCount <= 0
                ? "未勾选地址：请至少勾选一个 IPv4 地址（如 127.0.0.1）"
                : "已勾选 " + selectedCount + " 个地址，保存后只监听这些地址";
    }

    private static String modeToast(String mode, int selectedCount) {
        if (McpServerConfig.MODE_ALL.equals(mode)) return "已保存：全部网卡（仅可信网络使用）";
        return "已保存：已选 " + selectedCount + " 个地址";
    }

    private void showNetworkDialog() {
        if (busy || !dialog.isShowing()) return;
        final android.app.Dialog d = new android.app.Dialog(act, android.R.style.Theme_DeviceDefault_Light_NoActionBar);
        final String[] draftMode = { cfgMode };
        final LinkedHashSet<String> draftIps = new LinkedHashSet<>(cfgSelected);
        List<EgmNetworkInterface> interfaces = listInterfaces();
        // 勾选列表以当前可用网卡为准：已失效的地址不保留，避免绑定失败
        LinkedHashSet<String> available = new LinkedHashSet<>();
        for (EgmNetworkInterface ni : interfaces) {
            if (ni == null || ni.getAddresses() == null) continue;
            for (EgmNetworkAddress a : ni.getAddresses()) {
                if (a != null && a.getAddress() != null && !a.getAddress().isEmpty()) available.add(a.getAddress());
            }
        }
        draftIps.retainAll(available);

        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(PAGE_BG);

        TextView back = tv(26f, TXT, false);
        back.setText("←");
        back.setGravity(Gravity.CENTER_VERTICAL);
        back.setPadding(dp(18), dp(10), dp(18), dp(2));
        back.setOnClickListener(v -> d.dismiss());
        root.addView(back, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(46)));
        TextView title = tv(28f, TXT, false);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setText("网络访问");
        title.setPadding(dp(20), dp(2), dp(20), dp(2));
        root.addView(title, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView sv = new ScrollView(act);
        sv.setFillViewport(true);
        sv.setClipToPadding(false);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout content = new LinearLayout(act);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), 0, dp(16), dp(28));
        sv.addView(content, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        final TextView[] saveSubRef = new TextView[1];
        final Runnable[] updateSummary = new Runnable[1];
        updateSummary[0] = () -> {
            TextView sub = saveSubRef[0];
            if (sub != null) sub.setText(modeSummary(draftMode[0], draftIps.size()));
        };
        final Runnable[] rebuild = new Runnable[1];
        rebuild[0] = () -> {
            content.removeAllViews();
            buildNetworkContent(content, d, draftMode, draftIps, interfaces, saveSubRef, updateSummary, rebuild);
            updateSummary[0].run();
        };
        rebuild[0].run();

        d.setContentView(root);
        applyFullScreenWindow(d, root);
        d.show();
    }

    private void buildNetworkContent(LinearLayout content, android.app.Dialog d, String[] draftMode,
            LinkedHashSet<String> draftIps, List<EgmNetworkInterface> interfaces, TextView[] saveSubRef,
            Runnable[] updateSummary, Runnable[] rebuild) {
        content.addView(section("监听范围"));
        LinearLayout c1 = card();
        String[][] modes = {
                {McpServerConfig.MODE_SELECTED, "仅所选地址", "只监听勾选的 IPv4 地址（不自动叠加回环；需要本机访问请勾选 127.0.0.1）"},
                {McpServerConfig.MODE_ALL, "全部网卡", "绑定 0.0.0.0；仅可信网络使用，强制 Bearer Token"},
        };
        for (String[] rowData : modes) {
            final String mode = rowData[0];
            LinearLayout row = rowBase();
            row.addView(rowText(rowData[1], rowData[2], TXT, null),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            if (mode.equals(draftMode[0])) {
                TextView check = tv(17f, ACCENT, true);
                check.setText("✓");
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                clp.leftMargin = dp(12);
                row.addView(check, clp);
            }
            row.setOnClickListener(v -> {
                if (mode.equals(draftMode[0])) return;
                draftMode[0] = mode;
                rebuild[0].run();
            });
            c1.addView(row);
        }
        content.addView(c1);

        if (McpServerConfig.MODE_ALL.equals(draftMode[0])) {
            LinearLayout risk = card();
            LinearLayout row = rowBase();
            TextView warn = tv(13f, RED, false);
            warn.setText("风险提示：将监听全部网卡，同一网络内的设备均可尝试连接；仅限可信网络使用，仍强制 Bearer Token。");
            warn.setLineSpacing(dp(2), 1f);
            row.addView(warn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            risk.addView(row);
            content.addView(risk);
        }

        if (McpServerConfig.MODE_SELECTED.equals(draftMode[0])) {
            content.addView(section("可选网卡地址"));
            if (interfaces == null || interfaces.isEmpty()) {
                LinearLayout empty = card();
                LinearLayout row = rowBase();
                row.addView(rowText("未发现可选地址", "仅支持 IPv4，已过滤链路本地 / 组播 / 广播；127.0.0.1 始终可选", TXT, null),
                        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                empty.addView(row);
                content.addView(empty);
            } else {
                for (EgmNetworkInterface ni : interfaces) {
                    if (ni == null || ni.getAddresses() == null || ni.getAddresses().isEmpty()) continue;
                    LinearLayout c2 = card();
                    LinearLayout head = rowBase();
                    String disp = ni.getDisplayName() == null || ni.getDisplayName().isEmpty() ? ni.getName() : ni.getDisplayName();
                    String sub = ni.getName() == null || ni.getName().equals(disp) ? "" : ni.getName();
                    head.addView(rowText(disp, sub, TXT, null),
                            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                    c2.addView(head);
                    for (EgmNetworkAddress a : ni.getAddresses()) {
                        if (a == null) continue;
                        final String ip = a.getAddress();
                        if (ip == null || ip.isEmpty()) continue;
                        LinearLayout row = rowBase();
                        row.addView(rowText(ip, "", TXT, null),
                                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                        ToggleView sw = mkToggle();
                        sw.setChecked(draftIps.contains(ip));
                        sw.setOnChanged(checked -> {
                            if (checked) draftIps.add(ip); else draftIps.remove(ip);
                            if (updateSummary[0] != null) updateSummary[0].run();
                        });
                        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        slp.leftMargin = dp(12);
                        row.addView(sw, slp);
                        row.setOnClickListener(v -> sw.performClick());
                        c2.addView(row);
                    }
                    content.addView(c2);
                }
            }
        }

        LinearLayout c3 = card();
        LinearLayout saveRow = rowBase();
        LinearLayout saveCol = rowText("保存并应用", null, ACCENT, null);
        TextView saveTitle = (TextView) saveCol.getChildAt(0);
        saveTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        TextView sub = tv(13f, SUB, false);
        sub.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(4);
        saveCol.addView(sub, slp);
        saveSubRef[0] = sub;
        saveRow.addView(saveCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        saveRow.addView(chevron());
        saveRow.setOnClickListener(v -> {
            if (busy) return;
            if (McpServerConfig.MODE_SELECTED.equals(draftMode[0]) && draftIps.isEmpty()) {
                toast("仅所选地址至少需要勾选一个 IPv4 地址（如 127.0.0.1），或改用全部网卡");
                return;
            }
            Bundle ex = new Bundle();
            ex.putBoolean("enabled", cfg.optBoolean("enabled", false));
            ex.putInt("port", cfg.optInt("port", parsePortSafe()));
            ex.putString("network_mode", draftMode[0]);
            ex.putStringArrayList("selected_ips", new ArrayList<>(draftIps));
            String msg = modeToast(draftMode[0], draftIps.size());
            d.dismiss();
            applyAsync(ex, msg);
        });
        c3.addView(saveRow);
        content.addView(c3);
    }

    /** 打开 EGK 系统白名单引导；SDK 无法直接跳转时展示手动路径。 */
    private void openPowerGuide(int step, String title, String path, String desc) {
        boolean opened = false;
        try {
            opened = Egk.openPowerGuideStep(act, step);
        } catch (Throwable ignored) {
        }
        if (!opened) {
            toast(path == null || path.isEmpty() ? "请在系统设置中完成该项" : "请手动前往：" + path);
        }
    }

    // ---------------- 数据交互 ----------------

    private JSONObject callProvider(String method, Bundle extras) {
        return HostApi.call(act, method, extras);
    }

    private void reload() {
        new Thread(() -> {
            JSONObject r = callProvider("config_get", null);
            ui.post(() -> {
                if (!dialog.isShowing()) return;
                cfg = r;
                render();
            });
        }, "EgMcpUiLoad").start();
    }

    private void applyAsync(Bundle extras, String okToast) {
        if (busy) return;
        busy = true;
        new Thread(() -> {
            JSONObject r = callProvider("config_apply", extras);
            ui.post(() -> {
                busy = false;
                cfg = r;
                render();
                if (!r.optBoolean("ok", true)) toast("操作失败：" + r.optString("error", "未知错误"));
                else if (okToast != null) toast(okToast);
            });
        }, "EgMcpUiApply").start();
    }

    private void render() {
        boolean enabled = cfg.optBoolean("enabled", false);
        boolean running = cfg.optBoolean("running", false);
        int port = cfg.optInt("port", McpServerConfig.DEFAULT_PORT);
        swEnable.setChecked(enabled);
        String m = McpServerConfig.normalizeMode(cfg.optString("network_mode", ""));
        if (m == null) m = cfg.optBoolean("bind_all", false) ? McpServerConfig.MODE_ALL : McpServerConfig.MODE_SELECTED;
        cfgMode = m;
        cfgSelected = new ArrayList<>();
        JSONArray sel = cfg.optJSONArray("selected_ips");
        if (sel != null) {
            for (int i = 0; i < sel.length(); i++) {
                String ip = sel.optString(i, "");
                if (!ip.isEmpty()) cfgSelected.add(ip);
            }
        }
        boolean degraded = cfg.optBoolean("network_degraded", false);
        if (tvNetHint != null) tvNetHint.setText(modeHint(cfgMode, cfgSelected.size(), degraded));
        if (!etPort.hasFocus() || !enabled) etPort.setText(String.valueOf(port));

        if (running) {
            tvStatus.setText("已开启");
            tvStatus.setTextColor(ACCENT);
        } else if (enabled) {
            tvStatus.setText("未运行");
            tvStatus.setTextColor(RED);
        } else {
            tvStatus.setText("未启用");
            tvStatus.setTextColor(SUB);
        }
        String engine = cfg.optString("engine", "");
        JSONArray allUrls = cfg.optJSONArray("all_urls");
        StringBuilder usb = new StringBuilder();
        if (allUrls != null) {
            for (int i = 0; i < allUrls.length(); i++) {
                if (usb.length() > 0) usb.append('\n');
                usb.append(allUrls.optString(i));
            }
        }
        tvUrls.setText(usb.length() == 0 ? "—" : usb.toString());
        String lastErr = cfg.optString("last_error", "");
        String effMode = cfg.optString("effective_network_mode", cfgMode);
        tvStats.setText("调用 " + cfg.optInt("calls", 0) + " 次"
                + (engine.isEmpty() ? "" : " · 引擎 " + engine)
                + " · 网络 " + modeLabel(effMode)
                + (lastErr.isEmpty() ? "" : " · 最近错误：" + lastErr));

        String primary = (allUrls != null && allUrls.length() > 0) ? allUrls.optString(0, "") : null;
        if (primary == null || primary.isEmpty()) primary = pickPrimaryUrl(port, effMode);
        tvEndpoint.setText(primary);
        refreshTokenView();

        String logs = cfg.optString("log_tail", "");
        tvLog.setText(logs.trim().isEmpty() ? "—" : logs.trim());
    }

    private static String modeLabel(String mode) {
        if (McpServerConfig.MODE_ALL.equals(mode)) return "全部网卡";
        return "所选地址";
    }

    private static String modeHint(String mode, int selectedCount, boolean degraded) {
        if (McpServerConfig.MODE_ALL.equals(mode)) return "全部网卡 · 谨慎使用";
        if (selectedCount <= 0) return "请勾选地址";
        return "已选 " + selectedCount + " 个地址";
    }

    /** 把当前网络模式与勾选地址写入 config_apply 的 extras。 */
    private void putNetworkExtras(Bundle b) {
        b.putString("network_mode", cfgMode);
        b.putStringArrayList("selected_ips", new ArrayList<>(cfgSelected));
    }

    private int parsePortSafe() {
        try {
            return Integer.parseInt(etPort.getText().toString().trim());
        } catch (Throwable t) {
            return McpServerConfig.DEFAULT_PORT;
        }
    }

    private void refreshTokenView() {
        String t = cfg.optString("token", "");
        if (t.isEmpty()) {
            tvToken.setText("未生成");
        } else if (tokenVisible) {
            tvToken.setText(t);
        } else {
            tvToken.setText(EgmToken.mask(t));
        }
    }

    private String pickPrimaryUrl(int port, String mode) {
        if (McpServerConfig.MODE_ALL.equals(mode)) {
            return "http://0.0.0.0:" + port + "/mcp";
        }
        for (String ip : cfgSelected) {
            if (ip != null && !ip.isEmpty()) return "http://" + ip + ":" + port + "/mcp";
        }
        return "http://" + McpServerConfig.DEFAULT_SELECTED_IP + ":" + port + "/mcp";
    }

    private void savePort() {
        String s = etPort.getText().toString().trim();
        int p;
        try {
            p = Integer.parseInt(s);
        } catch (Throwable t) {
            toast("端口无效");
            return;
        }
        if (p < 1024 || p > 65535) {
            toast("端口范围 1024–65535");
            return;
        }
        etPort.clearFocus();
        Bundle b = new Bundle();
        b.putInt("port", p);
        b.putBoolean("enabled", cfg.optBoolean("enabled", false));
        putNetworkExtras(b);
        applyAsync(b, "端口已保存");
    }

    private void confirmResetToken(TextView label) {
        if (label == null) return;
        if (!"再次点击确认重置".equals(label.getText().toString())) {
            label.setText("再次点击确认重置");
            return;
        }
        label.setText("重置 Token");
        new Thread(() -> {
            JSONObject r = callProvider("token_reset", null);
            ui.post(() -> {
                cfg = r;
                render();
                toast("Token 已重置，请重新复制给 AI");
            });
        }, "EgMcpUiToken").start();
    }

    private void testRelay() {
        if (busy) return;
        busy = true;
        tvTestResult.setTextColor(SUB);
        tvTestResult.setText("正在通过米家中继读取设备…");
        new Thread(() -> {
            long t0 = System.currentTimeMillis();
            JSONObject r = callProvider("list", null);
            long ms = System.currentTimeMillis() - t0;
            ui.post(() -> {
                busy = false;
                if (r.optBoolean("ok", false)) {
                    tvTestResult.setText("中继正常：读取到 " + r.optInt("count", 0) + " 台设备（" + ms + "ms）");
                    tvTestResult.setTextColor(ACCENT);
                } else {
                    tvTestResult.setText("中继失败（" + ms + "ms）：" + r.optString("error", "未知错误"));
                    tvTestResult.setTextColor(RED);
                }
                reload();
            });
        }, "EgMcpUiTest").start();
    }

    private void copyAiConfig() {
        String ai = cfg.optString("ai_config", "");
        if (ai.isEmpty()) {
            toast("配置未就绪，请稍后再试");
            return;
        }
        copyToClipboard("米家 MCP 配置", ai, true);
        toast("已复制，发给 AI 助手即可配置");
    }

    private void copyToClipboard(String label, String text, boolean sensitive) {
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
            android.content.ClipData clip = android.content.ClipData.newPlainText(label, text);
            if (sensitive && android.os.Build.VERSION.SDK_INT >= 33) {
                try {
                    android.os.PersistableBundle pb = new android.os.PersistableBundle();
                    pb.putBoolean("android.content.extra.IS_SENSITIVE", true);
                    clip.getDescription().setExtras(pb);
                } catch (Throwable ignored) {
                }
            }
            cm.setPrimaryClip(clip);
        } catch (Throwable t) {
            toast("复制失败：" + t);
        }
    }

    private void toast(String s) {
        try {
            Toast.makeText(act, s, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }
}
