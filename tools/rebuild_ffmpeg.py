#!/usr/bin/env python3
"""不依赖 make，把 FFmpeg 里缺失/需要重编的目标文件单独编出来，再重新链接 so。

## 为什么不用 make

Windows 上没装 make（PortableGit 不带）。
而 1.118 当初用 make 编到一半失败在：

    libavcodec/hevc_mvs.c:368:23: error: use of undeclared identifier 'y0x00000000'

原因：`faandct.c` / `faanidct.c` 各自 `#define B0 1.0...` 却没 `#undef`，
4.3 的 unity build 把多个 .c 拼在一起编译时宏泄漏，污染了
`hevc_mvs.c` 里 `TAB_MVF_PU(B0)` -> `y0(B0)` 的 token 拼接，
`x ## B0` 变成 `xB0` 正常，但 `y ## B0` 里的 B0 已经被替换成数字，
于是出现 `y0x00000000`。

结果就是 `hevc_mvs.o` / `opus_pvq.o` 永远编不出来，
最终 so 里这 5 个符号是 UND，dlopen 时报
`cannot locate symbol "ff_hevc_luma_mv_merge_mode"`。

1.118 因此被判为「换库失败」。真实原因是这个宏 bug，不是库本身不能用。

## 本脚本做什么

1. 修正 faandct.c / faanidct.c（在文件末尾补 #undef B0）
2. 用 config.mak 里的真实 CFLAGS 逐文件编译需要重编的 .c
3. 用 llvm-ar / clang -shared 重新链接出 libffmpeg.so
4. 自检：新 so 里 ff_eac3_decoder 必须存在

## 用法
    python tools/rebuild_ffmpeg.py build
    python tools/rebuild_ffmpeg.py check
"""
import os
import re
import shutil
import subprocess
import sys

for _s in (sys.stdout, sys.stderr):
    try:
        _s.reconfigure(encoding='utf-8', errors='replace')
    except Exception:
        pass

FB = r'D:/Documents/vibe_coding/nplayer/ffmpeg-build'
SRC = os.path.join(FB, 'ffmpeg-src')
TC = os.path.join(FB, 'android-ndk-r27c', 'toolchains', 'llvm', 'prebuilt',
                  'windows-x86_64', 'bin')
CC = os.path.join(TC, 'aarch64-linux-android21-clang.cmd')
AR = os.path.join(TC, 'llvm-ar.exe')
READELF = os.path.join(TC, 'llvm-readelf.exe')

OUT_SO = os.path.join(FB, 'rebuild', 'libffmpeg.so')

# 需要重编的目标（因为宏污染导致当初编失败）
NEED_REBUILD = [
    'libavcodec/faandct.c',
    'libavcodec/faanidct.c',
    'libavcodec/hevc_mvs.c',
    'libavcodec/opus_pvq.c',
]

# 最终要导出的符号：确认 eac3 在
MUST_EXPORT = ['ff_eac3_decoder', 'ff_truehd_decoder', 'ff_mlp_decoder',
               'ff_ac3_decoder', 'ff_aac_decoder']


def sh(cmd, cwd=None, timeout=1800):
    env = dict(os.environ)
    env['PATH'] = TC + os.pathsep + env.get('PATH', '')
    r = subprocess.run(cmd, cwd=cwd, capture_output=True, env=env, timeout=timeout)
    out = (r.stdout or b'').decode('utf-8', 'replace')
    err = (r.stderr or b'').decode('utf-8', 'replace')
    if r.returncode != 0:
        print('  !! rc=%d' % r.returncode)
        if err.strip():
            print('  stderr:', err[-2500:])
        raise SystemExit(1)
    return out + err


def read_cflags():
    """从 ffbuild/config.mak 取真实的 CPPFLAGS/CFLAGS。"""
    path = os.path.join(SRC, 'ffbuild', 'config.mak')
    vals = {}
    for line in open(path, encoding='utf-8', errors='replace'):
        m = re.match(r'^(CPPFLAGS|CFLAGS)=(.*)$', line)
        if m:
            vals[m.group(1)] = m.group(2).strip()
    if 'CFLAGS' not in vals:
        raise SystemExit('读不到 CFLAGS')
    return vals.get('CPPFLAGS', ''), vals['CFLAGS']


def fix_b0_macro():
    """确保 faandct.c / faanidct.c 末尾有 #undef B0。"""
    for rel in ('libavcodec/faandct.c', 'libavcodec/faanidct.c'):
        p = os.path.join(SRC, rel)
        s = open(p, encoding='utf-8', errors='surrogateescape').read()
        if '#undef B0' in s:
            print('  %-24s 已有 #undef B0' % rel)
            continue
        s = s.rstrip('\n') + '\n\n#undef B0\n'
        open(p, 'w', encoding='utf-8', errors='surrogateescape', newline='\n').write(s)
        print('  %-24s 已补 #undef B0' % rel)


def compile_one(rel, cppflags, cflags):
    src = os.path.join(SRC, rel)
    obj = src[:-2] + '.o'
    if os.path.exists(obj):
        os.remove(obj)
    cmd = [CC, '-I.', '-I./', '-c', '-o', obj, src]
    if cppflags:
        cmd[1:1] = cppflags.split()
    cmd[1:1] = cflags.split()
    sh(cmd, cwd=SRC)
    print('  %-30s -> %s (%d bytes)' % (
        rel, os.path.basename(obj), os.path.getsize(obj)))
    return obj


def cmd_build():
    if not os.path.exists(CC):
        raise SystemExit('找不到编译器: %s' % CC)
    cppflags, cflags = read_cflags()
    print('[1/4] 修 B0 宏污染')
    fix_b0_macro()

    print('[2/4] 重编缺失的目标文件')
    objs = []
    for rel in NEED_REBUILD:
        objs.append(compile_one(rel, cppflags, cflags))

    print('[3/4] 收集全部 .o 并重新链接')
    all_objs = []
    for root, _, files in os.walk(SRC):
        # 跳过测试/工具目录
        if any(x in root for x in ('/tests', '/tools', '/doc', '/ffbuild')):
            continue
        for f in files:
            if f.endswith('.o'):
                all_objs.append(os.path.join(root, f))
    print('  共 %d 个 .o' % len(all_objs))

    os.makedirs(os.path.dirname(OUT_SO), exist_ok=True)
    if os.path.exists(OUT_SO):
        os.remove(OUT_SO)

    # 链接：clang -shared，导出全部全局符号（-Wl,--export-dynamic）
    rsp = os.path.join(FB, 'rebuild', 'objs.rsp')
    with open(rsp, 'w', encoding='utf-8') as f:
        for o in all_objs:
            f.write(o.replace('\\', '/') + '\n')

    cmd = [CC, '-shared', '-o', OUT_SO, '-Wl,--whole-archive', '@' + rsp,
           '-Wl,--no-whole-archive', '-Wl,-soname,libffmpeg.so',
           '-Wl,--export-dynamic', '-lm', '-lz', '-llog', '-landroid']
    sh(cmd, cwd=SRC, timeout=1800)
    print('  -> %s (%.1f MB)' % (OUT_SO, os.path.getsize(OUT_SO) / 1024 / 1024))

    print('[4/4] 自检')
    cmd_check()


def cmd_check():
    if not os.path.exists(OUT_SO):
        raise SystemExit('还没有产物，先 build')
    txt = sh([READELF, '--dyn-syms', OUT_SO])
    ok = True
    for s in MUST_EXPORT:
        # 只算「有定义」的，UND 不算
        found = False
        for line in txt.splitlines():
            if s in line and 'UND' not in line:
                found = True
                break
        print('  %-20s %s' % (s, '有定义 ✔' if found else '缺失 ✘'))
        ok = ok and found
    if not ok:
        raise SystemExit('自检未通过')


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return
    if sys.argv[1] == 'build':
        cmd_build()
    elif sys.argv[1] == 'check':
        cmd_check()
    else:
        print(__doc__)


if __name__ == '__main__':
    main()
