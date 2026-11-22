# nplayer-lab

nPlayer 1.8.0.7 的**实验性改装项目**。只做两件稳定版没做成的事：

1. **EAC3 / TrueHD / MLP 软解** —— 让杜比系音频能出声
2. **Dolby Vision** —— 让 DV 片源走对解码器

稳定版在 `D:\Documents\vibe_coding\nplayer`（1.117），**不动它**。

---

## 为什么另起一个项目

这两条改动都动 native（解码器选择路径），不是改个清单或注个 smali 就能完事。
稳定版已经打了 Release，不适合拿来当试验田——炸了要回滚一整套。

## 目录

```
diag/      诊断 APK 源码（先取证，别瞎改）
  java/com/nplayerlab/diag/DiagActivity.java
  AndroidManifest.xml
tools/     构建脚本
  build_diag.py     构建诊断 APK（aapt2 -> javac -> d8 -> sign，十几秒）
notes/     结论与证据
  eac3-dv-recheck-2026-11-22.md    ★ 推翻旧结论的复核报告，先看这个
out/       产物（gitignore）
```

## 操作步骤（按顺序走）

### 第 1 步：装诊断 APK，看系统底子

```bash
python tools/build_diag.py
adb install -r out/nplayer-lab-diag.apk
adb shell am start -n com.nplayerlab.diag/.DiagActivity
```

屏幕上看结果，同时写进 `Download/nplayer-lab-diag.txt`。

它回答三个问题：
- 系统到底有没有 `audio/eac3` 解码器？（声明 / findDecoderForFormat / 真 create 三重验证）
- 有没有 `video/dolby-vision`？支持哪些 profile？
- 设备声明的 HDR 类型里有没有 DOLBY_VISION？

### 第 2 步：播 EAC3 片源，抓 nPlayer 的实际解码路径

```bash
# 先在 nPlayer 里打开一个 EAC3 片源，播 10 秒以上
python tools/capture_eac3.py
```

或者让它清日志并倒计时，你在这段时间去播：

```bash
python tools/capture_eac3.py --watch --wait 25
```

产出 `out/eac3-capture-<时间>.txt`，末尾自带判读摘要。

**为什么要第 2 步**：诊断 APK 只能证明「系统有没有解码器」。
真正要证的是「nPlayer 在解码器创建失败后有没有回退到 FFmpegAudioDecoder」——
这只有播的时候抓 logcat 才能看到。

### 判读方式

| 诊断 APK 说 | 抓包说 | 结论 |
|---|---|---|
| 无 eac3 | 无 FFmpegAudioDecoder | 确认根因：硬解失败无回退 → 做 native 强制软解 |
| 无 eac3 | 有 FFmpegAudioDecoder | 软解调了但有问题 → 查 open 参数/采样格式/声道 |
| 有 eac3 | — | 问题不在解码器 → 查直通开关、渲染器、音轨选择 |

## 当前判断（2026-11-22）

### EAC3

**稳定版记录的结论是错的。** 旧记录说：

> nPlayer 自带 FFmpeg 显式 `--disable-decoder=eac3/truehd/mlp`（Dolby 授权规避）

实际情况（直接从官方 `libffmpeg.so` 里提出来的 configure 串）：

```
--disable-shared --disable-debug --disable-programs --disable-doc
--enable-network --disable-encoders --enable-encoder=aac --enable-encoder=mjpeg
--disable-muxers --enable-muxer=mp4 --enable-muxer=mpegts --enable-muxer=spdif
--enable-bsfs --disable-devices --disable-filters
--enable-zlib --enable-bzlib --enable-openssl --enable-libdav1d
```

**一个 `--disable-decoder` 都没有。** 而且：

- `ff_eac3_decoder` / `ff_ac3_decoder` / `ff_truehd_decoder` / `ff_mlp_decoder`
  四个符号全部导出，且都被 ABS64 重定位引用一次 = 已注册进 `codec_list[]`，
  与 `ff_h264_decoder` 的注册状态完全同级。
- `libnplayer.media.core.so` 里 `FFmpegAudioDecoder` 软解类完整存在。
- 1.118 那次重编的库跟原厂库在解码器集合上**没有差异**，还少了 189 个符号
  （原厂静态链了 BoringSSL/BZip2）。

所以「重编 FFmpeg」这条路从一开始就不成立，1.118 失败是必然。

真正可疑的是：`libnplayer.media.android.so` 里的 `AndroidMediaCodecAudioDecoder`
用 `AMediaCodec_createDecoderByType` 取 `audio/eac3`，国行机没这个解码器，
而 **音频硬解开关在 JNI 层没有导出**（只有视频的），Java 关不掉，
失败后似乎没有回退到 `FFmpegAudioDecoder`。

→ **诊断 APK 第一步就是验证这一环。**

### Dolby Vision

旧结论方向对（P5 必须走系统 DV 解码器），但漏了最关键的一环：

`libnplayer.media.android.so` 的全部 `video/*` MIME 里
**没有 `video/dolby-vision`，也没有 `dvhe` / `dvh1`**。
即 nPlayer 根本不具备向系统申请 DV 解码器的能力——DV 片源被当普通 HEVC 处理。
P8.x 因为有 HDR10 兼容层所以看着正常，P5 就崩了。

→ 如果诊断显示设备有 DV 解码器，那就有改造价值。

## 硬约束

1. 底座只用官方原版内层 APK（`nplayer/apk/inner1807/origin-1807.apk`）。
   不要拿成品壳再套（1.7.7.7 有 Overlapped entries，LSPatch 直接拒）。
2. 构建链沿用 1.117：JingMatrix LSPatch v1.2 + Java 21 + 16KB ELF 对齐。
3. **工具链目录绝不入 git**（1.118 把 NDK 提交进历史，push 被 GitHub 拒的事故）。
4. 别在 native 上做没验证过的补丁——先让诊断 APK 说话。
