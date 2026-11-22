package com.nplayerlab.dv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.util.Log;
import android.view.View;
import android.widget.Switch;
import android.widget.Toast;

/**
 * 三点菜单里的「杜比视界」入口。
 *
 * <h3>交互</h3>
 * 点「解码器类型」按钮 → 弹出对话框，里面是一个 Switch 开关，
 * 勾选/取消即刻生效，关闭对话框后自动重载视频并跳回原进度。
 *
 * <h3>为什么用对话框而不是直接在菜单里塞一个 Switch</h3>
 * 三点菜单是 XML 布局预定义的（mMenuLayout 里一串 mBtnMenuXxx），
 * 要新增一个带 Switch 的菜单项，得动布局、资源 id、findViewById 绑定
 * 三处联动。而对话框完全在 Java 里，不碰资源，风险低得多，
 * 且能清楚显示当前是「开」还是「关」——这是用户明确要求的。
 *
 * <h3>为什么不能直接改菜单里的现有 Switch</h3>
 * 菜单里确实有 Switch（「显示歌词」用的那个），但它是布局里的单一控件，
 * 被歌词功能占用了，复用它需要改那个控件的语义，会破坏原有功能。
 */
public final class DvMenuToggle {

    private static final String TAG = "nplabdv";

    private DvMenuToggle() {
    }

    /**
     * smali 注入入口：给「解码器类型」按钮挂点击监听。
     *
     * <p>注意：这个按钮本来就有点击行为（软/硬解切换）。
     * 这里用 <b>长按</b> 作为 DV 入口，短按保持原功能不变。
     * 长按是唯一不会破坏既有交互的挂载点——在没有布局改动能力的前提下，
     * 这是代价最小的选择。
     */
    public static void attach(View v) {
        try {
            if (v == null) return;
            v.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View view) {
                    showDialog(view);
                    return true;   // 消费，不触发短按的软/硬解切换
                }
            });
            Log.i(TAG, "已挂上杜比视界长按入口");
        } catch (Throwable t) {
            Log.w(TAG, "attach 失败: " + t);
        }
    }

    /** 弹出 DV 开关对话框 */
    private static void showDialog(View anchor) {
        try {
            final Context ctx = anchor.getContext();
            if (!(ctx instanceof Activity)) {
                Toast.makeText(ctx, "当前界面不支持", Toast.LENGTH_SHORT).show();
                return;
            }
            final Activity act = (Activity) ctx;

            NpDvHook.ensureLoaded();
            final boolean cur = NpDvHook.isEnabled();

            // 用代码构造 Switch，避免依赖布局资源
            final Switch sw = new Switch(ctx);
            sw.setChecked(cur);
            sw.setText(cur ? "杜比视界强制：开" : "杜比视界强制：关");
            sw.setTextSize(16f);
            int pad = (int) (ctx.getResources().getDisplayMetrics().density * 24);
            sw.setPadding(pad, pad, pad, pad);
            sw.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                    sw.setText(checked ? "杜比视界强制：开" : "杜比视界强制：关");
                }
            });

            new AlertDialog.Builder(ctx)
                    .setTitle("杜比视界 (Profile 5)")
                    .setView(sw)
                    .setMessage("播纯杜比视界片源时打开。\n"
                            + "片源发绿就是需要打开的信号。\n"
                            + "普通片源请关闭，否则可能异常。")
                    .setPositiveButton("应用", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface d, int which) {
                            applyAndReload(act, sw.isChecked());
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show();
        } catch (Throwable t) {
            Log.w(TAG, "showDialog 失败: " + t);
            NpDvHook.trace("showDialog 失败 " + t);
        }
    }

    /**
     * 应用开关并重载。
     *
     * <p>开关本身是运行时读的，立即生效；但<b>已创建的解码器不会变</b>，
     * 所以必须重开视频。这里走 DvReloader：记进度 → recreate → 恢复。
     */
    private static void applyAndReload(Activity act, boolean on) {
        boolean before = NpDvHook.isEnabled();
        NpDvHook.setEnabled(on);
        NpDvHook.persistFlag(on);
        NpDvHook.trace("应用开关=" + on);

        if (before == on) {
            Log.i(TAG, "开关未变化，不重载");
            Toast.makeText(act, on ? "已经是开启状态" : "已经是关闭状态",
                    Toast.LENGTH_SHORT).show();
            return;
        }

        // 取当前进度。取不到就按 0 处理（从头播），不因取进度失败而放弃重载
        double pos = DvPos.fetch(act);
        DvReloader.reload(act, pos);
    }
}
