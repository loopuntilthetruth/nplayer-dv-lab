"""读 MKV 判断杜比视界 profile。纯标准库，可离线跑。

## 为什么需要它

杜比视界 profile 决定「没有 DV 解码器时会不会偏色」：

| Profile | 结构 | 普通 HEVC 解码器解码的结果 |
|---|---|---|
| 5 (dvcC) | 单层，ICtCp，**无 HDR10 兼容层** | **偏绿/偏紫，完全没法看** |
| 7       | 双层（BL HDR10 + EL 增强层） | HDR10 正常，仅缺动态元数据 |
| 8 (dvvC)| 单层，BL 是 HDR10 或 HLG | HDR10 正常，仅缺动态元数据 |

经验判据（不是绝对）：
- 文件名带 `DoVi` 不带 `HDR` -> 多半 P5
- 文件名 `DV HDR` 双标注 -> 多半 P8.1

## 数据在哪

MKV 的 TrackEntry 里：
```
41E4 (BlockAdditionMapping)
  41E7 (BlockAddIDType)      值 4 字节 ASCII："dvcC" 或 "dvvC"
  41ED (BlockAddIDExtraData) 值 = DOVI configuration record（24 字节）
```
**注意不是 CodecPrivate** —— 那个只有几字节，是 hvcC 的裁剪版，不含 DV 信息。

record 结构（ISO/IEC 23009-1 / Dolby spec）：
```
byte0  dv_version_major
byte1  dv_version_minor
byte2  ┐
byte3  ┘ 接下来 16 bit：
         bit15-9  dv_profile (7 bits)
         bit8-3   dv_level   (6 bits)
         bit2     rpu_present
         bit1     el_present
         bit0     bl_present
```

## 用法
    python tools/mkv_dovi.py "文件.mkv"
    python tools/mkv_dovi.py "目录"      # 批量扫目录下的 mkv
"""
import os
import sys

DOVI_TAGS = (b'dvcC', b'dvvC', b'dvcE')

PROFILE_NOTE = {
    5: ('P5', '单层 ICtCp，无 HDR10 兼容层。'
              '没有 DV 解码器时色彩必然错（偏绿/偏紫），只能靠真 DV 解码。'),
    7: ('P7', '双层（BL HDR10 + EL）。普通 HEVC 能解出 HDR10，仅缺动态元数据。'),
    8: ('P8', '单层，BL 为 HDR10/HLG。普通 HEVC 能解出 HDR10，仅缺动态元数据。'),
    9: ('P9', '单层 AVC（H.264）。'),
}


def find_record(path, scan=4 * 1024 * 1024):
    """在前若干 MB 里找 DOVI configuration record。

    返回 (tag, record_bytes) 或 (None, None)。
    """
    with open(path, 'rb') as f:
        d = f.read(scan)
    for tag in DOVI_TAGS:
        i = d.find(tag)
        if i < 0:
            continue
        j = i + 4
        # BlockAddIDType 的 ID(41E7) 不在这；紧跟 dvcC 的应该是 41ED
        if d[j:j + 2] == bytes.fromhex('41ed'):
            size_byte = d[j + 2]
            # EBML vint：首字节高位是长度标记
            n = size_byte & 0x7F
            if 1 <= n <= 64:
                return tag, d[j + 3:j + 3 + n]
        # 兜底：不按 41ED 走，从 dvcC 后直接取 24 字节
        return tag, d[j:j + 24]
    return None, None


def describe(rec):
    if not rec or len(rec) < 6:
        return None
    v_major, v_minor = rec[0], rec[1]
    b = (rec[2] << 8) | rec[3]
    return {
        'ver': '%d.%d' % (v_major, v_minor),
        'profile': (b >> 9) & 0x7F,
        'level': (b >> 3) & 0x3F,
        'rpu': (b >> 2) & 0x1,
        'el': (b >> 1) & 0x1,
        'bl': b & 0x1,
    }


def check(path):
    tag, rec = find_record(path)
    if not rec:
        return None
    d = describe(rec)
    if not d:
        return None
    d['tag'] = tag.decode()
    d['record'] = rec[:8].hex()
    return d


def report(path, d):
    name = os.path.basename(path)
    if d is None:
        print('%s\n  -> 不是杜比视界（无 dvcC/dvvC 记录）' % name)
        return
    short, note = PROFILE_NOTE.get(d['profile'], ('P%d' % d['profile'], '未知 profile'))
    print('%s' % name)
    print('  标记=%s  version=%s  profile=%d  level=%d  rpu=%d el=%d bl=%d'
          % (d['tag'], d['ver'], d['profile'], d['level'], d['rpu'], d['el'], d['bl']))
    print('  -> %s：%s' % (short, note))


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return
    target = sys.argv[1]
    if os.path.isdir(target):
        files = sorted(f for f in os.listdir(target)
                       if f.lower().endswith(('.mkv', '.mp4')))
        for f in files:
            p = os.path.join(target, f)
            try:
                report(p, check(p))
            except Exception as e:
                print('%s\n  !! %s' % (f, e))
            print()
    else:
        report(target, check(target))


if __name__ == '__main__':
    main()
