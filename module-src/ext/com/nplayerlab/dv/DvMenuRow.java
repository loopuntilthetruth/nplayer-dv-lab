package com.nplayerlab.dv;

import android.app.Activity;
import android.content.Context;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

/**
 * 在播放器三点菜单里插入「杜比视界」开关行。
 *
 * <h3>样式怎么对齐</h3>
 * 不硬编码字号/边距——那样必然和原生菜单项对不上（1.229 就是这样：
 * 我的行字号偏大、左边距不齐、还挤在最底部）。
 * 改成<b>从菜单里找一个现成的同級 TextView，复制它的</b>：
 *   textSize / textColor / paddingLeft / 背景 / 最小高度
 * 这样无论 nPlayer 怎么改风格，我们的行都自动跟随。
 *
 * <h3>插在哪</h3>
 * 插在「关闭」那一行<b>之前</b>。1.229 用 addView 追加到末尾，
 * 结果落到了菜单最下面、隔着「关闭」，看着很突兀。
 *
 * <h3>为什么不改布局 XML</h3>
 * 三点菜单是 {@code mMenuLayout} 里一串 XML 预定义的项。
 * 走 XML 要动 布局 + values 里的 id + smali 里的 findViewById 绑定，
 * 还要重打 resources.arsc。代码 addView 不碰资源，出错最多是这行不好看。
 */
public final class DvMenuRow {

    private static final String TAG = "nplabdv";
    private static final String TAG_ROW = "nplab_dv_row";

    /** 待应用的重载（菜单关闭后才重载，避免菜单开着 recreate 丢焦点） */
    private static volatile boolean sPendingChange = false;
    private static volatile boolean sPendingValue = false;

    private DvMenuRow() {
    }

    /**
     * smali 注入入口：往菜单容器里插一行「杜比视界」开关。
     *
     * @param menuLayout 三点菜单容器（MediaControllerV2.mMenuLayout，运行时是 ViewGroup）
     */
    public static void insert(View menuLayout) {
        try {
            if (!(menuLayout instanceof ViewGroup)) {
                Log.w(TAG, "menuLayout 不是 ViewGroup，跳过插入");
                return;
            }
            ViewGroup vg = (ViewGroup) menuLayout;

            View exist = vg.findViewWithTag(TAG_ROW);
            if (exist != null) {
                refreshState(exist);
                return;
            }

            Context ctx = vg.getContext();

            // ★ 从现有菜单项里取样式模板，不硬编码字号/缩进
            TextView tmpl = findSampleTextView(vg);

            final LinearLayout row = new LinearLayout(ctx);
            row.setTag(TAG_ROW);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setLayoutParams(new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));

            int indent;
            if (tmpl != null) {
                // 缩进只算一次：把模板到菜单容器各层 paddingLeft 累加。
                // 1.230 在 row 和 label 两处都设了 padding，导致双重缩进，文字偏右。
                indent = accumulatedLeftInset(tmpl, vg);
                View tparent = (View) tmpl.getParent();
                if (tparent != null && tparent.getMinimumHeight() > 0) {
                    row.setMinimumHeight(tparent.getMinimumHeight());
                }
            } else {
                float dp = ctx.getResources().getDisplayMetrics().density;
                indent = (int) (20 * dp);
            }

            TextView label = new TextView(ctx);
            label.setText("杜比视界");
            if (tmpl != null) {
                // 字号/颜色/字体全部照抄，跟其它菜单项一致
                label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, tmpl.getTextSize());
                label.setTextColor(tmpl.getCurrentTextColor());
                label.setTypeface(tmpl.getTypeface());
            } else {
                label.setTextSize(15f);
                label.setTextColor(0xFFFFFFFF);
            }
            label.setPadding(indent, 0, 0, 0);   // 唯一的缩进来源
            NpDvHook.trace("菜单行缩进 indent=" + indent
                    + " tmplSelf=" + (tmpl != null ? tmpl.getPaddingLeft() : -1)
                    + " vgPad=" + vg.getPaddingLeft());

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            label.setLayoutParams(lp);
            row.addView(label);

            final Switch sw = new Switch(ctx);
            NpDvHook.ensureLoaded();
            sw.setTag("init");
            sw.setChecked(NpDvHook.isEnabled());
            sw.setTag(null);
            row.addView(sw);

            sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(CompoundButton b, boolean checked) {
                    if ("init".equals(b.getTag())) return;
                    NpDvHook.setEnabled(checked);
                    NpDvHook.persistFlag(checked);
                    NpDvHook.trace("菜单开关=" + checked);
                    Log.i(TAG, "菜单开关 -> " + checked);
                    sPendingChange = true;
                    sPendingValue = checked;
                }
            });

            // 插到「解码器」那一行之后（用户指定位置）
            int idx = findDecodeIndex(vg);
            if (idx >= 0) {
                vg.addView(row, idx);
            } else {
                vg.addView(row);
            }

            NpDvHook.trace("菜单行已插入 idx=" + idx);
            Log.i(TAG, "杜比视界开关行已插入，idx=" + idx + " 模板=" + (tmpl != null));
        } catch (Throwable t) {
            Log.w(TAG, "insert 失败: " + t);
            NpDvHook.trace("insert 失败 " + t);
        }
    }

    /**
     * 累计模板到菜单容器的左内边距。
     *
     * <p>菜单是嵌套容器，文字的实际左起点 = 各层 paddingLeft 之和。
     * 只取一层必然对不齐（1.230 就是这么错的）。
     */
    private static int accumulatedLeftInset(View from, View stopAt) {
        int sum = 0;
        View v = from;
        for (int guard = 0; guard < 12 && v != null; guard++) {
            // ★ 不累加 stopAt（菜单容器）自身的 padding：
            // 我们的行插进同一个容器，容器的 padding 已经自动生效，
            // 再算一遍就是双重缩进（1.233/1.234 缩进偏右就是这么来的）。
            if (v == stopAt) break;
            sum += v.getPaddingLeft();
            Object p = v.getParent();
            if (!(p instanceof View)) break;
            v = (View) p;
        }
        return sum;
    }

    /** 从菜单里找一个文字型菜单项当样式模板（优先找条目型的 TextView） */
    private static TextView findSampleTextView(ViewGroup vg) {
        TextView best = null;
        try {
            for (int i = 0; i < vg.getChildCount(); i++) {
                View c = vg.getChildAt(i);
                TextView tv = pickTv(c);
                if (tv != null && tv.getText() != null
                        && tv.getText().length() > 0
                        && tv.getTextSize() > 0) {
                    best = tv;
                    // 优先取「播放列表」这种纯条目，它的样式最接近我们要的
                    String s = tv.getText().toString();
                    if (s.contains("播放") || s.contains("重复") || s.contains("关闭")) {
                        return tv;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return best;
    }

    /** 从 View 里挖出 TextView（可能是嵌套的） */
    private static TextView pickTv(View v) {
        if (v instanceof TextView && !(v instanceof Switch)) return (TextView) v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextView tv = pickTv(g.getChildAt(i));
                if (tv != null) return tv;
            }
        }
        return null;
    }

    /**
     * 找「解码器」那一行的下标，新行插在它后面。
     *
     * <p>用户要求放在解码器下面，语义上也贴：两者都是解码相关。
     * 匹配用 contains 而不是 equals——这一项的文字会变
     * （「解码器 H/W」/「解码器 软解」之类），只认前缀更稳。
     */
    private static int findDecodeIndex(ViewGroup vg) {
        try {
            for (int i = 0; i < vg.getChildCount(); i++) {
                TextView tv = pickTv(vg.getChildAt(i));
                if (tv != null && tv.getText() != null) {
                    String s = tv.getText().toString().trim();
                    if (s.startsWith("解码器") || s.contains("解码器")) {
                        return i + 1;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static void refreshState(View row) {
        try {
            if (!(row instanceof ViewGroup)) return;
            ViewGroup g = (ViewGroup) row;
            for (int i = 0; i < g.getChildCount(); i++) {
                View c = g.getChildAt(i);
                if (c instanceof Switch) {
                    Switch s = (Switch) c;
                    s.setTag("init");
                    s.setChecked(NpDvHook.isEnabled());
                    s.setTag(null);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 菜单关闭时调用：若开关变过，重载视频并恢复进度。
     *
     * @param menuLayout 菜单容器（用它取 Activity）
     */
    public static void onMenuClosed(View menuLayout) {
        if (!sPendingChange) return;
        sPendingChange = false;
        boolean v = sPendingValue;
        Log.i(TAG, "菜单关闭，应用开关=" + v + " 并重载");
        NpDvHook.trace("菜单关闭，重载");

        Activity act = null;
        try {
            Context c = menuLayout != null ? menuLayout.getContext() : null;
            while (c instanceof android.content.ContextWrapper) {
                if (c instanceof Activity) { act = (Activity) c; break; }
                c = ((android.content.ContextWrapper) c).getBaseContext();
            }
        } catch (Throwable ignored) {
        }
        if (act == null) {
            Log.w(TAG, "取不到 Activity，跳过重载");
            return;
        }
        double pos = DvPos.fetch(act);
        DvReloader.reloadAuto(act, pos);
    }
}
