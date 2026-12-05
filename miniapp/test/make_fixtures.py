# 生成 XZ / BZ2 回归测试夹具（全部为合成数据，不含任何厂商固件内容）
# 所有大小的都是 4KiB 的整数倍，方便直接塞进合成 payload 的一个 op。
#   t7_bz_expand.bz2              单个 bzip2 块解开后 2MiB（触发旧版 900000 字节输出缓冲上限）
#   t8_xz_uncompressed_chunk.xz   未压缩块(0x01) + 紧随的 LZMA 块（旧版块结束规则下解码失败）
#   t9_xz_multichunk.xz           一个块里多个 LZMA2 块
#   t10_xz_multiblock.xz          双块 XZ 流（xz -T 多线程产物形态；旧版块结束规则下少 1 字节）
#   t11_xz_midstream_dictreset.xz 同一个块内出现“字典重置 + 状态重置 + 新属性”块
# 用法: python -I make_fixtures.py <输出目录>
import bz2
import hashlib
import io
import json
import lzma
import os
import random
import struct
import sys
import zlib

out = sys.argv[1]
os.makedirs(out, exist_ok=True)
rng = random.Random(20261205)
BLOCK = 4096


def rand_bytes(n):
    return bytes(rng.getrandbits(8) for _ in range(n))


def text_bytes(n, alphabet):
    return bytes(rng.choice(alphabet) for _ in range(n))


def walk(b):
    """返回 LZMA2 分块序列，例如 ['L e0', 'U 02', 'L 82', 'END']（只走第一个 XZ 块）"""
    seq, q = [], 24
    while q < len(b):
        c = b[q]
        if c == 0:
            seq.append("END")
            break
        if c >= 0x80:
            cs = ((b[q + 3] << 8) | b[q + 4]) + 1
            seq.append("L %02x" % c)
            q += (6 if (c & 0x40) else 5) + cs  # 0x40 位：后面跟新属性字节
        elif c in (1, 2):
            seq.append("U %02x" % c)
            q += 3 + ((b[q + 1] << 8) | b[q + 2]) + 1
        else:
            seq.append("BAD %02x" % c)
            break
    return seq


def xz(data, preset, dict_size):
    return lzma.compress(data, format=lzma.FORMAT_XZ, check=lzma.CHECK_NONE,
                         filters=[{"id": lzma.FILTER_LZMA2, "preset": preset, "dict_size": dict_size}])


def varint(v):
    o = b""
    while True:
        b7 = v & 0x7F
        v >>= 7
        o += bytes([b7 | 0x80]) if v else bytes([b7])
        if not v:
            return o


def lzma2_payload(blob):
    """块内 LZMA2 数据（不含块头和结束标记）"""
    hsz = (blob[12] + 1) * 4
    e = 12 + hsz
    while blob[e] != 0:
        c = blob[e]
        if c >= 0x80:
            e += (6 if (c & 0x40) else 5) + (((blob[e + 3] << 8) | blob[e + 4]) + 1)
        else:
            e += 3 + (((blob[e + 1] << 8) | blob[e + 2]) + 1)
    return blob[12 + hsz:e]


def stream_tail(unpadded, usize):
    """单块流的索引 + 流尾"""
    idx = b"\x00" + varint(1) + varint(unpadded) + varint(usize)
    idx += b"\x00" * ((4 - (len(idx) + 4) % 4) % 4)
    idx += struct.pack("<I", zlib.crc32(idx) & 0xFFFFFFFF)
    fb = struct.pack("<I", len(idx) // 4 - 1) + b"\x00\x00"
    return idx + struct.pack("<I", zlib.crc32(fb) & 0xFFFFFFFF) + fb + b"YZ"


def splice_blocks(b1, size1, b2, size2):
    """把两个单块 XZ 流拼成一个双块流（模拟 xz -T 多线程产物），重写索引与流尾"""
    # 各块长度：块头 + 数据 + 填充（check=None 时块尾没有校验字段）
    def span(blob):
        hsz = (blob[12] + 1) * 4
        e = 12 + hsz + len(lzma2_payload(blob)) + 1
        return (e - 12 + 3) & ~3, e - 12
    pad1, unp1 = span(b1)
    pad2, unp2 = span(b2)
    body = b1[12:12 + pad1] + b2[12:12 + pad2]
    idx = b"\x00" + varint(2) + varint(unp1) + varint(size1) + varint(unp2) + varint(size2)
    idx += b"\x00" * ((4 - (len(idx) + 4) % 4) % 4)
    idx += struct.pack("<I", zlib.crc32(idx) & 0xFFFFFFFF)
    fb = struct.pack("<I", len(idx) // 4 - 1) + b"\x00\x00"
    return b1[:12] + body + idx + struct.pack("<I", zlib.crc32(fb) & 0xFFFFFFFF) + fb + b"YZ"


meta = {}


def save(key, name, blob, src, **extra):
    assert len(src) % BLOCK == 0, "夹具大小必须是 4KiB 的整数倍"
    # 用标准库回解一遍，确认夹具本身没问题
    if name.endswith(".xz"):
        assert lzma.decompress(blob, format=lzma.FORMAT_XZ) == src
    else:
        assert bz2.decompress(blob) == src
    io.open(os.path.join(out, name), "wb").write(blob)
    meta[key] = dict(file=name, compressed=len(blob), size=len(src),
                     sha256=hashlib.sha256(src).hexdigest(), **extra)


# ---- T7: bzip2 单块膨胀到 2MiB ----
t7 = bytes(2 * 1024 * 1024)
save("t7", "t7_bz_expand.bz2", bz2.compress(t7, 9), t7, kind="bzip2")

# ---- T8: 含未压缩块（不可压缩数据）+ 其后的 LZMA 块 ----
t8 = rand_bytes(17 * BLOCK) + text_bytes(15 * BLOCK, b"abcdefgh")
best = None
for preset in (0, 1, 6):
    for ds in (1 << 16, 1 << 18, 1 << 20):
        blob = xz(t8, preset, ds)
        seq = walk(blob)
        kinds = [s[0] for s in seq]
        if "U" in kinds and "L" in kinds[kinds.index("U"):] and (best is None or len(blob) < len(best[1])):
            best = (seq, blob)
assert best, "没有生成含未压缩块的流"
save("t8", "t8_xz_uncompressed_chunk.xz", best[1], t8, chunks=best[0])

# ---- T9: 一个块里多个 LZMA2 块，最后是一个小块 ----
t9 = text_bytes(75 * BLOCK - 4095, b"0123456789abcdef") + bytes(4095)
best = None
for preset in (0, 1, 3, 6):
    for ds in (1 << 16, 1 << 18):
        blob = xz(t9, preset, ds)
        seq = walk(blob)
        if len([s for s in seq if s.startswith("L")]) >= 2 and (best is None or len(blob) < len(best[1])):
            best = (seq, blob)
assert best, "没有生成多块流"
save("t9", "t9_xz_multichunk.xz", best[1], t9, chunks=best[0])

# ---- T10: 双块 XZ 流（模拟 xz -T 多线程产物）----
d1 = text_bytes(23 * BLOCK, b"0123456789abcdef")
d2 = text_bytes(18 * BLOCK, b"ABCDEFGHIJKLMNOP")
b1, b2 = xz(d1, 6, 1 << 16), xz(d2, 6, 1 << 16)
t10 = d1 + d2
save("t10", "t10_xz_multiblock.xz", splice_blocks(b1, len(d1), b2, len(d2)), t10, blocks=2)

# ---- T11: 同一个块内出现“字典重置 + 状态重置 + 新属性”块（LZMA SDK 类编码器会这样分块）----
merged = lzma2_payload(b1) + lzma2_payload(b2) + b"\x00"
unp = 12 + len(merged)  # 未填充长度（索引里记录的是这个，不含对齐填充）
block = b1[12:24] + merged
block += b"\x00" * ((4 - unp % 4) % 4)
check = lzma.decompress(merged, format=lzma.FORMAT_RAW,
                        filters=[{"id": lzma.FILTER_LZMA2, "dict_size": 1 << 16}])
assert check == t10, "标准库不接受块内的字典重置"
blob = b1[:12] + block + stream_tail(unp, len(t10))
save("t11", "t11_xz_midstream_dictreset.xz", blob, t10, chunks=walk(blob))

io.open(os.path.join(out, "fixtures.json"), "w", encoding="utf-8").write(json.dumps(meta, indent=1, ensure_ascii=False) + "\n")
for k in sorted(meta):
    print(k, meta[k]["file"], "compressed=%d size=%d" % (meta[k]["compressed"], meta[k]["size"]), meta[k].get("chunks", ""))
