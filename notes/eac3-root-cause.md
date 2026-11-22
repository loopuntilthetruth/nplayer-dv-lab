# EAC3 根因定位（2026-11-22 静态分析）

## 结论一句话

**FFmpeg 侧完全正常（eac3 解码器已编入、已注册进 codec_list）。问题在 nPlayer 自有层，
不在解码器本身。** 1.118「重编 FFmpeg」之所以必然失败，就是因为改错了地方。

## 已排除的假设（都有判据）

| 假设 | 判据 | 结果 |
|---|---|---|
| FFmpeg 编译时 disable 了 eac3 | 从 `libffmpeg.so` 的 `.rodata` 提取真实 configure 串 | **否**，一个 `--disable-decoder` 都没有 |
| eac3 解码器符号缺失 | dynsym 导出 451 个 `ff_*_decoder` | **在**，`ff_eac3_decoder` @ 0xcc2c70 |
| eac3 没注册进 codec_list | `.rela.dyn` 里 ABS64 且 symbol 指向它 → 写入地址 | **已注册**，写入 0xca3ac8（`.data.rel.ro`），与 h264(0xca3498)/aac(0xca39d0)/ac3(0xca39e8)/mlp(0xca3b48)/truehd(0xca3c30) 同一连续数组 |
| codec_id 值不对 | 读 AVCodec 结构体：`ff_eac3_decoder` → name="eac3", type=1(音频), id=0x15028；对照 FFmpeg `codec_id.h` 枚举 | **正确**（AC3=0x15003, DTS=0x15004, MLP=0x15006, EAC3=0x15028, TRUEHD=0x1502f） |
| nPlayer 没有软解类 | dynsym 查 `FFmpegAudioDecoder` | **有**，open(AudioCodecInfo,bool)@0x7e7ec、open(AVCodecContext*)@0x7e900、decode@0x7eb60 |
| 硬解失败后不回退软解 | 反汇编 `AndroidMediaPlayer::new_audio_decoder`@0x39384 | **有回退**。流程：先 SPDIF → 再调基类 `MediaPlayerImpl::new_audio_decoder`（走 DTS/FFmpeg 链）→ 0x395e8 若拿到结果就返回，**根本不到 MediaCodec** |

## 实际调用链（反汇编还原）

```
AndroidMediaPlayer::new_audio_decoder (android.so @0x39384)
  ├─ 0x3948c  调 MediaPlayerImpl::new_audio_decoder  ← 先试软解链
  ├─ 0x39494  enable_spdif_output_priv()  → SPDIF 分支（常关，手机无 HDMI）
  ├─ 0x395e4  取上一步结果
  ├─ 0x395e8  cbnz x22 → 0x39648  ★ 软解成功就直接用，返回
  └─ 0x395ec  没拿到 → 再调一次 MediaPlayerImpl（兜底）
      └─ 若仍失败 → 0x396c0  走 [x21,#0x510] 硬解工厂 = create_audio_decoder
          create_audio_decoder (android.so @0x3c888, 80B) 无条件 new AndroidMediaCodecAudioDecoder
```

```
MediaPlayerImpl::new_audio_decoder (core.so @0x9c32c)
  ├─ 0x9c354  enable_spdif_output_priv → SPDIF(@0xdbd90)
  ├─ 0x9c38c  读 CodecInfo[0x1c] 的 codec_id，与 0x15004 比较 → DTSAudioDecoder(@0x10d264)
  ├─ 0x9c3f4  再次比较 0x15004
  └─ 0x9c4b0  否则 → FFmpegAudioDecoder(@0x7e488) + open(@0x7e7ec)
```

```
FFmpegAudioDecoder::open(AVCodecContext*)  (core.so @0x7e900)
  0x7e930  ldr w0,[x22,#0x18]      ; AVCodecContext->codec_id
  0x7e934  bl avcodec_find_decoder
  0x7e938  cbz x20, 0x7eaf4        ; 找不到 → 失败返回
  0x7e984  bl avcodec_open2
```

```
avcodec_from_codec_info (core.so @0x7e2a8)
  0x7e2d0  avcodec_alloc_context3(NULL)
  0x7e310  CodecInfo[0x18] == 1  → 音频分支，把 codec_id 写进 AVCodecContext
```

## 弹窗「此编码解码器不受支持」的真正来源

**不是** native 报错，是 Java 层主动弹的。资源名 `string/not_support_code`（0x7f0f0206）。
`PlayerServiceV2.java:317`（V2 界面）：

```java
public void onAudioStreamChanged(MediaPlayer mp, int i) {
    ...
    String t0 = t0(mp);                                  // = trackInfo[selected].getName()
    if (!K0(mp) && t0 != null) {
        Toast.makeText(this, String.format("%s (%s)",
            getString(R.string.not_support_code), t0.toUpperCase()), 0).show();
    }
}

public boolean K0(MediaPlayer mp) {                       // :1779
    int idx = mp.getSelectedAudioStreamIndex();
    if (idx < 0) return true;
    try {
        if (mp.getTrackInfo().get(idx).isEnabled()) return true;   // ★ 音轨 enabled 就不报
        return mp.isSPDIFOutput();
    } catch (IndexOutOfBoundsException e) { return true; }
}
```

即：**音轨 `isEnabled()` 为 false 且 SPDIF 未开 → 弹窗**。
EAC3 解码器建不起来，音轨自然不 enabled，于是弹。

## 下一步（需要真机验证）

静态分析已经排除了「FFmpeg 缺解码器」和「无软解回退」两个假设。
剩下唯一可能：**Demuxer 给出的 CodecInfo 里 codec_id 不是 0x15028**（比如填了 UNKNOWN=0，
或填了 AC3 的 0x15003 但 payload 是 E-AC3），导致 `avcodec_find_decoder` 返回 NULL。

## ★★ 1.118 换库失败的真正原因（新发现，推翻了「路径更深」的说法）

对比原厂库与 1.118 重编库的**导出符号集**：

| | 原厂 libffmpeg.so | 1.118 重编库 |
|---|---|---|
| 导出符号 | 5,611 | 5,422 |
| **丢失的导出** | — | **319 个** |
| 其中 BZ2（BZip2）函数 | 有 | **全丢**（35 个） |

原厂库把 **BZip2 静态链进来并对外导出**（`BZ2_bzDecompress`、`BZ2_bzCompressInit`、
`BZ2_bzRead` 等 35 个），配置串里对应 `--enable-bzlib`。nPlayer 的其他 so 依赖这些符号。

重编库的 configure 虽然也有 `--enable-zlib`，但**没有 `--enable-bzlib`**
（对比原厂串是 `--enable-zlib --enable-bzlib --enable-openssl --enable-libdav1d`，
重编串只有 `--enable-zlib --disable-bzlib --disable-openssl --disable-libdav1d`）。

→ 换库后 BZ2 符号消失，**加载期或运行期符号解析失败**，
这才是「换库后 EAC3 仍无声、且看不到解码活动」的最可能解释。
不是「nPlayer 音频选择路径更深」。

### 最重要的推论：1.118 的实验结论不可信，需要重做

原厂库本来就有完整 eac3 解码器（已注册进 codec_list，codec_id 正确）。
所以**根本不需要换库** —— 1.117 就已经具备 EAC3 软解能力。

要做的是找出为什么这个能力没被用上。而 1.118 那次「换库 → 仍无声」的结论，
因为引入了一个残缺的库，**不能用来证明「软解路径不通」**。

## 下一步（需要真机验证）

静态分析已经排除：
- ✗ FFmpeg 缺 eac3 解码器（完整在）
- ✗ eac3 没注册（在 codec_list 里，446 项连续数组）
- ✗ codec_id 不对（0x15028 与 FFmpeg 枚举一致）
- ✗ 没有软解回退（`AndroidMediaPlayer::new_audio_decoder` 先走软解链）
- ✗ 硬解器抢占（软解成功就直接返回，不到 MediaCodec）

**剩下唯一没验证的：nPlayer 到底有没有走到 `FFmpegAudioDecoder`。**

关键陷阱：**native 层不写 Android 日志**（`__android_log_print` 出现 0 次），
所以「1.118 无解码活动日志」这个观察本身就是无效证据 —— 它压根不产生日志。

验证手段（按可靠性排序）：

1. **在 1.117 上直接播 EAC3**（不带任何换库）。如果 1.117 就有声音，
   那整件事是个乌龙，1.118 的换库反而把它弄坏了。
2. **用 `dumpsys media.metrics` 看音频输出**：能看出有没有解码、采样率、声道数。
3. **Java 层插桩**：在 `PlayerServiceV2$c.onAudioStreamChanged` 里打印
   `trackInfo.getName()` 和 `isEnabled()`，看 nPlayer 认为音轨是什么、有没有启用。
   这个最安全（纯 smali 注入，不碰 native）。

## 环境备忘

- 反汇编：`ffmpeg-build/android-ndk-r27c/toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-objdump.exe`
- 读 ELF 符号：`llvm-readelf.exe --dyn-syms`
- ABS64 重定位必须按 **符号索引**（`info>>32`）比对，不能用 addend —— 这点踩过坑
- `.data.rel.ro` 里的指针在文件里是 0，必须按重定位表解析才能得到真实值
- nPlayer native 层**不写 logcat**，所有「无日志」的观察都不能当证据

---

## 附录：竖屏拉伸追踪（2026-11-22 16:47 实测日志）

### 关键事实

用户报的「竖屏拉伸」实际是个 **3840x1604 的横屏电影**（2.39:1）：

```
Insidious.Out.of.the.Further.2026.2160p.iT.WEB-DL.DDP5.1.DV.HDR.H.265-BYNDR.mkv
```

日志时间线（OPPO PKJ110）：

```
16:47:00.226  g0 rect=1440x810   rot=0  container=1440x3168   ← 上一个视频的残留
16:47:00.424  b0 event 3840x1604 (w-call=true) rot=0         ← native 上报正确
16:47:00.424  g0 rect=1440x601   rot=0  container=1440x3168  ← 正确！1440*1604/3840=601
16:47:00.509  g0 rect=1440x3168  rot=0  container=1440x3168  ← 错！被撑到满高
16:47:00.518  [scan] hop0 ...                                 ← SMB 扫描此刻才开始
```

### 排除的可能

- **不是 RotExt 算错**：`rot=0` 时 `rectW/rectH` 原样返回入参，不做任何变换。
- **不是 SMB 扫描抢带宽**：scan 在 `.518` 才开始，错的 g0 在 `.509`，早 9ms。
- **不是 retriggerLayout 触发**：`smb-scan` 到 `01.279` 才结束，远晚于 `.509`。
- **不是 EAC3/探针引起**：`b0` 上报的 3840x1604 完全正确。

### 结论

`1440x3168` 是 **native / 布局层自己算的**（`android._video-scaling = 1`）。
在 rot=0 的正常路径上，第一次算对（601），第二次算成容器满高（3168）。

这是 1.117 就存在的老问题，不是 lab 引入的（1.201/1.202 的 RotExt 与 1.117 逐字节一致，
campos 只有 classes.dex 被改）。

### 1.203 的处理：不去猜原因，做比例纠正

`RotExt.fixAspect()`：当 native 给的落屏矩形比例与视频实际比例偏差 >12% 时，
**保持宽度、按视频比例重算高度**。只在 rot==0/180 介入，90/270 走原有对调路径。

判据用 12% 容差：正常 letterbox/pillarbox 缩放不会偏这么远，
只有「算成容器满高」这种错误才会远超。

副作用待实测：如果 native 的坐标系是居中放置，只改高度可能导致位置偏移。
日志会打出 `fixAspect WxH -> WxNH (video=... rect=... want=... err=...%)`，
实测看是否真的修好且不歪。

---

## ★★ EAC3 铁证（2026-11-22 17:42 探针首次成功落盘）

`nplab-eac3.txt` 终于拿到了（1.205 修好了 MediaStore 写入）。**41 条轨道**：

```
[0] name=hevc    enabled=true   trackType=1   fmt={width=3840, height=1604}
[1] name=eac3    enabled=false  trackType=2   fmt={channel=6, sampleRate=48000}   <== SELECTED
[2..40] name=subrip enabled=true trackType=0
```

`decoderType=1 (built-in)`，`isSPDIFOutput=false`，`selectedAudioStreamIndex=1`。

### 结论（推翻此前所有假设）

1. **Demuxer 完全认得 eac3** —— 名字对、6 声道对、48kHz 对。
   所以「codec_id 填错」「avcodec_find_decoder 失败」这一串推断**全部不成立**。
2. **音轨被正确选中**（`selectedAudioStreamIndex=1` 指向 [1]）。
3. **唯一的异常是 `enabled=false`。**

`K0()` 的语义：
```java
if (idx < 0) return true;
if (trackInfo[idx].isEnabled()) return true;   // ← 这里是 false
return isSPDIFOutput();                        // ← 也是 false
```
→ 返回 false → 弹「此编码解码器不受支持。(EAC3)」

**所以真正要查的是：谁把 eac3 音轨设成了 enabled=false。**
不是「解码器存不存在」，而是「音轨启用流程在哪一步失败」。
最可能是 `selectTrack` → native 侧建解码器失败 → 回滚成 disabled。但目前 native
不写 logcat，看不到失败点。

下一步候选（待定）：
- 在 `MediaPlayer.selectTrack` / `setTrackEnabled` 附近插桩，看调用有没有发出
- 或者看 `getTrackInfo()` 里 enabled 是怎么算的（nPlayer 自己维护，还是问 native）
- 1.118 那套「换 ffmpeg 库」确实无关：库里有 eac3、也注册了、demuxer 也认，
  问题在音轨启用这一环

---

## 横屏满屏：skip 不是元凶，ASPECT_TOL 阈值太松

1.205 强制 `g0` 的 skip=false 后实测：

```
17:42:42.218  竖屏  g0-in w=1440 h=601  skip=false → aspect=2.396 vs 2.394 ✔
17:42:46.696  横屏  g0-in w=3168 h=1440 skip=false → aspect=2.200 vs 2.394 ✘
```

**skip 本来就是 false**，强制那一下完全没起作用。

真正原因：`fixAspect` 的阈值是 12%，横屏误差只有 **8.1%**，被漏掉了。

| 方向 | 容器 | 上层传入 | 比例 | 误差 | 应纠正为 |
|---|---|---|---|---|---|
| 竖屏 | 1440x3168 | 1440x3168 | 0.455 | **81%** | 1440x602 ✔ 已纠正 |
| 横屏 | 3168x1440 | 3168x1440 | 2.200 | **8.1%** | 3168x1323 ✘ 漏了 |

1.206 把 `ASPECT_TOL` 收到 **3%**。正常 letterbox 的误差应是 0.x% 级，
3% 足够容纳整数取整。

补充：转屏后 `mode` 从 1 变成 3（`toggleScreen` 在 1/3/2 间循环），
但不管 mode 是几，判据都是「矩形比例 == 视频比例」，与 mode 无关。

---

## ★★★ 关键转折：音频解码器从未被创建（2026-11-22 18:13）

`nplayer-diag (20).txt` 全文里，「实际创建的解码器组件」只有两处，全是 HEVC：

```
CCodec: allocate(c2.qti.hevc.decoder)
CCodec: Created component [c2.qti.hevc.decoder]
CCodec: allocate(c2.qti.hevc.decoder)
CCodec: Created component [c2.qti.hevc.decoder]
```

**没有任何音频解码器，连 AudioTrack 都没有。**

### 这推翻了「解码器创建失败后回滚」的假设

不是「尝试建 eac3 解码器 → 失败 → enabled 回滚为 false」，
而是 **nPlayer 压根没进入音频解码阶段**。`enabled=false` 是更早的决策结果。

再结合探针数据：
```
selectedAudioStreamIndex=1        ← native 说选中了索引 1
[1] name=eac3 enabled=false       ← 但这条是 disabled
```

这两个状态本身矛盾：选中了却不启用。
说明 native 侧「选中 → 尝试启用 → 启用不了 → 保持 disabled」，但没走到建解码器。

### 可能的跳过条件（未验证）

1. 6 声道 + 非 SPDIF 输出 → 被主动跳过（1.208 正在测这个）
2. 需要 license 才能启用的编码（DTS 有 installDTSDecoderLicense，Dolby 没找到对应接口）
3. 某个 openState 判定里对 eac3 硬编码了排除

### 1.207 的插桩缺陷（已修）

`getTrackNative 原始 JSON` 那一段输出为空。原因：
`getTrackCountNative` / `getTrackNative` 定义在 `NewinMediaPlayer` 上，
而 `mp.getClass()` 拿到的是 `MediaPlayer`（包装类），
原来的查找只走父类链、且异常被 catch 吞掉。
1.208 改成 `findMethodDeep`（getDeclaredMethod + 逐级父类）+ 显式打异常。

---

## ★★★★ 找到 enabled 的真正判定点（2026-11-22 反汇编）

### 轨道 JSON 在哪生成

不是 media.core.so，是 **`libnplayer.so`**。全库唯一同时含
`sampleRate` / `subtype` / `divx_packed` / `channel` 的 so。
证据（字符串常量，连续拼在 .rodata）：

```
lyrics.{.Video., .width: .height: .divx_packed: ."true".Audio.sampleRate: .
channel: .Subtitle.Attachment.Unknown.name: .subtype: .,.language:.description:.enabled:.true.false.}.
```

### 调用链

```
Java  getTrackNative(i)                    (NewinMediaPlayer, native 方法)
  ->  Java_com_..._NewinMediaPlayer_getTrackNative   (libnplayer.so @0x2545c)
      -> NativePlayerView::get_track(int)             (libnplayer.so @0x25fc0, 2024B)
         -> MediaPlayer::get_stream_info(i)      -> StreamInfo*
         -> MediaPlayer::get_codec_info(i)       -> CodecInfo*
```

### 决定 enabled 的三条指令

```asm
26610:  394142e8    ldrb w8, [x23, #0x50]   ; ★ x23 = StreamInfo*, 读 +0x50 那个字节
26614:  adrp x9, 0x4e000
2661c:  add  x9, x9, #0xd50                ; "true"
26620:  add  x10, x10, #0xd55              ; "false"
26624:  7100011f    cmp  w8, #0x0
2662c:  9a890141    csel x1, x10, x9, eq    ; 字节==0 -> "false"，否则 "true"
```

**`enabled` 就是 `StreamInfo + 0x50` 的 1 个字节。** 该片这里是 0。
没有任何许可证检查、没有解码器试探 —— 纯粹读一个结构体字段。

### 所以问题变成了：谁把 StreamInfo+0x50 写成 0？

这是下一步要查的（`get_stream_info` 的返回，或 demuxer 填 StreamInfo 的地方）。

### ⚠ 重要坑：dist 与 apk/inner 两份 libnplayer.so 不是同一份

| 来源 | 大小 | get_track 地址 | enabled 判断点 |
|---|---|---|---|
| `apk/inner/lib/libnplayer.so` | 403,512 | 0x25590 | 0x25be0 |
| `dist/nplayer-1.117.apk` 内层 | 415,800 | 0x25fc0 | **0x26610** |

两者函数结构完全一致，整体平移 +0x430。
构建用的是 dist 那份，所以补丁偏移必须取自 dist。
`tools/patch_so_eac3.py` 里用「补丁点 + 前后两条指令」三重校验，
版本不对会直接报错，不会静默打歪。

### 1.210 的实验补丁

```
0x26610: e8424139 (ldrb w8,[x23,#0x50])  ->  28008052 (mov w8,#1)
```
4 字节等长替换，文件大小不变，只改这一个 so。

预期二选一：
- **有声音** -> 解码链路本身通，只是启用条件错了 -> 查 StreamInfo+0x50 的写入方
- **仍无声** -> 解码器真建不起来，enabled 只是表象 -> 查 FFmpegAudioDecoder::open

---

## ★★ 1.210 为什么没生效：改错了层

实测 1.210（只改了内层 so）后：
- `enabled:"false"` 依旧（JSON 原话已拿到）
- logcat 里仍然只有 2 次 `c2.qti.hevc.decoder`，无任何音频解码器

原因：**LSPatch 外层 APK 的 `lib/arm64-v8a/` 里也有一整套 so（19 个）**，
系统实际解压并加载的是**外层那份**；内层 `assets/lspatch/origin.apk` 里的 so 只是备份。

检查发现：
```
外层 lib/arm64-v8a/libnplayer.so  415800  @0x26610 = e8424139  ← 原版，没改
内层 lib/arm64-v8a/libnplayer.so  415800  @0x26610 = 28008052  ← 改了但没用
```

1.211 起改成**内外层同时替换**，并在 verify 里加一道外层 so 检查。

### 顺带确认的好消息：反射修好了

1.209 的 `findMethodDeep` + `mMediaPlayer` 字段取对象生效，拿到了 native 原始 JSON：

```
impl=com.newin.nplayer.media.NewinMediaPlayer
trackCountNative=41
[0] {type: "Video", width: "3840", height: "1604", name: "hevc", subtype: 0,...
     enabled:"true"}
[1] {type: "Audio", sampleRate: "48000", channel: "6", name: "eac3", subtype: 8192,
     language:"eng",description:"",enabled:"false"}
[2] {type: "Subtitle", name: "subrip", subtype: 0,...
```

注意 `subtype: 8192`。EAC3 在 FFmpeg 里的 codec_id 是 0x15028，
而 8192 = 0x2000，这是 **StreamInfo.subtype 字段**（不是 codec_id）。
把它和 subtype 8192 对照 FFmpeg 的 AVCodecID：
AV_CODEC_ID_EAC3 = 0x15028 = 86056，不是 8192。
→ 8192 应该是 nPlayer 自己的 subtype 枚举，不是 codec_id。

`downmix=OK` 也确认了：`setAudioOutputStereoDownmix(true)` 调用成功了，但对 enabled 无效。

---

# ★★★★★ 结论定案（2026-11-22 19:25，真机 root 实证）

## 一句话

**实际打包用的 `libffmpeg.so` 里真的没有 eac3/truehd/mlp 解码器**，
configure 串明确写着 `--disable-decoder=eac3 --disable-decoder=truehd --disable-decoder=mlp`。
稳定版文档的结论是对的；**我之前推翻它是错的**——因为我分析错了库。

## 铁证（在 RMX3800 上 dlopen 真库跑出来的）

```
=== libffmpeg 解码器自检 ===
  AAC    0x15002  -> name=aac            id=0x15002
  AC3    0x15003  -> name=ac3            id=0x15003
  DTS    0x15004  -> name=dca            id=0x15004
  EAC3   0x15028  -> NULL   <<< 查不到
  TRUEHD 0x1502f  -> NULL（返回的是错的 binkaudio_rdft）
  FLAC   0x1500c  -> name=flac
  HEVC   0xad     -> name=hevc

--- avcodec_find_decoder_by_name ---
  "eac3"   -> NULL
  "ac3"    -> FOUND
  "truehd" -> NULL
  "mlp"    -> NULL

--- dlsym 符号 ---
ff_eac3_decoder    NULL
ff_ac3_decoder     FOUND
ff_truehd_decoder  NULL
ff_mlp_decoder     NULL
```

## 我错在哪（重要教训）

| 库 | 大小 | md5 | eac3 | disable-decoder |
|---|---|---|---|---|
| `nplayer/apk/inner/lib/libffmpeg.so`（官方原版） | 13,441,504 | ac824a86 | **有** | **0 个** |
| `nplayer/dist/nplayer-1.117.apk` 里（实际打包用的） | 13,927,200 | cb45c9f0 | **无** | **3 个** |

**前者只是参考样本，后者才是真正打进 APK 的。**
我前面所有"零个 disable"、"符号在 codec_list 里"的论断，全部来自前者，与事实无关。

真实的 configure 串（从 dist 那份提取）：
```
... --enable-static --disable-shared --cross-prefix=/usr/local/ndk-standalone/android-21/arm64/bin/aarch64-linux-android- --enable-libdav1d --disable-decoder=eac3 --disable-decoder=truehd --disable-decoder=mlp --pkg-config=pkg-config
```

## 连带修正：几个之前的"发现"都不成立

- ❌「eac3 已注册进 codec_list」→ 那是官方原版库，dist 里根本没有
- ❌「codec_id 0x15028 与枚举一致所以能找到」→ 找不到，因为解码器没编进去
- ❌「Demuxer 完全认得 eac3」→ 这部分是对的（探针证实了 name=eac3/6ch/48kHz），但认得 ≠ 能解
- ❌「1.118 换库失败是因为丢了 BZip2 符号」→ 当时没验证运行时，纯推测。真实原因待查
- ✅「enabled=false 是 GetTrackNative 读 StreamInfo+0x50」→ 反汇编结论仍成立
  但那只是**上报**状态，不是拦截原因。1.210/1.211 的 mov w8,#1 补丁方向无效

## 真正要做的事

**重编 libffmpeg.so，去掉 `--disable-decoder=eac3/truehd/mlp`。**
这可能本来就是 1.118 做过的事——但当时没验证成功与否，
以及是否因为别的原因（如 16KB 页对齐、符号丢失）导致加载后行为异常。
现在有 root，可以在真机上逐一验证每一步，不会再靠猜。

## 工具

- `tools/codec_check.c` — 设备上 dlopen libffmpeg 并甩出解码器清单
- `tools/symcheck.c` — 设备上 dlsym 查 ff_*_decoder 符号
- 运行方式：
  ```
  adb push codec_check /data/local/tmp/
  adb shell su -c 'LD_LIBRARY_PATH=<libdir> /data/local/tmp/codec_check <libdir>/libffmpeg.so'
  ```
- ⚠ Git Bash 必须 `export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'`，
  否则 adb push 的 `/data/local/tmp/...` 会被当成 Windows 路径

---

# ✅ 已解决（2026-11-22 19:39 真机验证）

## 结果

RMX3800（realme GT7 Pro，root）上播 Insidious 2026 EAC3 6ch：

- **有声音了**
- 探针 `[1] name=eac3 enabled=true`（原来是 false）
- native 原始 JSON `enabled:"true"`
- **没有**开 SPDIF 直通，也**没有**开 downmix（1.213 已移除强制 downmix）

## 最终根因（一句话）

`dist/nplayer-1.117.apk` 里的 `libffmpeg.so` 编译时带了
`--disable-decoder=eac3 --disable-decoder=truehd --disable-decoder=mlp`，
库里根本不存在这三个解码器。`avcodec_find_decoder(0x15028)` 返回 NULL →
nPlayer 无法启用音轨 → `enabled=false` → `K0()` 判定不支持 → 弹窗 + 静音。

## 修复方式

重编 `libffmpeg.so` 并替换（内外层都换，外层才是实际加载的）。

重编过程踩到两个坑，都是 1.118 当年失败的真因：

1. **B0 宏污染**：`faandct.c` / `faanidct.c` 各自 `#define B0 1.0...` 没有 `#undef`，
   4.3 的 unity build 把多个 .c 拼一起编时宏泄漏，
   污染 `hevc_mvs.c` 的 `TAB_MVF_PU(B0)` → `y ## B0` 展开成 `y0x00000000`，
   报 `use of undeclared identifier 'y0x00000000'`。
   → 在这两个文件**末尾**补 `#undef B0`（必须在末尾，unity build 才生效）。
2. **faanidct.c 缺 `emms_c`**：单独编译时 `libavutil/internal.h` 没被包含。
   → 补 `#include "libavutil/internal.h"`。

修好后 `hevc_mvs.o` / `opus_pvq.o` / `faandct.o` / `faanidct.o` 四个都能编出来，
链接不再有 UND 符号，dlopen 通过。

链接参数关键点：
```
clang -shared --whole-archive <all .o> --no-whole-archive -Wl,-Bsymbolic -lm -lz
```
**`-Bsymbolic` 必须加**，否则汇编目标文件（aarch64/fft_neon.o）对
`ff_cos_32` 等的绝对重定位会报
`R_AARCH64_ADR_PREL_PG_HI21 cannot be used against symbol ... recompile with -fPIC`。

## 副产品发现

- nPlayer 用的是**自带 FFmpeg 软解**，不走 Android MediaCodec。
  所以 logcat 里**永远不会有音频解码器的 `CCodec: Created component`**。
  我之前把「没有这项日志」当成「没有解码」是错的。
- 原厂 FFmpeg 的 codec_id 枚举与标准不符：
  `truehd` = 0x1502c、`mlp` = 0x1501d（标准分别是 0x1502f / 0x15006）。
  按标准枚举推算会全错。
- `StreamInfo+0x50` 确实是 `enabled` 的读取来源（反汇编没错），
  但它只是**上报**状态，不是拦截原因。1.210/1.211 往那里塞 `mov w8,#1`
  方向无效——只是让弹窗消失，不会真的让解码器出现。

## 工具沉淀

- `tools/rebuild_ffmpeg.py` — 不用 make 重编 libffmpeg（修宏 + 编缺失 .o + 重链接）
- `tools/codec_check.c` — 设备上 dlopen 并列出解码器：`avcodec_find_decoder(id)`
- `tools/symcheck.c` — 设备上 dlsym 查 ff_*_decoder 符号
- `tools/patch_so_eac3.py` — 已废弃（方向错的实验，保留作教训）
