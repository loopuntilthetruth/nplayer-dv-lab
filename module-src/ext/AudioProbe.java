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
            StringBuilder sb = new StringBuilder(512);
            sb.append("\n===== audio probe =====");

            if (mp == null) {
                sb.append("\n  mp == null");
                emit(sb);
                return;
            }

            Class<?> c = mp.getClass();

            sb.append("\n  class=").append(c.getName());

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

            // 所有音轨：名字 + enabled
            try {
                Object list = call(c, mp, "getTrackInfo");
                if (list instanceof ArrayList) {
                    ArrayList<?> arr = (ArrayList<?>) list;
                    sb.append("\n  trackCount=").append(arr.size());
                    int n = 0;
                    for (Object ti : arr) {
                        if (ti == null) continue;
                        StringBuilder one = new StringBuilder();
                        one.append("\n    [").append(n).append("] ");
                        Class<?> tc = ti.getClass();
                        try {
                            Object nm = call(tc, ti, "getName");
                            one.append("name=").append(nm);
                        } catch (Throwable ignored) { }
                        try {
                            Object en = call(tc, ti, "isEnabled");
                            one.append(" enabled=").append(en);
                        } catch (Throwable ignored) { }
                        try {
                            Object tt = call(tc, ti, "getTrackType");
                            one.append(" trackType=").append(tt);
                        } catch (Throwable ignored) { }
                        try {
                            Object mf = call(tc, ti, "getMediaFormat");
                            if (mf != null) {
                                // MediaFormat.toString() 会带 mime / sample-rate / channel-count
                                one.append("\n         fmt=").append(mf);
                            }
                        } catch (Throwable ignored) { }
                        // 标出选中的那条
                        if (sel != null && ((Integer) sel) == n) {
                            one.append("   <== SELECTED");
                        }
                        sb.append(one);
                        n++;
                    }
                } else {
                    sb.append("\n  getTrackInfo -> ").append(list);
                }
            } catch (Throwable t) {
                sb.append("\n  getTrackInfo: ").append(t);
            }

            emit(sb);
        } catch (Throwable t) {
            Log.e(TAG, "onAudio 失败", t);
        }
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
