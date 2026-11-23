package com.nplayerlab.dv;

/**
 * 修补 nPlayer 对 TS 家族扩展名的 MIME 判定。
 *
 * <h3>为什么需要</h3>
 * nPlayer 的 {@code com.newin.nplayer.utils.Util.getMimeType(File)} 是这么实现的：
 *
 * <pre>
 * String ext = MimeTypeMap.getFileExtensionFromUrl(uri.toString());
 * String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
 * return mime;   // m2ts 时返回 null
 * </pre>
 *
 * <b>Android 系统的 MimeTypeMap 表里没有 {@code m2ts}。</b>
 * 所以点原盘里的 {@code 00001.m2ts} 会拿到 null，
 * 调用处（fragments/e、fragments/d）走 else 分支：
 *
 * <pre>
 * if (mime == null) { intent.setDataAndType(uri, 未知类型); }
 * </pre>
 *
 * 于是弹「媒体类型无效」。
 *
 * <h3>为什么补这三个</h3>
 * - {@code m2ts} / {@code m2t}：蓝光原盘 / AVCHD 的容器扩展名，系统表里没有
 * - {@code ts}：系统表里其实有（video/mp2t），但一并兜住更保险
 *
 * 这三者都是 MPEG-TS 封装，MIME 统一用 {@code video/mp2t}。
 *
 * <h3>为什么只补 MIME，不改扩展名白名单</h3>
 * {@code libnplayer.media.core.so} 里的视频扩展名白名单
 * （{@code mp4;mov;...;ts;mts;m2ts;...}）本来就包含 m2ts，
 * 所以「列表里能看到、能点」是正常的。缺的只是 MIME 这一环。
 */
public final class TsMime {

    private static final String TAG = "nplabdv";

    private TsMime() {
    }

    /**
     * smali 注入入口：给 getMimeType 的结果打补丁。
     *
     * <p>调用约定：smali 在原逻辑拿到 mime 之后调这里。
     * 如果原值是 null 且扩展名属于 TS 家族，返回 {@code video/mp2t}；
     * 否则原样返回。
     *
     * @param filePath 文件路径（用来取扩展名）
     * @param orig     原逻辑算出的 MIME，可能是 null
     * @return 修正后的 MIME
     */
    public static String fix(String filePath, String orig) {
        if (orig != null && orig.length() > 0) return orig;
        if (filePath == null) return orig;

        String lower = filePath.toLowerCase();
        int dot = lower.lastIndexOf('.');
        if (dot < 0) return orig;

        String ext = lower.substring(dot + 1);
        // 处理带查询串的情况（SMB/HTTP 路径偶尔带 ?xxx）
        int q = ext.indexOf('?');
        if (q >= 0) ext = ext.substring(0, q);

        if ("m2ts".equals(ext) || "m2t".equals(ext) || "ts".equals(ext)) {
            NpDvHook.trace("TsMime: " + ext + " -> video/mp2t");
            return "video/mp2t";
        }
        return orig;
    }
}
