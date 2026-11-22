package com.nplayerlab.dv;

import android.app.Activity;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * 反射取当前播放位置。
 *
 * <h3>为什么用反射</h3>
 * {@code PlayerServiceV2.getCurrentPosition()} 和
 * {@code MediaControllerV2.getMediaPlayerControl()} 都是 nPlayer 的类，
 * 我们的 Java 代码编译时不该依赖它们（签名一变就编译不过，
 * 而且要把 nPlayer 的类路径塞进 javac，麻烦且脆弱）。
 * 反射在运行时找，找不到就返回 0，不会崩。
 *
 * <h3>取不到会怎样</h3>
 * 返回 0，重载后从头播。功能仍然生效（DV 开关是主要目的），
 * 只是丢了进度。比因为取进度失败而完全不重载要好。
 */
public final class DvPos {

    private static final String TAG = "nplabdv";

    private DvPos() {
    }

    /**
     * 尝试从 Activity 里取当前播放位置（秒）。
     * 依次尝试多条路径，全部失败返回 0。
     */
    public static double fetch(Activity act) {
        if (act == null) return 0;

        // 路径 1：PlayerActivityV2 的 h 字段就是 PlayerServiceV2
        try {
            Field f = findField(act.getClass(), "h");
            if (f != null) {
                f.setAccessible(true);
                Object svc = f.get(act);
                if (svc != null) {
                    double p = callGetCurrentPosition(svc);
                    if (p >= 0) {
                        Log.i(TAG, "进度取自 PlayerServiceV2: " + p);
                        return p;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "路径1 失败: " + t);
        }

        // 路径 2：找 mVideoView 之类的字段，再找 player
        try {
            for (String fname : new String[]{"k", "mVideoView", "videoView"}) {
                Field f = findField(act.getClass(), fname);
                if (f == null) continue;
                f.setAccessible(true);
                Object vv = f.get(act);
                if (vv == null) continue;
                Object player = tryGetMediaPlayer(vv);
                if (player != null) {
                    double p = callGetCurrentPosition(player);
                    if (p >= 0) {
                        Log.i(TAG, "进度取自 " + fname + ": " + p);
                        return p;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "路径2 失败: " + t);
        }

        Log.i(TAG, "取不到进度，按 0 处理");
        return 0;
    }

    /**
     * 从当前 Activity 里找回 MediaPlayer。
     *
     * <p>路径：PlayerActivityV2 的 h 字段（PlayerServiceV2）
     * -> 其内部的 MediaPlayer。走不通就返回 null。
     */
    public static Object findPlayerInCurrentActivity() {
        try {
            java.lang.ref.WeakReference<Activity> ref = DvReloader.activityRef();
            Activity act = ref != null ? ref.get() : null;
            if (act == null) return null;
            Field f = findField(act.getClass(), "h");
            if (f == null) return null;
            f.setAccessible(true);
            Object svc = f.get(act);
            if (svc == null) return null;
            return tryGetMediaPlayer(svc);
        } catch (Throwable t) {
            Log.w(TAG, "findPlayerInCurrentActivity 失败: " + t);
            return null;
        }
    }

    /** 在类及其父类里找字段 */
    private static Field findField(Class<?> cls, String name) {
        Class<?> c = cls;
        while (c != null && c != Object.class) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    /** 从 VideoView 之类对象里挖出 MediaPlayer */
    private static Object tryGetMediaPlayer(Object holder) {
        for (String name : new String[]{"mMediaPlayer", "player", "mPlayer", "d"}) {
            try {
                Field f = findField(holder.getClass(), name);
                if (f == null) continue;
                f.setAccessible(true);
                Object v = f.get(holder);
                if (v != null && v.getClass().getName().contains("MediaPlayer")) {
                    return v;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /** 调 getCurrentPosition()D，失败返回 -1 */
    private static double callGetCurrentPosition(Object target) {
        try {
            Method m = target.getClass().getMethod("getCurrentPosition");
            Object r = m.invoke(target);
            if (r instanceof Double) return (Double) r;
            if (r instanceof Number) return ((Number) r).doubleValue();
        } catch (Throwable t) {
            Log.w(TAG, "getCurrentPosition 调用失败: " + t);
        }
        return -1;
    }
}
