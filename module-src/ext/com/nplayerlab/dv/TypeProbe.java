package com.nplayerlab.dv;

/**
 * 网络/本地列表点击时的类型判定诊断。
 *
 * <h3>为什么需要</h3>
 * 现象矛盾：{@code m2ts} 明明在 {@code Util.movieExtensionSet} 里
 * （白名单串 {@code ...;m2t;m2ts;m2v;...}），
 * 但点原盘里的 {@code 00001.m2ts} 却弹「媒体类型无效」。
 *
 * 要判断的链路：
 * <pre>
 * onItemClick(i, view)
 *   → h/b/g.l()  取路径
 *   → h/b/g.j()  取类型位掩码（Video=5）
 *   → 按类型分支：
 *        5  → makeMediaPlayerPlayList → NPlayerApplication.w   （流式）
 *        其他 → doActionView / openNetFile                     （下载）
 * </pre>
 *
 * 所以只要拿到 {@code (路径, 类型)} 这一对，就能判断它到底走了哪条。
 *
 * <h3>为什么放在 isMovie 而不是 onItemClick</h3>
 * {@code onItemClick} 有 620 条指令、11 个寄存器，插桩容易踩坏原逻辑。
 * {@code Util.isMovie(String)} 只判断一个扩展名，签名简单：
 * <pre>
 * public static boolean isMovie(String ext) {
 *     return movieExtensionSet.contains(ext);
 * }
 * </pre>
 * 在这里记录「扩展名 → 是否视频」，就能确认 m2ts 有没有被认成视频。
 */
public final class TypeProbe {

    private static final String TAG = "nplabdv";

    private TypeProbe() {
    }

    /**
     * 记录扩展名判定结果。
     *
     * @param ext  扩展名（不含点）
     * @param isVid 原始判定结果
     * @return 原样返回，不改变行为
     */
    public static boolean onMovie(String ext, boolean isVid) {
        // 只记 m2ts / m2t / ts 这几个关心的，避免刷屏
        if (ext != null) {
            String e = ext.toLowerCase();
            if (e.equals("m2ts") || e.equals("m2t") || e.equals("ts")
                    || e.equals("mts") || e.equals("tp") || e.equals("trp")) {
                NpDvHook.trace("TypeProbe: ext=" + e + " isMovie=" + isVid);
            }
        }
        return isVid;
    }

    /**
     * 记录点击时的路径与类型。
     *
     * @param path 文件路径 / URL
     * @param type j() 的类型位掩码
     */
    public static void onClick(String path, int type) {
        String p = path == null ? "null" : path;
        // 只关心视频类，或者路径里带 m2ts
        String lower = p.toLowerCase();
        if (type == 5 || lower.contains("m2ts") || lower.contains("m2t")
                || lower.endsWith(".ts")) {
            NpDvHook.trace("TypeProbe: click type=" + type + " path=" + p);
        }
    }
}
