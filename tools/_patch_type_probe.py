"""类型判定诊断探针。

背景：m2ts 在 Util.movieExtensionSet 的白名单串里（...;m2t;m2ts;m2v;...），
但点 SMB 上原盘的 00001.m2ts 却弹「媒体类型无效」。

要确认的链路：
    onItemClick(i, view)
      -> h/b/g.l()  取路径
      -> h/b/g.j()  取类型位掩码（Video=5）
      -> 按类型分支：5 -> makeMediaPlayerPlayList -> NPlayerApplication.w（流式）
                     其他 -> doActionView / openNetFile（下载）

两个观察点分属不同 dex：
    Util.isMovie      -> classes1（smali_dir）
    fragments/e       -> classes2（smali-vv2）
所以拆成两个函数，各自在对应 dex 装配前调用。
"""


def _probe_movie(smali_dir):
    """注入 Util.isMovie 探针：扩展名有没有被认成视频。"""
    NL = chr(10)
    p1 = os.path.join(smali_dir, "com/newin/nplayer/utils/Util.smali")
    if not os.path.exists(p1):
        print("  [probe] 找不到 Util.smali")
        return False
    src = open(p1, "r", encoding="utf-8").read()
    if "PATCH-TYPEPROBE-MOVIE" in src:
        print("  [probe] isMovie 探针已存在")
        return True

    sig = ".method public static isMovie(Ljava/lang/String;)Z"
    k = src.find(sig)
    if k < 0:
        print("  [probe] 未找到 isMovie")
        return False
    kend = src.find(".end method", k)
    body = src[k:kend]

    # 扩寄存器 2 -> 3：p0 变 v2，腾出 v1 备份扩展名
    body = body.replace(".registers 2", ".registers 3", 1)
    hdr = body.find(".registers 3")
    ins = body.find(NL, hdr) + 1
    body = body[:ins] + (
        "    # [PATCH-TYPEPROBE-MOVIE] 备份扩展名" + NL +
        "    move-object v1, p0" + NL + NL
    ) + body[ins:]

    probe = (
        "    # [PATCH-TYPEPROBE-MOVIE] 记录判定结果" + NL +
        "    invoke-static {v1, p0}, Lcom/nplayerlab/dv/TypeProbe;->"
        "onMovie(Ljava/lang/String;Z)Z" + NL +
        "    move-result p0" + NL + NL
    )

    # 两个分支各有一个 "return p0"，分别插桩
    out = []
    pos = 0
    cnt = 0
    while True:
        r = body.find("    return p0", pos)
        if r < 0:
            out.append(body[pos:])
            break
        out.append(body[pos:r])
        out.append(probe)
        out.append("    return p0")
        pos = r + len("    return p0")
        cnt += 1
    body = "".join(out)

    src = src[:k] + body + src[kend:]
    open(p1, "w", encoding="utf-8", newline=NL).write(src)
    print("  [probe] 已注入 isMovie 探针（%d 处 return）" % cnt)
    return True


def _probe_click(smali_vv2_dir):
    """注入 onItemClick 探针：点击时的 (路径, 类型)。"""
    NL = chr(10)
    p2 = os.path.join(smali_vv2_dir, "com/newin/nplayer/fragments/e.smali")
    if not os.path.exists(p2):
        print("  [probe] 找不到 fragments/e.smali（classes2），跳过点击探针")
        return False
    src = open(p2, "r", encoding="utf-8").read()
    if "PATCH-TYPEPROBE-CLICK" in src:
        print("  [probe] 点击探针已存在")
        return True

    sig = ".method public onItemClick(ILandroid/view/View;)V"
    k = src.find(sig)
    if k < 0:
        print("  [probe] 未找到 onItemClick")
        return False
    kend = src.find(".end method", k)
    body = src[k:kend]

    # 此时 v5 = 路径(l() 结果)，p1 = 类型(j() 结果)
    anchor = "invoke-virtual {v0}, Lcom/newin/nplayer/h/b/g;->j()I"
    ai = body.find(anchor)
    if ai < 0:
        print("  [probe] onItemClick 里未找到 j() 调用")
        return False
    mr = body.find("move-result p1", ai)
    if mr < 0:
        print("  [probe] 未找到 move-result p1")
        return False
    ins_at = body.find(NL, mr) + 1

    body = body[:ins_at] + (
        "    # [PATCH-TYPEPROBE-CLICK] 记录 (路径, 类型)" + NL +
        "    invoke-static {v5, p1}, Lcom/nplayerlab/dv/TypeProbe;->"
        "onClick(Ljava/lang/String;I)V" + NL + NL
    ) + body[ins_at:]

    src = src[:k] + body + src[kend:]
    open(p2, "w", encoding="utf-8", newline=NL).write(src)
    print("  [probe] 已注入 onItemClick 点击探针")
    return True


def patch_type_probe(smali_dir):
    """classes1：只注入 isMovie 探针。"""
    return _probe_movie(smali_dir)


def patch_type_probe_click(smali_vv2_dir):
    """classes2：只注入 onItemClick 探针。"""
    return _probe_click(smali_vv2_dir)
