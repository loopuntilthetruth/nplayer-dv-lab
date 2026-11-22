# EAC3 / Dolby Vision 结论复核（2026-11-22）

> 复核对象：CHANGELOG 1.117「音频遗留」与「DV Profile 5 定案放弃」两段结论。
> 方法：直接解析官方 1.8.0.7 内层 APK 的 ELF（dynsym / .dynamic / .rela.dyn / .rodata），
> 不依赖之前的推断。所有结论附可复现判据。

---

## 一、EAC3：旧结论错在哪

### 旧结论（1.117 / 2026-11-22 记录）

```
nPlayer 自带 FFmpeg 编译配置显式 --disable-decoder=eac3/truehd/mlp（Dolby 授权规避），
系统 MediaCodec 也没有 EAC3 解码器 → 报"此编码解码器不受支持"。
修法 = 重编 FFmpeg N-99670 去掉三行 disable。
```

1.118 照此重编、换库，结果 EAC3 仍无声、无解码活动日志，然后定案放弃。

### 复核结果：这个前提不成立

**判据 1 — 原厂 `libffmpeg.so` 内嵌的 configure 串里根本没有 `--disable-decoder`。**

从 `.rodata` 提出的完整 configure（13,441,504 字节库，`--prefix=/Users/antworker/...`）：

```
--enable-cross-compile --target-os=darwin --arch=arm64
--disable-shared --disable-debug --disable-programs --disable-doc
--enable-network --disable-encoders --enable-encoder=aac --enable-encoder=mjpeg
--disable-muxers --enable-muxer=mp4 --enable-muxer=mpegts --enable-muxer=spdif
--enable-bsfs --disable-devices --disable-filters
--enable-zlib --enable-bzlib --enable-openssl --enable-libdav1d
--cross-prefix=... --target-os=linux --cpu=armv8-a --sysroot=...
```

没有 `--disable-decoder=eac3`、没有 `--disable-decoder=truehd`、没有 `--disable-decoder=mlp`。
grep 结果为 0。所谓「Dolby 授权规避」在二进制里找不到任何痕迹。

**判据 2 — 四个 decoder 符号都在，且都注册进了 codec_list。**

dynsym 导出（`ff_*_decoder` 共 451 个）：

| 符号 | st_value | ABS64 重定位引用 |
|---|---|---|
| ff_eac3_decoder | 0xcc2c70 | 1 |
| ff_ac3_decoder | 0xcc2d68 | 1 |
| ff_truehd_decoder | 0xccfec0 | 1 |
| ff_mlp_decoder | 0xccffb8 | 1 |

「被 ABS64 重定位引用 1 次」＝ 该符号地址被写进某个静态结构体数组指针，即
`codec_list.c` 生成的 `codec_list[]`。作为对照，ff_h264_decoder / ff_hevc_decoder
同样是 1 次。**EAC3 与 H.264 在注册状态上完全同级**。

**判据 3 — 1.118 的重编库与原厂库，解码器集合无差异。**

| | 原厂 libffmpeg.so | 1.118 重编 |
|---|---|---|
| 大小 | 13,441,504 | 14,562,432 |
| dynsym 符号数 | 5,611 | 5,422 |
| ff_eac3_decoder | 有 | 有 |
| ff_truehd_decoder | 有 | 有 |
| configure 含 disable-decoder | 无 | 无 |

重编库反而**少了 189 个符号**（主要是原厂静态链进去的 BoringSSL/BZip2：`BIO_*`、`BN_*`、
`BZ2_*`）。也就是说 1.118 换库不但没加解码能力，还削了原厂的 TLS/bz2 支持。
「换库后 EAC3 仍无声」完全符合预期——**两个库在这件事上等价，换与不换一样**。

### 真正的卡点在哪（高置信推断，待实机确认）

`libnplayer.media.core.so` 与 `libnplayer.media.android.so` 里并存两套音频解码器：

```
media/core:    FFmpegAudioDecoder        open(ctx) / open(AudioCodecInfo) / open(AudioCodecInfo,bool) / decode / flush
media/android: AndroidMediaCodecAudioDecoder  open(ctx) / open(AudioCodecInfo) / decode
               create_audio_decoder / new_audio_decoder / init_audio_decoder
```

即 **软解（FFmpeg）路径代码是存在的、链接了 libffmpeg 的**。
而 `AndroidMediaCodecAudioDecoder` 支持 MIME 表：`audio/eac3`、`audio/ac3`、`audio/dts`、
`audio/dtshd`、`audio/mpeg`、`audio/mp4a-latm`、`audio/flac`、`audio/opus`、`audio/vorbis`。

同时 native 里有：

```
MediaPlayer::set_enable_hardware_audio_decoding
MediaPlayerImpl::do_set_enable_hardware_audio_decoding
MediaPlayer::set_enable_hardware_audio_decoding_priv
MediaPlayer::reset_enable_hardware_audio_decoding_priv
```

**但 JNI 导出表里没有任何 audio 版本的开关**（只有 `setHardwareVideoDecodingEnabledNative`
与 `setHardwareCodecEnabledNative`）。即音频硬解是开的，且 Java 层无权关闭。

结论：EAC3 走的是 `AndroidMediaCodecAudioDecoder` → `AMediaCodec_createDecoderByType("audio/eac3")`
→ 国行机系统无 EAC3 解码器 → 创建失败 → **没有回退到 FFmpegAudioDecoder** → 无声。
「无解码活动日志」正是因为根本没进软解，压根没调用 libffmpeg。

这解释了当时全部三个现象：换库无效 / 无解码日志 / 报不支持。

### 新路线（优先级从高到低）

1. **验证假设**：找一台机器，播 EAC3 片源时
   `adb shell dumpsys media.metrics | grep -i "audio/eac3"`，以及
   `logcat | grep -iE "ACodec|MediaCodec|eac3"`。要看到 `createDecoderByType` 失败或
   根本没调。这一步 20 分钟，决定后面全部工作方向。
2. **让 EAC3 走 FFmpegAudioDecoder**（首选）
   - 路径 a：native hook `create_audio_decoder` / `new_audio_decoder`，对 eac3/ac3/truehd
     返回 FFmpegAudioDecoder。
   - 路径 b：native 二进制补丁，改 `create_audio_decoder` 的判定分支。
   - 路径 c：hook libmediandk 的 `AMediaCodec_createDecoderByType`，对 `audio/eac3`
     返回一个已配置好的软解 —— 不可行（返回类型是 AMediaCodec*），排除。
3. **降级方案**：如果证实是「硬解失败无回退」，最小补丁可以是让
   `set_enable_hardware_audio_decoding(false)` 生效（音频全走软解）。
   代价是 DTS 等原本硬解的也转软解，CPU 上升，但 EAC3 能出声。

### 不要做的事

- **不要再重编 FFmpeg**。原厂库已经有全部解码器，这条路 1.118 已经证伪。
- 不要试图从 Java 层找开关，JNI 没导出。

---

## 二、Dolby Vision：旧结论方向对，但漏了最关键的一环

### 旧结论（1.117）

```
DV Profile 5 无 VUI、无 HDR10 回退，必须走系统 DV 解码器（video/dolby-vision），
nPlayer 内修不划算；P5 片源建议用 ExoPlayer 系播放器。
```

### 复核：nPlayer 的 MIME 表里压根没有 DV 的 MIME

`libnplayer.media.android.so` 全部 `video/*` MIME 字符串（rodata 实际内容）：

```
video/3gpp  video/avc  video/flv1  video/hevc  video/jpeg  video/mjpeg
video/mjpg  video/mp42  video/mp43  video/mp4v-es  video/mpeg1  video/mpeg2
video/mpg4  video/sorenson  video/wmv1  video/wmv2  video/wvc1
video/x-ms-mpeg4v1  video/x-ms-mpeg4v2  video/x-ms-mpeg4v3
video/x-ms-wmv  video/x-ms-wmv7  video/x-ms-wmv8
video/x-vnd.on2.vp8  video/x-vnd.on2.vp9
```

判据：`video/dolby-vision` = 0 次，`video/dvhe` = 0 次，`dvh1` = 0 次，`dvhe` = 0 次。

**所以 nPlayer 永远不可能向系统申请 DV 解码器**——它连这个字符串都没有。
DV 片源（dvhe/dvh1）被当作普通 HEVC 送进 `video/hevc`，P5 无 HDR10 回退 → 色彩错。
P8.x 有 HDR10 兼容层，所以「DV 8.x 实测正常」也解释得通。

对比同类推测：`kHardwareCodec*` 表 19 项（H264/H264HI10P/HEVC/VP8/VP9/MPEG1/2/4/VC1/WMV1-3/
MJPEG/FLV1/H263/MP42/MP43/MPG4）里也没有 DV 项——硬解白名单本身不含 DV。

### 新路线

1. **先测**：同一台机器用系统播放器播同一 P5 片源，`dumpsys media.metrics` 看是否真的
   调起了 `c2.*.dolby-vision.decoder`。如果系统本身也不支持 DV 硬解，那 nPlayer 里做什么
   都没用（软件 DV 解码不现实）。
2. **若系统支持**：需要让 nPlayer 用 `video/dolby-vision` 创建解码器。三种做法：
   - native hook `AMediaCodec_createDecoderByType`，检测到 DV 片源时改写 MIME
     （需要先识别 DV：解 avcC/hvcC 的 `dvcC`/`dvvC` box，或读 `DOVI configuration record`）；
   - patch `libnplayer.media.android.so` 的 MIME 常量表，把某个不用的 MIME 等长改成
     `video/dvhe` 之类（注意 `video/dolby-vision` 18 字节 vs `video/hevc` 10 字节，不等长，
     要改 rodata + 重定位，比 1.86 的 `OMX.ffmpeg.`→`c2.android.` 难）；
   - 或在 Java 层拦截，把 DV 文件转交系统播放器（最省事，但等于放弃 nPlayer 的界面）。
3. **别碰 P5 的色彩转换**。P5 是 ICtCp + 专有映射，没有开源正确实现，
   只能依赖系统 DV 解码器。这条 1.117 的判断是对的。

---

## 三、给新实验项目的两条硬约束

1. **底座用官方原版 1.8.0.7 内层 APK**（`apk/inner1807/origin-1807.apk`），
   不要拿成品壳再套（老 1.7.7.7 有 Overlapped entries，LSPatch 直接拒）。
2. **构建链沿用 1.117 的**（JingMatrix LSPatch v1.2 + Java 21 + 16KB ELF 对齐），
   但**不要**再把 ffmpeg-build/ 放进 git（1.118 的 NDK 事故）。

---

## 附：复核用到的判据脚本思路

- dynsym 导出表：解析 ELF64 节头 → `.dynsym` + `.dynstr` → 枚举 `ff_*_decoder`。
- 注册判定：`.rela.dyn` 中 type=ABS64(257) 且 symbol 指向该符号 → codec_list 引用。
- configure 串：`.rodata` 内 `re.search(rb'--prefix=[^\x00]{50,4000}')`。
- MIME 表：`.rodata` 内 `re.findall(rb'video/[a-z0-9.-]+')`。
