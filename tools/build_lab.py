"""nplayer-lab 构建：在 1.117 稳定版基础上，只注入 EAC3 音频探针。

## 为什么从 1.117 的产物出发，而不是从官方原版重来

稳定版 1.117 已经验证可用（旋转、授权、通知、硬解判定都通过），
本实验只关心音频，没必要重做一遍那堆补丁。
所以直接拿 1.117 的 dist APK 当底座，只往里塞一个 AudioProbe。

## 塞什么

在 `PlayerServiceV2$c.onAudioStreamChanged(MediaPlayer,int)` 入口插一句：

    invoke-static {p1, p2}, Lext/AudioProbe;->onAudio(Ljava/lang/Object;I)V

它会打三样东西（native 层不写 logcat，只能从 Java 层看）：
  · getTrackInfo() 每条音轨的 name / enabled / MediaFormat
  · getSelectedAudioStreamIndex() / isSPDIFOutput() / getDecoderType()
  · 这三个值正好是 K0() 判断要不要弹「此编码解码器不受支持」的输入

## 为什么不做换库

1.118 换过库、失败了。本次复核发现那次换库**丢了 319 个导出符号、含全部 BZip2**，
实验环境本身就是坏的，结论不可信。
原厂库已经完整包含 eac3 解码器且已注册，先查清「为什么没用上」比换库有意义。

用法：
    python tools/build_lab.py build
    python tools/build_lab.py verify
"""
import io
import os
import re
import shutil
import subprocess
import sys
import zipfile

for _s in (sys.stdout, sys.stderr):
    try:
        _s.reconfigure(encoding='utf-8', errors='replace')
    except Exception:
        pass

LAB = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
NP = r'D:/Documents/vibe_coding/nplayer'

# 底座：1.117 正式版
BASE_APK = os.path.join(NP, 'dist', 'nplayer-1.117.apk')
WORK = os.path.join(LAB, 'build', 'lab')
DIST = os.path.join(LAB, 'out')

SDK = r'C:/Users/luoji/.workbuddy/binaries/android-sdk'
BUILD_TOOLS = os.path.join(SDK, 'build-tools', '36.0.0')
ANDROID_JAR = os.path.join(SDK, 'platforms', 'android-34', 'android.jar')
JAVA_HOME = r'C:/Users/luoji/.workbuddy/binaries/java/jdk-17.0.2'
JAVA = os.path.join(JAVA_HOME, 'bin', 'java.exe')
D8 = os.path.join(BUILD_TOOLS, 'd8.bat')
ZIPALIGN = os.path.join(BUILD_TOOLS, 'zipalign.exe')
APKSIGNER = os.path.join(BUILD_TOOLS, 'apksigner.bat')
KEYSTORE = os.path.join(SDK, 'debug.keystore')
KS_PASS = 'android'
KS_ALIAS = 'androiddebugkey'

tools_dir = os.path.join(NP, '.tools')
BAKSMALI = os.path.join(tools_dir, 'baksmali.jar')
SMALI = os.path.join(tools_dir, 'smali.jar')

EXT_SRC = os.path.join(LAB, 'module-src', 'ext')

OUT_NAME = "nplayer-lab-1.213.apk" if '--release' not in sys.argv else "nplayer-lab-1.213-release.apk" if '--release' not in sys.argv else "nplayer-lab-1.213-release.apk"
MOD_VER = "1.213-lab"

# 要打的 so（内外层路径相同）
SO_TARGET = 'lib/arm64-v8a/libffmpeg.so'

# release 模式：不注入任何诊断（AudioProbe / onG0 / selectTrack 观察点）
RELEASE = '--release' in sys.argv

# 注入点：PlayerServiceV2.l0(MediaPlayer)
#
# 为什么选它，而不是 onAudioStreamChanged：
#   · onAudioStreamChanged 在 PlayerServiceV2$c（内部类），**在 classes2.dex**，
#     而 PlayerServiceV2 本体在 classes.dex —— 两个 dex 分开，注入要处理两处。
#   · l0() 就在 classes.dex 的 PlayerServiceV2 里，且它正是「音频直通/解码器判定」
#     的执行点：里面读 getDecoderType()==1，再逐条音轨比对 AC3/EAC3/TRUEHD/DTS
#     去决定 setSPDIFOutput。这正是我想观测的那段逻辑。
#
# 参数：p0 = PlayerServiceV2(this)，p1 = MediaPlayer
PROBE_CLASS = 'com/newin/nplayer/PlayerServiceV2.smali'
PROBE_METHOD = '.method private l0(Lcom/newin/nplayer/media/MediaPlayer;)V'
PROBE_PATCH = '''
    # [PATCH-AUDIOPROBE] 打印音轨与解码器状态（只读，不影响播放）
    invoke-static {p1}, Lext/AudioProbe;->onAudio(Ljava/lang/Object;)V
'''


def sh(cmd, **kw):
    print('  $', ' '.join(str(c) for c in cmd)[:200])
    env = dict(os.environ)
    env['JAVA_HOME'] = JAVA_HOME
    env['PATH'] = os.path.join(JAVA_HOME, 'bin') + os.pathsep + env.get('PATH', '')
    r = subprocess.run(cmd, capture_output=True, env=env, **kw)
    out = (r.stdout or b'').decode('utf-8', 'replace')
    err = (r.stderr or b'').decode('utf-8', 'replace')
    if r.returncode != 0:
        print('  !! failed rc=%d' % r.returncode)
        for tag, s in (('stdout', out), ('stderr', err)):
            if s.strip():
                print('  %s: %s' % (tag, s[-3000:]))
        raise SystemExit(1)
    return out


def read_zip_entry(zf_path, name):
    import zipfile
    with zipfile.ZipFile(zf_path) as z:
        return z.read(name)


INNER_ENTRY = 'assets/lspatch/origin.apk'


def find_newin_dex(inner_apk_bytes):
    """在**内层** origin.apk 里找到含 PlayerServiceV2 的 dex。

    注意：1.117 是 LSPatch 双层包，外层 classes.dex 只有 12KB（loader），
    真正的 nPlayer 在 assets/lspatch/origin.apk 里。改错层等于白干。
    """
    import zipfile
    import io
    with zipfile.ZipFile(io.BytesIO(inner_apk_bytes)) as z:
        names = [n for n in z.namelist() if re.match(r'classes\d*\.dex$', n)]
        for n in names:
            if b'PlayerServiceV2' in z.read(n):
                return n
    raise SystemExit('内层没找到含 PlayerServiceV2 的 dex')


def build_ext_dex():
    cls = os.path.join(WORK, 'ext-classes')
    dexdir = os.path.join(WORK, 'ext-dex')
    os.makedirs(os.path.join(cls, 'ext'), exist_ok=True)
    os.makedirs(dexdir, exist_ok=True)
    # 清残留，避免 d8 打进上一轮的类
    for f in os.listdir(os.path.join(cls, 'ext')):
        if f.endswith('.class'):
            os.remove(os.path.join(cls, 'ext', f))
    srcs = [os.path.join(EXT_SRC, f) for f in ('AudioProbe.java', 'RotExt.java')]
    if RELEASE:
        # release 不编 AudioProbe（诊断类），只留 RotExt
        srcs = [os.path.join(EXT_SRC, 'RotExt.java')]
    sh([os.path.join(JAVA_HOME, 'bin', 'javac.exe'), '-encoding', 'UTF-8',
        '-source', '8', '-target', '8', '-bootclasspath', ANDROID_JAR,
        '-d', cls] + srcs)
    classes = [os.path.join(cls, 'ext', f) for f in os.listdir(os.path.join(cls, 'ext'))
               if f.endswith('.class')]
    print('  ext classes:', len(classes))
    sh([D8, '--min-api', '28', '--lib', ANDROID_JAR, '--output', dexdir] + classes)
    return open(os.path.join(dexdir, 'classes.dex'), 'rb').read()


def find_dex_with(inner_bytes, needle, label):
    with zipfile.ZipFile(io.BytesIO(inner_bytes)) as z:
        names = sorted(n for n in z.namelist() if re.match(r'classes\d*\.dex$', n))
        for n in names:
            if needle in z.read(n):
                return n
    raise SystemExit('内层没找到含 %s 的 dex' % label)


def _dex_defined_classes(d):
    """解析 dex 的 class_defs，返回该 dex **定义**的全部类名（Lxxx; 形式）。

    为什么不能用 `b'Lext/RotExt;' in dex_bytes` 判断归属：
    那只说明这个 dex **引用了**该类（比如别的类 invoke-static 它），
    不代表定义在这里。踩过一次：classes2 只是引用，真正定义在 classes3。
    """
    import struct
    string_ids_size = struct.unpack_from('<I', d, 0x38)[0]
    string_ids_off = struct.unpack_from('<I', d, 0x3c)[0]
    type_ids_off = struct.unpack_from('<I', d, 0x44)[0]
    class_defs_size = struct.unpack_from('<I', d, 0x60)[0]
    class_defs_off = struct.unpack_from('<I', d, 0x64)[0]

    def getstr(idx):
        off = struct.unpack_from('<I', d, string_ids_off + idx * 4)[0]
        p = off
        while d[p] & 0x80:
            p += 1
        p += 1
        e = d.index(b'\0', p)
        return d[p:e]

    out = []
    for i in range(class_defs_size):
        class_idx = struct.unpack_from('<I', d, class_defs_off + i * 32)[0]
        type_idx = struct.unpack_from('<I', d, type_ids_off + class_idx * 4)[0]
        out.append(getstr(type_idx))
    return out


def find_dex_defining(inner_bytes, class_name):
    """找出**定义**了 class_name 的 dex。"""
    with zipfile.ZipFile(io.BytesIO(inner_bytes)) as z:
        names = sorted(n for n in z.namelist() if re.match(r'classes\d*\.dex$', n))
        for n in names:
            d = z.read(n)
            if class_name in _dex_defined_classes(d):
                return n
    raise SystemExit('没有任何 dex 定义 %s' % class_name.decode())


def strip_and_rebuild_dex(inner_bytes, dex_name, drop_prefixes):
    """从指定 dex 里删掉给定的类文件，然后重新打包。

    为什么必须删：RotExt 在 classes2.dex 里有一份旧实现（1.117 的 8s 超时版本），
    我们把新版编进 classes4.dex。两个同名类共存时，**ART 会按 dex 顺序取先找到的**，
    classes2 在 classes4 之前 → 实际生效的仍是旧的 8s 超时版本，改动完全白做。

    做法：baksmali 反汇编 → 删 smali 文件 → smali 重打。
    只删不增，不会破坏其他类。
    """
    print('  反汇编 %s 准备删旧类' % dex_name)
    with zipfile.ZipFile(io.BytesIO(inner_bytes)) as z:
        dex = z.read(dex_name)

    sdir = os.path.join(WORK, 'strip-' + dex_name.replace('.', '_'))
    if os.path.isdir(sdir):
        shutil.rmtree(sdir, ignore_errors=True)
    os.makedirs(sdir, exist_ok=True)
    tmp = os.path.join(WORK, 'strip-tmp.dex')
    open(tmp, 'wb').write(dex)
    sh([JAVA, '-Xmx4g', '-jar', BAKSMALI, 'disassemble', tmp, '-o', sdir])

    removed = []
    for root, _, files in os.walk(sdir):
        for f in files:
            if not f.endswith('.smali'):
                continue
            full = os.path.join(root, f)
            rel = os.path.relpath(full, sdir).replace('\\', '/')
            for pre in drop_prefixes:
                if rel.startswith(pre):
                    os.remove(full)
                    removed.append(rel)
                    break
    if not removed:
        print('  !! 没删到任何类，检查前缀:', drop_prefixes)
        raise SystemExit('删类失败')
    print('  删除', len(removed), '个 smali:', removed[:5])

    outdex = os.path.join(WORK, 'stripped.dex')
    if os.path.exists(outdex):
        os.remove(outdex)
    sh([JAVA, '-Xmx4g', '-jar', SMALI, 'assemble', '--api', '28', sdir, '-o', outdex])
    nd = open(outdex, 'rb').read()
    print('  %s: %d -> %d bytes' % (dex_name, len(dex), len(nd)))
    return nd


def patch_select_track(smali_dir):
    """MediaPlayer.selectTrack(int) 入口记录调用（1.207）。

    MediaPlayer.selectTrack 只是转发 iMediaPlayer.selectTrack(i)，实现在 native。
    这里记录：谁调了、调的哪条、当时那条音轨 enabled 是什么。
    纯观察，不改变任何行为。
    """
    target = 'com/newin/nplayer/media/MediaPlayer.smali'
    p = os.path.join(smali_dir, target)
    if not os.path.exists(p):
        print('  [track] %s 不在，跳过' % target)
        return False
    src = open(p, 'r', encoding='utf-8').read()
    if 'PATCH-SELECTTRACK' in src:
        print('  [track] 已是补丁态，跳过')
        return True
    sig = '.method public selectTrack(I)V'
    i = src.find(sig)
    if i < 0:
        print('  [track] 未找到 %s，跳过' % sig)
        return False
    reg = src.find('.registers', i)
    j = src.find('\n', reg)
    inject = (
        '\n    # [PATCH-SELECTTRACK] 记录选轨调用（1.207，只读）\n'
        '    invoke-static {p0, p1}, Lext/AudioProbe;->onSelectTrack(Ljava/lang/Object;I)V\n'
    )
    new = src[:j + 1] + inject + src[j + 1:]
    open(p, 'w', encoding='utf-8', newline='\n').write(new)
    print('  [track] 已注入 selectTrack 观察点')
    return True


def patch_g0_force(smali_dir):
    """VideoViewV2.g0(IIZ)V 入口：记录原始 z，并把 z 强制改成 false。

    g0 的语义（1.8.0.7 反编译确认）：
        public void g0(int w, int h, boolean skip) {
            if (skip) return;              // ★ skip=true 直接跳过，沿用上次尺寸
            layoutParams.width = w;
            layoutParams.height = h;
            layoutParams.topMargin = (getHeight() - h) / 2;   // 自己会居中
            ...
        }

    横屏满屏的怀疑：从竖屏转横屏时上层传 skip=true，g0 什么都不做，
    画面沿用竖屏算出的 1440x601，被 SurfaceView 拉伸铺满 3168x1440。

    这个补丁做两件事：
      1. 把 p3(skip) 强制置 false，让每次都能重算
      2. 把原始 skip 值记进日志，确认上面那个怀疑对不对
    """
    target = 'com/newin/nplayer/media/widget/VideoViewV2.smali'
    p = os.path.join(smali_dir, target)
    if not os.path.exists(p):
        print('  [g0] %s 不在这个 dex，跳过' % target)
        return False
    src = open(p, 'r', encoding='utf-8').read()
    if 'PATCH-G0-FORCE' in src:
        print('  [g0] 已是补丁态，跳过')
        return True

    sig = '.method protected g0(IIZ)V'
    i = src.find(sig)
    if i < 0:
        print('  [g0] 未找到 %s，跳过' % sig)
        return False

    # 在 .registers 之后插入，此时 p3 还活着
    reg = src.find('.registers', i)
    j = src.find('\n', reg)
    # 需要把原始 z 传出去观察，再清零。用 v0 做临时（g0 原体第一个局部变量也是 v0，
    # 但这里在方法最开头，v0 还没被赋值，安全）。
    inject = (
        '\n    # [PATCH-G0-FORCE] 记录原始 skip 并强制 false（1.205）\n'
        '    invoke-static {p1, p2, p3}, Lext/RotExt;->onG0(IIZ)V\n'
        '\n'
        '    const/4 p3, 0x0\n'
    )
    new = src[:j + 1] + inject + src[j + 1:]
    open(p, 'w', encoding='utf-8', newline='\n').write(new)
    print('  [g0] 已注入：强制 skip=false + 记录原始值')
    return True


def patch_probe(smali_dir):
    p = os.path.join(smali_dir, PROBE_CLASS)
    if not os.path.exists(p):
        raise SystemExit('找不到 %s' % PROBE_CLASS)
    src = open(p, 'r', encoding='utf-8').read()
    if 'PATCH-AUDIOPROBE' in src:
        print('  [probe] 已存在，跳过')
        return
    i = src.find(PROBE_METHOD)
    if i < 0:
        raise SystemExit('找不到方法 %s' % PROBE_METHOD)
    # 在 .registers 行之后插入
    j = src.find('\n', src.find('.registers', i))
    if j < 0:
        raise SystemExit('.registers 行没找到')
    new = src[:j + 1] + PROBE_PATCH + src[j + 1:]
    open(p, 'w', encoding='utf-8', newline='\n').write(new)
    print('  [probe] 已注入 AudioProbe 调用')


def cmd_build():
    os.makedirs(WORK, exist_ok=True)
    os.makedirs(DIST, exist_ok=True)
    if not os.path.exists(BASE_APK):
        raise SystemExit('底座不存在: %s\n先确认 nplayer/dist/nplayer-1.117.apk 在' % BASE_APK)

    print('[1/7] 取出内层 origin.apk')
    inner_bytes = read_zip_entry(BASE_APK, INNER_ENTRY)
    print('  内层 %.1f MB' % (len(inner_bytes) / 1024.0 / 1024.0))

    print('[2/7] 定位含 PlayerServiceV2 的 dex（在内层）')
    dex_name = find_newin_dex(inner_bytes)
    print('  ->', dex_name)
    import io
    with zipfile.ZipFile(io.BytesIO(inner_bytes)) as z:
        dex = z.read(dex_name)

    # release 模式不注入 AudioProbe，所以没必要反汇编/重打 classes.dex：
    # baksmali/smali 往返虽然语义等价，但会改动字节（字符串池顺序、指令编码），
    # release 应保持原样。
    if RELEASE:
        print('[3/7] release 模式：不做 baksmali/smali 往返，classes.dex 原样保留')
        new_dex = dex
    else:
        print('[3/7] 反汇编')
        smali_dir = os.path.join(WORK, 'smali')

        if os.path.isdir(smali_dir):
            shutil.rmtree(smali_dir, ignore_errors=True)
        os.makedirs(smali_dir, exist_ok=True)
        tmpdex = os.path.join(WORK, 'tmp.dex')
        open(tmpdex, 'wb').write(dex)
        sh([JAVA, '-Xmx4g', '-jar', BAKSMALI, 'disassemble', tmpdex, '-o', smali_dir])

        print('[4/7] 注入 AudioProbe')
        patch_probe(smali_dir)

        print('[5/7] 重打 dex + 编译 ext dex')
        outdex = os.path.join(WORK, 'patched.dex')
        if os.path.exists(outdex):
            os.remove(outdex)
        sh([JAVA, '-Xmx4g', '-jar', SMALI, 'assemble', '--api', '28', smali_dir, '-o', outdex])
        new_dex = open(outdex, 'rb').read()
        print('  %s: %d -> %d bytes' % (dex_name, len(dex), len(new_dex)))

    # ★ 1.205：VideoViewV2 在另一个 dex（classes2），g0 的 skip 强制要在那边改。
    #   做法：反汇编那个 dex → 注入 g0 → 重打，和 PlayerServiceV2 那轮分开处理。
    vv2_dex = find_dex_defining(inner_bytes, b'Lcom/newin/nplayer/media/widget/VideoViewV2;')
    g0_dex = None
    g0_new_dex = None
    if vv2_dex != dex_name:
        print('  VideoViewV2 在 %s，单独反汇编注入 g0' % vv2_dex)
        with zipfile.ZipFile(io.BytesIO(inner_bytes)) as z:
            vv2_raw = z.read(vv2_dex)
        vdir = os.path.join(WORK, 'smali-vv2')
        if os.path.isdir(vdir):
            shutil.rmtree(vdir, ignore_errors=True)
        os.makedirs(vdir, exist_ok=True)
        vtmp = os.path.join(WORK, 'vv2.dex')
        open(vtmp, 'wb').write(vv2_raw)
        sh([JAVA, '-Xmx4g', '-jar', BAKSMALI, 'disassemble', vtmp, '-o', vdir])
        # release 不碰 classes2（没有任何注入），保持原样
        if not RELEASE:
            changed = patch_g0_force(vdir)
            changed = patch_select_track(vdir) or changed
            if changed:
                vout = os.path.join(WORK, 'vv2-patched.dex')
                if os.path.exists(vout):
                    os.remove(vout)
                sh([JAVA, '-Xmx4g', '-jar', SMALI, 'assemble', '--api', '28', vdir, '-o', vout])
                g0_dex = vv2_dex
                g0_new_dex = open(vout, 'rb').read()
                print('  %s: %d -> %d bytes' % (vv2_dex, len(vv2_raw), len(g0_new_dex)))
        else:
            print('  release 模式：classes2 不注入（g0/selectTrack 观察点已移除）')
    else:
        print('  VideoViewV2 和 PlayerServiceV2 同 dex，跳过 g0 注入')

    # ★ 关键：RotExt 旧版在 classes2.dex，新版编进 classes4.dex。
    #   同名类共存时 ART 取先出现的 —— classes2 在前，旧版会赢，改动全白做。
    #   所以必须把 classes2 里的 ext/RotExt* 全部删掉。
    # ★ 必须按「类定义」找，不能按字符串引用找。
    #   踩过：classes2.dex 里只是 invoke-static Lext/RotExt; 的**引用**，
    #   真正的定义在 classes3.dex（27KB 的 ext 专包）。按引用找会删错文件、
    #   删不到任何 smali，然后白跑一轮。
    rot_dex = find_dex_defining(inner_bytes, b'Lext/RotExt;')
    print('  旧 RotExt 定义在', rot_dex)
    if rot_dex == dex_name:
        raise SystemExit('RotExt 和 PlayerServiceV2 在同一个 dex，需要合并处理，未实现')
    stripped_dex = strip_and_rebuild_dex(inner_bytes, rot_dex, ('ext/RotExt',))

    ext_dex = build_ext_dex()
    print('  ext dex:', len(ext_dex), 'bytes')

    # ★ 1.210：EAC3 enabled 补丁（实验性，打 libnplayer.so 的 4 字节指令）
    #   目的：验证「enabled=false 是不是唯一障碍」。
    #   详见 tools/patch_so_eac3.py 顶部的推理。
    #
    #   ⚠ 关键坑（1.210 踩过）：LSPatch 外层 APK 的 lib/arm64-v8a/ 里也有一整套 so，
    #   而且系统实际加载的是**外层**那份（外层的 so 会被解压进 app 私有 lib 目录）。
    #   内层 assets/lspatch/origin.apk 里的 so 只是备份。
    #   1.210 只改了内层 -> 跑起来仍是旧行为，白测一轮。
    #   所以两份都要改。
    # ★ 1.212：换成重编的 libffmpeg.so（去掉 --disable-decoder=eac3/truehd/mlp）
    #
    # 1.210/1.211 打 StreamInfo+0x50 的 enabled 补丁是错的方向 —— 那只影响上报，
    # 不拦解码。真因是库里根本没有 eac3 解码器（真机 dlopen 实证：
    # avcodec_find_decoder(0x15028) 返回 NULL）。
    #
    # 重编过程见 tools/rebuild_ffmpeg.py：修了 faandct/faanidct 的 B0 宏污染
    # （正是 1.118 编译失败的真因），补了 4 个缺失的 .o，重新链接。
    ffmpeg_rebuild = os.path.join(
        r'D:/Documents/vibe_coding/nplayer/ffmpeg-build', 'rebuild', 'libffmpeg.so')
    so_patched = None
    if '--orig-ffmpeg' in sys.argv:
        print('  [ffmpeg] --orig-ffmpeg：用原厂库')
    else:
        if not os.path.exists(ffmpeg_rebuild):
            raise SystemExit(
                '重编库不存在: %s（先跑 python tools/rebuild_ffmpeg.py build）'
                % ffmpeg_rebuild)
        so_patched = open(ffmpeg_rebuild, 'rb').read()
        print('  [ffmpeg] 换入重编库 %.1f MB（含 eac3/truehd/mlp）'
              % (len(so_patched) / 1024 / 1024))

    print('[6/7] 重建内层 + 外包装回')
    with zipfile.ZipFile(io.BytesIO(inner_bytes)) as z:
        existing = set(n for n in z.namelist() if re.match(r'classes\d*\.dex$', n))
    n = 2
    while 'classes%d.dex' % n in existing:
        n += 1
    ext_name = 'classes%d.dex' % n
    print('  ext dex 作为', ext_name)

    new_inner = os.path.join(WORK, 'new-inner.apk')
    with zipfile.ZipFile(io.BytesIO(inner_bytes)) as zin, \
            zipfile.ZipFile(new_inner, 'w', zipfile.ZIP_DEFLATED) as zout:
        for item in zin.infolist():
            data = zin.read(item.filename)
            if item.filename == dex_name:
                data = new_dex
            elif item.filename == rot_dex:
                data = stripped_dex
            elif g0_dex and item.filename == g0_dex:
                data = g0_new_dex
            elif so_patched is not None and item.filename == SO_TARGET:
                data = so_patched
            # 内层的 META-INF 签名会因 dex 变化而失效，LSPatch 外壳不校验内层签名
            # （config.json 里 originalSignature 是原版证书，由 pm hook 伪造）
            zout.writestr(item, data)
        zout.writestr(ext_name, ext_dex)

    unsigned = os.path.join(WORK, 'unsigned.apk')
    with zipfile.ZipFile(BASE_APK) as zin, \
            zipfile.ZipFile(unsigned, 'w', zipfile.ZIP_DEFLATED) as zout:
        for item in zin.infolist():
            data = zin.read(item.filename)
            if item.filename == INNER_ENTRY:
                data = open(new_inner, 'rb').read()
            elif so_patched is not None and item.filename == SO_TARGET:
                # ★ 外层这份才是系统实际加载的。1.210 漏了这里，白测一轮。
                data = so_patched
                print('  [so] 外层 %s 已替换' % item.filename)
            zout.writestr(item, data)

    print('[7/7] 对齐 + 签名')
    aligned = os.path.join(WORK, 'aligned.apk')
    sh([ZIPALIGN, '-f', '-p', '4', unsigned, aligned])
    final = os.path.join(DIST, OUT_NAME)
    if os.path.exists(final):
        os.remove(final)
    sh([APKSIGNER, 'sign', '--ks', KEYSTORE, '--ks-pass', 'pass:' + KS_PASS,
        '--ks-key-alias', KS_ALIAS, '--key-pass', 'pass:' + KS_PASS,
        '--v1-signing-enabled', 'true', '--v2-signing-enabled', 'true',
        '--v3-signing-enabled', 'true',
        '--min-sdk-version', '28', '--out', final, aligned])
    sh([APKSIGNER, 'verify', '--min-sdk-version', '28', final])

    size = os.path.getsize(final)
    print('\nOK -> %s  (%.1f MB)' % (final, size / 1024.0 / 1024.0))


def cmd_verify(skip_so=False):
    so_patched_expected = not skip_so
    final = os.path.join(DIST, OUT_NAME)
    if not os.path.exists(final):
        raise SystemExit('产物不存在，先 build')

    # ★ 关键：改动都在内层 assets/lspatch/origin.apk 里。
    #   只校外层 dex 会全是 ✘ —— 这个坑第一版就踩了。
    inner = read_zip_entry(final, INNER_ENTRY)
    print('  内层 %.1f MB' % (len(inner) / 1024.0 / 1024.0))

    found_probe = False
    found_patch = False
    so_ok = False
    with zipfile.ZipFile(io.BytesIO(inner)) as z:
        names = z.namelist()
        for n in names:
            if not re.match(r'classes\d*\.dex$', n):
                continue
            d = z.read(n)
            if b'Lext/AudioProbe;' in d:
                found_probe = True
                print('  AudioProbe 类: 在 %s' % n)
            if b'PlayerServiceV2' in d:
                found_patch = True
                # 确认注入标记真的在这条 dex 里
                if b'AudioProbe' in d:
                    print('  注入点 PlayerServiceV2: 在 %s（含 AudioProbe 调用）' % n)
        so_ok = ('lib/arm64-v8a/libnplayer.media.core.so' in names
                 and 'lib/arm64-v8a/libffmpeg.so' in names)

    print('  AudioProbe 已打入     :', '✔' if found_probe else '✘')
    print('  PlayerServiceV2 存在  :', '✔' if found_patch else '✘')
    print('  native so 完整        :', '✔' if so_ok else '✘')

    # 内外层的 libffmpeg.so 都必须是重编版（外层才是系统实际加载的）
    if so_patched_expected:
        import subprocess
        ndk = (r'D:/Documents/vibe_coding/nplayer/ffmpeg-build/android-ndk-r27c'
               r'/toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-readelf.exe')
        zf = zipfile.ZipFile(final)
        zi2 = zipfile.ZipFile(io.BytesIO(zf.read(INNER_ENTRY)))
        for tag, zz in (('外层', zf), ('内层', zi2)):
            ok = False
            if SO_TARGET in zz.namelist():
                import tempfile
                with tempfile.NamedTemporaryFile(suffix='.so', delete=False) as t:
                    t.write(zz.read(SO_TARGET))
                    tp = t.name
                r = subprocess.run([ndk, '--dyn-syms', tp], capture_output=True)
                txt = r.stdout.decode('utf8', 'replace')
                ok = any('ff_eac3_decoder' in l and 'UND' not in l
                         for l in txt.splitlines())
                os.unlink(tp)
            print('  %s libffmpeg 含 eac3  : %s' % (tag, '✔' if ok else '✘'))

    sh([APKSIGNER, 'verify', '--min-sdk-version', '28', final])
    print('  签名校验              : ✔')

    if not (found_probe and found_patch and so_ok):
        raise SystemExit('校验未全通过')


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return
    cmd = sys.argv[1]
    if cmd == 'build':
        cmd_build()
    elif cmd == 'verify':
        cmd_verify(skip_so=('--no-so' in sys.argv))
    else:
        print('未知命令:', cmd)
        print(__doc__)


if __name__ == '__main__':
    main()
