def patch_ts_mime(smali_dir):
    """修 nPlayer 对 m2ts/m2t/ts 的 MIME 判定。

    根因：Util.getMimeType(File) 走 Android 的 MimeTypeMap，
    而系统表里没有 m2ts -> 返回 null -> 调用处走 else 分支
    -> setDataAndType(uri, 未知类型) -> 弹「媒体类型无效」。

    做法：在原方法开头把 File 路径存进 v1，结尾 return 前调
    TsMime.fix(路径, 原mime)。寄存器从 2 扩到 3（p0 变 v2，腾出 v0/v1）。
    """
    p = os.path.join(smali_dir, "com/newin/nplayer/utils/Util.smali")
    if not os.path.exists(p):
        print("  [ts] 找不到 Util.smali，跳过")
        return False
    src = open(p, "r", encoding="utf-8").read()
    if "PATCH-TSMIME" in src:
        print("  [ts] MIME 补丁已存在，跳过")
        return True

    sig = ".method public static getMimeType(Ljava/io/File;)Ljava/lang/String;"
    k = src.find(sig)
    if k < 0:
        print("  [ts] 未找到 getMimeType(File)，跳过")
        return False
    kend = src.find(".end method", k)
    body = src[k:kend]

    NL = chr(10)

    # 1) 扩寄存器 2 -> 3
    body = body.replace(".registers 2", ".registers 3", 1)

    # 2) 开头保存路径（扩寄存器后 p0 实际是 v2）
    prologue = (
        "    # [PATCH-TSMIME] 存下文件路径，供结尾修正 MIME 用" + NL +
        "    invoke-virtual {p0}, Ljava/io/File;->getPath()Ljava/lang/String;" + NL +
        "    move-result-object v1" + NL +
        NL
    )
    hdr = body.find(".registers 3")
    ins = body.find(NL, hdr) + 1
    body = body[:ins] + prologue + body[ins:]

    # 3) return 前调修正
    tail = (
        "    # [PATCH-TSMIME] 修正 TS 家族 MIME（安卓系统表里没有 m2ts）" + NL +
        "    invoke-static {v1, p0}, Lcom/nplayerlab/dv/TsMime;->fix(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;" + NL +
        "    move-result-object p0" + NL +
        NL
    )
    ri = body.rfind("    return-object p0")
    if ri < 0:
        print("  [ts] 未找到 return-object p0，跳过")
        return False
    body = body[:ri] + tail + body[ri:]

    src = src[:k] + body + src[kend:]
    open(p, "w", encoding="utf-8", newline=NL).write(src)
    print("  [ts] 已注入 MIME 修正（getMimeType）")
    return True
