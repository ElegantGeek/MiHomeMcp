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
import android.widget.EditText;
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

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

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
    private List<String> cfgBind = new ArrayList<>();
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
        // 网络访问：多选具体 IPv4 绑定地址（EGM 0.7.0），点击进入二级页勾选
        LinearLayout netRow = rowBase();
        netRow.addView(rowText("网络访问", "选择 MCP 监听的 IPv4 地址", TXT, null),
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
        portRow.addView(rowText("监听端口", "默认 18988，修改后自动重启服务", TXT, null),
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
        c5.addView(clickRow("日志查询与导出", "按级别 / target / 关键字 / 时间过滤，游标分页、统计、JSONL 导出与清理",
                TXT, "", v -> showLogDialog()));
        c5.addView(clickRow("导出全部日志（JSONL）", "导出 EGLC 全部记录到 app 私有 exports 目录",
                TXT, "", v -> exportAllLogsQuick()));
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

    // ---------------- 网络访问二级页（多选具体 IPv4 绑定地址） ----------------

    private static List<EgmNetworkInterface> listInterfaces() {
        try {
            return EgmNetworks.INSTANCE.list();
        } catch (Throwable t) {
            return new ArrayList<>();
        }
    }

    private static String bindSummary(int selectedCount) {
        return selectedCount <= 0
                ? "未勾选地址：请至少勾选一个具体 IPv4 地址（如 127.0.0.1）"
                : "已勾选 " + selectedCount + " 个地址，保存后只监听这些地址";
    }

    private static String bindToast(int selectedCount) {
        return "已保存：已选 " + selectedCount + " 个地址";
    }

    private void showNetworkDialog() {
        if (busy || !dialog.isShowing()) return;
        final android.app.Dialog d = new android.app.Dialog(act, android.R.style.Theme_DeviceDefault_Light_NoActionBar);
        final LinkedHashSet<String> draftIps = new LinkedHashSet<>(cfgBind);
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
            if (sub != null) sub.setText(bindSummary(draftIps.size()));
        };
        buildNetworkContent(content, d, draftIps, interfaces, saveSubRef, updateSummary);
        updateSummary[0].run();

        d.setContentView(root);
        applyFullScreenWindow(d, root);
        d.show();
    }

    private void buildNetworkContent(LinearLayout content, android.app.Dialog d,
            LinkedHashSet<String> draftIps, List<EgmNetworkInterface> interfaces, TextView[] saveSubRef,
            Runnable[] updateSummary) {
        content.addView(section("监听地址"));
        LinearLayout c1 = card();
        LinearLayout infoRow = rowBase();
        infoRow.addView(rowText("只监听勾选的 IPv4 地址", "只监听勾选的地址，不自动追加 127.0.0.1；需要本机访问请勾选 127.0.0.1；至少勾选一个地址", TXT, null),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        c1.addView(infoRow);
        content.addView(c1);

        content.addView(section("可选网卡地址"));
        if (interfaces == null || interfaces.isEmpty()) {
            LinearLayout empty = card();
            LinearLayout row = rowBase();
            row.addView(rowText("未发现可选地址", "仅支持 IPv4，已过滤链路本地 / 组播 / 广播；列表包含 127.0.0.1 普通选项", TXT, null),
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
            if (draftIps.isEmpty()) {
                toast("请至少勾选一个具体 IPv4 地址（如 127.0.0.1）");
                return;
            }
            Bundle ex = new Bundle();
            ex.putBoolean("enabled", cfg.optBoolean("enabled", false));
            ex.putInt("port", cfg.optInt("port", parsePortSafe()));
            ex.putStringArrayList("bind_addresses", new ArrayList<>(draftIps));
            String msg = bindToast(draftIps.size());
            d.dismiss();
            applyAsync(ex, msg);
        });
        c3.addView(saveRow);
        content.addView(c3);
    }

    // ---------------- 日志查询与导出二级页（EGLC 完整能力） ----------------

    private static final String[] LOG_LEVEL_LABELS = {"不限", "Trace", "Debug", "Info", "Warn", "Error", "Fatal"};
    private static final int[] LOG_LEVEL_VALUES = {-1, 0, 1, 2, 3, 4, 5};
    private static final int[] LOG_PAGE_SIZES = {50, 100, 200};

    private void exportAllLogsQuick() {
        if (busy) return;
        busy = true;
        new Thread(() -> {
            Bundle ex = new Bundle();
            ex.putInt("limit", 200);
            ex.putString("order", "oldest");
            JSONObject r = callProvider("logs_export", ex);
            ui.post(() -> {
                busy = false;
                String path = r.optString("path", "");
                if (r.optBoolean("ok", false) && !path.isEmpty()) {
                    copyToClipboard("日志导出路径", path, false);
                    toast("已导出并复制路径：" + path);
                } else {
                    toast("导出失败：" + r.optString("error", "未知错误"));
                }
            });
        }, "EgMcpUiExport").start();
    }

    private void showLogDialog() {
        if (!dialog.isShowing()) return;
        final android.app.Dialog d = new android.app.Dialog(act, android.R.style.Theme_DeviceDefault_Light_NoActionBar);
        LogView lv = new LogView(d);
        lv.show();
    }

    /** 日志查询/导出二级页；保持与网络访问二级页相同的米家原生样式。 */
    private final class LogView {
        final android.app.Dialog d;
        TextView tvStats, tvResult, tvExportPath, tvMore, tvMinLevel, tvMaxLevel, tvOrder, tvPageSize, tvClear;
        EditText etKeyword, etTarget, etFrom, etTo;
        int minLevel = -1, maxLevel = -1;
        int pageSize = 50;
        boolean newestFirst = true;
        boolean hasMore = false;
        String nextCursor = "";
        String resultText = "";
        int clearConfirm = 0;

        LogView(android.app.Dialog d) {
            this.d = d;
        }

        void show() {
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
            title.setText("日志查询与导出");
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

            // 统计
            content.addView(section("统计"));
            LinearLayout cStats = card();
            LinearLayout statWrap = new LinearLayout(act);
            statWrap.setOrientation(LinearLayout.VERTICAL);
            statWrap.setPadding(dp(20), dp(14), dp(20), dp(14));
            tvStats = tv(13f, SUB, false);
            tvStats.setText("正在读取 EGLC 统计…");
            tvStats.setLineSpacing(dp(2), 1f);
            tvStats.setTextIsSelectable(true);
            statWrap.addView(tvStats);
            cStats.addView(statWrap);
            content.addView(cStats);

            // 过滤条件
            content.addView(section("过滤条件"));
            LinearLayout cFilter = card();
            etKeyword = inputBox("留空不限", "");
            cFilter.addView(inputRow("关键字", etKeyword));
            etTarget = inputBox("留空不限，区分大小写", "");
            cFilter.addView(inputRow("Target 前缀", etTarget));
            tvMinLevel = cycleValue(labelForLevel(minLevel));
            cFilter.addView(cycleRow("最低级别", "包含该级别与更高级别；点击切换", tvMinLevel, v -> {
                minLevel = nextLevel(minLevel);
                tvMinLevel.setText(labelForLevel(minLevel));
            }));
            tvMaxLevel = cycleValue(LOG_LEVEL_LABELS[0]);
            cFilter.addView(cycleRow("最高级别", "包含该级别与更低级别；点击切换", tvMaxLevel, v -> {
                maxLevel = nextLevel(maxLevel);
                tvMaxLevel.setText(labelForLevel(maxLevel));
            }));
            etFrom = inputBox("留空不限；YYYY-MM-DD HH:mm:ss 或毫秒", "");
            cFilter.addView(inputRow("起始时间", etFrom));
            etTo = inputBox("留空不限；YYYY-MM-DD HH:mm:ss 或毫秒", "");
            cFilter.addView(inputRow("结束时间", etTo));
            tvOrder = cycleValue("最新在前");
            cFilter.addView(cycleRow("排序", "点击切换最新在前 / 最早在前", tvOrder, v -> {
                newestFirst = !newestFirst;
                tvOrder.setText(newestFirst ? "最新在前" : "最早在前");
            }));
            tvPageSize = cycleValue("50 条/页");
            cFilter.addView(cycleRow("每页条数", "点击切换 50 / 100 / 200", tvPageSize, v -> {
                int idx = 0;
                for (int i = 0; i < LOG_PAGE_SIZES.length; i++) if (LOG_PAGE_SIZES[i] == pageSize) idx = i;
                pageSize = LOG_PAGE_SIZES[(idx + 1) % LOG_PAGE_SIZES.length];
                tvPageSize.setText(pageSize + " 条/页");
            }));
            cFilter.addView(clickRow("查询", "应用过滤条件并从第一页开始", ACCENT, "", v -> query(true)));
            content.addView(cFilter);

            // 结果
            content.addView(section("查询结果"));
            LinearLayout cResult = card();
            LinearLayout resWrap = new LinearLayout(act);
            resWrap.setOrientation(LinearLayout.VERTICAL);
            resWrap.setPadding(dp(20), dp(14), dp(20), dp(14));
            tvResult = tv(12f, TXT, false);
            tvResult.setTypeface(Typeface.create("monospace", Typeface.NORMAL));
            tvResult.setText("点击「查询」加载日志");
            tvResult.setLineSpacing(dp(2), 1f);
            tvResult.setTextIsSelectable(true);
            resWrap.addView(tvResult);
            cResult.addView(resWrap);
            tvMore = actionText("没有更多了", SUB);
            tvMore.setPadding(dp(20), dp(12), dp(20), dp(12));
            tvMore.setOnClickListener(v -> {
                if (hasMore && nextCursor != null && !nextCursor.isEmpty()) query(false);
            });
            cResult.addView(tvMore);
            content.addView(cResult);

            // 导出与清理
            content.addView(section("导出与清理"));
            LinearLayout cAct = card();
            cAct.addView(clickRow("导出当前筛选 JSONL", "按当前过滤条件导出全部匹配记录（忽略分页游标）",
                    TXT, "", v -> exportCurrent()));
            cAct.addView(clickRow("清空全部日志", "删除全部 EGLC 分段（含活跃段）；再次点击确认", RED, "", v -> clearLogs()));
            tvExportPath = tv(12f, SUB, false);
            tvExportPath.setTextIsSelectable(true);
            tvExportPath.setPadding(dp(20), dp(4), dp(20), dp(14));
            cAct.addView(tvExportPath);
            content.addView(cAct);

            d.setContentView(root);
            applyFullScreenWindow(d, root);
            d.show();
            query(true);
        }

        LinearLayout inputRow(String title, EditText et) {
            LinearLayout row = rowBase();
            row.addView(rowText(title, null, TXT, null), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(160), ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = dp(8);
            row.addView(et, lp);
            return row;
        }

        EditText inputBox(String hint, String initial) {
            EditText et = new EditText(act);
            et.setText(initial == null ? "" : initial);
            et.setHint(hint);
            et.setHintTextColor(SUB);
            et.setTextColor(TXT);
            et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            et.setIncludeFontPadding(false);
            et.setSingleLine(true);
            et.setBackground(round(FIELD_BG, 8f));
            et.setPadding(dp(10), dp(9), dp(10), dp(9));
            return et;
        }

        TextView cycleValue(String text) {
            TextView v = tv(15f, ACCENT, true);
            v.setText(text);
            v.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
            v.setPadding(dp(6), dp(6), dp(2), dp(6));
            v.setClickable(true);
            return v;
        }

        LinearLayout cycleRow(String title, String sub, TextView value, View.OnClickListener click) {
            LinearLayout row = rowBase();
            row.addView(rowText(title, sub, TXT, null), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = dp(10);
            row.addView(value, lp);
            row.setOnClickListener(v -> {
                if (click != null) click.onClick(v);
            });
            return row;
        }

        int nextLevel(int cur) {
            int idx = 0;
            for (int i = 0; i < LOG_LEVEL_VALUES.length; i++) if (LOG_LEVEL_VALUES[i] == cur) idx = i;
            return LOG_LEVEL_VALUES[(idx + 1) % LOG_LEVEL_VALUES.length];
        }

        String labelForLevel(int value) {
            for (int i = 0; i < LOG_LEVEL_VALUES.length; i++) if (LOG_LEVEL_VALUES[i] == value) return LOG_LEVEL_LABELS[i];
            return "不限";
        }

        long parseTimeNs(String raw, boolean isEnd) {
            String s = raw == null ? "" : raw.trim();
            if (s.isEmpty()) return 0L;
            long millis;
            try {
                if (s.matches("^-?\\d+$")) {
                    millis = Long.parseLong(s);
                } else {
                    String norm = s.replace('T', ' ');
                    if (norm.length() == 16) norm = norm + ":00";
                    if (norm.length() == 19) {
                        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
                        fmt.setLenient(false);
                        Date date = fmt.parse(norm);
                        millis = date == null ? -1 : date.getTime();
                    } else {
                        throw new IllegalArgumentException("格式应为 YYYY-MM-DD HH:mm:ss 或毫秒时间戳");
                    }
                }
            } catch (Throwable t) {
                throw new IllegalArgumentException("时间格式无效：" + s + "（应为 YYYY-MM-DD HH:mm:ss 或毫秒时间戳）");
            }
            if (millis <= 0) throw new IllegalArgumentException("时间必须为正数");
            return millis * 1_000_000L;
        }

        Bundle filterExtras(String cursor) {
            Bundle ex = new Bundle();
            if (minLevel >= 0) ex.putInt("min_level", minLevel);
            if (maxLevel >= 0) ex.putInt("max_level", maxLevel);
            long from = parseTimeNs(etFrom.getText().toString(), false);
            long to = parseTimeNs(etTo.getText().toString(), true);
            if (from > 0) ex.putLong("from_ns", from);
            if (to > 0) ex.putLong("to_ns", to);
            String kw = etKeyword.getText().toString().trim();
            if (!kw.isEmpty()) ex.putString("keyword", kw);
            String target = etTarget.getText().toString().trim();
            if (!target.isEmpty()) ex.putString("target_prefix", target);
            ex.putInt("limit", pageSize);
            ex.putString("order", newestFirst ? "newest" : "oldest");
            if (cursor != null && !cursor.isEmpty()) ex.putString("cursor", cursor);
            return ex;
        }

        String formatRecord(JSONObject r) {
            String ts = r.optString("ts", "");
            String t = ts;
            if (ts.length() >= 19 && ts.charAt(10) == 'T') t = ts.substring(5, 10) + " " + ts.substring(11, 19);
            String target = r.optString("target", "app");
            String level = r.optString("level", "info");
            String levelLabel;
            switch (level == null ? "" : level.toLowerCase(Locale.ROOT)) {
                case "trace": levelLabel = "TRACE"; break;
                case "debug": levelLabel = "DEBUG"; break;
                case "warn": levelLabel = "WARN"; break;
                case "error": levelLabel = "ERROR"; break;
                case "fatal": levelLabel = "FATAL"; break;
                case "info": levelLabel = "INFO"; break;
                default: levelLabel = level.toUpperCase(Locale.ROOT);
            }
            return t + " [" + target + "] [" + levelLabel + "] " + r.optString("message", "");
        }

        void updateStats(JSONObject st) {
            if (st == null) st = new JSONObject();
            long records = st.optLong("records", 0L);
            long bytes = st.optLong("bytes", 0L);
            long segments = st.optLong("segments", 0L);
            long dropped = st.optLong("dropped", 0L);
            long oldest = st.optLong("oldest_ns", 0L);
            long newest = st.optLong("newest_ns", 0L);
            String range = "—";
            if (oldest > 0 || newest > 0) {
                SimpleDateFormat fmt = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT);
                String a = oldest > 0 ? fmt.format(new Date(oldest / 1_000_000L)) : "—";
                String b = newest > 0 ? fmt.format(new Date(newest / 1_000_000L)) : "—";
                range = a + " ~ " + b;
            }
            String size = bytes < 1024 ? (bytes + " B")
                    : (bytes < 1024 * 1024 ? String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)
                    : String.format(Locale.ROOT, "%.2f MiB", bytes / (1024.0 * 1024.0)));
            tvStats.setText("记录 " + records + " 条 · 分段 " + segments + " · 丢弃 " + dropped
                    + " · 大小 " + size + "\n时间范围 " + range);
        }

        void query(boolean reset) {
            if (d == null || !d.isShowing()) return;
            final Bundle ex;
            try {
                ex = filterExtras(reset ? "" : nextCursor);
            } catch (Throwable t) {
                toast(t.getMessage() == null ? "过滤条件无效" : t.getMessage());
                return;
            }
            if (!reset) {
                if (!hasMore || nextCursor == null || nextCursor.isEmpty()) return;
                tvMore.setText("加载中…");
            } else {
                resultText = "";
                nextCursor = "";
                hasMore = false;
                tvResult.setText("正在查询…");
                tvMore.setText("加载中…");
            }
            new Thread(() -> {
                JSONObject r = callProvider("logs_query", ex);
                ui.post(() -> {
                    if (!d.isShowing()) return;
                    if (!r.optBoolean("ok", false)) {
                        toast("日志查询失败：" + r.optString("error", "未知错误"));
                        tvMore.setText(hasMore ? "加载更多（还有更多）" : "查询失败");
                        return;
                    }
                    JSONObject page = r.optJSONObject("page");
                    JSONArray items = page == null ? null : page.optJSONArray("items");
                    StringBuilder sb = new StringBuilder(resultText);
                    if (items != null && items.length() > 0) {
                        for (int i = 0; i < items.length(); i++) {
                            JSONObject item = items.optJSONObject(i);
                            if (item == null) continue;
                            if (sb.length() > 0) sb.append('\n');
                            sb.append(formatRecord(item));
                        }
                    }
                    resultText = sb.toString();
                    tvResult.setText(resultText.isEmpty() ? "没有匹配的日志记录" : resultText);
                    hasMore = page != null && page.optBoolean("has_more", false);
                    Object nc = page == null ? null : page.opt("next_cursor");
                    nextCursor = (nc == null || nc == JSONObject.NULL) ? "" : String.valueOf(nc);
                    if (hasMore && nextCursor.isEmpty()) hasMore = false;
                    tvMore.setText(hasMore ? "加载更多（还有更多）" : "没有更多了");
                    tvMore.setTextColor(hasMore ? ACCENT : SUB);
                    tvMore.setClickable(hasMore);
                    updateStats(r.optJSONObject("stats"));
                });
            }, "EgMcpUiLogQuery").start();
        }

        void exportCurrent() {
            final Bundle ex;
            try {
                ex = filterExtras("");
                ex.remove("cursor");
            } catch (Throwable t) {
                toast(t.getMessage() == null ? "过滤条件无效" : t.getMessage());
                return;
            }
            tvExportPath.setText("正在导出…");
            new Thread(() -> {
                JSONObject r = callProvider("logs_export", ex);
                ui.post(() -> {
                    if (!d.isShowing()) return;
                    if (r.optBoolean("ok", false)) {
                        String path = r.optString("path", "");
                        tvExportPath.setText("已导出：" + path);
                        copyToClipboard("日志导出路径", path, false);
                        toast("已导出 JSONL 并复制路径");
                    } else {
                        String err = r.optString("error", "未知错误");
                        tvExportPath.setText("导出失败：" + err);
                        toast("导出失败：" + err);
                    }
                });
            }, "EgMcpUiLogExport").start();
        }

        void clearLogs() {
            if (clearConfirm == 0) {
                clearConfirm = 1;
                tvClear = null;
                toast("再次点击「清空全部日志」确认");
                // 通过第二次点击才真正清理；为不改变行标题，使用计数 + 短时提示。
                ui.postDelayed(() -> { clearConfirm = 0; }, 4000);
                return;
            }
            clearConfirm = 0;
            tvExportPath.setText("正在清空…");
            new Thread(() -> {
                JSONObject r = callProvider("logs_clear", new Bundle());
                ui.post(() -> {
                    if (!d.isShowing()) return;
                    if (r.optBoolean("ok", false)) {
                        tvExportPath.setText("已清空日志（删除 " + r.optLong("removed_segments", 0) + " 个分段）");
                        toast("日志已清空");
                        query(true);
                    } else {
                        String err = r.optString("error", "未知错误");
                        tvExportPath.setText("清空失败：" + err);
                        toast("清空失败：" + err);
                    }
                });
            }, "EgMcpUiLogClear").start();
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
        cfgBind = new ArrayList<>();
        JSONArray bind = cfg.optJSONArray("bind_addresses");
        if (bind != null) {
            for (int i = 0; i < bind.length(); i++) {
                String ip = bind.optString(i, "");
                if (!ip.isEmpty()) cfgBind.add(ip);
            }
        }
        if (tvNetHint != null) tvNetHint.setText(bindHint(cfgBind.size()));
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
                + " · 监听 " + cfgBind.size() + " 个地址"
                + (lastErr.isEmpty() ? "" : " · 最近错误：" + lastErr));

        String primary = (allUrls != null && allUrls.length() > 0) ? allUrls.optString(0, "") : null;
        if (primary == null || primary.isEmpty()) primary = pickPrimaryUrl(port);
        tvEndpoint.setText(primary);
        refreshTokenView();

        String logs = cfg.optString("log_tail", "");
        tvLog.setText(logs.trim().isEmpty() ? "—" : logs.trim());
    }

    private static String bindHint(int selectedCount) {
        if (selectedCount <= 0) return "请勾选地址";
        return "已选 " + selectedCount + " 个地址";
    }

    /** 把当前绑定地址列表写入 config_apply 的 extras。 */
    private void putNetworkExtras(Bundle b) {
        b.putStringArrayList("bind_addresses", new ArrayList<>(cfgBind));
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

    private String pickPrimaryUrl(int port) {
        for (String ip : cfgBind) {
            if (ip != null && !ip.isEmpty() && !"0.0.0.0".equals(ip)) return "http://" + ip + ":" + port + "/mcp";
        }
        return "http://" + McpServerConfig.DEFAULT_BIND_ADDRESS + ":" + port + "/mcp";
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
        if (McpServerConfig.isConflictPort(p)) {
            toast(McpServerConfig.PORT_CONFLICT_ERROR);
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
