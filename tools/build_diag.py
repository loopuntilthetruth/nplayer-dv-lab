"""构建 nplayer-lab 诊断 APK（单 Activity，无依赖）。

为什么手搓而不用 gradle：
  整个 APK 只有一个类 + 一个清单，gradle 启动 3 分钟纯属浪费。
  aapt2 -> javac -> d8 -> zipalign -> apksigner，五步、十几秒。

用法：
    python tools/build_diag.py

产物：
    out/nplayer-lab-diag.apk
"""
import os
import shutil
import subprocess
import sys

# Windows 控制台是 GBK，javac/d8 的报错含中文会炸 UnicodeDecodeError。
# 统一用 replace 解码，宁可丢几个字也不能吞掉真正的报错。
for _s in (sys.stdout, sys.stderr):
    try:
        _s.reconfigure(encoding='utf-8', errors='replace')
    except Exception:
        pass

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DIAG = os.path.join(ROOT, 'diag')
OUT = os.path.join(ROOT, 'out')
BUILD = os.path.join(ROOT, 'build', 'diag')

SDK = r'C:/Users/luoji/.workbuddy/binaries/android-sdk'
BUILD_TOOLS = os.path.join(SDK, 'build-tools', '36.0.0')
ANDROID_JAR = os.path.join(SDK, 'platforms', 'android-34', 'android.jar')
JAVA_HOME = r'C:/Users/luoji/.workbuddy/binaries/java/jdk-17.0.2'
KEYSTORE = os.path.join(SDK, 'debug.keystore')
KS_PASS = 'android'
KS_ALIAS = 'androiddebugkey'

AAPT2 = os.path.join(BUILD_TOOLS, 'aapt2.exe')
D8 = os.path.join(BUILD_TOOLS, 'd8.bat')
ZIPALIGN = os.path.join(BUILD_TOOLS, 'zipalign.exe')
APKSIGNER = os.path.join(BUILD_TOOLS, 'apksigner.bat')
JAVAC = os.path.join(JAVA_HOME, 'bin', 'javac.exe')

PKG = 'com.nplayerlab.diag'
APK_NAME = 'nplayer-lab-diag.apk'


def sh(cmd, **kw):
    print('  $', ' '.join(str(c) for c in cmd) if isinstance(cmd, list) else cmd)
    # d8.bat / apksigner.bat 靠 JAVA_HOME 找 java；本机 PATH 里没有 java。
    env = dict(os.environ)
    env['JAVA_HOME'] = JAVA_HOME
    env['PATH'] = os.path.join(JAVA_HOME, 'bin') + os.pathsep + env.get('PATH', '')
    r = subprocess.run(cmd, capture_output=True, env=env, **kw)
    out = (r.stdout or b'').decode('utf-8', 'replace')
    err = (r.stderr or b'').decode('utf-8', 'replace')
    if r.returncode != 0:
        print('  !! failed rc=%d' % r.returncode)
        if out.strip():
            print('  stdout:', out[-4000:])
        if err.strip():
            print('  stderr:', err[-4000:])
        raise SystemExit(1)
    return out


def clean():
    for d in (BUILD,):
        if os.path.isdir(d):
            shutil.rmtree(d, ignore_errors=True)
    for d in (BUILD, os.path.join(BUILD, 'res'), os.path.join(BUILD, 'classes'),
              os.path.join(BUILD, 'dex')):
        os.makedirs(d, exist_ok=True)
    os.makedirs(OUT, exist_ok=True)


def main():
    os.makedirs(OUT, exist_ok=True)
    os.makedirs(BUILD, exist_ok=True)
    clean()

    # 1) 编译资源 + 生成 R.java + 链接 base APK
    print('[1/6] aapt2 compile res')
    res_dir = os.path.join(DIAG, 'res')
    flat = os.path.join(BUILD, 'res.zip')
    # 没有 res 就不编译，直接 link
    if os.path.isdir(res_dir) and any(os.scandir(res_dir)):
        sh([AAPT2, 'compile', '--dir', res_dir, '-o', flat])

    print('[2/6] aapt2 link')
    base_apk = os.path.join(BUILD, 'base.apk')
    link = [AAPT2, 'link', '-o', base_apk,
            '-I', ANDROID_JAR,
            '--manifest', os.path.join(DIAG, 'AndroidManifest.xml'),
            '--java', BUILD,
            '--min-sdk-version', '28',
            '--target-sdk-version', '34']
    if os.path.exists(flat):
        link.append(flat)
    sh(link)

    # 2) 编译 Java
    print('[3/6] javac')
    srcs = []
    for root, _, files in os.walk(os.path.join(DIAG, 'java')):
        for f in files:
            if f.endswith('.java'):
                srcs.append(os.path.join(root, f))
    print('  sources:', len(srcs))
    classes = os.path.join(BUILD, 'classes')
    sh([JAVAC, '-encoding', 'UTF-8', '-source', '8', '-target', '8',
        '-bootclasspath', ANDROID_JAR, '-classpath', ANDROID_JAR,
        '-d', classes] + srcs)

    # 3) d8（关 desugaring，避免引入额外依赖）
    print('[4/6] d8')
    cls_files = []
    for root, _, files in os.walk(classes):
        for f in files:
            if f.endswith('.class'):
                cls_files.append(os.path.join(root, f))
    print('  classes:', len(cls_files))
    sh([D8, '--min-api', '28', '--lib', ANDROID_JAR,
        '--output', BUILD] + cls_files)

    dex = os.path.join(BUILD, 'classes.dex')
    if not os.path.exists(dex):
        raise SystemExit('d8 没产出 classes.dex')

    # 4) 把 dex 塞进 base.apk（保持 stored/deflate 均可，apksigner 之后校验）
    print('[5/6] 打包 dex')
    import zipfile
    unsigned = os.path.join(BUILD, 'unsigned.apk')
    with zipfile.ZipFile(base_apk, 'r') as zin, \
            zipfile.ZipFile(unsigned, 'w', zipfile.ZIP_DEFLATED) as zout:
        for item in zin.infolist():
            if item.filename in ('classes.dex',):
                continue
            zout.writestr(item, zin.read(item.filename))
        zout.write(dex, 'classes.dex')

    # 5) zipalign + 签名
    print('[6/6] zipalign + sign')
    aligned = os.path.join(BUILD, 'aligned.apk')
    sh([ZIPALIGN, '-f', '-p', '4', unsigned, aligned])
    final = os.path.join(OUT, APK_NAME)
    sh([APKSIGNER, 'sign', '--ks', KEYSTORE, '--ks-pass', 'pass:' + KS_PASS,
        '--ks-key-alias', KS_ALIAS, '--key-pass', 'pass:' + KS_PASS,
        '--v1-signing-enabled', 'true', '--v2-signing-enabled', 'true',
        '--min-sdk-version', '28',
        '--out', final, aligned])
    sh([APKSIGNER, 'verify', '--min-sdk-version', '28', final])

    size = os.path.getsize(final)
    print('\nOK -> %s  (%.1f KB)' % (final, size / 1024.0))


if __name__ == '__main__':
    main()
