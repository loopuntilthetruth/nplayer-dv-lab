package com.nplayerlab.dv;

import android.util.Log;

import java.lang.reflect.Method;

/**
 * 重载后恢复播放进度。
 *
 * <h3>注入位置</h3>
 * {@code PlayerActivityV2.r(MediaPlayer, int, int)}。
 * 这是视频尺寸变化回调（onVideoSizeChanged），原方法是空的。
 * 它只在播放器真正就绪、拿到视频帧尺寸后才触发，
 * 所以在这里 seek 是安全的——比在 onCreate 里 seek 可靠得多
 * （那时 MediaPlayer 还没 prepare，seek 会被忽略）。
 *
 * <h3>为什么用反射调 seekTo</h3>
 * 同在 DvPos 里的理由：不把 nPlayer 的类编进依赖。
 * MediaPlayer.seekTo 的签名在不同版本可能变，反射调用失败只记日志。
 */
public final class DvRestore {

    private static final String TAG = "nplabdv";

    /** 防止同一次重载里重复 seek（尺寸回调可能多次触发） */
    private static boolean sDone = false;

    /**
     * 当前播放器实例，由 smali 在 r(MediaPlayer,II) 里用 sput-object 直接写入。
     *
     * <h3>为什么用这种方式传 player</h3>
     * 1.225 试过让 smali 把 player 当参数传（{p1,p2,p3} → onVideoReady(...)），
     * 结果 NoSuchMethodError：参数描述符被写成
     * Lcom/newin/nplayer/media/MediaPlayer;，而我们的 Java 类不能依赖它，
     * 写 Object 又对不上。
     * 改成 sput-object 写静态字段就没这问题：字段类型是 Object，
     * 运行时 MediaPlayer 天然是 Object 子类，赋值合法，也不涉及方法描述符。
     */
    public static Object sPlayer;

    /** 视频宽高，便于日志确认回调确实来过 */
    public static int sW, sH;

    private DvRestore() {
    }

    /**
     * smali 调用入口。
     *
     * <p>⚠ 参数类型必须是 android.media.MediaPlayer，不能写成 Object。
     * smali 的 invoke-static 会把方法描述符写成
     * (Lcom/newin/nplayer/media/MediaPlayer;II)V，而 nPlayer 的 MediaPlayer
     * 继承自 android.media.MediaPlayer，两者描述符不同 ->
     * NoSuchMethodError。1.225 就是这么崩的。
     */
    public static void onVideoReady(int w, int h) {
        try {
            if (!DvReloader.hasPendingSeek()) return;
            if (sDone) return;

            double pos = DvReloader.takePendingSeek();
            if (Double.isNaN(pos) || pos <= 0) {
                sDone = false;
                return;
            }
            sDone = true;
            boolean ok = trySeekEverywhere(pos);
            Log.i(TAG, "恢复进度 " + pos + "s -> " + (ok ? "成功" : "失败"));
            NpDvHook.trace("DvRestore: 恢复进度 " + pos + " ok=" + ok);

            if (!ok) {
                // 视频尺寸回调可能早于播放器完成 prepare，此时 seek 会被忽略。
                // 延迟 800ms 再试一次（只重试一轮，避免死循环）。
                final double retryPos = pos;
                new android.os.Handler(android.os.Looper.getMainLooper())
                        .postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    NpDvHook.trace("DvRestore: 延迟重试 seek");
                                    boolean ok2 = trySeekEverywhere(retryPos);
                                    NpDvHook.trace("DvRestore: 延迟重试结果=" + ok2);
                                } catch (Throwable t) {
                                    NpDvHook.trace("DvRestore: 延迟重试异常 " + t);
                                }
                            }
                        }, 800);
            }

            if (!ok) {
                // 视频尺寸回调可能早于播放器完成 prepare，此时 seek 会被忽略。
                // 延迟 800ms 再试一次（只重试一轮，避免死循环）。
                final double retryPos = pos;
                new android.os.Handler(android.os.Looper.getMainLooper())
                        .postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    NpDvHook.trace("DvRestore: 延迟重试 seek");
                                    boolean ok2 = trySeekEverywhere(retryPos);
                                    NpDvHook.trace("DvRestore: 延迟重试结果=" + ok2);
                                } catch (Throwable t) {
                                    NpDvHook.trace("DvRestore: 延迟重试异常 " + t);
                                }
                            }
                        }, 800);
            }
            // 下次重载要能再触发
            sDone = false;
        } catch (Throwable t) {
            Log.w(TAG, "onVideoReady 失败: " + t);
            NpDvHook.trace("DvRestore 失败 " + t);
        }
    }

    /**
     * 在新界面里找回 MediaPlayer 并 seek。
     *
     * <p>为什么不直接用 smali 传进来的 player：见 DvReloader 里的说明。
     * 这里按「新界面 -> PlayerServiceV2 -> 当前 MediaPlayer」的路径反射找。
     */
    private static boolean trySeekEverywhere(double pos) {
        // 首选 smali 直接写进来的实例（当前 Activity 真实在用的那个）
        Object player = sPlayer;
        NpDvHook.trace("DvRestore: sPlayer=" + player);
        if (player == null) {
            player = DvPos.findPlayerInCurrentActivity();
            NpDvHook.trace("DvRestore: 反射找player=" + player);
        }
        if (player == null) {
            player = DvReloader.getPlayer();
            NpDvHook.trace("DvRestore: 回退记录的player=" + player);
        }
        if (player == null) {
            Log.w(TAG, "找不到 MediaPlayer，跳过 seek");
            NpDvHook.trace("DvRestore: 找不到 player，放弃");
            return false;
        }

        // 打印 player 的真实类型，便于判断反射该找哪个方法
        NpDvHook.trace("DvRestore: player类型=" + player.getClass().getName());

        boolean ok = callSeekTo(player, pos);
        NpDvHook.trace("DvRestore: seekTo(" + pos + ") =" + ok);

        // ★ 不管 seek 成功与否都尝试开播——用户要的是「别再手点播放」
        if (DvReloader.shouldAutoPlay()) {
            boolean started = callStart(player);
            Log.i(TAG, "自动续播 -> " + started);
            NpDvHook.trace("DvRestore: 自动续播=" + started);
        }
        return ok;
    }

    /** 尝试调 start() 继续播放 */
    private static boolean callStart(Object player) {
        try {
            java.lang.reflect.Method m = player.getClass().getMethod("start");
            m.invoke(player);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "start 失败: " + t);
            return false;
        }
    }

    /** 调 seekTo(double)，兼容 seekTo(D)V 与 seekTo(long) 两种签名 */
    private static boolean callSeekTo(Object player, double pos) {
        try {
            Method m = player.getClass().getMethod("seekTo", double.class);
            m.invoke(player, pos);
            NpDvHook.trace("DvRestore: seekTo(double) 成功");
            return true;
        } catch (Throwable t) {
            NpDvHook.trace("DvRestore: seekTo(double) 失败 " + t);
        }
        try {
            Method m = player.getClass().getMethod("seekTo", long.class);
            m.invoke(player, (long) pos);
            NpDvHook.trace("DvRestore: seekTo(long) 成功");
            return true;
        } catch (Throwable t) {
            NpDvHook.trace("DvRestore: seekTo(long) 失败 " + t);
        }
        try {
            // 兜底：seekTo 可能声明在接口上，用接口方法找
            for (Method m : player.getClass().getMethods()) {
                if ("seekTo".equals(m.getName()) && m.getParameterTypes().length == 1) {
                    Class<?> pt = m.getParameterTypes()[0];
                    if (pt == double.class) {
                        m.invoke(player, pos);
                        return true;
                    }
                    if (pt == long.class || pt == int.class) {
                        m.invoke(player, (long) pos);
                        return true;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "seekTo 兜底失败: " + t);
        }
        return false;
    }
}
