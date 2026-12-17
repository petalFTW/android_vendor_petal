#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Give a Wear OS APK its own package name so it can sit next to its phone twin.

Wear and phone builds of a Data Layer app share one applicationId, and Android keeps one APK per
package for the whole device, so the watch copy gets renamed to <pkg>.petalwear. petal microG on the
watch node strips the suffix again on the wire, so the phone app still sees its own package talking.

Only the binary manifest changes: package attr, self-declared permissions (+ their uses), and
authorities derived from the package. Class names are never touched (code still lives in <pkg>.*).
New strings get appended to the pool instead of edited in place, a string shared with a class name
stays intact that way.

usage: petal_wear_repack.py IN.apk OUT.apk --ks KEYSTORE [--ks-pass pass:x] [--key-pass pass:x]
       petal_wear_repack.py IN.apk OUT.apk --unsigned
"""
import argparse
import os
import shutil
import struct
import subprocess
import sys
import tempfile
import zipfile

SUFFIX = '.petalwear'
ANDROID_NS = 'http://schemas.android.com/apk/res/android'

RES_STRING_POOL = 0x0001
RES_XML = 0x0003
RES_XML_START_ELEMENT = 0x0102
UTF8_FLAG = 0x100
TYPE_STRING = 0x03

# element -> android: attrs holding a permission name we may have renamed
PERMISSION_REF_ATTRS = {'permission', 'readPermission', 'writePermission'}


class StringPool:
    def __init__(self, data):
        (self.type, self.header_size, self.size, count, style_count, self.flags,
         strings_start, styles_start) = struct.unpack_from('<HHIIIIII', data, 0)
        if style_count:
            raise SystemExit('manifest string pool has styles, not handled')
        self.utf8 = bool(self.flags & UTF8_FLAG)
        offsets = struct.unpack_from('<%dI' % count, data, self.header_size)
        self.strings = [self._read(data, strings_start + off) for off in offsets]

    def _read(self, data, pos):
        if self.utf8:
            pos += 2 if data[pos] & 0x80 else 1  # utf16 length, unused
            n = data[pos]
            if n & 0x80:
                n = ((n & 0x7f) << 8) | data[pos + 1]
                pos += 2
            else:
                pos += 1
            return data[pos:pos + n].decode('utf-8')
        n = struct.unpack_from('<H', data, pos)[0]
        pos += 2
        if n & 0x8000:
            n = ((n & 0x7fff) << 16) | struct.unpack_from('<H', data, pos)[0]
            pos += 2
        return data[pos:pos + n * 2].decode('utf-16-le')

    def add(self, s):
        self.strings.append(s)
        return len(self.strings) - 1

    @staticmethod
    def _len_prefix(n, wide):
        if wide:
            return struct.pack('<H', n) if n < 0x8000 else struct.pack('<HH', 0x8000 | (n >> 16), n & 0xffff)
        return bytes([n]) if n < 0x80 else bytes([0x80 | (n >> 8), n & 0xff])

    def encode(self):
        blob = bytearray()
        offsets = []
        for s in self.strings:
            offsets.append(len(blob))
            if self.utf8:
                raw = s.encode('utf-8')
                blob += self._len_prefix(len(s.encode('utf-16-le')) // 2, False)
                blob += self._len_prefix(len(raw), False) + raw + b'\0'
            else:
                raw = s.encode('utf-16-le')
                blob += self._len_prefix(len(raw) // 2, True) + raw + b'\0\0'
        while len(blob) % 4:
            blob += b'\0'
        header_size = 28
        strings_start = header_size + 4 * len(self.strings)
        size = strings_start + len(blob)
        flags = self.flags & ~0x1  # appended strings break SORTED, drop the claim
        return (struct.pack('<HHIIIIII', RES_STRING_POOL, header_size, size, len(self.strings), 0,
                            flags, strings_start, 0)
                + struct.pack('<%dI' % len(self.strings), *offsets) + bytes(blob))


def iter_chunks(data, pos, end):
    while pos < end:
        ctype, hsize, size = struct.unpack_from('<HHI', data, pos)
        yield pos, ctype, hsize, size
        pos += size


def rewrite_manifest(axml, optional_wear_lib=False):
    ftype, fhsize, fsize = struct.unpack_from('<HHI', axml, 0)
    if ftype != RES_XML:
        raise SystemExit('not a binary xml manifest')
    chunks = list(iter_chunks(axml, fhsize, len(axml)))
    pool_pos = next(p for p, t, _, _ in chunks if t == RES_STRING_POOL)
    pool = StringPool(axml[pool_pos:pool_pos + struct.unpack_from('<I', axml, pool_pos + 4)[0]])
    s = pool.strings
    try:
        android_ns = s.index(ANDROID_NS)
    except ValueError:
        android_ns = -1

    elements = []  # (offset, name, [(attr_offset, ns, name, raw, dtype, data)])
    for pos, ctype, hsize, size in chunks:
        if ctype != RES_XML_START_ELEMENT:
            continue
        _ns, name, astart, asize, acount = struct.unpack_from('<IIHHH', axml, pos + hsize)
        attrs = []
        for i in range(acount):
            ap = pos + hsize + astart + i * asize
            ans, aname, raw, _vs, _r0, dtype, adata = struct.unpack_from('<IIIHBBI', axml, ap)
            attrs.append((ap, ans, aname, raw, dtype, adata))
        elements.append((pos, s[name], attrs))

    def attr(attrs, want, android=True):
        for a in attrs:
            if s[a[2]] == want and ((a[1] == android_ns) if android else a[1] == 0xffffffff):
                return a
        return None

    manifest = next(e for e in elements if e[1] == 'manifest')
    pkg_attr = attr(manifest[2], 'package', android=False)
    old = s[pkg_attr[3]]
    if old.endswith(SUFFIX):
        raise SystemExit('%s is already repacked' % old)
    new = old + SUFFIX

    def rename(value):
        return new + value[len(old):] if value == old or value.startswith(old + '.') else value

    declared = {s[attr(a, 'name')[3]] for _, n, a in elements
                if n in ('permission', 'permission-tree', 'permission-group') and attr(a, 'name')}
    renamed_perms = {p: rename(p) for p in declared if rename(p) != p}

    patches = []  # (attr_offset, new string)
    patches.append((pkg_attr[0], new))
    report = {'package': (old, new), 'permissions': renamed_perms, 'authorities': {}, 'expanded': []}
    for _, name, attrs in elements:
        for a in attrs:
            if a[1] != android_ns or a[4] != TYPE_STRING:
                continue
            key, value = s[a[2]], s[a[3]]
            if key == 'authorities' and name == 'provider':
                parts = value.split(';')
                fixed = ';'.join(rename(p) for p in parts)
                if fixed != value:
                    report['authorities'][value] = fixed
                    patches.append((a[0], fixed))
            elif key == 'name' and value in renamed_perms and name in (
                    'permission', 'permission-tree', 'uses-permission', 'uses-permission-sdk-23'):
                patches.append((a[0], renamed_perms[value]))
            elif key in PERMISSION_REF_ATTRS and value in renamed_perms:
                patches.append((a[0], renamed_perms[value]))
            elif key == 'name' and value.startswith('.') and name in (
                    'application', 'activity', 'activity-alias', 'service', 'receiver', 'provider', 'instrumentation'):
                # relative class name was relative to the OLD package, pin it before the package moves
                report['expanded'].append(value)
                patches.append((a[0], old + value))
            elif key == 'targetActivity' and value.startswith('.'):
                patches.append((a[0], old + value))
            elif key == 'sharedUserId':
                raise SystemExit('sharedUserId apps are not supported (%s)' % value)

    out = bytearray(axml)
    if optional_wear_lib:
        # lib is just button-metadata stubs; flip required=true so it installs on builds without it
        for _, name, attrs in elements:
            if name != 'uses-library':
                continue
            if not any(a[1] == android_ns and s[a[2]] == 'name' and a[3] != 0xffffffff and s[a[3]] == 'com.google.android.wearable' for a in attrs):
                continue
            for a in attrs:
                if a[1] == android_ns and s[a[2]] == 'required' and a[4] == 0x12:
                    struct.pack_into('<I', out, a[0] + 16, 0)
                    report['wear_lib_optional'] = True
    for ap, value in patches:
        idx = pool.add(value)
        struct.pack_into('<I', out, ap + 8, idx)       # rawValue
        struct.pack_into('<I', out, ap + 16, idx)      # typedValue.data
    pool_size = struct.unpack_from('<I', axml, pool_pos + 4)[0]
    new_pool = pool.encode()
    out = out[:pool_pos] + new_pool + out[pool_pos + pool_size:]
    struct.pack_into('<I', out, 4, len(out))
    return bytes(out), report


def repack(src, dst, optional_wear_lib=False):
    with zipfile.ZipFile(src) as zin:
        names = zin.namelist()
        manifest, report = rewrite_manifest(zin.read('AndroidManifest.xml'), optional_wear_lib)
        with zipfile.ZipFile(dst, 'w') as zout:
            for info in zin.infolist():
                n = info.filename
                if n.startswith('META-INF/') and (n.endswith(('.SF', '.RSA', '.DSA', '.EC')) or n == 'META-INF/MANIFEST.MF'):
                    continue  # old signature is toast anyway
                data = manifest if n == 'AndroidManifest.xml' else zin.read(n)
                zi = zipfile.ZipInfo(n, info.date_time)
                zi.compress_type = info.compress_type
                zi.external_attr = info.external_attr
                zout.writestr(zi, data)
    if 'AndroidManifest.xml' not in names:
        raise SystemExit('no manifest?')
    return report


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('src')
    ap.add_argument('dst')
    ap.add_argument('--ks')
    ap.add_argument('--ks-pass', default='pass:android')
    ap.add_argument('--key-pass')
    ap.add_argument('--unsigned', action='store_true')
    ap.add_argument('--optional-wear-lib', action='store_true', help='mark com.google.android.wearable not required')
    ap.add_argument('--build-tools', default=os.path.join(os.environ.get('PETAL_SDK', os.path.expanduser('~/Android/Sdk')), 'build-tools', '36.0.0'))
    args = ap.parse_args()
    if not args.unsigned and not args.ks:
        ap.error('need --ks or --unsigned')

    work = tempfile.mkdtemp()
    try:
        raw = os.path.join(work, 'raw.apk')
        report = repack(args.src, raw, args.optional_wear_lib)
        if args.unsigned:
            shutil.move(raw, args.dst)
        else:
            aligned = os.path.join(work, 'aligned.apk')
            subprocess.run([os.path.join(args.build_tools, 'zipalign'), '-f', '-p', '4', raw, aligned], check=True)
            cmd = [os.path.join(args.build_tools, 'apksigner'), 'sign', '--ks', args.ks, '--ks-pass', args.ks_pass]
            if args.key_pass:
                cmd += ['--key-pass', args.key_pass]
            subprocess.run(cmd + ['--out', args.dst, aligned], check=True)
    finally:
        shutil.rmtree(work, ignore_errors=True)
    old, new = report['package']
    print('package     %s -> %s' % (old, new))
    for k, v in sorted(report['permissions'].items()):
        print('permission  %s -> %s' % (k, v))
    for k, v in sorted(report['authorities'].items()):
        print('authority   %s -> %s' % (k, v))
    for v in report['expanded']:
        print('expanded    %s' % v)


if __name__ == '__main__':
    sys.exit(main())
