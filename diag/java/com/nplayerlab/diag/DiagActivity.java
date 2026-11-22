package com.nplayerlab.diag;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Gravity;
import android.widget.HorizontalScrollView;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * nplayer-lab 诊断器（EAC3 / Dolby Vision 前置取证）
 *
 * 目标：不依赖猜，回答三个问题——
 *   1. 这台机器的系统 MediaCodec 到底有没有 audio/eac3 解码器？
 *   2. 有没有 video/dolby-vision（DV）解码器，支持哪些 profile？
 *   3. 声明的解码器能不能真的 createDecoderByType 起来（声明 ≠ 可用）？
 *
 * 判定逻辑：
 *   - 若 eac3 解码器「不存在」→ nPlayer 走 AndroidMediaCodecAudioDecoder 必然失败，
 *     问题在「是否回退到 FFmpegAudioDecoder」，而不是「FFmpeg 有没有编 eac3」。
 *   - 若 eac3 解码器「声称存在但 create 失败」→ 是权限/实例数/实现缺失问题。
 *   - 若 eac3 解码器「存在且可用」→ nPlayer 无声另有原因（直通/渲染器/轨道选择）。
 *
 * 报告同时写入 Download/nplayer-lab-diag.txt，并可直接在屏幕上看。
 */
public class DiagActivity extends Activity {

    /** 关心的 MIME。nPlayer 的 AndroidMediaCodecAudioDecoder 支持表 + DV 全集。 */
    private static final String[] AUDIO_MIMES = {
            "audio/eac3", "audio/ac3", "audio/truehd", "audio/dts", "audio/dtshd",
            "audio/mpeg", "audio/mp4a-latm", "audio/flac", "audio/opus", "audio/vorbis"
    };
    private static final String[] VIDEO_MIMES = {
            "video/dolby-vision", "video/dvhe", "video/dvh1", "video/av01",
            "video/hevc", "video/avc", "video/x-vnd.on2.vp9"
    };

    private final StringBuilder sb = new StringBuilder();
    private TextView tv;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);

        tv = new TextView(this);
        tv.setTextSize(11f);
        tv.setPadding(24, 24, 24, 24);
        tv.setTextIsSelectable(true);
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.addView(sv);
        setContentView(hsv);

        try {
            collect();
        } catch (Throwable t) {
            line("!! 采集异常: " + t);
        }

        tv.setText(sb.toString());
        String path = persist(sb.toString());
        if (path != null) {
            tv.append("\n\n=== 已写入: " + path + " ===");
        }
    }

    private void line(String s) {
        sb.append(s).append('\n');
    }

    private void head(String s) {
        sb.append('\n').append("========== ").append(s).append(" ==========").append('\n');
    }

    // ------------------------------------------------------------------ 采集

    private void collect() {
        line("nplayer-lab diag  " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .format(new Date()));

        head("设备");
        line("厂商/型号 : " + Build.MANUFACTURER + " / " + Build.MODEL);
        line("品牌/设备 : " + Build.BRAND + " / " + Build.DEVICE);
        line("SoC       : " + safe(Build.SOC_MANUFACTURER) + " " + safe(Build.SOC_MODEL));
        line("Android   : " + Build.VERSION.RELEASE + "  (SDK " + Build.VERSION.SDK_INT + ")");
        line("ABI       : " + String.join(",", Build.SUPPORTED_ABIS));
        line("页大小    : " + pageSize() + " bytes " + (pageSize() >= 16384 ? "(16KB ok)" : ""));

        head("HDR / Dolby Vision 能力（系统声明）");
        hdrCaps();

        head("音频解码器（系统 MediaCodec）");
        for (String m : AUDIO_MIMES) probe(m);

        head("视频 / DV 解码器（系统 MediaCodec）");
        for (String m : VIDEO_MIMES) probe(m);

        head("全部含 dolby / dv / eac3 关键字的编解码器");
        listMatching();

        head("结论提示");
        verdict();
    }

    /** 单个 MIME 三重判定：列表声明 / findDecoderForFormat / createDecoderByType。 */
    private void probe(String mime) {
        line("--- " + mime);

        // 1) MediaCodecList 全量里声明了哪些（含 name 与是否硬件加速）
        List<String> declared = new ArrayList<>();
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.ALL_CODECS);
            for (MediaCodecInfo ci : list.getCodecInfos()) {
                if (ci.isEncoder()) continue;
                for (String t : ci.getSupportedTypes()) {
                    if (mime.equalsIgnoreCase(t)) {
                        declared.add(ci.getName() + (ci.isHardwareAccelerated() ? " [HW]" : " [SW]")
                                + (ci.isSoftwareOnly() ? " [SW-only]" : ""));
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            line("    列表枚举失败: " + t);
        }
        line("    声明: " + (declared.isEmpty() ? "无" : declared.size() + " 个"));
        for (String d : declared) line("      · " + d);

        // 2) findDecoderForFormat（现代 API）
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                MediaFormat f = new MediaFormat();
                f.setString(MediaFormat.KEY_MIME, mime);
                String name = new MediaCodecList(MediaCodecList.ALL_CODECS)
                        .findDecoderForFormat(f);
                line("    findDecoderForFormat: " + (name == null ? "null" : name));
            } catch (Throwable t) {
                line("    findDecoderForFormat 异常: " + t);
            }
        }

        // 3) 真的创建一次（唯一可靠的「可用」判据）
        MediaCodec c = null;
        try {
            c = MediaCodec.createDecoderByType(mime);
            String got = c.getName();
            line("    createDecoderByType: OK -> " + got);
            // 没声明却创建成功，且拿到的是别的解码器 → 厂商伪装。
            if (declared.isEmpty()) {
                line("      !! 未声明但创建成功，实际落到 " + got + "（厂商伪装，可用）");
            }
        } catch (Throwable t) {
            line("    createDecoderByType: 失败 -> " + t.getClass().getSimpleName()
                    + ": " + t.getMessage());
        } finally {
            if (c != null) {
                try { c.release(); } catch (Throwable ignored) { }
            }
        }
    }

    /** 全量扫一遍，把名字或类型里带 dolby/dv/eac3/ac3/truehd 的挑出来。 */
    private void listMatching() {
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.ALL_CODECS);
            int total = 0;
            for (MediaCodecInfo ci : list.getCodecInfos()) {
                if (ci.isEncoder()) continue;
                total++;
                String name = ci.getName().toLowerCase(Locale.US);
                StringBuilder types = new StringBuilder();
                for (String t : ci.getSupportedTypes()) {
                    types.append(t).append(' ');
                }
                String tl = types.toString().toLowerCase(Locale.US);
                if (name.contains("dolby") || name.contains("dolby-vision")
                        || name.contains("dv") || tl.contains("eac3")
                        || tl.contains("ac3") || tl.contains("truehd")
                        || tl.contains("dolby-vision") || tl.contains("dvhe")) {
                    line("  " + ci.getName());
                    line("      types: " + types.toString().trim());
                    line("      " + (ci.isHardwareAccelerated() ? "HW" : "SW")
                            + (ci.isSoftwareOnly() ? " SW-only" : ""));
                }
            }
            line("（解码器总数: " + total + "）");
        } catch (Throwable t) {
            line("  扫描失败: " + t);
        }
    }

    @SuppressWarnings("deprecation")
    private void hdrCaps() {
        try {
            Display d = getWindowManager().getDefaultDisplay();
            DisplayMetrics dm = new DisplayMetrics();
            d.getRealMetrics(dm);
            line("屏幕      : " + dm.widthPixels + "x" + dm.heightPixels
                    + " @" + dm.densityDpi + "dpi");

            Display.HdrCapabilities hc = d.getHdrCapabilities();
            int[] types = (hc == null) ? new int[0] : hc.getSupportedHdrTypes();
            StringBuilder s = new StringBuilder();
            for (int t : types) {
                switch (t) {
                    case 1: s.append("DOLBY_VISION "); break;
                    case 2: s.append("HDR10 "); break;
                    case 3: s.append("HLG "); break;
                    case 4: s.append("HDR10+ "); break;
                    default: s.append("type").append(t).append(' '); break;
                }
            }
            line("HDR types : " + (s.length() == 0 ? "无" : s.toString().trim()));
            if (hc != null) {
                // HdrCapabilities 没有 frame-average 的 getter，只有这三个。
                line("亮度范围  : max=" + hc.getDesiredMaxLuminance()
                        + " min=" + hc.getDesiredMinLuminance()
                        + " avg=" + hc.getDesiredMaxAverageLuminance());
            }
        } catch (Throwable t) {
            line("HDR 查询失败: " + t);
        }

        // DV 的 profile 支持要看 codec 详情，这里列 dolby-vision 的 profileLevels
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.ALL_CODECS);
            for (MediaCodecInfo ci : list.getCodecInfos()) {
                if (ci.isEncoder()) continue;
                for (String t : ci.getSupportedTypes()) {
                    if (!"video/dolby-vision".equalsIgnoreCase(t)) continue;
                    line("DV 解码器 : " + ci.getName());
                    MediaCodecInfo.CodecCapabilities cap = ci.getCapabilitiesForType(t);
                    Set<String> ps = new LinkedHashSet<>();
                    for (MediaCodecInfo.CodecProfileLevel pl : cap.profileLevels) {
                        ps.add("0x" + Integer.toHexString(pl.profile));
                    }
                    line("    profiles: " + ps);
                }
            }
        } catch (Throwable t) {
            line("DV profile 查询失败: " + t);
        }
    }

    // ------------------------------------------------------------------ 判定

    private void verdict() {
        boolean eac3Declared = isDeclared("audio/eac3");
        String eac3Name = creatableName("audio/eac3");
        boolean eac3Creatable = eac3Name != null;
        line("audio/eac3  声明=" + eac3Declared + "  可创建=" + eac3Creatable
                + (eac3Name != null ? "  (" + eac3Name + ")" : ""));

        boolean dvDeclared = isDeclared("video/dolby-vision");
        String dvActualName = creatableName("video/dolby-vision");
        boolean dvCreatable = dvActualName != null;
        line("video/dolby-vision 声明=" + dvDeclared + "  可创建=" + dvCreatable
                + (dvActualName != null ? "  (" + dvActualName + ")" : ""));

        // DV 的「假成功」判定：MIME 没声明，却创建出了 HEVC 解码器。
        // 说明厂商把 DV 塞进 HEVC 解码器，framework 不单独注册 MIME —— 这是能用的。
        boolean dvMasquerade = !dvDeclared && dvCreatable
                && dvActualName != null && dvActualName.toLowerCase(Locale.US).contains("hevc");
        if (dvMasquerade) {
            line("检测: DV MIME 未声明但落到 HEVC 解码器 → 厂商侧 DV 硬解可用（伪装型）");
        }

        sb.append('\n');
        if (!eac3Declared && !eac3Creatable) {
            line("【EAC3】系统完全没有 audio/eac3 解码器（声明无、创建 NAME_NOT_FOUND）。");
            line("  → nPlayer 的 AndroidMediaCodecAudioDecoder 必失败；");
            line("  → 关键变成「它有没有回退到 FFmpegAudioDecoder」。");
            line("  → 下一步做 nPlayer 内的 native 侧日志，确认走没走到软解。");
        } else if (!eac3Declared && eac3Creatable) {
            line("【EAC3】★ MIME 未声明但能创建（" + eac3Name + "）—— 与 DV 同款伪装。");
            line("  → 让 nPlayer 用原 MIME 请求即可，不用软解。");
        } else if (eac3Declared && !eac3Creatable) {
            line("【EAC3】声明有解码器但创建失败 —— 实现/实例/权限问题。");
            line("  → 试 stop 掉占用实例后重测；若仍失败，仍需软解兜底。");
        } else {
            line("【EAC3】系统解码器可用（" + eac3Name + "）。nPlayer 无声另有原因：");
            line("  → 查直通(spdifOutput)是否被开、音频渲染器、音轨选择逻辑。");
        }

        sb.append('\n');
        if (!dvDeclared && !dvCreatable) {
            line("【DV】系统既没声明、也创建不出 video/dolby-vision 解码器。");
            line("  → 这台机器没有 DV 硬解通路，nPlayer 里做什么都没用。");
            line("  → DV Profile 5 无解；P8.x 只能靠 HEVC 基础层 + HDR10 兼容层。");
        } else if (!dvDeclared && dvCreatable) {
            // ★ 最有价值的情况：MIME 未声明，但厂商 codec 实际接得住。
            // 实测在 SM8650 上 createDecoderByType("video/dolby-vision") 会返回
            // c2.qti.hevc.decoder —— 高通把 DV 塞进 HEVC 解码器，只在 framework
            // 层不给 DV 单独注册 MIME。这种机器 DV 硬解是能用的。
            line("【DV】★ MIME 未声明，但能创建出解码器（" + dvActualName + "）。");
            line("  → 厂商把 DV 能力塞在 HEVC 解码器里，framework 不单独注册 MIME。");
            line("  → 这意味着：只要让 nPlayer 用 video/dolby-vision 去建解码器，");
            line("     DV Profile 5 大概率能正常出图。这是可做的。");
            line("  → 落地方式：native 层 hook AMediaCodec_createDecoderByType，");
            line("    检测到 DV 片源（dvcC/dvvC box）时把 MIME 改写成 video/dolby-vision。");
        } else if (dvDeclared && !dvCreatable) {
            line("【DV】声明有但创建失败，可能是被系统播放器独占或厂商限制。");
        } else {
            line("【DV】系统 DV 解码器完整可用（" + dvActualName + "）。");
            line("  → nPlayer 缺的只是 MIME，改造价值最高。");
        }
    }

    private boolean isDeclared(String mime) {
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.ALL_CODECS);
            for (MediaCodecInfo ci : list.getCodecInfos()) {
                if (ci.isEncoder()) continue;
                for (String t : ci.getSupportedTypes()) {
                    if (mime.equalsIgnoreCase(t)) return true;
                }
            }
        } catch (Throwable ignored) { }
        return false;
    }

    private boolean isCreatable(String mime) {
        return creatableName(mime) != null;
    }

    /** 创建成功就返回解码器名，失败返回 null。判定需要这个名字。 */
    private String creatableName(String mime) {
        MediaCodec c = null;
        try {
            c = MediaCodec.createDecoderByType(mime);
            return c == null ? null : c.getName();
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) try { c.release(); } catch (Throwable ignored) { }
        }
    }

    // ------------------------------------------------------------------ 输出

    private long pageSize() {
        try {
            return android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE);
        } catch (Throwable t) {
            return -1;
        }
    }

    private static String safe(String s) {
        return s == null || s.isEmpty() ? "?" : s;
    }

    /** 写 Download。Q+ 走 MediaStore，28 走直写。 */
    private String persist(String text) {
        String name = "nplayer-lab-diag.txt";
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                cv.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = getContentResolver()
                        .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) return null;
                OutputStream os = getContentResolver().openOutputStream(uri);
                if (os == null) return null;
                os.write(text.getBytes(StandardCharsets.UTF_8));
                os.close();
                return "Download/" + name;
            }
            File f = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), name);
            FileOutputStream fos = new FileOutputStream(f);
            fos.write(text.getBytes(StandardCharsets.UTF_8));
            fos.close();
            return f.getAbsolutePath();
        } catch (Throwable t) {
            // 兜底：私有目录（无权限时也能拿到）
            try {
                File f = new File(getExternalFilesDir(null), name);
                FileOutputStream fos = new FileOutputStream(f);
                fos.write(text.getBytes(StandardCharsets.UTF_8));
                fos.close();
                return f.getAbsolutePath();
            } catch (Throwable t2) {
                return null;
            }
        }
    }
}
