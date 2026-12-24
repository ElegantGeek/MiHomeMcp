package com.elegantgeek.mihomemcp.hooks;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.graphics.drawable.GradientDrawable;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedModule;

/**
 * 米家「我的 → 设置」页注入「米家 MCP」入口（仿 WPSNoteMcp：设置入口内嵌宿主 App，模块自身不再作为入口）。
 *
 * 目标：com.xiaomi.smarthome.miio.page.SettingMainPageV2（设置页 Fragment）
 *  - 生命周期 onCreateView / onResume 后延迟查找已 inflate 的卡片容器（id 0x7f0b1916，最后一张卡片内）
 *  - 用米家原生 ItemOptionView 追加一行，保证字号/点击态/排版与原生设置项一致
 *  - 点击打开进程内设置面板 {@link McpSettingsPanel}
 */
public final class MiHomeSettingsEntry {
    private static final String TAG = "EgMiMcp-Entry";
    private static final String FRAG_CLASS = "com.xiaomi.smarthome.miio.page.SettingMainPageV2";
    private static final String ITEM_CLASS = "com.xiaomi.smarthome.miio.page.ItemOptionView";
    private static final String TAG_INJECTED = "eg_mcp_entry";

    private static final int ACCENT = 0xFF00A862;

    private final XposedModule module;
    private final ClassLoader cl;
    private volatile boolean installed = false;
    private static volatile java.lang.ref.WeakReference<View> sEntryRef = new java.lang.ref.WeakReference<>(null);

    public MiHomeSettingsEntry(XposedModule module, ClassLoader cl) {
        this.module = module;
        this.cl = cl;
    }

    public void install() {
        if (installed) return;
        try {
            Class<?> frag = Class.forName(FRAG_CLASS, false, cl);
            Method onCreateView = find(frag, "onCreateView", 3);
            if (onCreateView != null) {
                module.hook(onCreateView).intercept(chain -> {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        scheduleOnView(self, 0);
                    } catch (Throwable t) {
                        Log.w(TAG, "onCreateView hook: " + t);
                    }
                    return r;
                });
            }
            Method onResume = find(frag, "onResume", 0);
            if (onResume != null) {
                module.hook(onResume).intercept(chain -> {
                    Object r = chain.proceed();
                    try {
                        scheduleOnView(chain.getThisObject(), 2);
                    } catch (Throwable t) {
                        Log.w(TAG, "onResume hook: " + t);
                    }
                    return r;
                });
            }
            Method onHidden = find(frag, "onHiddenChanged", 1);
            if (onHidden != null) {
                module.hook(onHidden).intercept(chain -> {
                    Object r = chain.proceed();
                    try {
                        Object[] args = chain.getArgs().toArray();
                        boolean hidden = args.length > 0 && Boolean.TRUE.equals(args[0]);
                        if (!hidden) scheduleOnView(chain.getThisObject(), 2);
                    } catch (Throwable t) {
                        Log.w(TAG, "onHiddenChanged hook: " + t);
                    }
                    return r;
                });
            }
            installed = true;
            Log.i(TAG, "settings entry hook installed (onCreateView=" + (onCreateView != null)
                    + ", onResume=" + (onResume != null) + ", onHiddenChanged=" + (onHidden != null) + ")");
        } catch (Throwable t) {
            Log.w(TAG, "install failed: " + t);
        }
    }

    private static Method find(Class<?> c, String name, int paramCount) {
        for (Method m : c.getDeclaredMethods()) {
            if (m.getName().equals(name) && m.getParameterTypes().length == paramCount) return m;
        }
        return null;
    }

    private void scheduleOnView(Object fragment, int retries) {
        if (fragment == null) return;
        try {
            Method getView = fragment.getClass().getMethod("getView");
            Object v = getView.invoke(fragment);
            if (v instanceof View) {
                View root = (View) v;
                if (retries > 0) {
                    root.postDelayed(() -> tryInject(fragment, root, 0), 350L * retries);
                } else {
                    root.post(() -> tryInject(fragment, root, 0));
                }
            } else {
                // Fragment 视图尚未创建：交由下一次生命周期/延迟重试
                Log.d(TAG, "fragment view not ready");
            }
        } catch (Throwable t) {
            Log.w(TAG, "scheduleOnView: " + t);
        }
    }

    private void tryInject(Object fragment, View root, int attempt) {
        try {
            if (isInjected(root)) return;
            // 1) 优先插到「更多设置」正下方（与它同一张卡片、同一个容器）
            Object[] anchor = findRowAndParent(root, ANCHOR_TITLE);
            ViewGroup container = anchor == null ? null : (ViewGroup) anchor[0];
            int insertIndex = anchor == null ? -1 : (Integer) anchor[1];
            // 2) 兜底：按控件类型动态找包含多行 ItemOptionView 的卡片容器，不依赖会随版本变化的资源 id。
            if (container == null) {
                container = findCardContainer(root);
                insertIndex = -1;
            }
            if (container == null) {
                if (attempt < 20) {
                    root.postDelayed(() -> tryInject(fragment, root, attempt + 1), 300);
                }
                return;
            }
            Activity act = null;
            try {
                Object a = fragment.getClass().getMethod("getActivity").invoke(fragment);
                if (a instanceof Activity) act = (Activity) a;
            } catch (Throwable ignored) {
            }
            if (act == null) {
                Context ctx = root.getContext();
                if (ctx instanceof Activity) act = (Activity) ctx;
            }
            if (act == null) {
                Log.w(TAG, "no activity, skip");
                return;
            }
            View entry = createEntry(act);
            if (entry == null) return;
            entry.setTag(TAG_INJECTED);
            sEntryRef = new java.lang.ref.WeakReference<>(entry);
            final Activity fAct = act;
            entry.setOnClickListener(v -> McpSettingsPanel.show(fAct, () -> refreshEntrySubtitle(sEntryRef.get())));
            refreshEntrySubtitle(entry);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (insertIndex >= 0 && insertIndex <= container.getChildCount()) {
                container.addView(entry, insertIndex, lp);
            } else {
                container.addView(entry, lp);
            }
            Log.i(TAG, "entry injected into settings container (" + container.getClass().getSimpleName()
                    + " id=0x" + Integer.toHexString(container.getId()) + " index=" + insertIndex
                    + " children=" + container.getChildCount() + ")");
        } catch (Throwable t) {
            Log.w(TAG, "inject failed: " + t);
        }
    }

    private static final String ANCHOR_TITLE = "更多设置";

    /** 动态查找设置页里包含至少两个 ItemOptionView 行的卡片容器（取最后一个命中）。 */
    private static ViewGroup findCardContainer(View root) {
        final ViewGroup[] found = new ViewGroup[1];
        collectCardContainers(root, found);
        return found[0];
    }

    private static void collectCardContainers(View v, ViewGroup[] found) {
        if (!(v instanceof ViewGroup)) return;
        ViewGroup g = (ViewGroup) v;
        if (g instanceof LinearLayout && countOptionRows(g) >= 2) found[0] = g;
        for (int i = 0; i < g.getChildCount(); i++) {
            collectCardContainers(g.getChildAt(i), found);
        }
    }

    private static int countOptionRows(ViewGroup g) {
        int n = 0;
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c != null && c.getClass().getName().contains("ItemOptionView")) n++;
        }
        return n;
    }

    /**
     * 在视图树中找到文本为「更多设置」的那一行，返回 { 所在卡片容器, 插入下标(该行之后) }。
     * 行控件是米家原生 ItemOptionView（或包含它的可点击行），卡片容器为其父 LinearLayout。
     */
    private static Object[] findRowAndParent(View v, String title) {
        try {
            if (v instanceof TextView) {
                CharSequence cs = ((TextView) v).getText();
                if (cs != null && title.contentEquals(cs.toString().trim())) {
                    // 从命中文本向上找到 ItemOptionView 行，再取它的父容器（卡片内 LinearLayout）
                    View row = v;
                    ViewGroup parent = null;
                    View cur = v;
                    for (int depth = 0; depth < 8 && cur != null; depth++) {
                        String cn = cur.getClass().getName();
                        if (cn.endsWith("ItemOptionView") || cn.contains("ItemOptionView")) {
                            row = cur;
                            break;
                        }
                        cur = cur.getParent() instanceof View ? (View) cur.getParent() : null;
                    }
                    if (row.getParent() instanceof ViewGroup) {
                        parent = (ViewGroup) row.getParent();
                        int idx = parent.indexOfChild(row);
                        if (idx >= 0) return new Object[]{parent, idx};
                    }
                    // 极端兜底：直接把命中行的父容器当容器
                    View p = (View) v.getParent();
                    if (p instanceof LinearLayout) {
                        ViewGroup g = (ViewGroup) p;
                        return new Object[]{g, g.indexOfChild(v) + 1};
                    }
                }
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    Object[] r = findRowAndParent(g.getChildAt(i), title);
                    if (r != null) return r;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean isInjected(View root) {
        try {
            View hit = root.findViewWithTag(TAG_INJECTED);
            return hit != null;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 优先用米家原生 ItemOptionView，失败则回退到自绘行。 */
    private View createEntry(Activity act) {
        try {
            Class<?> cls = Class.forName(ITEM_CLASS, true, cl);
            Object obj = cls.getConstructor(Context.class).newInstance(act);
            if (obj instanceof View) {
                try {
                    cls.getMethod("setTitle", CharSequence.class).invoke(obj, "米家 MCP");
                } catch (Throwable ignored) {
                }
                try {
                    cls.getMethod("setSubTitle", CharSequence.class).invoke(obj, "服务未启用");
                } catch (Throwable ignored) {
                }
                // 自绘同风格图标（圆角浅色底 + 线性图形），与同卡片其他图标风格一致但可辨认
                try {
                    cls.getMethod("setIcon", Drawable.class).invoke(obj, new McpEntryIcon(act));
                } catch (Throwable ignored) {
                }
                singleLineTitle((View) obj);
                return (View) obj;
            }
        } catch (Throwable t) {
            Log.w(TAG, "ItemOptionView unavailable, fallback: " + t);
        }
        return fallbackRow(act);
    }

    /**
     * 与米家原生设置图标 1:1 同规范（反编译 ItemOptionView 内部布局 + 图标 vector 得到）：
     *  - 画布 46dp；圆角方底 30dp（8dp 内缩）、圆角 8dp = 8/46 画布比例
     *  - 底色 = 主色 alpha 0.17（原生 #28ACFF fillAlpha 0.15，叠加在卡片上自动得日/夜底色）
     *  - 图形 = 主色 #FF7A3D 线性描边（约 1.9dp、圆头圆角），插头=AI 客户端接入，与蓝色靶心区分
     */
    static final class McpEntryIcon extends Drawable {
        private final float density;
        private final int INK = 0xFFFF7A3D;
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fg = new Paint(Paint.ANTI_ALIAS_FLAG);

        McpEntryIcon(Activity act) {
            density = act.getResources().getDisplayMetrics().density;
            bg.setColor(INK);
            bg.setAlpha(43); // 0.17
            edge.setStyle(Paint.Style.STROKE);
            edge.setColor(INK);
            edge.setAlpha(26);
            edge.setStrokeWidth(dp(0.2f));
            fg.setStyle(Paint.Style.STROKE);
            fg.setColor(INK);
            fg.setStrokeCap(Paint.Cap.ROUND);
            fg.setStrokeJoin(Paint.Join.ROUND);
        }

        private float dp(float v) { return v * density; }

        @Override public int getIntrinsicWidth() { return (int) dp(46); }
        @Override public int getIntrinsicHeight() { return (int) dp(46); }

        @Override public void draw(Canvas c) {
            Rect b = getBounds();
            float w = b.width(), h = b.height();
            float inset = w * (8f / 46f);
            float rad = w * (8f / 46f);
            RectF box = new RectF(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset);
            c.drawRoundRect(box, rad, rad, bg);
            RectF boxEdge = new RectF(box.left + dp(0.1f), box.top + dp(0.1f), box.right - dp(0.1f), box.bottom - dp(0.1f));
            c.drawRoundRect(boxEdge, rad - dp(0.1f), rad - dp(0.1f), edge);
            fg.setStrokeWidth(box.width() * 0.062f);
            // 插头图形：两脚插头 + 线（AI 客户端接入米家）
            float cx = box.centerX();
            float u = box.width() / 30f;          // 归一化：30dp 方底
            float top = box.top;
            // 两根插脚
            c.drawLine(cx - 3.4f * u, top + 7.5f * u, cx - 3.4f * u, top + 12.5f * u, fg);
            c.drawLine(cx + 3.4f * u, top + 7.5f * u, cx + 3.4f * u, top + 12.5f * u, fg);
            // 插头主体（圆角矩形）
            RectF body = new RectF(cx - 6.6f * u, top + 12.5f * u, cx + 6.6f * u, top + 21.5f * u);
            float br = 4.2f * u;
            c.drawRoundRect(body, br, br, fg);
            // 尾部线缆（短竖线 + 小弯）
            Path cord = new Path();
            cord.moveTo(cx, top + 21.5f * u);
            cord.lineTo(cx, top + 24.0f * u);
            cord.quadTo(cx, top + 26.0f * u, cx + 2.6f * u, top + 26.0f * u);
            c.drawPath(cord, fg);
        }

        @Override public void setAlpha(int alpha) {
            int a = (alpha * 43) / 255;
            bg.setAlpha(a);
            edge.setAlpha((alpha * 26) / 255);
            fg.setAlpha(alpha);
        }
        @Override public void setColorFilter(ColorFilter cf) {
            bg.setColorFilter(cf); edge.setColorFilter(cf); fg.setColorFilter(cf);
        }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** 读宿主本地 HostApi 的当前状态，入口右侧文案固定二选一：服务已启用 / 服务未启用。 */
    static void refreshEntrySubtitle(View entry) {
        if (entry == null) return;
        try {
            new Thread(() -> {
                String text = "服务未启用";
                try {
                    // v1.2.0 起配置/服务状态已迁入米家宿主进程本地，不再走模块 Provider（会 Unknown authority）。
                    org.json.JSONObject o = com.elegantgeek.mihomemcp.core.HostApi.call(
                            entry.getContext(), "config_get", null);
                    if (o != null) {
                        boolean enabled = o.optBoolean("enabled", false);
                        boolean running = o.optBoolean("running", false);
                        // 固定二态，不附端口/未运行/引擎等细节。
                        text = (running || enabled) ? "服务已启用" : "服务未启用";
                    }
                } catch (Throwable ignored) {
                }
                final String desc = text;
                entry.post(() -> {
                    try {
                        java.lang.reflect.Method m = entry.getClass().getMethod("setSubTitle", CharSequence.class);
                        m.invoke(entry, desc);
                    } catch (Throwable ignored) {
                    }
                });
            }, "EgMcpEntryStatus").start();
        } catch (Throwable ignored) {
        }
    }

    /** 原生 ItemOptionView 的标题默认可能换行，强制单行以对齐同行其他设置项。 */
    private static void singleLineTitle(View root) {
        try {
            if (root instanceof TextView) {
                ((TextView) root).setSingleLine(true);
            } else if (root instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) root;
                for (int i = 0; i < g.getChildCount(); i++) singleLineTitle(g.getChildAt(i));
            }
        } catch (Throwable ignored) {
        }
    }

    private View fallbackRow(Activity act) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(act, 20), dp(act, 14), dp(act, 20), dp(act, 14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFFFFFFF);
        bg.setCornerRadius(dp(act, 16));
        row.setBackground(bg);
        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(act);
        t.setText("米家 MCP");
        t.setTextSize(15f);
        t.setTextColor(0xFF1A1A1A);
        col.addView(t);
        TextView s = new TextView(act);
        s.setText("服务未启用");
        s.setTextSize(12f);
        s.setTextColor(0xFF8C8C8C);
        col.addView(s);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView arrow = new TextView(act);
        arrow.setText("›");
        arrow.setTextSize(20f);
        arrow.setTextColor(ACCENT);
        arrow.setTypeface(Typeface.DEFAULT_BOLD);
        row.addView(arrow);
        return row;
    }

    private static int dp(Activity act, float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, act.getResources().getDisplayMetrics());
    }
}
