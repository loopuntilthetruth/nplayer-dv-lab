# 原盘（BDMV）播放：进度与结论

## 目标

在 nPlayer 里直接播 SMB 上的原盘文件夹（BDMV 结构），
不转 MKV，不要花絮，主片当普通文件播。

样本：`Memoirs of a Geisha 2005 UHD BluRay 2160p HEVC Atmos TrueHD7.1-MTeam`

## 原盘结构（已实测）

```
BDMV/STREAM/00001.m2ts   83140061184 (83GB)  ← 整部电影，单文件
BDMV/PLAYLIST/00095.mpls      13100         ← 主播放列表（101 段, 1.88h）
其余几百 MB                                   ← 花絮/预告片
```

**主片是单一文件，不需要拼接。** 这对实现有利。

## 原盘流构成（ffmpeg 实测，30 条流）

```
#0:0  HEVC Main10 3840x2160  主画面
#0:1  HEVC Main10 1920x1080  画中画
#0:2  TrueHD Atmos 7.1       主音轨
#0:3  AC-3 5.1               TrueHD 兼容层
#0:4-8  DTS-HD MA 5.1 ×5
#0:9-10 AC-3 5.1 ×2
#0:11-29 PGS 字幕 ×19
```

字幕 19 条、音轨 10 条。`MediaInfoFetcher` 压力大。

## 已确认的事实

### 1. nPlayer 内部对原盘零支持

| 层 | 检查 | 结果 |
|---|---|---|
| libffmpeg.so | bluray demuxer | ❌ 只有 `ff_pcm_bluray_decoder`（LPCM 音频，无关） |
| libnplayer.media.core.so | m2ts/PLAYLIST | 仅普通字符串，无解析逻辑 |
| 所有 dex | `BDMV`/`MPLS` | ❌ 零命中 |

`libffmpeg.so` 编译时没带 `--enable-libbluray`，FFmpeg 那条路也堵死。

### 2. `.m2ts` 扩展名被拒绝

用 intent 打开 `.m2ts` → 弹窗「媒体类型无效」。
so 里只找到 `.ts` 字样，没有 `.m2ts`。

### 3. 但「媒体类型无效」不止针对 .m2ts

**关键发现**：用 `file://` intent 打开**正常 mp4** 也报同样错误。

```
标题栏：tiny.mp4        ← 文件名正确传入
弹窗：媒体类型无效       ← 一样报错
```

**结论：`file://` intent 这条路本身走不通**，不能用它验证播放能力。
必须从 App 自己的列表里点文件。这是前面十几轮测试全部白做的原因。

### 4. 文件列表看不到推送的文件

```
su 10380 -c "ls /storage/emulated/0/Movies/TEST/"
→ Permission denied
```

nPlayer uid = 10380。adb 推送的文件属主是 shell，App 读不到。
`MANAGE_EXTERNAL_STORAGE: default`（未授予），且 **manifest 里没声明**
`MANAGE_EXTERNAL_STORAGE` —— 所以设置页那个开关是灰的，无法打开。
这是 nPlayer 自身设计：靠媒体库(MediaStore)读文件，不扫目录。

## 崩溃记录（重要，别误判）

### 崩溃 1：ff_seek_frame_binary 空指针

```
signal 11 (SIGSEGV), fault addr 0x0
#00 libffmpeg.so  ff_seek_frame_binary+196
#01 libffmpeg.so  av_seek_frame+580
#03 libnplayer.media.core.so  MediaInfoFetcher::do_fetch
```

**原因：用 `head -c 30MB` 硬切 83GB 文件。** TS 流被截断后
FFmpeg 找不到关键帧锚点。**不是 nPlayer 的问题，不是 hook 的问题**
（当时开关=关，hook 只做原样透传）。

正确切法：用 ffmpeg `-ss 15 -t 120 -c copy`，生成的文件带完整锚点。

### 崩溃 2：ffmpeg 生成的 m2ts 前多 4 字节

```
0e bf 46 22 | 47 40 11 10 ...   ← 前 4 字节多余
```

标准 m2ts 应从 `47 40` 开始。已用 python 去掉前 4 字节修正（test3.ts）。
**但这个修正是否解决了问题，还没验证。**

## 测试环境现状

- 设备：真我 GT6（RMX3800），Android 16，SM8650，**有 root**
- 主空间 User 0 / 分身 User 999（MultiApp，nPlayer 跑在分身里）
- 但 MediaStore 里文件 `_data` 都指向 `/storage/emulated/0/`，
  两个空间共用同一份存储，不是隔离问题

## 明天从这里继续

### 第一步：确认列表能显示什么

`/sdcard/Movies/TEST/` 里已放三个文件，让用户手动看主应用列表：

```
a.mkv      480KB  标准 MKV，nPlayer 一定认识
tiny.mp4   480KB  标准 MP4
tiny.ts    521KB  TS 封装
```

判读：
- **三个都看到** → 权限没问题，直接测播放
- **只看到 mkv/mp4** → nPlayer 不认 .ts，需改扩展名白名单（明确改造点）
- **一个都看不到** → 权限问题，用 root 改文件属主为 10380

**用户实测反馈：显示 0 个文件。**

三个文件（a.mkv / tiny.mp4 / tiny.ts）一个都不显示 → 命中上面第三种情况：
**权限问题，不是扩展名问题**。

所以 .ts 到底认不认，目前还没验证出来 —— 先解决权限。

### 明天第一件事：解决文件不可见

线索：
- nPlayer uid = 10380
- adb 推送的文件属主是 shell（或 u0_a300），权限 `rw-rw----`
- `su 10380 -c "ls /storage/emulated/0/Movies/TEST/"` → Permission denied
- sdcard 是 FUSE 挂载，`chmod`/`chown` 在 FUSE 层会被忽略
- MANAGE_EXTERNAL_STORAGE 未声明，设置页开关是灰的，开不了

可选方向（按优先级）：
1. **用 nPlayer 自己下载/新建文件** —— 在 App 内的「下载」功能里
   建一个文件，看属主是什么，照着改
2. **改用 SMB 路径测** —— 最终目标本来就是 SMB 原盘。
   让用户在 App 里手动连 SMB 播放，绕开本地存储权限问题。
   **这可能是最直接的验证路径。**
3. root 下用 `su 10380` 直接写入文件（以 App 身份创建，属主天然对）
4. 若都失败，考虑改 App 的权限声明（加 MANAGE_EXTERNAL_STORAGE
   到 manifest，需重打包）

### 第二步：如果 .ts 能认，测原盘直读

关键问题：83GB 走 SMB，`MediaInfoFetcher` 要扫多久？
能不能直接播而不用等扫完？

### 第三步（若 .ts 不认）：改白名单

要找 nPlayer 判断扩展名的地方，把 m2ts 加进去。
注意 `.ts` 在 so 里出现过，`.m2ts` 没有 —— 白名单可能在 Java 层。

## 教训（写给自己）

1. **不要用 `file://` intent 验证播放能力** —— 这条路径本身被拒，
   会把「打不开」误判成「格式不支持」。浪费了十几轮。
2. **不要用 `head -c` 切媒体文件** —— 必然缺索引，会崩。
3. **手机息屏时截图是黑的** —— 先查 `dumpsys power | grep mWakefulness`。
4. **不要用 `force-stop` 后当成崩溃** —— 那是自己杀的，`exit-info` 里
   reason=10 (USER REQUESTED) 会写明。
5. **截图坐标要按真实分辨率换算** —— 1264x2780，截图被缩放过。
6. **优先让用户手动操作 + 肉眼看** —— 比我反复猜测可靠得多。
