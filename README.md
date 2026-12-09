# nplayer-lab

nPlayer 1.8.0.7 的改装项目。目标两件事：

1. **EAC3 / TrueHD / MLP 软解** —— ✅ **已完成**（1.213）
2. **Dolby Vision** —— ✅ **已完成**（1.235）

稳定版在 `D:/Documents/vibe_coding/nplayer`（1.118），**不动它**。

---

## Dolby Vision 已解决（1.235）

真机实测（OPPO PKJ110 / 骁龙 8 Gen3 / Android 17），P5 片源从偏绿恢复正常出画。

**根因**：nPlayer 不走 `AMediaCodec_createDecoderByType(mime)`，
而是硬编码组件名调 `createCodecByName("c2.qti.hevc.decoder")`。
P5 是 ICtCp，被通用 HEVC 解码器按 YCbCr 解释 → 偏绿。

**修法**：hook `dlsym`，把 `hevc.decoder` 换成 `c2.qti.dv.decoder`。

**用法**：三点菜单 →「解码器」下面的「杜比视界」开关 → 拨动即生效，
关菜单后自动重载 + 恢复进度 + 自动开播。

详细实现与踩坑记录见 `notes/dv-p5-solved.md`。

### 全片源验证

| 片源 | 结果 |
|---|---|
| H.264 | 正常（不介入，组件名不含 hevc） |
| 普通 H.265 | 正常 |
| DV P8 | 正常，与不开肉眼无差别 |
| DV P5 | **从偏绿变正常** |

判断方法：片源发绿 = P5，打开开关。

---

## 结论先行：EAC3 已修好

真机实测（RMX3800 / realme GT7 Pro，root）播 Insidious 2026
`3840x1604 / EAC3 6ch 48kHz / DV HDR HEVC`：**有声音**，
探针 `[1] name=eac3 enabled=true`（修复前是 `false`）。

### 根因（一句话）

`dist/nplayer-1.117.apk` 里的 `libffmpeg.so`，编译时带了

```
--disable-decoder=eac3 --disable-decoder=truehd --disable-decoder=mlp
```

**库里根本不存在这三个解码器。** `avcodec_find_decoder(0x15028)` 返回 NULL
→ 音轨无法启用 → `enabled=false` → `K0()` 判定不支持 → 弹窗 + 静音。

稳定版文档的结论是对的。lab 早期两份笔记推翻了它，那是**分析错库**导致的误判。

### 修法

重编 `libffmpeg.so`（去掉那三个 disable），替换内外层。
见 `tools/rebuild_ffmpeg.py`。

---

## 曾经踩的坑（省得下次再踩）

### 坑 1：分析错了库，结论全错

| 库 | 大小 | eac3 | `--disable-decoder` |
|---|---|---|---|
| `nplayer/apk/inner/lib/libffmpeg.so` | 13,441,504 | **有** | 0 个 |
| `nplayer/dist/nplayer-1.117.apk` 内 | 13,927,200 | **无** | **3 个** |

前者只是参考样本，后者才是打进 APK 的。早期结论全部来自前者，与实际无关。

### 坑 2：LSPatch 外层 so 才是实际加载的

外层 APK 的 `lib/arm64-v8a/` 也有一整套 so，**系统加载外层**；
内层 `assets/lspatch/origin.apk` 里的只是备份。改内层 = 白改。

### 坑 3：1.118 换库失败的真正原因（不是 BZip2）

两个编译错误：

1. **`B0` 宏污染**：`faandct.c` / `faanidct.c` 各自 `#define B0 1.0...` 没 `#undef`，
   4.3 的 unity build 把多个 .c 拼一起编时宏泄漏，污染 `hevc_mvs.c` 的
   `TAB_MVF_PU(B0)` → `y ## B0` 展开成 `y0x00000000`，编译直接失败。
   → 在这两文件**末尾**补 `#undef B0`（末尾才有效）。
2. **`faanidct.c` 缺 `emms_c`**：单独编译时没包含 `libavutil/internal.h`。

后果：`hevc_mvs.o` / `opus_pvq.o` 编不出来 → so 里 5 个符号是 UND →
`dlopen` 报 `cannot locate symbol "ff_hevc_luma_mv_merge_mode"`。

### 坑 4：链接必须 `-Wl,-Bsymbolic`

否则汇编目标文件（`aarch64/fft_neon.o`）对 `ff_cos_32` 等的绝对重定位报
`R_AARCH64_ADR_PREL_PG_HI21 cannot be used against symbol ... recompile with -fPIC`。

### 坑 5：nPlayer 不走 Android MediaCodec

用的是自带 FFmpeg 软解。所以 logcat 里**永远不会有音频的
`CCodec: Created component`**。把「没有这项日志」当成「没有解码」是错的。

### 坑 6：原厂 FFmpeg 的 codec_id 枚举被改过

- `truehd` = **0x1502c**（标准 0x1502f）
- `mlp` = **0x1501d**（标准 0x15006）

按标准枚举推算会全错。

### 一个走错方向但结论仍成立的枝节

`StreamInfo+0x50` 确实是 `enabled` 的读取来源（反汇编 `get_track` 没错），
但那只是**上报**状态，不是拦截原因。
往那里塞 `mov w8,#1`（1.210/1.211）只会让弹窗消失，不会让解码器出现。
`tools/patch_so_eac3.py` 留作反面教材。

---

## 构建

```bash
# 正式版（无任何诊断代码）
python tools/build_lab.py build --release
# -> out/nplayer-lab-1.213-release.apk

# 诊断版（注入 AudioProbe，播放时写 Download/nplab-eac3.txt）
python tools/build_lab.py build
# -> out/nplayer-lab-1.213.apk

# 用原厂 ffmpeg（回退）
python tools/build_lab.py build --release --orig-ffmpeg

# 校验
python tools/build_lab.py verify
```

release 版的特征（verify 会检查）：

- `classes.dex` / `classes2.dex` **与原版字节一致**（完全没动）
- `classes3.dex` 只删了旧 `RotExt`（必要）
- `classes4.dex` 只有 7 个 `RotExt` 类，**无 AudioProbe**
- 内外层 `libffmpeg.so` 都含 `ff_eac3_decoder`

## 重编 FFmpeg

```bash
python tools/rebuild_ffmpeg.py build   # 修宏 + 编缺失 .o + 重链接
python tools/rebuild_ffmpeg.py check   # 确认 eac3/truehd/mlp 符号
```

产物 `nplayer/ffmpeg-build/rebuild/libffmpeg.so`，build_lab 会自动用它。

## 设备上验证解码器（需 root）

```bash
adb push build/codec_check /data/local/tmp/
LIB=$(adb shell su -c 'ls -d /data/app/*/com.newin.nplayer.pro*/lib/arm64' | tr -d '\r')
adb shell su -c "LD_LIBRARY_PATH=$LIB /data/local/tmp/codec_check $LIB/libffmpeg.so"
```

⚠ Git Bash 必须先 `export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'`，
否则 `adb push` 的 `/data/local/tmp/...` 会被当成 Windows 路径。

## 目录

```
module-src/ext/     RotExt.java（旋转/比例） AudioProbe.java（诊断，仅诊断版）
tools/              build_lab.py 主构建 / rebuild_ffmpeg.py 重编 ffmpeg
                    codec_check.c symcheck.c 设备端解码器自检
notes/              排查过程与证据
out/                产物（gitignore）
```

## 待办

- **Dolby Vision**：未开始。注意本片是 `DV HDR H.265`，设备声明
  `hdrTypes` 里有 `DOLBY_VISION`，但 nPlayer 走软解，需单独查。
- 旧笔记里「推翻稳定版结论」的部分已被本轮真机实证推翻，**以本 README 为准**。

---

## 1.124-merged：并入主线的 EAC3 修复与权限功能

底座仍是本仓库的 DV 线（1.237），把另一条线（`vibe_coding/nplayer`，1.123）的三块改动并进来。

| 项 | 来源 | 状态 |
|---|---|---|
| EAC3 / TrueHD / MLP 软解 | 主线 1.123 的重编库 | 实测有声（6ch 48kHz 播满 12s） |
| 全文件访问权限 | 主线 1.119/1.120 | 弹窗引导正常，非 root 可用 |
| DV 开关 | 本仓库 1.235 | 功能保留 |

**为什么换掉 lab 原来的 ffmpeg 库**：那把库同样缺 `ff_seek_frame_binary` 里
`if (st->index_entries)` 的空检查（`cbz` 计数为 0），遇到无索引容器（TS）
在 `find_stream_info` 之前 seek 会段错误。主线的库已修（加显式 else 分支 +
120 符号 version-script 链接）。

合并时踩的坑：

1. **不能用原始壳重打** —— 直接拿 origin-1807 做壳会丢掉 1.117 的全部旋转补丁。
   正解是「1.117 的内层 + 带双权限的外壳」拼混合壳。
2. **LSPatch 外壳有重叠条目**，普通 zipfile 读取报 `Overlapped entries`。
   用 `nplayer/tools/clean_apk.py` 按本地文件头 raw 读后重打成干净 zip。
3. **批量删除会被安全钩子拦**（smali 目录 8000+ 文件）。构建工作目录改成
   `build/lab-<pid>`，每轮独立，不触发 rmtree。

产物：`out/nplayer-1.124-merged.apk`（68,955,405 B）。

---

## 构建前置（1.124 起本仓库自包含）

不再依赖 `vibe_coding/nplayer` 那条线。构建前需要本机存在：

| 路径 | 大小 | 说明 |
|---|---|---|
| `.tools/` | 25 MB | baksmali / smali / lspatch 等 jar |
| `vendor/shell-117-v12d.apk` | 66 MB | 1.117 内层 + 双权限的混合壳（旋转补丁的载体） |
| `vendor/libffmpeg-eac3.so` | 14 MB | 修好的 FFmpeg（EAC3/TrueHD/MLP + seek 空检查） |
| NDK（`NPLAYER_NDK_ROOT`） | 2.3 GB | 只编 `libnplabdv.so` 用，默认找 `nplayer/ffmpeg-build` |

前三项体积大、不入库；NDK 用环境变量指定：

```bash
export NPLAYER_NDK_ROOT=/d/path/to/ffmpeg-build
python tools/build_lab.py build --release
```

产物：`out/nplayer-1.124-merged.apk`。
