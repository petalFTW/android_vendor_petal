#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Turn jadx-decompiled protobuf-lite classes back into a .proto-ish schema.

Lite protos keep their layout in a packed "RawMessageInfo" string handed to newMessageInfo
(shows up in jadx as  X.R(DEFAULT, "\\u0000\\u0005...", new Object[]{"b", "c", Foo.class, ...})).
usage: protolite_schema.py SOURCES_DIR Class [Class...]    (follows message fields recursively)
"""
import os
import re
import sys

TYPES = ['double', 'float', 'int64', 'uint64', 'int32', 'fixed64', 'fixed32', 'bool', 'string', 'message',
         'bytes', 'uint32', 'enum', 'sfixed32', 'sfixed64', 'sint32', 'sint64', 'group']


def type_name(t):
    if t < 18:
        return TYPES[t], ''
    if t < 35:
        return TYPES[t - 18], 'repeated '
    if t < 50:
        packed = ['double', 'float', 'int64', 'uint64', 'int32', 'fixed64', 'fixed32', 'bool', 'uint32', 'enum',
                  'sfixed32', 'sfixed64', 'sint32', 'sint64', 'group']
        return packed[t - 35], 'repeated(packed) '
    if t == 50:
        return 'map', ''
    if t < 69:
        return TYPES[t - 51], 'oneof '
    return 'type%d' % t, ''


def unescape(s):
    return [ord(c) for c in s.encode('latin-1', 'backslashreplace').decode('unicode_escape')]


def find_info(src):
    # R(...) / newMessageInfo call: first string literal arg + Object[] list
    m = re.search(r'(?:\.\w+|new \w+)\(\s*\w+\s*,\s*"((?:[^"\\]|\\.)*)"\s*,\s*new Object\[\]\{(.*?)\}\s*\)', src, re.S)
    if not m:
        return None, None
    objs = re.findall(r'"([^"]*)"|([\w$]+)\.class|([\w$.]+)\s*(?=,|$)', m.group(2))
    out = []
    for s, cls, other in objs:
        out.append(('s', s) if s or (not cls and not other) else ('c', cls) if cls else ('o', other))
    return unescape(m.group(1)), out


def decode(chars, objs):
    it = iter(chars)

    def nxt():
        v = next(it)
        if v < 0xD800:
            return v
        r, shift = v & 0x1FFF, 13
        while True:
            v = next(it)
            if v < 0xD800:
                return r | (v << shift)
            r |= (v & 0x1FFF) << shift
            shift += 13

    flags = nxt()
    count = nxt()
    if count == 0:
        return []
    oneofs = nxt()
    hasbits = nxt()
    nxt(); nxt()  # min, max field number
    nxt(); nxt(); nxt()  # entries, maps, repeated
    nxt()  # checkInitialized count; the fields carry 0x400 themselves, no list follows
    # object list starts with 2 per oneof (value + case) and one per has-bits int
    o = oneofs * 2 + hasbits
    fields = []
    for _ in range(count):
        num = nxt()
        tx = nxt()
        t = tx & 0xFF
        ref = None
        if t >= 51:
            idx = nxt()
            if t - 51 in (9, 17):
                ref = objs[o][1] if o < len(objs) else None
                o += 1
            elif t - 51 == 12 and (tx & 0x800):
                o += 1
            name = 'oneof%d' % idx
        else:
            name = objs[o][1] if o < len(objs) else '?'
            o += 1
            if t in (27, 49):
                ref = objs[o][1] if o < len(objs) else None
                o += 1
            elif t == 50:
                ref = objs[o][1] if o < len(objs) else None
                o += 1
                if tx & 0x800:
                    o += 1
            elif t in (12, 30, 44) and (tx & 0x800):
                o += 1
            if tx & 0x1000:
                nxt()  # has-bit index
        tn, label = type_name(t)
        fields.append((num, label, tn, name, ref))
    return fields


def main():
    root = sys.argv[1]
    todo = list(sys.argv[2:])
    seen = set()
    while todo:
        cls = todo.pop(0)
        if cls in seen:
            continue
        seen.add(cls)
        path = os.path.join(root, 'defpackage', cls + '.java')
        if not os.path.exists(path):
            print('// %s: not in this dex' % cls)
            continue
        src = open(path, encoding='utf-8', errors='replace').read()
        chars, objs = find_info(src)
        decl = dict((n, t) for t, n in re.findall(r'^\s+public ([\w$.]+) ([a-z]+);', src, re.M))
        if chars is None:
            print('// %s: no message info (enum or not a message)' % cls)
            continue
        try:
            fields = decode(chars, objs)
        except StopIteration:
            print('// %s: info string ran short' % cls)
            continue
        print('message %s {' % cls)
        for num, label, tn, name, ref in fields:
            if ref is None and tn in ('message', 'group') and name in decl:
                ref = decl[name]
            r = ' -> ' + ref if ref else ''
            print('  %s%s %s = %d;%s' % (label, tn, name, num, r))
            if ref and re.match(r'^[a-z]{3,5}$', ref) and tn in ('message', 'group', 'map'):
                todo.append(ref)
        print('}')


if __name__ == '__main__':
    main()
