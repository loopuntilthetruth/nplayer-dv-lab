package ext;

import android.util.Log;

import java.lang.reflect.Method;
import java.util.ArrayList;

/**
 * EAC3 探针（1.201）
 *
 * 挂载点：PlayerServiceV2$c.onAudioStreamChanged(MediaPlayer, int) 入口
 *         （每次音频流变化都会调，包括首次打开）
 *
 * 目的：nPlayer 的 native 层**不写 logcat**（`__android_log_print` 出现 0 次），
 *       所以从 native 侧看不到任何解码信息。但这个 Java 回调把一切都暴露了：
 *         - getTrackInfo() 每个音轨的名字与 enabled 状态
 *         - getSelectedAudioStreamIndex()
 *         - isSPDIFOutput()
 *         - getDecoderType()（1=内置, 2/3=UPnP）
 *
 *       这三个值正好是 PlayerServiceV2.K0() 判定要不要弹
 *       「此编码解码器不受支持」的输入。打出来就能反推 nPlayer 的认知。
 *
 * 输出：logcat -s nplab:V
 *       同时追加写 Download/nplab-eac3.txt（方便直接取）
 *
 * 安全性：全程 try/catch Throwable，反射调用，失败只记日志不影响播放。
 */
public final class AudioProbe {

    private static final String TAG = "nplab";
    private static final String FILE = "nplab-eac3.txt";
    private static final long MAX_BYTES = 256 * 1024;

    private static volatile boolean sFileBroken = false;

    private AudioProbe() {
    }

    /** smali 注入点（PlayerServiceV2.l0）。参数是 nPlayer 的 MediaPlayer。 */
    public static void onAudio(Object mp) {
        try {
            // ★ 1.208 实验：先把音频输出强制成立体声 downmix，再看 eac3 是否变 enabled。
            //
            // 依据：实测该片 eac3 是 6 声道（channel=6），enabled=false，
            // 且 logcat 里从头到尾没有任何音频解码器被创建 —— 说明不是解码失败，
            // 而是根本没进入解码。一个常见原因是多声道在非 SPDIF 输出下被主动跳过。
            // setAudioOutputStereoDownmix 是现成的静态 native 接口，改一次即可。
            ensureStereoDownmix();

            StringBuilder sb = new StringBuilder(2048);
            sb.append("\n===== audio probe =====");

            if (mp == null) {
                sb.append("\n  mp == null");
                emit(sb);
                return;
            }

            Class<?> c = mp.getClass();

            sb.append("\n  class=").append(c.getName());
            sb.append("\n  downmix=").append(sDownmixResult);

            // decoderType：1=内置解码器；2/3=UPnP 投屏
            try {
                Object v = call(c, mp, "getDecoderType");
                sb.append("\n  decoderType=").append(v)
                  .append(v != null && ((Integer) v) == 1 ? " (built-in)" : " (NOT built-in!)");
            } catch (Throwable t) {
                sb.append("\n  decoderType: ").append(t);
            }

            // selectedAudioStreamIndex
            Object sel = null;
            try {
                sel = call(c, mp, "getSelectedAudioStreamIndex");
                sb.append("\n  selectedAudioStreamIndex=").append(sel);
            } catch (Throwable t) {
                sb.append("\n  selectedAudioStreamIndex: ").append(t);
            }

            // SPDIF（直通）
            try {
                Object v = call(c, mp, "isSPDIFOutput");
                sb.append("\n  isSPDIFOutput=").append(v);
            } catch (Throwable t) {
                sb.append("\n  isSPDIFOutput: ").append(t);
            }

            // ★ 1.209：从 mMediaPlayer 字段取出真正的 native 实现对象再反射。
            //
            //   1.207/1.208 一直输出 "找不到 getTrackCountNative"：
            //   因为 getTrackCountNative / getTrackNative 是 **NewinMediaPlayer** 的
            //   native 方法，而 mp 是 MediaPlayer（包装类），它没有继承 NewinMediaPlayer，
            //   只是持有一个 private IMediaPlayer mMediaPlayer 字段。
            //   必须先把真实对象从字段里挖出来。
            sb.append("\n  --- getTrackNative 原始 JSON ---");
            try {
                Object impl = fieldOf(mp.getClass(), mp, "mMediaPlayer");
                sb.append("\n  impl=").append(impl == null ? "null" : impl.getClass().getName());
                if (impl != null) {
                    Class<?> ic = impl.getClass();
                    Method cntM = findMethodDeep(ic, "getTrackCountNative");
                    if (cntM == null) {
                        sb.append("\n  !! impl 上也没有 getTrackCountNative");
                    } else {
                        int n = (Integer) cntM.invoke(impl);
                        sb.append("\n  trackCountNative=").append(n);
                        Method gtM = findMethodDeep(ic, "getTrackNative", int.class);
                        if (gtM == null) {
                            sb.append("\n  !! impl 上也没有 getTrackNative");
                        } else {
                            int lim = Math.min(n, 3);
                            for (int i = 0; i < lim; i++) {
                                try {
                                    String js = (String) gtM.invoke(impl, i);
                                    sb.append("\n  [").append(i).append("] ").append(js);
                                } catch (Throwable t) {
                                    sb.append("\n  [").append(i).append("] ERR ").append(t);
                                }
                            }
                            if (n > lim) sb.append("\n  ... 共 ").append(n).append(" 条");
                        }
                    }
                }
            } catch (Throwable t) {
                sb.append("\n  raw JSON 获取失败: ").append(t);
            }

            // 通过 TrackInfo 组装后的视图（对照用）
            sb.append("\n  --- getTrackInfo() 组装后 ---");
            try {
                Object list = call(c, mp, "getTrackInfo");
                if (list instanceof ArrayList) {
                    ArrayList<?> arr = (ArrayList<?>) list;
                    sb.append("\n  trackCount=").append(arr.size());
                    int n = 0;
                    for (Object ti : arr) {
                        if (ti == null) continue;
                        Class<?> tc = ti.getClass();
                        // 只关心 视频/音频 两类，字幕太多不刷
                        Object tt = null;
                        try { tt = call(tc, ti, "getTrackType"); } catch (Throwable ignored) { }
                        int ttI = (tt instanceof Integer) ? (Integer) tt : -1;
                        if (ttI == 0 && n > 4) { n++; continue; }
                        StringBuilder one = new StringBuilder();
                        one.append("\n    [").append(n).append("] ");
                        try { one.append("name=").append(call(tc, ti, "getName")); }
                        catch (Throwable ignored) { }
                        try { one.append(" enabled=").append(call(tc, ti, "isEnabled")); }
                        catch (Throwable ignored) { }
                        one.append(" trackType=").append(ttI);
                        try {
                            Object mf = call(tc, ti, "getMediaFormat");
                            if (mf != null) one.append("\n         fmt=").append(mf);
                        } catch (Throwable ignored) { }
                        if (sel != null && ((Integer) sel) == n) one.append("   <== SELECTED");
                        sb.append(one);
                        n++;
                    }
                }
            } catch (Throwable t) {
                sb.append("\n  getTrackInfo: ").append(t);
            }

            emit(sb);
        } catch (Throwable t) {
            Log.e(TAG, "onAudio 失败", t);
        }
    }

    /**
     * 1.207：MediaPlayer.selectTrack(int) 插桩。
     *
     * 想确认：自动选轨/手动切轨时 selectTrack 发出没有，选完 enabled 有没有变。
     * 只读不拦截。
     */
    public static void onSelectTrack(Object mp, int idx) {
        try {
            StringBuilder sb = new StringBuilder(256);
            sb.append("\n[selectTrack] idx=").append(idx);
            if (mp == null) {
                sb.append(" mp=null");
                emit(sb);
                return;
            }
            try {
                Object sel = call(mp.getClass(), mp, "getSelectedAudioStreamIndex");
                sb.append(" -> selectedAudioStreamIndex=").append(sel);
            } catch (Throwable ignored) { }
            try {
                Object list = call(mp.getClass(), mp, "getTrackInfo");
                if (list instanceof ArrayList) {
                    ArrayList<?> arr = (ArrayList<?>) list;
                    if (idx >= 0 && idx < arr.size() && arr.get(idx) != null) {
                        Object ti = arr.get(idx);
                        Class<?> tc = ti.getClass();
                        try { sb.append(" name=").append(call(tc, ti, "getName")); }
                        catch (Throwable ignored) { }
                        try { sb.append(" enabled=").append(call(tc, ti, "isEnabled")); }
                        catch (Throwable ignored) { }
                    }
                }
            } catch (Throwable ignored) { }
            emit(sb);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 1.208 实验：把音频输出设为立体声 downmix（只设一次）。
     *
     * 目的：验证「多声道在非直通输出下被跳过」这个假设。
     * 若设完 eac3 变 enabled=true，说明就是它；若没变，说明是解码器问题。
     * 两类结论的后续动作完全不同，所以这一步很值。
     */
    private static volatile boolean sDownmixTried = false;

    private static volatile String sDownmixResult = "(未尝试)";

    private static void ensureStereoDownmix() {
        if (sDownmixTried) return;
        sDownmixTried = true;
        try {
            Class<?> c = Class.forName("com.newin.nplayer.media.MediaPlayer");
            Method m = c.getMethod("setAudioOutputStereoDownmix", boolean.class);
            m.invoke(null, Boolean.TRUE);
            sDownmixResult = "OK";
            Log.i(TAG, "setAudioOutputStereoDownmix(true) 已调用");
        } catch (Throwable t) {
            sDownmixResult = "失败: " + t;
            Log.w(TAG, "setAudioOutputStereoDownmix 失败: " + t);
        }
    }

    /** 读私有字段（沿继承链）。 */
    private static Object fieldOf(Class<?> c, Object obj, String name) throws Exception {
        Class<?> k = c;
        while (k != null) {
            try {
                java.lang.reflect.Field f = k.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException e) {
                k = k.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name + " on " + c.getName());
    }

    /** 沿继承链找方法（含 private），找不到返回 null。 */
    private static Method findMethodDeep(Class<?> c, String name, Class<?>... params) {
        Class<?> k = c;
        while (k != null) {
            try {
                Method m = k.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException e) {
                k = k.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    /** 无参方法调用，兼容父类声明（nPlayer 的实现类可能不覆写）。 */
    private static Object call(Class<?> c, Object obj, String name) throws Exception {
        Method m = null;
        Class<?> k = c;
        while (k != null && m == null) {
            try {
                m = k.getDeclaredMethod(name);
            } catch (NoSuchMethodException e) {
                k = k.getSuperclass();
            }
        }
        if (m == null) throw new NoSuchMethodException(name + " on " + c.getName());
        m.setAccessible(true);
        return m.invoke(obj);
    }

    private static void emit(StringBuilder sb) {
        String s = sb.toString();
        Log.i(TAG, s);
        if (sFileBroken) return;
        try {
            // ★ 必须用 MediaStore。Android 10+ 的 scoped storage 下，
            //   直接 FileWriter("/sdcard/Download/...") 会静默失败
            //   （1.204 之前就是这么写的，用户说"手机里没有 eac3.txt"）。
            //   RotExt 用的是 MediaStore，所以它的 nplab-smb.txt 一直能拿到。
            android.content.Context ctx = appContext();
            if (ctx == null) {
                Log.w(TAG, "拿不到 Context，只走 logcat");
                return;
            }
            byte[] data = s.getBytes("UTF-8");
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                android.content.ContentValues cv = new android.content.ContentValues();
                cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, FILE);
                cv.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                cv.put("relative_path", "Download/");
                android.net.Uri uri = ctx.getContentResolver().insert(
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) {
                    sFileBroken = true;
                    Log.w(TAG, "MediaStore insert 返回 null");
                    return;
                }
                java.io.OutputStream os = ctx.getContentResolver().openOutputStream(uri);
                if (os == null) {
                    sFileBroken = true;
                    Log.w(TAG, "openOutputStream 返回 null");
                    return;
                }
                os.write(data);
                os.close();
            } else {
                java.io.File f = new java.io.File(
                        android.os.Environment.getExternalStoragePublicDirectory(
                                android.os.Environment.DIRECTORY_DOWNLOADS), FILE);
                java.io.FileOutputStream fos = new java.io.FileOutputStream(f);
                fos.write(data);
                fos.close();
            }
        } catch (Throwable t) {
            sFileBroken = true;
            Log.w(TAG, "写文件失败（后续只走 logcat）: " + t);
        }
    }

    /**
     * 拿 Application Context。
     * AudioProbe 由 smali 注入到 PlayerServiceV2.l0，拿不到 this；
     * 用 ActivityThread.currentApplication() 反射取，这是最稳的方式。
     */
    private static android.content.Context sApp;

    private static android.content.Context appContext() {
        if (sApp != null) return sApp;
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            java.lang.reflect.Method m = at.getMethod("currentApplication");
            Object o = m.invoke(null);
            if (o instanceof android.content.Context) {
                sApp = (android.content.Context) o;
            }
        } catch (Throwable ignored) {
        }
        if (sApp == null) {
            try {
                Class<?> at = Class.forName("android.app.AppGlobals");
                java.lang.reflect.Method m = at.getMethod("getInitialApplication");
                Object o = m.invoke(null);
                if (o instanceof android.content.Context) {
                    sApp = (android.content.Context) o;
                }
            } catch (Throwable ignored) {
            }
        }
        return sApp;
    }
}
