package com.nplayerlab.dv;

import android.util.Log;

import java.io.File;

/**
 * Dolby Vision MIME 改写开关。
 *
 * <p>为什么是文件开关而不是界面开关：nPlayer 的界面在 PlayerActivity 里，
 * 改 UI 要动布局和大量 smali，成本远高于收益。P5 片源是少数，
 * 用户自己知道哪个片发绿，用文件开关足够。
 *
 * <p>用法（免 root，adb 即可）：
 * <pre>
 *   adb shell touch /sdcard/Download/nplab-dv-on    # 开
 *   adb shell rm /sdcard/Download/nplab-dv-on       # 关
 * </pre>
 * 开关状态在每次播放开始时读取一次，改完重进播放器生效。
 *
 * <p>实现：开关决定 native hook 是否把
 * {@code createDecoderByType("video/hevc")} 改写成
 * {@code "video/dolby-vision"}。
 */
public final class NpDvHook {

    private static final String TAG = "nplabdv";

    /** 标志文件：存在即为开 */
    private static final String FLAG = "/sdcard/Download/nplab-dv-on";

    private static boolean sLoaded = false;
    private static boolean sLoadTried = false;

    private NpDvHook() {
    }

    /** 载入 native hook（幂等）。失败只记日志，不影响播放。 */
    public static synchronized void ensureLoaded() {
        if (sLoaded || sLoadTried) return;
        sLoadTried = true;
        try {
            System.loadLibrary("nplabdv");
            sLoaded = true;
            Log.i(TAG, "libnplabdv 已加载");
            trace("ensureLoaded: so 加载成功");
        } catch (Throwable t) {
            Log.w(TAG, "libnplabdv 加载失败（DV 功能不可用）: " + t);
            trace("ensureLoaded: so 加载失败 " + t);
        }
    }

    /**
     * 写一行诊断到 Download/nplab-dv.log。
     *
     * <p>为什么还要写文件：logcat 环形缓冲区在多任务下极易被冲掉，
     * 排查「注入到底有没有执行」时几次都抓不到日志，白等。
     * 文件落盘后 adb pull 或直接用文件管理器就能看。
     */
    private static void trace(String msg) {
        try {
            File f = new File("/sdcard/Download/nplab-dv.log");
            java.io.FileWriter w = new java.io.FileWriter(f, true);
            java.text.SimpleDateFormat fmt =
                    new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US);
            w.write(fmt.format(new java.util.Date()) + " " + msg + "\n");
            w.close();
        } catch (Throwable ignored) {
        }
    }

    /** 按标志文件同步开关状态。每次开始播放调一次。 */
    public static void syncFromFlag() {
        trace("syncFromFlag 进入");
        ensureLoaded();
        if (!sLoaded) {
            trace("syncFromFlag: so 未加载，退出");
            return;
        }
        boolean on = false;
        try {
            on = new File(FLAG).exists();
        } catch (Throwable ignored) {
        }
        try {
            setEnabled(on);
            Log.i(TAG, "DV MIME 改写: " + (on ? "开" : "关")
                    + (on ? "（hook " + (isHooked() ? "已装" : "未装") + "）" : ""));
            trace("syncFromFlag: 开关=" + on + " hooked=" + isHooked());
        } catch (Throwable t) {
            Log.w(TAG, "设置开关失败: " + t);
        }
    }

    // native
    public static native void setEnabled(boolean on);

    public static native boolean isEnabled();

    public static native boolean isHooked();

    /** 把开关状态写回标志文件，保证下次启动同步。 */
    public static void persistFlag(boolean on) {
        try {
            File f = new File(FLAG);
            if (on) {
                if (!f.exists()) f.createNewFile();
            } else {
                if (f.exists()) f.delete();
            }
        } catch (Throwable t) {
            Log.w(TAG, "写标志文件失败: " + t);
        }
    }
}
