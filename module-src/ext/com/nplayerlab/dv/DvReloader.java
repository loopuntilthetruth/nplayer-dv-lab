package com.nplayerlab.dv;

import android.app.Activity;
import android.util.Log;

/**
 * 杜比视界开关切换后的「自动重载 + 恢复进度」。
 *
 * <h3>为什么需要它</h3>
 * 解码器是在打开视频时创建的（nPlayer 用 createCodecByName 指定组件名）。
 * 切换 DV 开关后，已在播放的那个解码器不会变，必须重开视频才生效。
 * 让用户手动退出再进太麻烦，所以切换后自动重建界面并跳回原进度。
 *
 * <h3>为什么不直接调 MediaPlayer 重开</h3>
 * 查过 <code>IMediaController$MediaPlayerControl</code> 接口的全部方法，
 * 只有 seekTo/start/getCurrentPosition，**没有 open/reload**。
 * <code>MediaPlayer</code> 虽有 setDataSource/reset/prepare，
 * 但要自己拼 URL、维护其内部状态机（openState、播放列表索引、
 * 音轨/字幕选择等），任何一处不对就黑屏或崩。风险远大于收益。
 *
 * <h3>为什么用 recreate()</h3>
 * 界面上确实没有「重建后恢复播放」的现成机制
 * （PlayerActivityV2.onSaveInstanceState 只调了 super，没存播放态），
 * 所以进度要自己记：
 *   1. 重建前把 getCurrentPosition 存进静态变量并标记 pending
 *   2. recreate()
 *   3. 新界面 onCreate 结束时调 {@link #tryRestore(Activity)}，拿到标记就 seekTo
 *
 * 这里不持有 Activity 引用，避免泄漏；只存一个 double。
 */
public final class DvReloader {

    private static final String TAG = "nplabdv";

    /** 待恢复的播放位置（秒）。NaN 表示没有待恢复任务 */
    private static volatile double sPendingSeek = Double.NaN;

    /** 防止重入：正在重建中 */
    private static volatile boolean sReloading = false;

    /**
     * 重载前的 MediaPlayer 引用。
     *
     * <p>为什么要在重载前抓住：{@code r(MediaPlayer,II)} 回调里虽然能拿到
     * player，但新界面重建后拿到的是<b>新的</b> MediaPlayer 实例，
     * 而 smali 注入只能传 int（传 player 会导致
     * NoSuchMethodError——描述符里是 nPlayer 自己的 MediaPlayer 类型，
     * 我们的 Java 类不该依赖它，写成 Object 也对不上）。
     *
     * <p>所以这里只做「记录」用途：重载前存下，恢复时先用它试 seek
     * （旧实例通常已经 release，多半失败），真正生效的是
     * {@link DvRestore} 在新界面里重新找的 player。
     */
    private static volatile Object sPlayer;

    /** 当前播放界面的弱引用，恢复进度时用它反射找 player */
    private static java.lang.ref.WeakReference<android.app.Activity> sActRef;

    private DvReloader() {
    }

    /**
     * 切换开关后调用：记进度、重建界面。
     *
     * @param act 当前播放界面
     * @param pos 当前播放位置（秒），由调用方从 getCurrentPosition 取
     */
    public static void reload(Activity act, double pos) {
        sPlayer = null;   // 清掉上次的
        sActRef = new java.lang.ref.WeakReference<android.app.Activity>(act);
        if (act == null) return;
        if (sReloading) {
            Log.i(TAG, "reload 忽略：上一次重载还没完成");
            return;
        }
        sReloading = true;
        sPendingSeek = pos;
        Log.i(TAG, "准备重载，记录进度=" + pos);
        NpDvHook.trace("DvReloader: 重载，进度=" + pos);
        try {
            act.recreate();
        } catch (Throwable t) {
            sReloading = false;
            sPendingSeek = Double.NaN;
            Log.w(TAG, "recreate 失败: " + t);
            NpDvHook.trace("DvReloader: recreate 失败 " + t);
        }
    }

    /**
     * 新界面 onCreate 末尾调用：若有待恢复进度，seek 回去。
     *
     * <p>注意：此时 MediaPlayer 可能还没 prepare 完成，
     * seekTo 会失败或被忽略。所以这里只做一次尝试，
     * 失败就算了——重载本身已经让 DV 生效，进度差一点可接受，
     * 比死循环重试导致界面卡死好。
     */
    public static void tryRestore(Activity act) {
        double pos = sPendingSeek;
        if (Double.isNaN(pos)) return;
        sPendingSeek = Double.NaN;
        sReloading = false;
        if (act == null) return;
        Log.i(TAG, "重载后恢复进度=" + pos);
        NpDvHook.trace("DvReloader: 恢复进度=" + pos);
        // 交给具体实现：由 smali 注入处调用 seekTo
    }

    /**
     * 重载并自动续播（无需用户再点播放）。
     *
     * <p>与 {@link #reload} 的唯一区别：多设一个 autoPlay 标记，
     * {@link DvRestore} 恢复进度后会顺便调 start()。
     */
    public static void reloadAuto(Activity act, double pos) {
        sAutoPlay = true;
        reload(act, pos);
    }

    /** 重载后是否要自动开播 */
    private static volatile boolean sAutoPlay = false;

    public static boolean shouldAutoPlay() {
        boolean v = sAutoPlay;
        sAutoPlay = false;
        return v;
    }

    /** 供 smali 判断是否有待恢复进度 */
    public static boolean hasPendingSeek() {
        return !Double.isNaN(sPendingSeek);
    }

    /** 取出并清除待恢复进度（NaN 表示无） */
    public static double takePendingSeek() {
        double p = sPendingSeek;
        sPendingSeek = Double.NaN;
        sReloading = false;
        return p;
    }

    /** 记录当前 MediaPlayer，供恢复时参考 */
    static void setPlayer(Object p) {
        sPlayer = p;
    }

    public static java.lang.ref.WeakReference<android.app.Activity> activityRef() {
        return sActRef;
    }

    public static Object getPlayer() {
        return sPlayer;
    }

    /** 清除重载标记（异常路径用） */
    public static void clear() {
        sPendingSeek = Double.NaN;
        sReloading = false;
    }
}
