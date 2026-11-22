# Dolby Vision P5 偏绿：根因与对照实验（2026-11-22）

## 结论

**不是设置问题，是 nPlayer 把 DV 片源当成 SDR HEVC 硬解。**

## 判据 1：片源是 P5（已用 mkv_dovi.py 实测）

```
《空枪》...DoVi.H265...       dvcC  profile=5  level=8  rpu=1  el=0  bl=1
Insidious...DV.HDR.H.265...  dvvC  profile=8  level=6  rpu=1  el=0  bl=1
```

`el_present=0` + `dvcC`（而非 dvvC）= 纯 P5，无 HDR10 兼容层。
ICtCp 数据被按 YCbCr 解释 → 必然偏绿。

## 判据 2：nPlayer 传给系统的参数全是 SDR（真机 logcat）

```
CreateByComponentName: name c2.qti.hevc.decoder
configure: string mime = "video/hevc"          <- 请求通用 HEVC，不是 DV
  int32_t profile = 1                          <- HEVC Main（8bit），但这片是 10bit
  int32_t android._dataspace = 260             <- SDR / BT.709
  int32_t color-standard = 1                   <- BT.709
  int32_t color-transfer = 3                   <- SMPTE170M
  Buffer hdr-static-info = { 全 0 }            <- 无 HDR 元数据
W csd-0 size is 0                              <- 参数集没传
```

`CreateByComponentName` 出现 2 次 → 第一次建完立刻 stop 重建，解码器出过问题。

## 判据 3：对照组（极空间 com.zentraedi.zspace）怎么做的

它用 libVLC，logcat 里这行是决定性的：

```
VLC demux: Allow to use video/dolby-vision, set profile/level read from stream.
```

**VLC 请求的是 `video/dolby-vision` MIME，且把从码流读到的 profile/level
一起交给系统。** 所以系统给了 `c2.qti.dv.decoder`，DV 正确解码。

而 OPPO 自带播放器也偏绿 —— 说明它也按 `video/hevc` 走的。

## 判据 4：OPPO 的 DV 解码器确实可用（设备上实测）

```
createDecoderByType("video/dolby-vision")  -> 成功, configure(3840x1604) = 0 (OK)
createCodecByName("c2.qti.dv.decoder")     -> 成功, configure = 0 (OK)
```

系统能力没问题。

## 要修什么

不是「改一个 MIME 字符串」那么简单，需要同时做三件事：

1. **MIME** 改成 `video/dolby-vision`
2. **传 profile / level**（从 FFmpeg 的 DOVI record 读，libffmpeg.so 有完整能力）
3. **色彩元数据**：`dataspace` / `color-standard` / `color-transfer` 不能再报 SDR

只改 MIME 不改 2、3，DV 解码器收到的是「DV 容器 + SDR 参数」，结果仍然不对。

## 实现障碍

nPlayer 的 MIME 和色彩参数在 `libnplayer.media.android.so` 里，
通过 `AMediaFormat_setString/setInt32` 设置，字符串走 adrp+add 直接寻址
（不是 .data.rel.ro 里的指针表），指令级 patch 需要加代码空间。

更可行的路：**LD_PRELOAD 拦截 `AMediaCodec_createDecoderByType` +
`AMediaFormat_setString/setInt32`**，在检测到 DV 片源时改写。
但 nPlayer 跑在 LSPatch 下，LD_PRELOAD 的注入点要另外解决。

## 为什么 1.117 当初判定「不划算」

它的结论是「P5 无 HDR10 回退，必须系统 DV 解码器，nPlayer 内修不划算」。
前半句对，后半句在 OPPO 上其实可做 —— 系统有 `c2.qti.dv.decoder`。
只是改动量大（MIME + profile + 色彩元数据三处），不是几行 smali 能解决的。
