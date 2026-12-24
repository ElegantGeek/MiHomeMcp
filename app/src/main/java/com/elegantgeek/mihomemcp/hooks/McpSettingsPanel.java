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

import com.elegantgeek.egm.EgmToken;
import com.elegantgeek.mihomemcp.core.HostApi;
import com.elegantgeek.mihomemcp.core.mcp.McpServerConfig;

import org.json.JSONArray;
import org.json.JSONObject;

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

    private TextView tvStatus, tvUrls, tvStats, tvEngine;
    private ToggleView swEnable, swBindAll;
    private TextView etPort, tvEndpoint, tvToken, tvTestResult, tvLog;
    private TextView btnShow, btnCopyToken, btnRegenTitle, btnSavePort;
    private JSONObject cfg = new JSONObject();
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
        swBindAll = mkToggle();
        c2.addView(switchRow("允许外部连接", "绑定 0.0.0.0，EasyTier / 局域网设备可直连；仅可信网络使用，强制 Bearer Token", swBindAll));
        swEnable.setOnChanged(checked -> {
            if (busy || !dialog.isShowing()) return;
            Bundle ex = new Bundle();
            ex.putBoolean("enabled", checked);
            ex.putBoolean("bind_all", swBindAll.isChecked());
            ex.putInt("port", cfg.optInt("port", parsePortSafe()));
            applyAsync(ex, checked ? "正在启动米家 MCP…" : "米家 MCP 已停止");
        });
        swBindAll.setOnChanged(checked -> {
            if (busy || !dialog.isShowing()) return;
            Bundle ex = new Bundle();
            ex.putBoolean("enabled", swEnable.isChecked());
            ex.putBoolean("bind_all", checked);
            ex.putInt("port", cfg.optInt("port", parsePortSafe()));
            applyAsync(ex, checked ? "已允许外部连接" : "仅本机回环可连");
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
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
            dialog.getWindow().setStatusBarColor(PAGE_BG);
            dialog.getWindow().setNavigationBarColor(PAGE_BG);
            int flags = night ? 0 : (View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | (Build.VERSION.SDK_INT >= 26 ? View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0));
            dialog.getWindow().getDecorView().setSystemUiVisibility(flags);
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
        dialog.setOnShowListener(d -> {
            try { root.requestApplyInsets(); } catch (Throwable ignored) {}
        });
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
        boolean bindAll = cfg.optBoolean("bind_all", false);
        int port = cfg.optInt("port", McpServerConfig.DEFAULT_PORT);
        swEnable.setChecked(enabled);
        swBindAll.setChecked(bindAll);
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
        tvStats.setText("调用 " + cfg.optInt("calls", 0) + " 次"
                + (engine.isEmpty() ? "" : " · 引擎 " + engine)
                + (lastErr.isEmpty() ? "" : " · 最近错误：" + lastErr));

        String primary = (allUrls != null && allUrls.length() > 0) ? allUrls.optString(0, "") : null;
        if (primary == null || primary.isEmpty()) primary = pickPrimaryUrl(port, bindAll);
        tvEndpoint.setText(primary);
        refreshTokenView();

        String logs = cfg.optString("log_tail", "");
        tvLog.setText(logs.trim().isEmpty() ? "—" : logs.trim());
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

    private String pickPrimaryUrl(int port, boolean bindAll) {
        if (bindAll) {
            JSONArray ips = cfg.optJSONArray("ips");
            if (ips != null) {
                for (int i = 0; i < ips.length(); i++) {
                    String ip = ips.optString(i, "");
                    if (!ip.isEmpty()) return "http://" + ip + ":" + port + "/mcp";
                }
            }
        }
        return "http://127.0.0.1:" + port + "/mcp";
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
        b.putBoolean("bind_all", cfg.optBoolean("bind_all", false));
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
