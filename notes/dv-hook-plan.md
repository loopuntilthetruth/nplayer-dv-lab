# DV P5 hook 方案（技术侦察结论，2026-11-22）

## 目标

让 nPlayer 播 P5 片源时，把
  mime=video/hevc + dataspace=260(SDR) + 空 hdr-static-info
改成
  mime=video/dolby-vision + 正确的 profile/level + HDR 色彩元数据

## 侦察结果：GOT 覆写可行

`libnplayer.media.android.so` 对 NDK MediaCodec 的调用全部走 PLT + GOT：

```
R_AARCH64_GLOB_DAT @ 0x7ef58   AMediaFormat_setString
R_AARCH64_GLOB_DAT @ 0x7efa0   AMediaFormat_setInt32
R_AARCH64_GLOB_DAT @ 0x7ef90   AMediaCodec_createDecoderByType
R_AARCH64_GLOB_DAT @ 0x7ed68   AMediaCodec_createCodecByName
R_AARCH64_GLOB_DAT @ 0x7efb0   AMediaFormat_setBuffer (hdr-static-info 走这个)
```

### 好消息

- 这四个槽**全在同一个 4KB 页（0x7e000 页）**，一次 mprotect 全搞定
- 都是 GLOB_DAT，加载时由 linker 填实际函数地址，覆写即 hook
- 函数指针存于 GOT，改指针比改指令安全得多

### 障碍

- 有 `BIND_NOW` + `GNU_RELRO`（0x77f20-0x7f000），加载后该页只读
  → 需要 `mprotect(PROT_READ|PROT_WRITE)` 解除
- Android 上 mprotect 可直接用 libc 的，不需要 root

## 实施路径

1. 写一个 hook so（`libnplabdv.so`），打进 APK
2. Java 端在 nPlayer 初始化前 `System.loadLibrary("nplabdv")`
3. so 的 constructor 里：
   - 找到 `libnplayer.media.android.so` 的加载基址（dl_iterate_phdr）
   - mprotect 0x7e000 页为可写
   - 覆写 4 个 GOT 槽指向自己的 wrapper
4. wrapper 逻辑：
   - 记录当前是否在配置视频解码器
   - `createDecoderByType("video/hevc")` 时，若已识别为 DV 片源 → 改成
     `video/dolby-vision`
   - `setInt32(KEY_COLOR_STANDARD / COLOR_TRANSFER / COLOR_RANGE / DATASPACE)`
     时改写成 HDR 值
   - `setBuffer(hdr-static-info)` 时填入从片源解析出的元数据

## 待解决

- **如何判断「这是 DV 片源」**：hook so 里不好解析 MKV。
  更简单：由 Java 层先把结论传进来（Java 能调 MediaMetadataRetriever，
  或读 MKV 头判断 dvcC/dvvC）。
- profile / level 需要从片源读，或在 setInt32 时按固定值试（P5 level 8）

## 风险

- 改色彩元数据后如果 DV 解码器不接受，可能黑屏
- 需要实验验证，不能一次到位
