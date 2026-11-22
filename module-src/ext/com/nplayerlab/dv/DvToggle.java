package com.nplayerlab.dv;

import android.view.KeyEvent;
import android.widget.Toast;
import android.util.Log;
import android.app.Activity;

import java.io.File;

/**
 * DV 开关的界面入口：播放界面里长按音量上键 1.5 秒切换。
 *
 * <p>为什么不改 UI：加按钮要动布局、菜单资源、事件分发，工程量远大于收益。
 * 长按音量上键不占用任何现有功能（短按仍是调音量），且一生只用一个手势。
 *
 * <p>切换后**立即**生效，不需要重进播放器：native hook 的开关是运行时读的。
 * 但已经建好的解码器不受影响，所以切换后会提示「重新打开这个视频」。
 */
public final class DvToggle {

    private static final String TAG = "nplabdv";

    /** 长按阈值（毫秒）。低于此值视为正常音量键 */
    private static final long HOLD_MS = 1500;

    /** 只用 KEYCODE_VOLUME_UP */
    private static final int KEY = KeyEvent.KEYCODE_VOLUME_UP;

    private DvToggle() {
    }

    /**
     * 在 onKeyUp 里调用。
     *
     * @return true 表示已消费这个事件（不再走原有音量逻辑）
     */
    public static boolean onKeyUp(Activity act, int keyCode, KeyEvent ev) {
        if (keyCode != KEY || ev == null) return false;
        long held = ev.getEventTime() - ev.getDownTime();
        if (held < HOLD_MS) return false;

        // 长按也能触发加载：PlayerServiceV2 不一定会被创建（主界面启动时不创建），
        // 这里兜底，保证 hook 在任何播放路径下都能装上。
        NpDvHook.ensureLoaded();

        boolean now = !NpDvHook.isEnabled();
        NpDvHook.setEnabled(now);
        NpDvHook.persistFlag(now);

        String msg = now
                ? "杜比视界强制: 开\n请重新打开视频"
                : "杜比视界强制: 关\n请重新打开视频";
        Log.i(TAG, "长按音量上切换 -> " + (now ? "开" : "关"));
        try {
            Toast.makeText(act, msg, Toast.LENGTH_LONG).show();
        } catch (Throwable ignored) {
        }
        return true;
    }
}
