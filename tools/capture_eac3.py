"""EAC3 取证：一键抓齐「nPlayer 播 EAC3 时到底走没走到软解」的证据。

为什么要有这个脚本：
  诊断 APK 只能告诉你「系统有没有 eac3 解码器」。
  真正要证的是——nPlayer 在解码器创建失败后，有没有回退到 FFmpegAudioDecoder。
  这只能靠「播放时抓 logcat + media.metrics」。

用法：
    # 1. 先在 nPlayer 里打开 EAC3 片源，播 10 秒以上
    # 2. 跑这个
    python tools/capture_eac3.py

    # 或者让它帮你清日志 + 等待
    python tools/capture_eac3.py --watch

产出：
    out/eac3-capture-<时间>.txt
"""
import argparse
import os
import re
import subprocess
import sys
import time
from datetime import datetime

for _s in (sys.stdout, sys.stderr):
    try:
        _s.reconfigure(encoding='utf-8', errors='replace')
    except Exception:
        pass

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(ROOT, 'out')
ADB_CANDIDATES = [
    r'D:/Documents/vibe_coding/_tools/platform-tools/adb.exe',
    r'C:/Users/luoji/.workbuddy/binaries/android-sdk/platform-tools/adb.exe',
]
PKG = 'com.newin.nplayer'


def find_adb():
    for p in ADB_CANDIDATES:
        if os.path.exists(p):
            return p
    return 'adb'


ADB = find_adb()


def run(*args, timeout=30):
    """跑 adb，返回文本。不做失败即退出——诊断脚本要尽量把能拿的都拿到。"""
    try:
        r = subprocess.run([ADB] + list(args), capture_output=True, timeout=timeout)
        return (r.stdout or b'').decode('utf-8', 'replace'), \
               (r.stderr or b'').decode('utf-8', 'replace')
    except subprocess.TimeoutExpired:
        return '', '[timeout]'
    except Exception as e:
        return '', str(e)


def getprop(k):
    o, _ = run('shell', 'getprop', k)
    return o.strip()


def section(sb, title):
    sb.append('\n' + '=' * 70)
    sb.append('# ' + title)
    sb.append('=' * 70)


def grep(text, *pats, invert=None):
    """多模式过滤（任一命中即保留），可再排除。"""
    out = []
    rx = re.compile('|'.join(pats), re.I) if pats else None
    rxi = re.compile(invert, re.I) if invert else None
    for ln in text.splitlines():
        if rx and not rx.search(ln):
            continue
        if rxi and rxi.search(ln):
            continue
        out.append(ln)
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--watch', action='store_true',
                    help='清日志后等待，提示你去播 EAC3 片源，再抓')
    ap.add_argument('--wait', type=int, default=25,
                    help='--watch 模式等待秒数（默认 25）')
    args = ap.parse_args()

    os.makedirs(OUT, exist_ok=True)

    # 设备检查
    devs, _ = run('devices')
    lines = [l for l in devs.splitlines() if l.strip() and 'List of' not in l]
    if not lines:
        print('!! 没有检测到设备。开 USB 调试、确认授权弹窗已点「允许」。')
        print('   adb 路径:', ADB)
        return 1

    print('设备:', lines[0])

    if args.watch:
        print('清空 logcat 缓冲区…')
        run('logcat', '-c')
        print('请在 nPlayer 里打开一个 EAC3 片源，播放 %d 秒…' % args.wait)
        for i in range(args.wait, 0, -1):
            sys.stdout.write('\r  倒计时 %2d 秒 ' % i)
            sys.stdout.flush()
            time.sleep(1)
        print('\r  采集中…        ')

    sb = []
    sb.append('nplayer-lab EAC3 取证')
    sb.append('时间: ' + datetime.now().strftime('%Y-%m-%d %H:%M:%S'))
    sb.append('adb : ' + ADB)

    # ---------------------------------------------------------------- 设备
    section(sb, '设备')
    for k, label in [
        ('ro.product.manufacturer', '厂商'),
        ('ro.product.model', '型号'),
        ('ro.build.version.release', 'Android'),
        ('ro.build.version.sdk', 'SDK'),
        ('ro.board.platform', '平台'),
        ('ro.hardware', '硬件'),
        ('ro.product.cpu.abi', 'ABI'),
    ]:
        sb.append('%-10s %s' % (label + ':', getprop(k)))

    o, _ = run('shell', 'getconf', 'PAGE_SIZE')
    sb.append('%-10s %s' % ('页大小:', o.strip()))

    # ------------------------------------------------------- 系统解码器
    section(sb, '系统 MediaCodec 里的杜比系解码器')
    o, e = run('shell', 'dumpsys', 'media.codec')
    hits = grep(o, r'audio/eac3', r'audio/ac3', r'audio/truehd', r'audio/dts',
                r'eac3', r'truehd', r'c2\.\S*dolby', r'OMX\.\S*dolby')
    if hits:
        sb.extend(hits[:120])
        if len(hits) > 120:
            sb.append('... 共 %d 行，截断' % len(hits))
    else:
        sb.append('（未匹配到任何杜比系音频解码器）')
        if e.strip():
            sb.append('stderr: ' + e.strip()[:500])

    # ------------------------------------------------------------ 进程
    section(sb, 'nPlayer 进程')
    o, _ = run('shell', 'pidof', PKG)
    pid = o.strip()
    sb.append('pid: ' + (pid or '（未运行）'))

    # ------------------------------------------------- media.metrics
    section(sb, 'media.metrics —— 真实使用的解码器（最关键）')
    o, _ = run('shell', 'dumpsys', 'media.metrics')
    hits = grep(o, PKG, r'nplayer', r'audio/eac3', r'audio/ac3', r'audio/truehd')
    if hits:
        sb.extend(hits[:200])
        if len(hits) > 200:
            sb.append('... 共 %d 行，截断' % len(hits))
    else:
        sb.append('（没有 nplayer 相关记录。可能没播过、或 metrics 已被清）')
        sb.append('提示：先播一段再跑本脚本。')

    # ------------------------------------------------------------- logcat
    section(sb, 'logcat —— 解码器创建与选择路径')
    o, _ = run('shell', 'logcat', '-d', '-v', 'time', timeout=60)
    hits = grep(o, r'eac3', r'truehd', r'audio/ac3', r'MediaCodec', r'ACodec',
                r'AudioDecoder', r'createDecoder', r'create_audio_decoder',
                r'FFmpegAudioDecoder', r'AndroidMediaCodecAudioDecoder',
                invert=r'google|chromium|WebView')
    sb.extend(hits[:400])
    if len(hits) > 400:
        sb.append('... 共 %d 行，截断（完整请用 adb logcat > file）' % len(hits))
    if not hits:
        sb.append('（无匹配。可能日志已滚动，用 --watch 模式重试）')

    section(sb, 'logcat —— nPlayer 自身')
    o, _ = run('shell', 'logcat', '-d', '-v', 'time', timeout=60)
    hits = grep(o, r'nplayer', r'NewinMediaPlayer', r'PlayerServiceV2',
                invert=r'google|chromium')
    sb.extend(hits[:200])
    if not hits:
        sb.append('（无）')

    # ------------------------------------------------------------ 结论
    section(sb, '自动判读')
    text = '\n'.join(sb)
    has_eac3_codec = bool(re.search(r'audio/eac3', text, re.I))
    has_ffmpeg_audio = bool(re.search(r'FFmpegAudioDecoder', text))
    has_created = bool(re.search(r'createDecoderByType.*audio/eac3.*(ok|success)', text, re.I))
    metric_eac3 = bool(re.search(r'audio/eac3', text.split('media.metrics')[1]
                                 if 'media.metrics' in text else '', re.I))

    sb.append('系统声明 audio/eac3 解码器 : ' + ('是' if has_eac3_codec else '否'))
    sb.append('日志出现 FFmpegAudioDecoder: ' + ('是' if has_ffmpeg_audio else '否'))
    sb.append('metrics 出现 audio/eac3     : ' + ('是' if metric_eac3 else '否'))
    sb.append('')
    if not has_eac3_codec:
        sb.append('→ 系统没有 audio/eac3 解码器。')
        sb.append('  nPlayer 的 AndroidMediaCodecAudioDecoder 必然创建失败。')
        if not has_ffmpeg_audio:
            sb.append('  且日志里没有 FFmpegAudioDecoder —— 印证「失败后没回退到软解」。')
            sb.append('  这就是 EAC3 无声的根因，下一步做 native 侧强制软解。')
        else:
            sb.append('  但日志里有 FFmpegAudioDecoder —— 说明软解被调了，问题在别处')
            sb.append('  （采样格式/声道映射/渲染器），需要进一步看 FFmpegAudioDecoder 的 open 参数。')
    else:
        sb.append('→ 系统有 audio/eac3 解码器。nPlayer 无声另有原因，')
        sb.append('  优先查：直通(spdifOutput)是否被打开、音频渲染器选择、音轨是否被静音。')

    txt = '\n'.join(sb)
    stamp = datetime.now().strftime('%Y%m%d-%H%M%S')
    path = os.path.join(OUT, 'eac3-capture-%s.txt' % stamp)
    with open(path, 'w', encoding='utf-8') as f:
        f.write(txt)

    print('\n' + '=' * 60)
    print('自动判读摘要：')
    for ln in sb[-12:]:
        print('  ' + ln)
    print('=' * 60)
    print('\n完整报告 -> %s' % path)
    print('把这个文件拖给助手。')
    return 0


if __name__ == '__main__':
    sys.exit(main())
