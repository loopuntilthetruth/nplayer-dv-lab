# Dolby Vision P5 偏绿：已解决（2026-11-22）

## 结论

**P5 片源在 nPlayer 里正常出画了。** 真机验证（OPPO PKJ110 /
Android 17 / 4800x1608 / 《空枪》Profile 5）。

## 真正的根因

nPlayer **不走** `AMediaCodec_createDecoderByType(mime)`，
而是硬编码组件名调 `AMediaCodec_createCodecByName("c2.qti.hevc.decoder")`。

日志实证（1.222，只观察不改）：
```
native: createCodecByName(c2.qti.hevc.decoder)
native: createCodecByName(c2.qti.hevc.decoder)
```
**全程没有一次 createDecoderByType。** 所以：
- 改 MIME 字符串没用 —— 它不按 MIME 匹配
- nPlayer 的 MIME 表里没有 video/dolby-vision 也不重要 —— 它压根不用

P5 是 ICtCp，被通用 HEVC 解码器按 YCbCr 解释 → 偏绿。
系统播放器同样偏绿，也是这个原因（同样硬编码 HEVC 组件）。

## 修法

`createCodecByName` 时，若开关打开且组件名以 `hevc.decoder` 结尾，
改用 `c2.qti.dv.decoder`。失败则回退原组件（不破坏播放）。

日志实证（1.223）：
```
native: createCodecByName(c2.qti.hevc.decoder)
native: 替换组件 -> c2.qti.dv.decoder
native: DV 解码器创建成功      ← 反复出现，稳定
```

**只换组件名就够了。** 不需要改 dataspace / color-standard / hdr-static-info
—— 那些之前看着像问题（全是 SDR 值），但 DV 解码器自己从码流取元数据，
换对解码器后色彩就正了。

## 实现要点

1. **hook `dlsym`**，不改任何 nPlayer 的 GOT 槽：
   `libnplayer.media.android.so` 的 `dlsym@GOT` 在 offset `0x7e390`
   （`R_AARCH64_JUMP_SLOT`）。接管后，它对
   `AMediaCodec_createCodecByName` 的 dlsym 直接拿到我们的实现。
2. GOT 槽在 `GNU_RELRO` 覆盖范围内，需 `mprotect(PROT_READ|PROT_WRITE)`。
   设备实测可成功，无 W^X 拦截。
3. **只改目标 so 的 GOT，不改自己库的** —— 否则 wrapper 内部调 dlsym 会递归。
4. 开关默认关。关时原样透传，行为与原生一致。

## 走过两次弯路（别再走）

**弯路 1（1.214）：覆写 GOT 槽 0x7ef90 → SIGSEGV**
那是 nPlayer 运行时 `dlopen+dlsym` 自己填的函数指针变量，
写入模式是「读变量地址 → dlsym → 写变量」三步。
改槽内容后第二步读到的是我的代码地址，第三步往代码段写 → SEGV_ACCERR。

**弯路 2（1.216）：改 0x7f178（真正的变量）**
不崩了，但时机太晚：
```
22:12:44  解码器已创建
22:12:50  hook 才装上     ← 晚 6 秒
```
只能等变量被填好才能替换，那一刻解码器已建。**这个思路有根本性的时间窗口问题。**

hook dlsym 才彻底消除时机问题 —— 在它第一次解析之前就接管。

## 用法

播放界面**长按音量上键 1.5 秒**切换开关，弹 Toast 提示。
状态存 `/sdcard/Download/nplab-dv-on`（存在=开）。

**切换后重新打开视频**：解码器是打开时创建的，已建的不受影响。

- 播 P5 片源 → 开
- 播普通片源 → 关（开着会让普通 HEVC 也进 DV 解码器，可能异常）


---

## 补充（1.235）：菜单开关 + 自动重载

### 交互

三点菜单 →「解码器」下面多一行「杜比视界」→ Switch 拨动即生效
→ 关菜单后自动重载 + 恢复进度 + 自动开播。

### 关键实现细节（都是踩过的坑）

**1. 传 MediaPlayer 给 Java：不能用参数，要用静态字段**

1.225 让 smali 把 player 当参数传：
```smali
invoke-static {p1, p2, p3}, DvRestore;->onVideoReady(LMediaPlayer;II)V
```
崩 NoSuchMethodError——参数描述符写成
`Lcom/newin/nplayer/media/MediaPlayer;`，我们的 Java 类不能依赖它，
写 `Object` 又对不上。

改成静态字段赋值（1.235）：
```smali
sput-object p1, Lcom/nplayerlab/dv/DvRestore;->sPlayer:Ljava/lang/Object;
```
字段类型是 Object，MediaPlayer 天然是 Object 子类，赋值合法，
不涉及方法描述符匹配。日志确认：
`DvRestore: sPlayer=com.newin.nplayer.media.MediaPlayer@b50d590`

**2. 反射猜字段名找 player 不可靠**

试过猜 `h` / `mMediaPlayer` / `player`，全部返回 null。
字段名随版本变，这条路从一开始就不该走。

**3. 跨 dex 访问：被 smali 调用的方法必须 public static**

1.227 崩 IllegalAccessError：`DvRestore` 写成包内可见（`final class`），
nPlayer 的类在另一个 dex，访问不到。已加进构建期校验。

**4. 菜单项缩进：不能累加菜单容器自身的 padding**

菜单是嵌套容器，文字左起点 = 各层 paddingLeft 之和。
但我们的行插进同一个容器后，容器的 padding 已经自动生效，
再算一遍就是双重缩进（文字右移约 22px）。

正确做法：累加到「菜单容器之前」就停，不累加容器的 padding。

**5. 不要用 post() 做坐标校正**

试过 `getLocationInWindow` 在 `post` 里量坐标反算偏移，
但那时视图还没布局完成，量出来恒为 `0`，
diff=0 却继续往上加偏移 → 越改越偏。已删除。

### 构建期校验（防止重复踩坑）

`tools/build_lab.py` 的 `check_inject_targets()` 现在检查三项：
1. 方法存在（防 onG0 被删还注入）
2. 是 public（防跨 dex IllegalAccessError）
3. 是 static（invoke-static 要求）

参数签名对不上（1.225 那种）它查不出，只能安装前反汇编手工比对。

---

## 全片源验证结果（OPPO PKJ110 / 骁龙 8 Gen3 / Android 17）

| 片源类型 | 是否替换组件 | 结果 |
|---|---|---|
| H.264 (`c2.qti.avc.decoder`) | 否（不含 hevc 子串） | 正常，开关无影响 |
| 普通 H.265 (`c2.qti.hevc.decoder`) | 是 → dv.decoder | 正常 |
| DV P8 (`dvvC`, Main10HDR10) | 是 → dv.decoder | 正常，与不开肉眼无差别 |
| DV P5 (`dvcC`, DvheStn) | 是 → dv.decoder | **从偏绿变正常** |

结论：`c2.qti.dv.decoder` 在这台机器上不挑 profile。
`dumpsys` 只广告了 `DvheStn`/`DvheSt` 两档，但 `configure` 不校验，
普通 Main10 也能正常出画。

**换设备或系统升级后需重新验证这一条。**

### 开关定位

保持手动（默认关）。理由：虽然实测开着无害，
但上面那条结论是设备相关的，保守起见按需开启。

判断方法：片源发绿 = P5，打开开关。
