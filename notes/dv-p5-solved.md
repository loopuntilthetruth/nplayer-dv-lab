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
