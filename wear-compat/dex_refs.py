# SPDX-License-Identifier: Apache-2.0
"""Read symbolic IDs, not disassembly, execution traces or reflective strings."""
import hashlib
import re
import struct
import zlib
from collections import defaultdict
from functools import lru_cache


def inspect_dex(data):
    if len(data) < 112 or not re.fullmatch(rb'dex\n\d{3}\0', data[:8]):
        raise ValueError('malformed DEX header')
    if not re.fullmatch(rb'0(?:35|37|38|39|40)', data[4:7]):
        raise ValueError('unsupported DEX version (expected standard DEX 035–040)')

    def u32(at):
        return struct.unpack_from('<I', data, at)[0]

    if (u32(32) != len(data) or u32(36) != 112 or u32(40) != 0x12345678
            or u32(8) != zlib.adler32(memoryview(data)[12:])
            or data[12:32] != hashlib.sha1(memoryview(data)[32:]).digest()):
        raise ValueError('DEX header, size or checksum mismatch')

    def table(header, fmt):
        count, start = struct.unpack_from('<II', data, header)
        row = struct.Struct(fmt)
        if count > 1_000_000 or (count and (start % 4 or start < 112
                                            or start + count * row.size > len(data))):
            raise ValueError('DEX ID table is out of bounds')
        return memoryview(data)[start:start + count * row.size], row

    strings, st = table(56, '<I')
    types, ty = table(64, '<I')
    protos, pr = table(72, '<III')
    fields, fi = table(80, '<HHI')
    methods, me = table(88, '<HHI')
    classes, cl = table(96, '<8I')

    @lru_cache(maxsize=8192)
    def string(idx):
        at, = st.unpack_from(strings, idx * st.size)
        if not 112 <= at < len(data):
            raise ValueError('DEX string offset is out of bounds')
        for _ in range(5):
            byte = data[at]
            at += 1
            if byte < 128:
                break
        else:
            raise ValueError('invalid DEX string length prefix')
        end = data.find(b'\0', at, at + 4096)
        if end < 0:
            raise ValueError('unterminated or oversized DEX identifier')
        # DEX MUTF-8 represents supplementary characters as UTF-16 surrogate pairs.
        text = data[at:end].replace(b'\xc0\x80', b'\0').decode('utf-8', 'surrogatepass')
        return text.encode('utf-16-le', 'surrogatepass').decode('utf-16-le', 'surrogatepass')

    @lru_cache(maxsize=65536)
    def type_at(idx):
        return string(ty.unpack_from(types, idx * ty.size)[0])

    @lru_cache(maxsize=65536)
    def proto(idx):
        _, result, offset = pr.unpack_from(protos, idx * pr.size)
        args = ''
        if offset:
            n = u32(offset)
            if offset < 112 or offset % 4 or n > 255 or offset + 4 + n * 2 > len(data):
                raise ValueError('DEX prototype parameter list out of bounds')
            parts = [type_at(i) for i in struct.unpack_from(f'<{n}H', data, offset + 4)]
            if sum(map(len, parts)) > 8192:
                raise ValueError('DEX prototype descriptor is oversized')
            args = ''.join(parts)
        return f'({args}){type_at(result)}'

    owners = defaultdict(set)
    if sum(len(table_) // row.size for table_, row in ((types, ty), (methods, me), (fields, fi))) > 250_000:
        raise ValueError('DEX exceeds symbolic reference limit')
    defined = {type_at(row[0]) for row in cl.iter_unpack(classes)}
    for i in range(len(types) // ty.size):
        descriptor = type_at(i).lstrip('[')
        if descriptor.startswith('L') and descriptor.endswith(';'):
            owners[descriptor]
    budget = 16 * 1024 * 1024
    for owner, signature, name in me.iter_unpack(methods):
        symbol = string(name) + proto(signature)
        budget -= len(symbol)
        if budget < 0:
            raise ValueError('DEX symbol text budget exceeded')
        owners[type_at(owner).lstrip('[')].add(symbol)
    for owner, value, name in fi.iter_unpack(fields):
        symbol = string(name) + ':' + type_at(value)
        budget -= len(symbol)
        if budget < 0:
            raise ValueError('DEX symbol text budget exceeded')
        owners[type_at(owner)].add(symbol)
    return defined, owners
