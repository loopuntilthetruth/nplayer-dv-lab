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

---

# 深入反编译结论（2026-11-23 上午，设备未连接时）

用 jadx 1.5.7 重做反编译（旧产物 55 个类失败，含最关键的 BaseListFragmentV2）。
同时用 baksmali 手工还原了 jadx 放弃的 620 指令方法。

## 一、流式播放确实存在，且是视频的默认路径

`fragments/e.onItemClick`（混淆名）完整控制流：

```java
int type = item.j();          // 类型位掩码
String path = item.l();       // 路径

if (type == 0x30000) {              // Playlist
    doPlaylistURL(path);
    return;
}
if (type == 5 || type == 3 || type == 9 || type == 0xb) {
    goto cond_183;                  // ★ Video/Audio/Subtitle → 流式播放
}
if (type == 7) {                    // Image
    startActivity(ImageViewerActivity);
    return;
}
if (type == 1) {                    // Directory
    if (!isRoot() && isPlaylistURL(path)) { ...流式... }
    // 否则往下
}
// cond_e8:
if (path.startsWith("file://")) {
    doActionView(path, type);       // 本地
} else {
    openNetFile(item);              // ★ 网络非视频：整片下载到 cache/tmp
}
```

**结论：Video(5) 走的是 `makeMediaPlayerPlayList` + `NPlayerApplication.w`，
是流式播放，不下载。** `openNetFile`（83GB 下载）只作用于非视频类型。

**所以之前担心的「83GB 下载」不是视频路径的问题。**

## 二、类型常量表（从 h/b/g.v(String) 反出）

| 类型串 | 值 |
|---|---|
| Directory | 0x10000 (65536) |
| **Video** | **5** |
| Audio | 3 |
| Image | 7 |
| Document | 0xd (13) |
| Subtitle | 9 |
| 0xb (11) | 未知，与 Subtitle 同组 |
| Playlist | 0x30000 |
| Server | 0x50000 |
| SMB | 0x430000 |

## 三、makeMediaPlayerPlayList 的过滤逻辑（关键）

遍历文件列表构建 playlist，**只有以下 type 会被加入**：

```java
for (g item : list) {
    int t = item.j();
    ArrayList<g> subs = new ArrayList<>();
    if (t == 3 || t == 5 || t == 1 || t == 0xb) {
        subs = getSubtitleURLs(item, allSubs);   // 找同名外挂字幕
    } else if (t == 7) {
        subs = null;                             // Image，跳过字幕
    } else if (t != 9) {
        continue;                                // ★ 其他类型直接跳过
    }
    playlist.addItem(new MediaPlayerItem(
        item.l(), item.b(), item.b(), t, item.c()));
}
```

若起始项找不到（`item == null`），返回 `null`；
`onItemClick` 收到 null 就 `return`（静默退出）。

## 四、已定位的薄弱点

### 1. movieExtensionSet 大小写敏感

```java
// 构建：全小写
movieExtensionSet = new HashSet<>(Arrays.asList(
    "264;...;m2t;m2ts;m2v;...".split(";")));

// 查询：不转小写
public static String getFileExtenstion(String str) {
    int i = str.lastIndexOf(".");
    return i == -1 ? "" : str.substring(i + 1);   // 原样返回
}
```

文件名叫 `00001.M2TS` 或 `00001.M2ts` 就判定失败。
原盘通常全小写，但 SMB 服务器（尤其 Windows）可能改变大小写。

### 2. Util.getMimeType 对 m2ts 返回 null

```java
MimeTypeMap.getSingleton().getMimeTypeFromExtension("m2ts")  // → null
```

安卓系统表里没有 m2ts。1.236 已修（TsMime.fix）。

### 3. utils/e.b(File) 的自有映射表也没有 ts 家族

`utils/e.a` 是个 60+ 条的 HashMap（asm/epub/gz/ttf/dwg/adp/mka/mj2/mpa/ogv/flv/mkv...），
**没有 ts/m2ts/m2t/mts**。不过这条只被 `e.b(File)` 用，主流程不走它。

## 五、尚未确认（等设备验证）

「媒体类型无效」弹窗的确切出处还未找到。候选：
1. `NPlayerApplication.C()` 里播放器初始化失败
2. `MediaPlayerPlayList` 为空时上层报错
3. 解码器能力判定（弹窗资源与「外部解码器版本不匹配」相邻）

**1.237 已注入两个探针，装到手机点一次 m2ts 就能定位：**
- `TypeProbe: ext=m2ts isMovie=true/false` —— 扩展名判定
- `TypeProbe: click type=N path=...` —— 实际类型值

## 六、工具

- jadx 1.5.7 已存：`D:/Documents/vibe_coding/_tools/jadx/lib/jadx-1.5.7-all.jar`
- 全量反编译太慢（11678 类，40 分钟未完成），建议按 dex 分片：
  `java -jar jadx-1.5.7-all.jar -d OUT --no-res --show-bad-code <某个dex>`

---

# 完整反编译成功（同日上午，第二次）

## 之前失败的原因

**`jadx-1.5.7-all.jar` 的 Main-Class 是 `jadx.gui.JadxGUI`，不是 CLI。**
用 `java -jar` 启动的是 GUI 版，它要开 AWT 窗口，在无显示器环境挂死：

```
Exception in thread "AWT-EventQueue-0" java.awt.HeadlessException
    at java.desktop/java.awt.Frame.<init>
    at jadx.gui.ui.MainWindow.<init>(MainWindow.java:268)
```

之前两次「跑 40 分钟无产出」全是这个原因，不是性能问题。

## 正确用法

```bash
java -cp jadx-1.5.7-all.jar jadx.cli.JadxCLI \
     -d OUT --no-res --show-bad-code -j 8 app.apk
```

**22 秒完成 3605 个类**，产出 5392 个 java 文件。

## 成果对比

| | 旧产物 | 新产物 |
|---|---|---|
| java 文件 | 265 | **5392** |
| 反编译失败的文件 | 55 | **12** |
| 关键类 | ❌ BaseListFragmentV2 失败 | ✅ fragments/e.java 7562 行完整 |

`onItemClick`（620 指令）、`makeMediaPlayerPlayList`（1320 行）全部反出。

## 关键结构（完整反编译确认）

### 类名对应（混淆名 → 真实用途）

| 混淆 | 真实 |
|---|---|
| `fragments/e` | BaseListFragmentV2（SMB/网络列表） |
| `fragments/d` | BaseListFragment（本地列表） |
| `h/b/g` | 文件项（j()=类型 int，l()=路径，b()=文件名） |
| `j/g` | **另一个同名类**，j() 返回 long（大小）—— 别搞混 |

### makeMediaPlayerPlayList 的 null 返回点

```java
protected MediaPlayerPlayList makeMediaPlayerPlayList(
        List<g> list, ArrayList<g> subs, String dir, String startPath, boolean z) {

    MediaPlayerPlayList pl = new MediaPlayerPlayList();

    // ★ 按路径找起始项，String.equals 严格比较
    do {
        if (!it.hasNext()) { next = null; break; }
        next = it.next();
    } while (!next.l().equals(startPath));

    if (next == null) return null;        // ★ 找不到 → null

    int t = next.j();
    if (t == 3)      { ... }
    else if (t == 5) { /* Video，进 z4=true 流程 */ }
    else if (t == 1) { z5 = true; }
    else if (t == 11){ z6 = true; }
    else if (t == 7) { z7 = true; }
    else if (t == 9) { /* Subtitle → 找同名媒体 */ }
    else return null;                     // ★ 其他类型全返回 null
    ...
}
```

调用处：

```java
pl = makeMediaPlayerPlayList(...);
if (pl == null) return;                   // ★ 静默退出，无提示
NPlayerApplication.w(activity, pl, ..., 4096);
```

**结论：任何导致 `next == null` 或类型不匹配的原因，表现都是"点了没反应"。**

## 待验证（等设备）

`TypeProbe` 会打出：
- `TypeProbe: ext=m2ts isMovie=true/false`
- `TypeProbe: click type=N path=...`

三种可能：
1. `type=5` 且成功播放 → 之前的问题可能已由 TsMime 修复
2. `type=5` 但仍失败 → 问题在播放器/解码阶段，不在类型判定
3. `type!=5` → 扩展名判定失败，查 SMB 返回的扩展名大小写

## 工具位置

- jadx 1.5.7：`D:/Documents/vibe_coding/_tools/jadx/lib/jadx-1.5.7-all.jar`
- 完整反编译产物：`build/jadx-full2/sources/`（5392 文件）
