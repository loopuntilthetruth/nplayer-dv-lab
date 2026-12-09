"""把 LSPatch 产出的 APK 重新打成「无重叠条目」的普通 zip，
供 lab 的构建脚本（普通 zipfile 读取）使用。

背景：LSPatch 写的包条目在中央目录里偏移有重叠，Python zipfile 会以
"Overlapped entries (possible zip bomb)" 拒绝读取。主线用 read_raw_entry
按本地文件头绕过；lab 没这层处理，所以先清洗一份。
"""
import io
import os
import struct
import sys
import zipfile
import zlib

sys.path.insert(0, r'D:/Documents/vibe_coding/nplayer/tools')


def raw_entry(zf, raw, name):
    zi = zf.getinfo(name)
    off = zi.header_offset
    (sig, _ver, flags, method, _mt, _md, crc, csize, usize,
     nlen, elen) = struct.unpack('<IHHHHHIIIHH', raw[off:off + 30])
    assert sig == 0x04034b50, hex(sig)
    start = off + 30 + nlen + elen
    data = raw[start:start + csize]
    if method == 0:
        return data
    return zlib.decompress(data, -15)


def main(src, dst):
    raw = open(src, 'rb').read()
    zf = zipfile.ZipFile(src)
    n = 0
    with zipfile.ZipFile(dst, 'w') as out:
        for zi in zf.infolist():
            if zi.is_dir():
                continue
            data = raw_entry(zf, raw, zi.filename)
            nz = zipfile.ZipInfo(zi.filename, zi.date_time)
            nz.compress_type = zi.compress_type
            nz.external_attr = zi.external_attr
            nz.create_system = zi.create_system
            out.writestr(nz, data)
            n += 1
    print('%s -> %s  %d 条目' % (src, dst, n))


if __name__ == '__main__':
    main(sys.argv[1], sys.argv[2])
