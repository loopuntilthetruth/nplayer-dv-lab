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

### ★ 1.117 本来就该有 EAC3 能力（推翻了稳定版结论）

稳定版记录说 nPlayer 的 FFmpeg 显式 `--disable-decoder=eac3/truehd/mlp`。
**这条是错的。** 从官方 `libffmpeg.so` 里提出真实 configure 串，一个 `--disable-decoder` 都没有：

```
--disable-shared --disable-debug --disable-programs --disable-doc
--enable-network --disable-encoders --enable-encoder=aac --enable-encoder=mjpeg
--disable-muxers --enable-muxer=mp4 --enable-muxer=mpegts --enable-muxer=spdif
--enable-bsfs --disable-devices --disable-filters
--enable-zlib --enable-bzlib --enable-openssl --enable-libdav1d
```

而且 eac3 解码器**已注册进 codec_list**（`.data.rel.ro` 里 446 个连续槽位，间距全 8 字节），
codec_id = 0x15028 与 FFmpeg 枚举一致。软解类 `FFmpegAudioDecoder` 完整存在。

### ★ 1.118 换库失败的真正原因（不是「路径更深」）

对比原厂库与 1.118 重编库的**导出符号**：

| | 原厂 | 1.118 重编 |
|---|---|---|
| 导出符号 | 5,611 | 5,422 |
| 丢失 | — | **319 个** |
| 其中 BZip2 | 有 | **全丢（35 个）** |

原厂把 BZip2 静态链进去并对外导出（`BZ2_bzDecompress` 等），
重编的 configure 写的是 `--disable-bzlib`。换库后这些符号消失，
**实验环境本身就是坏的**，所以「换库仍无声」不能证明「软解路径不通」。

另外：**nPlayer native 层不写 logcat**（`__android_log_print` 出现 0 次），
所以当时「无解码活动日志」这个观察**本身无效** —— 它压根不产生日志。

### 已排除的假设

| 假设 | 结果 |
|---|---|
| FFmpeg 缺 eac3 | ✗ 完整存在 |
| eac3 未注册 | ✗ 在 codec_list 里 |
| codec_id 不对 | ✗ 0x15028 正确 |
| 硬解失败无回退 | ✗ `AndroidMediaPlayer::new_audio_decoder` 先走软解链，成功就直接返回 |
| 硬解器抢占 | ✗ 软解有结果就不到 MediaCodec |

## 操作步骤

### 第 1 步：装 lab 包，播 EAC3 + 竖屏视频，抓两份日志

```bash
python tools/build_lab.py build      # 2 分钟左右（要反汇编两个 dex）
python tools/build_lab.py verify
adb install -r out/nplayer-lab-1.204.apk
```

装好后**做两件事**：

1. 播一个 EAC3 片源 10 秒（验证音频）
2. 从 NAS/SMB 打开那个会拉伸的竖屏视频（验证画面比例）

然后取两份日志：

```bash
adb shell cat /sdcard/Download/nplab-eac3.txt    # 音频探针
adb shell cat /sdcard/Download/nplab-smb.txt     # SMB 旋转解析全链路
```

或直接 `adb logcat -s nplab:V RotExt:V`。

### 1.204 相对 1.203 修了什么（收尾）

1.203 让画面正常了，但有两个副作用：

1. **`fixAspect` 日志刷屏**：`g0` 每帧调用，`fixAspect` 每帧命中，
   1 秒打出 80+ 行，把 logcat 环形缓冲冲掉，诊断反而失效。
   → 加 `lastFixSig` 去重，只在参数变化时打一次。
2. **`logRect` 每帧做反射**：`getMethod("getScalingMode")` 原本在去重**之前**，
   等于每帧一次反射查找；而且签名里含 `view.getWidth/Height`，
   布局过程中这两个值每帧在变 → 去重完全失效。
   → 签名改成只看 `w x h @ rot`，且反射挪到去重之后。

画面表现应与 1.203 完全一致，只是日志干净了、少了每帧反射开销。

### 1.202 相对 1.201 修了什么

**画面拉伸**：定位到 `RotExt.readRotationFromContainer` 的两个问题。

```java
// 旧：总超时 8 秒，SMB 上拉 16MB moov 根本不够
private static final long READ_TIMEOUT_MS = 8000;

// readAt 里：只要拿到部分数据就算成功
failed = total == 0;   // ← 拉一半也返回，得到截断的 moov
```

截断的 moov 解析不出 tkhd 矩阵 → `rot=0` → 不做宽高对调 → 竖屏拉伸。

改成**空闲超时**（连续 5 秒无新数据才判失败，总上限 30 秒），
并且在 `readAt` / `readRotationFromContainer` 的每个失败点都记 `scanLog`，
最终落盘到 `nplab-smb.txt`，能直接看出卡在第几跳、moov 是否完整。

**同时修掉一个会白干整个构建的坑**：RotExt 旧版定义在 `classes3.dex`，
新版编进 `classes4.dex`。同名类共存时 ART 取先出现的 → classes3 在 classes4 之前，
**旧版会赢，所有改动失效**。构建脚本现在会先把 classes3 里的
`ext/RotExt*` 全部删掉再打包（7 个 smali：RotExt + 5 个内部类 + State）。

判断 dex 归属必须按**类定义**看（解析 `class_defs`），
不能搜字节串——`classes2.dex` 里只是 `invoke-static Lext/RotExt;` 的**引用**，
按引用找会删错文件、删不到东西然后白跑一轮。

### 判读表 — EAC3

| 探针看到 | 含义 | 下一步 |
|---|---|---|
| 音轨 mime = `audio/eac3`，enabled=false | Demuxer 认得，但解码器没接管 | 查软解为何没成功 |
| 音轨 mime 是别的（如 `audio/ac3`） | Demuxer 认错了 | 补 codec 映射 |
| 有音轨但 `name` 为空/null | Demuxer 完全没识别 | 查 demuxer |
| enabled=true 但没声音 | 解码成功，问题在渲染/输出 | 查 AudioTrack / 声道映射 |

### 判读表 — 画面比例（看 `nplab-smb.txt`）

| 看到 | 含义 |
|---|---|
| `最终 rot=90/180/270` 但画面还是拉伸 | 解析对了，问题在布局（对调没生效） |
| `最终 rot=0` + `moov 不完整` | 超时导致 moov 截断 → 1.202 已放宽，若仍出现说明要更大 |
| `最终 rot=0` + `hop0 head短/空` | URLConnection 根本读不到数据（SMB 连接问题） |
| `最终 rot=0` + `未见 moov` | 盒子链扫了 32 跳没找到 moov（文件结构特殊） |
| `moov解析 rot=0` | 找到 moov 但 tkhd 里矩阵是单位阵（文件本身没旋转标记） |

### 第 2 步（可选）：对比实验

用手机自带的播放器播同一个 EAC3 文件。如果自带播放器也没声音，
说明问题在系统层（无解码器且无软解），nPlayer 能修；如果自带播放器有声音，
说明系统层有别的解码途径，可以从那边反推。

## 施工纪律

- 底座是 `nplayer/dist/nplayer-1.117.apk`（已打 Release 的稳定版），**只加探针，不改别的**。
- 改动在**内层** `assets/lspatch/origin.apk` 的 classes.dex，外层 dex 不能动。
- 新增的类放 `classes4.dex`（原版只有 classes~classes3，无冲突）。
- **不做换库**。原厂库已经够了，先查清「为什么没用上」。

### Dolby Vision（详见文末，EAC3 完成后再做）

OPPO PKJ110 有独立 DV 解码器（P5+P8 都支持），值得做。
realme RMX3800 没有，做不了。

## 硬约束

1. 底座是 `nplayer/dist/nplayer-1.117.apk`。**不改 native so**，先让探针说话。
2. 构建链沿用 1.117：JingMatrix LSPatch v1.2 + Java 21 + 16KB ELF 对齐。
3. **工具链目录绝不入 git**（1.118 把 NDK 提交进历史，push 被 GitHub 拒的事故）。
4. 别在 native 上做没验证过的补丁。

---

## ⏸ Dolby Vision（EAC3 完成后再做）

### OPPO PKJ110（SM8750 / Android 17）—— 能做

诊断结果：

```
HDR types : DOLBY_VISION HDR10 HLG HDR10+
DV 解码器 : c2.qti.dv.decoder            profiles: [0x20, 0x100]
DV 解码器 : c2.qti.dv.decoder.secure     profiles: [0x20, 0x100]
video/dolby-vision 声明=true 可创建=true
```

`0x20` = `DolbyVisionProfileDvheStn` = **Profile 5**
`0x100` = `DolbyVisionProfileDvheSt` = **Profile 8**

这台机器有独立的 DV 解码器，P5 和 P8 硬件都支持。
而 nPlayer 的 MIME 表里没有 `video/dolby-vision`（`dolby-vision`/`dvhe`/`dvh1` 串一次都没有），
所以 DV 片源被当普通 HEVC 喂进去 → P5 色彩错。

**改造路径**：让 nPlayer 对 DV 片源申请 `video/dolby-vision`。
- 识别 DV：解 `avcC`/`hvcC` 旁边的 `dvcC`/`dvvC` box，或读 DOVI configuration record
- 换 MIME：native 层 `AMediaCodec_createDecoderByType` 处改写，
  或在 `CodecInfo` 构造阶段把 mime 定成 DV

### realme RMX3800（SM8650 / Android 16）—— 做不了

```
HDR types : HDR10 HLG HDR10+
video/dolby-vision 声明=false
全部含 dolby/dv 关键字的解码器：（无）
```

**注意诊断器的一个误报**：这台机器 `createDecoderByType("video/dolby-vision")`
返回了 `c2.qti.hevc.decoder`（成功），但那是 `createDecoderByType` 的兜底行为落到了
默认 HEVC 解码器，**不代表支持 DV** —— HDR 列表里没有 DOLBY_VISION，
`dumpsys media.codec` 里也没有任何 dv 解码器。这台机器 P5 无解，P8 只能退回 HDR10 基础层。
