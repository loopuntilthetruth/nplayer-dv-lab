"""libnplayer.so 的 EAC3 enabled 补丁（实验性）。

## 为什么打这里

`get_track(int)` 是 native 侧拼轨道 JSON 的函数（libnplayer.so @ 0x25590）。
里面决定 `"enabled"` 字段的只有三条指令：

    25be0:  ldrb  w8, [x23, #0x50]     ; x23 = get_stream_info(i) 返回的 StreamInfo*
    25bf4:  cmp   w8, #0x0
    25bfc:  csel  x1, x10, x9, eq      ; 0 -> "false"，非 0 -> "true"

实测该片（Insidious 2026, 3840x1604, EAC3 6ch）stream_info[1]+0x50 == 0，
所以 JSON 里是 "enabled": false，于是：
    · PlayerServiceV2.K0() 返回 false -> 弹「此编码解码器不受支持」
    · 音轨不进解码流程（logcat 里完全没有音频解码器被创建）

## 这个补丁做什么

把 `ldrb w8,[x23,#0x50]` 换成 `mov w8,#1`，让 enabled 恒为 true。

**这是诊断性实验，不是最终方案。** 目的是回答一个二选一：
  A. 强制 enabled=true 后**有声音了** -> 说明解码链路本身通，只是启用条件错了
     -> 要去查 StreamInfo+0x50 是谁写的、为什么是 0（大概率是 codec_info 判定）
  B. 强制 enabled=true 后**仍然没声音** -> 说明解码器真建不起来，enabled 只是表象
     -> 要转去查 FFmpegAudioDecoder::open 里 avcodec_find_decoder 的结果

补丁全为 4 字节等长替换，不改文件大小，不影响 ELF 结构。

## ⚠ 偏移来自哪一份 so，这点踩过坑

`nplayer/dist/nplayer-1.117.apk` 里的 `lib/arm64-v8a/libnplayer.so`（415800 字节）
和 `nplayer/apk/inner/lib/libnplayer.so`（403512 字节）**不是同一份**。
两者的 get_track 差 0x430（0x25fc0 vs 0x25590），但函数结构完全一样。

本脚本的偏移取自 **dist/nplayer-1.117.apk 内层**那份（构建实际用到的那份），
并用「前后指令字节」做双重校验 —— 换版本时会直接报错，不会静默打歪。
"""
import struct

# 目标文件（相对内层 APK）
TARGET = 'lib/arm64-v8a/libnplayer.so'

# libnplayer.so 的 .text: vaddr == file offset（已验证 addr=off=0x22b90）
PATCH_SITES = [
    # (文件偏移, 期望原字节, 新字节, 说明)
    (0x26610,
     bytes.fromhex('e8424139'),   # ldrb w8, [x23, #0x50]   ← 读 StreamInfo+0x50
     bytes.fromhex('28008052'),   # mov  w8, #1
     'enabled 恒为 true'),
]

# 基线校验：补丁点前后各条指令必须与预期一致，否则说明 so 版本不对
EXPECT = [
    (0x26610, 'e8424139', 'ldrb w8,[x23,#0x50]'),
    (0x26624, '1f010071', 'cmp  w8,#0x0'),
    (0x2662c, '4101899a', 'csel x1,x10,x9,eq'),
]


def apply(so_bytes: bytes, dry_run: bool = False) -> bytes:
    buf = bytearray(so_bytes)

    for off, hexbytes, desc in EXPECT:
        want = bytes.fromhex(hexbytes)
        got = buf[off:off + len(want)]
        if got != want:
            raise SystemExit(
                '基线不匹配 @%#x（%s）: 期望 %s 实际 %s\n'
                '说明这份 so 不是预期的版本，先从 ELF 重新定位 get_track 和 '
                '"enabled:"/"false" 字符串引用。'
                % (off, desc, want.hex(), got.hex()))

    for off, old, new, note in PATCH_SITES:
        cur = buf[off:off + len(old)]
        if cur != old:
            raise SystemExit('补丁点 %#x 不匹配: 期望 %s 实际 %s'
                             % (off, old.hex(), cur.hex()))
        if not dry_run:
            buf[off:off + len(new)] = new
        print('  [so] %#x: %s -> %s  (%s)'
              % (off, old.hex(), new.hex(), note))

    return bytes(buf)


def verify(so_bytes: bytes) -> bool:
    ok = so_bytes[0x26610:0x26614] == bytes.fromhex('28008052')
    print('  [so] enabled 补丁存在:', '✔' if ok else '✘')
    return ok
