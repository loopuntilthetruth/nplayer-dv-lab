package ext;

import android.content.Context;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 修复「带旋转元数据的竖拍视频画面比例不对」。
 *
 * 背景（1.89 排查结论）：
 * nPlayer 的 native 播放管线不读容器旋转矩阵（1.7.7.7 / 1.8.0.7 两个底座的
 * libnplayer.media.*.so 都没有导入 av_display_rotation_get / side-data 系列函数，
 * GL 渲染器也没有旋转能力），竖拍视频（横着存储 + display matrix 转正，
 * 典型如 iPhone 录制、微信传输的视频）被按存储宽高显示 → 横向压扁/拉伸。
 * 其他播放器都会读旋转矩阵，所以只有 nPlayer 不对。
 *
 * 修法（纯 Java 层，不动 native）：
 *   1. VideoViewV2.b0（onVideoSizeChanged）入口调 adjW/adjH：
 *      读旋转角（按 URL 缓存），90/270 时把上报的 w/h 对调；
 *   2. VideoViewV2.setScalingMode(I) 入口调 swapDims()：同上对调 s0 的宽高；
 *   3. VideoViewV2.g0（最终落矩形）入口调 rectW/rectH：
 *      把算好的矩形再对调一次（容器横向摆、中心不变），并对
 *      SurfaceView/TextureView setRotation(90/270)。180° 只旋转、不对调。
 *
 * ⚠ smali 接口约定（1.90 教训）：**不要用 long 打包返回两个 int**。
 * smali 侧 move-result-wide 之后用 32 位 move 读宽寄存器对的**高半位**，
 * ART 校验器拒绝（VerifyError）→ 一进播放器就闪退。
 * 接口全部是独立的 int 返回（幂等、开销只是 HashMap 查询）。
 *
 * 旋转角的来源（1.91 起，按 URL 协议分路）：
 *   - 本地文件 / content://：MediaMetadataRetriever，同步（快）；
 *   - http(s)：MediaMetadataRetriever，后台线程，完成后重触发布局；
 *   - SMB/FTP/SFTP/WebDAV/UPnP：retriever 打不开私有协议，改用 app 自带的
 *     net.URLConnection（native 网络栈，支持带 offset 打开）读容器盒子：
 *     跳过 ftyp/mdat 等巨盒，只把 moov 拉下来（≤16MB），解析
 *     moov→trak→tkhd 的 36 字节 display matrix，rotation = atan2(b, a)
 *     （ISO BMFF tkhd 矩阵 (a,b,u,c,d,v,tx,ty,w)，16.16 定点，比值与
 *     MediaMetadataRetriever 的"顺时针度数"约定一致——已用实机样本
 *     VID20260808164251.mp4（ffprobe -90 / MediaStore orientation=90）核对）。
 *     解析失败不缓存，等下次视频尺寸事件重试。
 */
public final class RotExt {

    private static final Map<String, Integer> sRotCache = new HashMap<String, Integer>();
    private static final Map<View, State> sStates = new WeakHashMap<View, State>();
    private static final Handler sMain = new Handler(Looper.getMainLooper());
    /** 1.99：g0 落屏历史环形缓冲（cap 40），step 诊断导出。 */
    private static final java.util.ArrayDeque<String> sRectLog = new java.util.ArrayDeque<String>();

    private static final class State {
        String url;
        int rotation;      // 0 / 90 / 180 / 270（解析中为 0，完成后重触发布局）
        boolean resolving;
        boolean loggedSize; // 每个 URL 只打一次 size 日志
        String lastSizeSig; // 1.106：b0 事件去重
        String lastRectSig; // g0 日志去重
        String lastFixSig;  // fixAspect 日志去重（1.204）
        int rawW, rawH;    // b0 上报的宽高（仅记录用）
    }

    private RotExt() {
    }

    /** 诊断日志（1.92）：发布版 m.c 是空实现，这里用系统 Log 便于 adb logcat -s RotExt 抓取。 */
    private static void log(String s) {
        try {
            android.util.Log.i("RotExt", s);
        } catch (Throwable ignored) {
        }
    }

    private static volatile String sLastG0Sig;

    /**
     * VideoViewV2.g0(int w, int h, boolean skip) 入口旁路记录（1.205）。
     *
     * <p>只观察不改变：g0 里 skip=true 会直接 return，画面沿用上次尺寸。
     * 转屏时若上层传 skip=true，会出现「竖屏算的尺寸被拉伸铺满横屏」。
     * 实际强制 false 的动作在 smali 里做（const/4 p3, 0x0）。
     *
     * <p>⚠ 1.213 的 release 清理中曾误删本方法，而诊断版仍注入
     * `invoke-static {p1,p2,p3}, Lext/RotExt;->onG0(IIZ)V`，
     * 导致 NoSuchMethodError 崩溃（VideoViewV2.setScalingMode）。
     * **不要删**：smali 注入依赖它存在。
     */
    public static void onG0(int w, int h, boolean skip) {
        try {
            String sig = w + "x" + h + "@skip=" + skip;
            synchronized (RotExt.class) {
                if (sig.equals(sLastG0Sig)) {
                    return;
                }
                sLastG0Sig = sig;
            }
            log("g0-in w=" + w + " h=" + h + " skip=" + skip);
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------- b0 (onVideoSizeChanged)

    /** 元数据旋转角。 */
    private static int totalRot(State st) {
        if (st == null) {
            return 0;
        }
        return ((st.rotation % 360) + 360) % 360;
    }

    /** VideoViewV2.b0 入口：返回（必要时对调后的）视频宽。 */
    public static int adjW(View view, int w, int h) {
        State st = resolve(view);
        logSizeEvent(view, st, w, h, true);
        if (st != null) {
            st.rawW = w;
            st.rawH = h;
        }
        int rot = totalRot(st);
        if (rot == 90 || rot == 270) {
            return h;
        }
        return w;
    }

    /** VideoViewV2.b0 入口：返回（必要时对调后的）视频高。 */
    public static int adjH(View view, int w, int h) {
        State st = resolve(view);
        logSizeEvent(view, st, w, h, false);
        if (st != null) {
            st.rawW = w;
            st.rawH = h;
        }
        int rot = totalRot(st);
        if (rot == 90 || rot == 270) {
            return w;
        }
        return h;
    }

    /** 1.106：每次 b0 尺寸事件都记（值变化才算新事件），看清 native 的事件序列。 */
    private static void logSizeEvent(View view, State st, int w, int h, boolean isW) {
        if (st == null) {
            return;
        }
        String sig = w + "x" + h;
        if (sig.equals(st.lastSizeSig)) {
            return;
        }
        logFirstSize(view, st, w, h); // 首个事件：全量日志 + 触发诊断采集
        st.lastSizeSig = sig;
        if (sRotateBtn != null && !sRotateBtn.isAttachedToWindow()) {
            sLongPressAttached = false; // 界面重建，旧按钮失效，重新挂载
            sRotateBtn = null;
        }
        tryAttachLongPress(view); // 1.114：给旋转按钮挂长按（恢复重力）
        log("b0 event " + sig + " (w-call=" + isW + ") rot=" + st.rotation
                + " total=" + totalRot(st));
    }

    /** b0 首次尺寸事件：打印原始宽高、旋转角、以及按文件记忆的画面比例（e0/f0）。 */
    private static void logFirstSize(View view, State st, int w, int h) {
        if (st == null || st.loggedSize) {
            return;
        }
        st.loggedSize = true;
        double e0 = doubleField(view, "e0");
        double f0 = doubleField(view, "f0");
        log("first size raw=" + w + "x" + h + " rot=" + st.rotation
                + " savedAspect=" + e0 + ":" + f0 + " url=" + safeUrl(String.valueOf(st.url)));
        diagOnce(view.getContext(), st.url);
    }

    // ------------------------------------------------- 1.95 诊断（DV/HDR 能力探测）

    private static volatile String sDiagUrl = null;

    /** 1.97：每个新视频抓一次（12 秒延迟等解码器日志），覆盖写同一个诊断文件。 */
    private static void diagOnce(final Context ctx, final String url) {
        if (url == null || url.equals(sDiagUrl)) {
            return;
        }
        sDiagUrl = url;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(12000);
                } catch (InterruptedException ignored) {
                }
                writeDiag(ctx.getApplicationContext(), url);
            }
        }, "RotExt-diag").start();
    }

    /** 读自身 logcat（app 只能读自己 UID 的日志，解码器选择记录就在里面）。 */
    private static String ownLogcat() {
        try {
            int pid = android.os.Process.myPid();
            Process p = Runtime.getRuntime().exec(
                    new String[]{"logcat", "-d", "--pid=" + pid, "-t", "4000"});
            java.io.InputStreamReader r = new java.io.InputStreamReader(p.getInputStream(), "UTF-8");
            java.io.BufferedReader br = new java.io.BufferedReader(r);
            StringBuilder sb = new StringBuilder();
            String line;
            int kept = 0;
            while ((line = br.readLine()) != null && kept < 260) {
                String low = line.toLowerCase();
                if (low.contains("codec") || low.contains("decoder") || low.contains("hevc")
                        || low.contains("color") || low.contains("pixel") || low.contains("render")
                        || low.contains("dolby") || low.contains("format") || low.contains("omx")
                        || low.contains("rotext") || low.contains("g0 rect") || low.contains("step")
                        || low.contains("orientation") || low.contains("surfacesize")
                        || low.contains("requested")) {
                    sb.append(line).append('\n');
                    kept++;
                }
            }
            br.close();
            return sb.toString();
        } catch (Throwable t) {
            return "(logcat ERR: " + t + ")";
        }
    }

    private static String hdrName(int t) {
        switch (t) {
            case 1: return "DOLBY_VISION";
            case 2: return "HDR10";
            case 3: return "HLG";
            case 4: return "HDR10_PLUS";
            default: return String.valueOf(t);
        }
    }

    private static void writeDiag(Context ctx, String url) {
        StringBuilder sb = new StringBuilder();
        try {
            sb.append("diagUrl=").append(safeUrl(String.valueOf(url))).append('\n');
            sb.append("model=").append(android.os.Build.MANUFACTURER).append(' ')
                    .append(android.os.Build.MODEL)
                    .append(" android=").append(android.os.Build.VERSION.RELEASE)
                    .append(" sdk=").append(android.os.Build.VERSION.SDK_INT).append('\n');
            try {
                Object wm = ctx.getSystemService(Context.WINDOW_SERVICE);
                android.view.Display d = ((android.view.WindowManager) wm).getDefaultDisplay();
                android.view.Display.HdrCapabilities h = d.getHdrCapabilities();
                int[] types = (h == null) ? new int[0] : h.getSupportedHdrTypes();
                sb.append("hdrTypes=");
                for (int t : types) {
                    sb.append(hdrName(t)).append(' ');
                }
                sb.append('\n');
            } catch (Throwable t) {
                sb.append("hdrTypes=ERR ").append(t).append('\n');
            }
            try {
                Class<?> sp = Class.forName("android.os.SystemProperties");
                java.lang.reflect.Method g = sp.getMethod("get", String.class);
                String[] keys = {"ro.vendor.dolby.dap.version", "ro.vendor.dolby.vision.support",
                        "ro.dolby.media", "vendor.dolby.media", "ro.hardware", "ro.board.platform"};
                for (String k : keys) {
                    try {
                        String v = (String) g.invoke(null, k);
                        if (v != null && !v.isEmpty()) {
                            sb.append(k).append('=').append(v).append('\n');
                        }
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable ignored) {
            }
            android.media.MediaCodecList mcl = new android.media.MediaCodecList(
                    android.media.MediaCodecList.REGULAR_CODECS);
            for (android.media.MediaCodecInfo ci : mcl.getCodecInfos()) {
                if (ci.isEncoder()) {
                    continue;
                }
                String n = ci.getName();
                String low = n.toLowerCase();
                String mark = (low.contains("dolby") || low.contains(".dv") || low.contains("dvhe"))
                        ? "   <-- DV?" : "";
                StringBuilder types = new StringBuilder();
                for (String t : ci.getSupportedTypes()) {
                    types.append(t).append(' ');
                }
                sb.append("DEC ").append(n).append(" | ").append(types).append(mark).append('\n');
                if (types.toString().contains("video/hevc")) {
                    try {
                        android.media.MediaCodecInfo.CodecCapabilities cap =
                                ci.getCapabilitiesForType("video/hevc");
                        for (android.media.MediaCodecInfo.CodecProfileLevel pl : cap.profileLevels) {
                            sb.append("    profile=0x").append(Integer.toHexString(pl.profile))
                                    .append(" level=0x").append(Integer.toHexString(pl.level)).append('\n');
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable t) {
            sb.append("ERR ").append(t).append('\n');
        }
        sb.append("===== 自身 logcat（解码器选择/渲染/色彩线索）=====\n");
        sb.append(ownLogcat()).append('\n');
        String out = sb.toString();
        try {
            java.io.File f = new java.io.File(ctx.getExternalFilesDir(null), "nplayer-diag.txt");
            java.io.FileWriter w = new java.io.FileWriter(f);
            w.write(out);
            w.close();
        } catch (Throwable ignored) {
        }
        try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                android.content.ContentValues cv = new android.content.ContentValues();
                cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, "nplayer-diag.txt");
                cv.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                cv.put("relative_path", "Download/");
                cv.put("is_pending", 1);
                android.net.Uri uri = ctx.getContentResolver().insert(
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri != null) {
                    java.io.OutputStream os = ctx.getContentResolver().openOutputStream(uri);
                    os.write(out.getBytes("UTF-8"));
                    os.close();
                    cv.clear();
                    cv.put("is_pending", 0);
                    ctx.getContentResolver().update(uri, cv, null, null);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** VideoViewV2.setScalingMode(I) 入口：当前视频是否应对调宽高。 */
    public static boolean swapDims(View view) {
        State st = sStates.get(view);
        int rot = totalRot(st);
        return rot == 90 || rot == 270;
    }

    // ---------------------------------------------------------- g0（落屏矩形）

    /** VideoViewV2.g0 入口：返回（必要时对调后的）落屏宽（1.93 已验证语义）。 */
    public static int rectW(View view, int w, int h) {
        State st = sStates.get(view);
        int rot = totalRot(st);
        setSurfaceRotation(view, rot);
        logRect(view, w, h, rot);
        if (rot == 90 || rot == 270) {
            return h;
        }
        // ★ 1.206：宽度方向也要纠正。
        //   实测横屏（容器 3168x1440）上层传 g0(3168, 1440)，
        //   比例 2.200 vs 视频 2.394 —— 满宽满高，上下没有黑边。
        //   这里按视频比例收缩：若矩形太「高」，就保持宽度不变，
        //   高度交给 rectH 收（两个方法必须一致，否则会算出不同的比例）。
        return w;
    }
    /** VideoViewV2.g0 入口：返回（必要时对调后的）落屏高。 */
    public static int rectH(View view, int w, int h) {
        State st = sStates.get(view);
        int rot = totalRot(st);
        if (rot == 90 || rot == 270) {
            return w;
        }
        // rot=0/180：矩形比例明显不对时按视频实际比例纠正（1.203）
        int[] fixed = fixAspect(st, w, h);
        if (fixed != null) {
            return fixed[1];
        }
        return h;
    }
    /**
     * 1.203：矩形比例纠正。
     *
     * 现象（OPPO PKJ110 + 3840x1604 的 mkv，实测）：
     *   g0 先后被调两次 —— 先 1440x601（正确，=1440*1604/3840），
     *   再 1440x3168（= 容器满高，比例 0.45，视频实际 2.39:1）。
     *   rot=0 时我们原样返回，所以 3168 是 native/布局层自己算歪的。
     *
     * 这里不去猜 native 为什么算歪，只做一件事：**当给出的矩形比例和视频
     * 实际比例严重不符时，按视频比例重算**。判据用容差 12%，
     * 正常缩放（含 letterbox/pillarbox）不会偏离这么远。
     *
     * 只在 rot==0/180 时介入；90/270 走原有的宽高对调路径，不碰。
     *
     * @return 纠正后的 {w, h}；不需要纠正时返回 null
     */
    /**
     * 1.203/1.206：矩形比例纠正。
     *
     * 实测（OPPO PKJ110 + 3840x1604 mkv）：
     *   竖屏 容器 1440x3168 → 上层传 1440x3168（比例 0.455，误差 81%）→ 需纠正
     *   横屏 容器 3168x1440 → 上层传 3168x1440（比例 2.200，误差 8.1%）→ 也需纠正
     *
     * ★ 1.206 修：阈值原来是 12%，横屏那个 8.1% 的误差正好被漏掉，
     *   导致横屏满屏没黑边（用户看到的"略微拉伸"）。收到 3%：
     *   正常 letterbox 缩放算出来的矩形误差应该是 0.x% 级，
     *   3% 足够容纳 View 整数取整和容器尺寸的小幅差异。
     *
     * 只在 rot==0/180 时介入；90/270 走原有的宽高对调路径，不碰。
     */
    private static final double ASPECT_TOL = 0.03;

    private static int[] fixAspect(State st, int w, int h) {
        if (st == null || st.rawW <= 0 || st.rawH <= 0) {
            return null;
        }
        if (w <= 0 || h <= 0) {
            return null;
        }
        double videoAspect = (double) st.rawW / (double) st.rawH;
        double rectAspect = (double) w / (double) h;
        double err = Math.abs(rectAspect - videoAspect) / videoAspect;
        if (err <= ASPECT_TOL) {
            return null; // 比例基本对，不插手
        }
        // 保持宽度（宽度已经等于容器宽，是对的），按视频比例算高
        int nh = (int) Math.round(w / videoAspect);
        if (nh <= 0) {
            return null;
        }
        // ★ 去重：g0 每帧都调，这里每帧都会命中。只在参数变化时打一次日志，
        //   否则 1 秒刷 80 多行，logcat 环被冲掉、诊断反而失效。
        String sig = w + "x" + h + "->" + nh + "@" + st.rawW + "x" + st.rawH;
        if (!sig.equals(st.lastFixSig)) {
            st.lastFixSig = sig;
            log("fixAspect " + w + "x" + h + " -> " + w + "x" + nh
                    + " (video=" + st.rawW + "x" + st.rawH
                    + " rect=" + String.format(java.util.Locale.US, "%.3f", rectAspect)
                    + " want=" + String.format(java.util.Locale.US, "%.3f", videoAspect)
                    + " err=" + String.format(java.util.Locale.US, "%.1f%%", err * 100) + ")");
        }
        return new int[]{w, nh};
    }

    // ------------------------------------------------- 旋转按钮（屏幕方向循环）


    /**
     * 旋转按钮 onClick（1.113 双模式+双击恢复）：
     * 单按 = 屏幕方向顺时针 90°（四方向固定循环，重力死）；
     * 350ms 内连按两下 = 恢复重力自动（设置面板选"自动"等效）。
     */
    public static void step(View btn) {
        try {
            if (btn == null) {
                return;
            }
            android.app.Activity act = findActivity(btn.getContext());
            if (act == null) {
                return;
            }
            int rot = act.getWindowManager().getDefaultDisplay().getRotation(); // 0/1/2/3
            int next = (rot + 1) % 4;
            // ActivityInfo 常量：0=LANDSCAPE 1=PORTRAIT 9=REVERSE_PORTRAIT 8=REVERSE_LANDSCAPE
            // （注意 2 是 SCREEN_ORIENTATION_USER，不是反向竖屏！1.109b 曾背错）
            int ori = (next == 0) ? 1 : (next == 1) ? 0 : (next == 2) ? 9 : 8;
            act.setRequestedOrientation(ori); // 固定方向，直呼不过网关
            sManualLock = true; // 保持重力禁用（防 app 重申重力跟随）
            updateRotateButton(next); // 图标选中 + 旋转到新方向
            View vv = findVideoView(btn);
            if (vv != null) {
                nudgeController(vv); // 重置控制条/状态栏的隐藏节奏
            }
            log("step screen -> rotation=" + rot + " next=" + next + " ori=" + ori);
        } catch (Throwable ignored) {
        }
    }

    /** 1.112 双模式：默认 false——打开视频先用手机自带重力感应（原厂行为）；
     *  按旋转按钮 → 切入手动模式（四方向固定，重力死）；
     *  设置面板"屏幕方向"选自动 → 切回重力模式（gateOrientationUser 解锁）。 */
    private static volatile boolean sManualLock = false;

    /**
     * app 内 setRequestedOrientation 调用点的网关（smali 补丁改道至此）。
     * 图片查看器：透传（重力保留）；视频活动：锁定期间强制 LOCKED（重力死）；
     * 其他界面：透传。
     */
    public static void gateOrientation(android.app.Activity act, int orientation) {
        String cn = act.getClass().getName();
        if (cn.endsWith("ImageViewerActivity")) {
            try {
                act.setRequestedOrientation(orientation);
            } catch (Throwable ignored) {
            }
            return;
        }
        if (cn.endsWith("PlayerActivity")) {
            if (sManualLock) {
                log("gate video: blocked " + orientation + " -> LOCKED");
                try {
                    act.setRequestedOrientation(14);
                } catch (Throwable ignored) {
                }
                return;
            }
            try {
                act.setRequestedOrientation(orientation);
            } catch (Throwable ignored) {
            }
            return;
        }
        try {
            act.setRequestedOrientation(orientation);
        } catch (Throwable ignored) {
        }
    }

    /** 设置面板里的手动选择走这里：尊重用户选择并解除视频重力锁定。 */
    public static void gateOrientationUser(android.app.Activity act, int orientation) {
        sManualLock = false;
        updateRotateButton(-1); // 面板切回自动：图标回正立/非选中
        log("gate user orientation=" + orientation + " (lock released)");
        try {
            act.setRequestedOrientation(orientation);
        } catch (Throwable ignored) {
        }
    }

    /** 1.114：长按旋转按钮 = 恢复重力。监听器在首个尺寸事件时反射挂载。 */
    private static volatile boolean sLongPressAttached = false;
    /** 1.115：旋转按钮引用（图标旋转指示当前屏幕方向/模式）。 */
    private static volatile View sRotateBtn;

    private static void tryAttachLongPress(View videoView) {
        if (sLongPressAttached) {
            return;
        }
        try {
            Object controller = fieldOf(videoView, "B"); // VideoViewV2 持有的控制器
            if (controller == null) {
                return;
            }
            Object btnObj = fieldOf(controller, "mBtnRotate");
            if (!(btnObj instanceof View)) {
                return;
            }
            ((View) btnObj).setOnLongClickListener(new android.view.View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    restoreGravity(v);
                    return true;
                }
            });
            sLongPressAttached = true;
            sRotateBtn = (View) btnObj;
            updateRotateButton(-1); // 挂载时处于重力模式：图标正立、非选中
            log("long-press attached to mBtnRotate");
        } catch (Throwable ignored) {
        }
    }

    /** 1.116 简化：两种图标——重力=不带锁（正立非选中）；手动=带锁（选中态）。
     *  图标不随角度旋转（角度看状态栏/控制栏即可）。 */
    private static void updateRotateButton(int oriIdx) {
        View btn = sRotateBtn;
        if (btn == null) {
            return;
        }
        try {
            btn.setSelected(oriIdx >= 0); // 选中态 = 带锁图标
            btn.setRotation(0f);
        } catch (Throwable ignored) {
        }
    }

    /** 长按旋转按钮：解除手动锁定，恢复重力自动（1.117 去掉 Toast）。 */
    public static void restoreGravity(View v) {
        try {
            sManualLock = false;
            android.app.Activity act = findActivity(v.getContext());
            if (act != null) {
                act.setRequestedOrientation(4); // FULL_SENSOR
            }
            updateRotateButton(-1);
            log("long-press -> gravity restored");
        } catch (Throwable ignored) {
        }
    }

    /** 1.117：转屏后触发控制条"显示+定时隐藏"，状态栏/图标的消失节奏保持一致。 */
    private static void nudgeController(View videoView) {
        try {
            Object controller = fieldOf(videoView, "B");
            if (controller == null) {
                return;
            }
            controller.getClass().getMethod("show").invoke(controller);
        } catch (Throwable ignored) {
        }
    }

    /** 从按钮一路向上找 VideoViewV2（控制条是 VideoView 的子视图）。 */
    private static View findVideoView(View from) {
        View v = from;
        while (v != null) {
            if (v.getClass().getName().endsWith("VideoViewV2")) {
                return v;
            }
            Object p = v.getParent();
            v = (p instanceof View) ? (View) p : null;
        }
        // 兜底：父链上没找到（比如控制条是独立窗口），取任一已挂载的受管视图
        for (View vv : sStates.keySet()) {
            if (vv.isAttachedToWindow()) {
                return vv;
            }
        }
        return null;
    }

    private static android.app.Activity findActivity(Context ctx) {
        while (ctx instanceof android.content.ContextWrapper) {
            if (ctx instanceof android.app.Activity) {
                return (android.app.Activity) ctx;
            }
            ctx = ((android.content.ContextWrapper) ctx).getBaseContext();
        }
        return (ctx instanceof android.app.Activity) ? (android.app.Activity) ctx : null;
    }

    private static void toast(Context ctx, String msg) {
        try {
            android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ 内部

    /** b0 路径：确保按当前 URL 解析过旋转，返回状态（异常时返回 null）。 */
    private static State resolve(View view) {
        try {
            State st = state(view);
            if (st.resolving) {
                return st; // 后台解析进行中，先用 0，完成后 retrigger
            }
            String url = currentUrl(view);
            if (url == null) {
                if (st.url != null) {
                    st.url = null;
                    st.rotation = 0;
                }
                return st;
            }
            if (!url.equals(st.url)) {
                st.url = url;
                st.rotation = 0;
                st.resolving = false;
                st.loggedSize = false;
                st.lastSizeSig = null;
                st.lastRectSig = null;
                Integer cached = sRotCache.get(url);
                if (cached != null) {
                    st.rotation = cached;
                    log("resolve cached rot=" + cached + " url=" + safeUrl(url));
                } else if (isLocalScheme(url)) {
                    st.rotation = resolveRotationByRetriever(view.getContext(), url);
                    sRotCache.put(url, st.rotation);
                    log("resolve local rot=" + st.rotation + " url=" + safeUrl(url));
                } else {
                    log("resolve async url=" + safeUrl(url));
                    resolveAsync(view, st, url);
                }
            }
            return st;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 日志里抹掉 URL 里的账号密码等敏感段，只留协议+文件名。 */
    private static String safeUrl(String url) {
        try {
            int q = url.indexOf("://");
            String proto = q >= 0 ? url.substring(0, q + 3) : "";
            String rest = q >= 0 ? url.substring(q + 3) : url;
            int at = rest.lastIndexOf('@');
            if (at >= 0) {
                rest = "***" + rest.substring(at);
            }
            int slash = rest.indexOf('/');
            if (slash >= 0) {
                rest = rest.substring(0, slash) + "/..." + rest.substring(rest.lastIndexOf('/'));
            }
            return proto + rest;
        } catch (Throwable ignored) {
            return "(url)";
        }
    }

    private static State state(View view) {
        State st = sStates.get(view);
        if (st == null) {
            st = new State();
            sStates.put(view, st);
        }
        return st;
    }

    private static boolean isLocalScheme(String url) {
        String low = url.toLowerCase();
        return low.startsWith("file://") || low.startsWith("content://") || low.startsWith("/");
    }

    private static boolean isPrivateScheme(String url) {
        String low = url.toLowerCase();
        return low.startsWith("smb://") || low.startsWith("ftp://") || low.startsWith("sftp://")
                || low.startsWith("ftps://") || low.startsWith("webdav") || low.startsWith("dav")
                || low.startsWith("upnp");
    }

    // -------------------------------------------------------- 旋转角解析分路

    private static void resolveAsync(final View view, final State st, final String url) {
        st.resolving = true;
        final Context ctx = view.getContext().getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                int rot;
                if (isPrivateScheme(url)) {
                    rot = readRotationFromContainer(url); // 私有协议：走 app 自己的网络栈读盒子
                    log("smb-scan rot=" + rot + " url=" + safeUrl(url));
                    // 1.201-lab：把整条 SMB 解析链路落盘，出问题能直接看卡在哪一步
                    writeScanDump(ctx, url, rot);
                } else {
                    rot = resolveRotationByRetriever(ctx, url); // http(s) 等
                    log("http-scan rot=" + rot);
                }
                sMain.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!url.equals(st.url)) {
                            return; // 已经切了别的视频
                        }
                        st.rotation = rot;
                        st.resolving = false;
                        retriggerLayout(view);
                    }
                });
            }
        }, "RotExt-rot").start();
    }

    /** 旋转解析完成后重跑一次布局（等价于改一次缩放模式触发重算）。 */
    private static void retriggerLayout(View view) {
        try {
            Method get = view.getClass().getMethod("getScalingMode");
            Method set = view.getClass().getMethod("setScalingMode", int.class);
            Object mode = get.invoke(view);
            if (mode instanceof Integer) {
                set.invoke(view, ((Integer) mode).intValue());
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 1.201-lab：把 SMB 解析全链路写 Download/nplab-smb.txt。
     * 稳定版这些中间态只进 logcat，用户拿不到；这里直接落盘。
     */
    private static void writeScanDump(Context ctx, String url, int rot) {
        try {
            String dump = takeScanLog();
            StringBuilder sb = new StringBuilder();
            sb.append("nplayer-lab SMB 旋转解析诊断\n");
            sb.append("url=").append(safeUrl(String.valueOf(url))).append('\n');
            sb.append("最终 rot=").append(rot)
              .append(rot == 0 ? "   <== 0 表示解析失败，这就是拉伸的原因" : "   <== OK").append('\n');
            sb.append("model=").append(android.os.Build.MANUFACTURER).append(' ')
              .append(android.os.Build.MODEL).append('\n');
            sb.append("---- 逐跳扫描 ----\n").append(dump);

            java.io.File f = new java.io.File(ctx.getExternalFilesDir(null), "nplab-smb.txt");
            java.io.FileWriter w = new java.io.FileWriter(f);
            w.write(sb.toString());
            w.close();

            if (android.os.Build.VERSION.SDK_INT >= 29) {
                android.content.ContentValues cv = new android.content.ContentValues();
                cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, "nplab-smb.txt");
                cv.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                cv.put("relative_path", "Download/");
                android.net.Uri uri = ctx.getContentResolver().insert(
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri != null) {
                    java.io.OutputStream os = ctx.getContentResolver().openOutputStream(uri);
                    if (os != null) {
                        os.write(sb.toString().getBytes("UTF-8"));
                        os.close();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static int resolveRotationByRetriever(Context ctx, String url) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            String low = url.toLowerCase();
            if (low.startsWith("file://")) {
                mmr.setDataSource(url.substring(7));
            } else if (low.startsWith("content://")) {
                mmr.setDataSource(ctx, Uri.parse(url));
            } else if (low.startsWith("http://") || low.startsWith("https://")) {
                mmr.setDataSource(url, new HashMap<String, String>());
            } else {
                return 0; // 私有协议不走这里
            }
            String r = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            if (r == null) {
                return 0;
            }
            return normalizeDeg(Integer.parseInt(r.trim()));
        } catch (Throwable ignored) {
            return 0;
        } finally {
            try {
                mmr.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private static int normalizeDeg(int d) {
        d = d % 360;
        if (d < 0) {
            d += 360;
        }
        if (d == 90 || d == 180 || d == 270) {
            return d;
        }
        return 0;
    }

    // ------------------------------------------- 私有协议：读容器盒子拿旋转矩阵

    private static final long BOX_CAP = 16L * 1024 * 1024; // moov 上限
    // 1.201-lab：8s 对 SMB 拉大 moov 不够用（实测 NAS 上 1MB/s 都要 16s）。
    // 拉到一半被总超时截断 → moov 不完整 → 解析失败 rot=0 → 竖屏拉伸。
    // 改成「总时长放宽 + 空闲超时」，只要还在持续来数据就不判定失败。
    private static final long READ_TIMEOUT_MS = 30000;
    private static final long READ_IDLE_MS = 5000;

    /**
     * 1.201-lab 诊断：把 SMB 解析全链路的中间结果记下来。
     * 稳定版的 readRotationFromContainer 每个失败点都是裸 return 0，
     * 出问题完全看不出卡在哪。这里逐跳记录。
     */
    private static final StringBuilder sScanLog = new StringBuilder();

    private static void scanLog(String s) {
        synchronized (sScanLog) {
            if (sScanLog.length() < 6000) {
                sScanLog.append(s).append('\n');
            }
        }
        log("[scan] " + s);
    }

    private static String takeScanLog() {
        synchronized (sScanLog) {
            String s = sScanLog.toString();
            sScanLog.setLength(0);
            return s;
        }
    }

    private static final Object Q_END = new Object();
    private static final Object Q_ERROR = new Object();

    /**
     * 用 app 的 net.URLConnection（native 网络栈，支持 smb/ftp/webdav 等 + offset 打开）
     * 从 url 的 offset 处读最多 maxBytes 字节，读完或流结束即 cancel。
     * 回调来自 native 线程，经 BlockingQueue 交给调用线程。
     */
    private static byte[] readAt(String url, long offset, long maxBytes) {
        final BlockingQueue<Object> q = new ArrayBlockingQueue<Object>(64);
        InvocationHandler handler = new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method m, Object[] args) {
                String n = m.getName();
                if ("onRecevieData".equals(n)) {
                    if (args != null && args.length >= 2 && args[1] != null) {
                        byte[] data;
                        if (args[1] instanceof byte[]) {
                            data = (byte[]) args[1];
                        } else if (args[1] instanceof ByteBuffer) {
                            ByteBuffer bb = ((ByteBuffer) args[1]).duplicate();
                            data = new byte[bb.remaining()];
                            bb.get(data);
                        } else {
                            return null;
                        }
                        q.offer(data);
                    }
                } else if ("onError".equals(n)) {
                    q.offer(Q_ERROR);
                } else if ("onComplete".equals(n) || "onTearDown".equals(n)) {
                    q.offer(Q_END);
                }
                // onConnect 等：无需处理（void）
                return null;
            }
        };
        try {
            Class<?> connCls = Class.forName("com.newin.nplayer.net.URLConnection");
            final Class<?> listenerItf = Class.forName(
                    "com.newin.nplayer.net.URLConnection$OnURLConnectionListener");
            Object proxy = Proxy.newProxyInstance(listenerItf.getClassLoader(),
                    new Class<?>[]{listenerItf}, handler);
            Object conn = connCls.getConstructor(String.class, long.class, listenerItf)
                    .newInstance(url, Long.valueOf(offset), proxy);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            long total = 0;
            boolean failed = false;
            boolean truncated = false;
            try {
                final long hardDeadline = System.currentTimeMillis() + READ_TIMEOUT_MS;
                long idleDeadline = System.currentTimeMillis() + READ_IDLE_MS;
                while (total < maxBytes) {
                    long now = System.currentTimeMillis();
                    // 硬上限：整轮最长 READ_TIMEOUT_MS
                    if (now >= hardDeadline) {
                        failed = total == 0;
                        truncated = total > 0 && total < maxBytes;
                        break;
                    }
                    // 空闲上限：连续 READ_IDLE_MS 没新数据才算失败
                    if (now >= idleDeadline) {
                        failed = total == 0;
                        truncated = total > 0 && total < maxBytes;
                        break;
                    }
                    long wait = Math.min(hardDeadline, idleDeadline) - now;
                    Object o = q.poll(Math.max(1, wait), TimeUnit.MILLISECONDS);
                    if (o == null) {
                        continue;
                    }
                    if (o == Q_ERROR) {
                        failed = total == 0;
                        truncated = total > 0 && total < maxBytes;
                        break;
                    }
                    if (o == Q_END) {
                        break;
                    }
                    byte[] chunk = (byte[]) o;
                    long remain = maxBytes - total;
                    if (chunk.length > remain) {
                        byte[] cut = new byte[(int) remain];
                        System.arraycopy(chunk, 0, cut, 0, (int) remain);
                        chunk = cut;
                    }
                    out.write(chunk);
                    total += chunk.length;
                    // 有新数据就把空闲计时往后推
                    idleDeadline = System.currentTimeMillis() + READ_IDLE_MS;
                }
            } finally {
                try {
                    connCls.getMethod("cancel").invoke(conn);
                } catch (Throwable ignored) {
                }
                try {
                    connCls.getMethod("release").invoke(conn);
                } catch (Throwable ignored) {
                }
                q.clear();
            }
            if (failed || total == 0) {
                scanLog("readAt FAIL off=" + offset + " want=" + maxBytes + " got=" + total);
                return null;
            }
            if (truncated) {
                scanLog("readAt TRUNC off=" + offset + " want=" + maxBytes + " got=" + total);
            }
            return out.toByteArray();
        } catch (Throwable t) {
            scanLog("readAt EX off=" + offset + " " + t);
            return null;
        }
    }

    private static long u32be(byte[] b, int off) {
        return ((b[off] & 0xffL) << 24) | ((b[off + 1] & 0xffL) << 16)
                | ((b[off + 2] & 0xffL) << 8) | (b[off + 3] & 0xffL);
    }

    private static int type4(byte[] b, int off) {
        return ((b[off] & 0xff) << 24) | ((b[off + 1] & 0xff) << 16)
                | ((b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
    }

    private static int typeInt(String s) {
        return ((s.charAt(0) & 0xff) << 24) | ((s.charAt(1) & 0xff) << 16)
                | ((s.charAt(2) & 0xff) << 8) | (s.charAt(3) & 0xff);
    }

    private static boolean isType(int t, String s) {
        return t == typeInt(s);
    }

    /**
     * 顶层盒子链跳跃：ftyp → (free/mdat 等巨盒跳过) → moov。
     * iPhone 直录的 MOV moov 在文件尾，靠 offset 打开跳过 mdat，避免拉几 GB。
     */
    private static int readRotationFromContainer(String url) {
        try {
            long offset = 0;
            for (int hop = 0; hop < 32; hop++) {
                byte[] head = readAt(url, offset, 64);
                if (head == null || head.length < 16) {
                    scanLog("hop" + hop + " head短/空 off=" + offset
                            + " len=" + (head == null ? -1 : head.length));
                    return 0;
                }
                long size = u32be(head, 0);
                int type = type4(head, 4);
                String typeStr = boxName(type);
                if (size == 1) {
                    if (head.length < 16) {
                        scanLog("hop" + hop + " largesize 头不足");
                        return 0;
                    }
                    size = (u32be(head, 8) << 32) | u32be(head, 12);
                } else if (size == 0) {
                    scanLog("hop" + hop + " size=0 到EOF 未见moov type=" + typeStr);
                    return 0; // 到 EOF 的盒子还没见到 moov → 放弃
                }
                if (size < 8) {
                    scanLog("hop" + hop + " size非法=" + size + " type=" + typeStr);
                    return 0;
                }
                scanLog("hop" + hop + " off=" + offset + " size=" + size
                        + " type=" + typeStr);
                if (isType(type, "moov")) {
                    long want = Math.min(size, BOX_CAP);
                    byte[] moov = readAt(url, offset, want);
                    if (moov == null) {
                        scanLog("moov 读取失败 want=" + want);
                        return 0;
                    }
                    if (moov.length < size) {
                        scanLog("moov 不完整 got=" + moov.length + " expect=" + size);
                        // 仍然尝试解析（部分 moov 可能已含 tkhd），但记下来
                    }
                    int r = rotationFromMoov(moov, (int) Math.min(size, moov.length));
                    scanLog("moov解析 rot=" + r);
                    return r;
                }
                offset += size;
            }
            scanLog("超过 32 跳仍未找到 moov");
        } catch (Throwable t) {
            scanLog("readRotationFromContainer EX " + t);
        }
        return 0;
    }

    /** 4 字节 box 类型转可读字符串（诊断用，非打印字符换成 .）。 */
    private static String boxName(int t) {
        char[] c = new char[4];
        for (int i = 0; i < 4; i++) {
            int b = (t >> (24 - i * 8)) & 0xff;
            c[i] = (b >= 0x20 && b < 0x7f) ? (char) b : '.';
        }
        return new String(c);
    }

    private static int rotationFromMoov(byte[] moov, int len) {
        try {
            int pos = 8; // 跳过 moov 自己的 header
            while (pos + 8 <= len) {
                long size = u32be(moov, pos);
                int type = type4(moov, pos + 4);
                if (size == 1) {
                    if (pos + 16 > len) {
                        break;
                    }
                    size = (u32be(moov, pos + 8) << 32) | u32be(moov, pos + 12);
                } else if (size < 8) {
                    break;
                }
                if (isType(type, "trak")) {
                    int r = rotationFromTrak(moov, pos, (int) Math.min(pos + size, len));
                    if (r >= 0) {
                        return r;
                    }
                }
                pos += (int) size;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    /** 返回 -1 表示这个 trak 里没有视频 tkhd，继续找下一个 trak。 */
    private static int rotationFromTrak(byte[] moov, int start, int end) {
        int pos = start + 8;
        try {
            while (pos + 8 <= end) {
                long size = u32be(moov, pos);
                int type = type4(moov, pos + 4);
                if (size == 1) {
                    if (pos + 16 > end) {
                        break;
                    }
                    size = (u32be(moov, pos + 8) << 32) | u32be(moov, pos + 12);
                } else if (size < 8) {
                    break;
                }
                int boxEnd = (int) Math.min(pos + size, end);
                if (isType(type, "tkhd") && boxEnd >= pos + 16) {
                    int ver = moov[pos + 8] & 0xff;
                    // tkhd: header 12B + (v0: 20B / v1: 32B) + reserved 8B + layer/vol 8B
                    int matrixOff = pos + 12 + (ver == 1 ? 32 : 20) + 16;
                    int whOff = pos + (ver == 1 ? 96 : 84);
                    long w16 = (whOff + 8 <= boxEnd) ? u32be(moov, whOff) : 0;
                    long h16 = (whOff + 8 <= boxEnd) ? u32be(moov, whOff + 4) : 0;
                    if (w16 == 0 && h16 == 0) {
                        return -1; // 音频/元数据轨
                    }
                    if (matrixOff + 36 <= boxEnd) {
                        // ISO BMFF tkhd 矩阵 (a,b,u,c,d,v,tx,ty,w)，16.16 定点。
                        // 内容旋转角（顺时针为正）= atan2(b, a)，与 retriever 约定一致。
                        double deg = Math.toDegrees(
                                Math.atan2((double) (int) u32be(moov, matrixOff + 4),
                                           (double) (int) u32be(moov, matrixOff)));
                        int rot = (int) Math.round(deg / 90.0) * 90;
                        return ((rot % 360) + 360) % 360;
                    }
                    return 0;
                }
                pos = boxEnd;
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    // ------------------------------------------------------------- reflection

    private static String currentUrl(View view) {
        try {
            Object control = fieldOf(view, "s0"); // IMediaController.MediaPlayerControl
            if (control == null) {
                return null;
            }
            Class<?> ctrlIf = Class.forName(
                    "com.newin.nplayer.media.widget.IMediaController$MediaPlayerControl");
            Method mPl = ctrlIf.getMethod("getMediaPlayerPlayList");
            mPl.setAccessible(true);
            Object list = mPl.invoke(control);
            if (list == null) {
                return null;
            }
            Method mCur = Class.forName("com.newin.nplayer.media.MediaPlayerPlayList")
                    .getMethod("getCurrentItem");
            mCur.setAccessible(true);
            Object item = mCur.invoke(list);
            if (item == null) {
                return null;
            }
            Method mUrl = Class.forName("com.newin.nplayer.media.MediaPlayerItem")
                    .getMethod("getUrl");
            mUrl.setAccessible(true);
            Object u = mUrl.invoke(item);
            return (u == null) ? null : u.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object fieldOf(Object host, String name) {
        Class<?> cls = host.getClass();
        while (cls != null) {
            try {
                Field f = cls.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(host);
            } catch (Throwable ignored) {
                cls = cls.getSuperclass();
            }
        }
        return null;
    }

    private static double doubleField(Object host, String name) {
        // double 字段不能走 fieldOf（装箱路径不同），单独处理
        Class<?> cls = host.getClass();
        while (cls != null) {
            try {
                Field f = cls.getDeclaredField(name);
                f.setAccessible(true);
                return f.getDouble(host);
            } catch (Throwable ignored) {
                cls = cls.getSuperclass();
            }
        }
        return -1;
    }

    private static void logRect(View view, int w, int h, int rot) {
        State st = sStates.get(view);
        // ★ 去重必须放在反射之前。g0 每帧都调，一次反射 getMethod 在 4K 播放时
        //   是真能感觉到的开销（1.203 实测每秒 80+ 次）。
        String sig = w + "x" + h + "@" + rot;
        if (st != null && sig.equals(st.lastRectSig)) {
            return;
        }
        if (st != null) {
            st.lastRectSig = sig;
        }
        int vm = -1;
        try {
            Method g = view.getClass().getMethod("getScalingMode");
            Object o = g.invoke(view);
            if (o instanceof Integer) {
                vm = (Integer) o;
            }
        } catch (Throwable ignored) {
        }
        // 1.99：完整历史进环形缓冲（step 诊断文件导出，定位拉伸用）
        synchronized (sRectLog) {
            sRectLog.addLast("rect=" + w + "x" + h + " rot=" + rot
                    + " total=" + totalRot(st) + " mode=" + vm
                    + " container=" + view.getWidth() + "x" + view.getHeight());
            while (sRectLog.size() > 40) {
                sRectLog.removeFirst();
            }
        }
        log("g0 rect=" + w + "x" + h + " rot=" + rot
                + " mode=" + vm
                + " container=" + view.getWidth() + "x" + view.getHeight()
                + " raw=" + (st == null ? "?" : (st.rawW + "x" + st.rawH))
                + " aspect=" + String.format(java.util.Locale.US, "%.3f", h > 0 ? (double) w / h : 0)
                + " vs " + (st == null || st.rawH <= 0 ? "?"
                            : String.format(java.util.Locale.US, "%.3f", (double) st.rawW / st.rawH)));
    }

    private static void setSurfaceRotation(View host, int rot) {
        try {
            View sv = (View) fieldOf(host, "p"); // SurfaceView
            View tv = (View) fieldOf(host, "q"); // TextureView
            if (sv != null && sv.getRotation() != rot) {
                sv.setRotation(rot);
            }
            if (tv != null && tv.getRotation() != rot) {
                tv.setRotation(rot);
            }
            if (rot == 90 || rot == 270) {
                ensureNoClip(sv != null ? sv : tv, host);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 1.93 关键修复：旋转后的 surface 横向超出容器（2247 > 屏宽 1264），默认
     * clipChildren=true 的父容器把超出部分裁掉 → 可见区域只剩
     * min(容器宽, surface高) × min(容器高, surface高) = 1264x1264 正方形
     * （内容不变形、只是被裁，正是用户看到的"1:1"）。
     * 把 surface 的整条父链 setClipChildren(false) 解除裁剪。
     * 旋转后的 surface 仍只在自己的变换后边界内绘制，不会污染别处视图。
     */
    private static void ensureNoClip(View surface, View host) {
        try {
            View v = surface;
            while (v != null) {
                if (v instanceof android.view.ViewGroup) {
                    android.view.ViewGroup g = (android.view.ViewGroup) v;
                    if (g.getClipChildren()) {
                        g.setClipChildren(false);
                    }
                }
                if (v.getParent() == null) {
                    break;
                }
                Object p = v.getParent();
                v = (p instanceof View) ? (View) p : null;
            }
        } catch (Throwable ignored) {
        }
    }
}
