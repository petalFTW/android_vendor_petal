// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearcompat.watch;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * On-device twin of repack/petal_wear_repack.py: renames a Wear APK to <pkg>.petalwear so it can sit next
 * to its phone twin (one APK per package, device wide). Binary manifest only, class names untouched,
 * new strings appended so a string a class name shares never gets clobbered. Output is UNSIGNED.
 * No android.* imports on purpose, the host tests run this straight on the JVM.
 */
public final class WearApkRepacker {
    public static final String SUFFIX = ".petalwear";
    /** original signer cert(s), DER, one entry each. covered by our new v2/v3 signature so it can't be swapped */
    public static final String ORIGINAL_SIGNER_PREFIX = "petalwear/original-signer-";

    private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";
    private static final int RES_STRING_POOL = 0x0001;
    private static final int RES_XML = 0x0003;
    private static final int RES_XML_START_ELEMENT = 0x0102;
    private static final int UTF8_FLAG = 0x100;
    private static final int TYPE_STRING = 0x03;
    private static final int TYPE_BOOLEAN = 0x12;
    private static final String WEAR_LIB = "com.google.android.wearable";
    private static final Set<String> PERMISSION_REF_ATTRS = Set.of("permission", "readPermission", "writePermission");
    private static final Set<String> COMPONENTS = Set.of("application", "activity", "activity-alias", "service", "receiver", "provider", "instrumentation");

    public static final class Report {
        public String oldPackage;
        public String newPackage;
        public final Map<String, String> permissions = new LinkedHashMap<>();
        public final Map<String, String> authorities = new LinkedHashMap<>();
        public final List<String> expanded = new ArrayList<>();
        public boolean wearLibMadeOptional;
    }

    public static final class RepackException extends IOException {
        public RepackException(String message) {
            super(message);
        }
    }

    private WearApkRepacker() {
    }

    /** rewrite one apk (base or split) into out, unsigned. originalSigners may be empty */
    public static Report repack(ZipFile in, OutputStream out, List<byte[]> originalSigners) throws IOException {
        return repack(in, out, originalSigners, false);
    }

    /** optionalWearLib: device has no com.google.android.wearable lib, mark it not-required so the apk installs anyway */
    public static Report repack(ZipFile in, OutputStream out, List<byte[]> originalSigners, boolean optionalWearLib) throws IOException {
        ZipEntry manifestEntry = in.getEntry("AndroidManifest.xml");
        if (manifestEntry == null) throw new RepackException("no AndroidManifest.xml");
        Report report = new Report();
        byte[] manifest = rewriteManifest(readAll(in.getInputStream(manifestEntry)), report, optionalWearLib);
        try (ZipOutputStream zout = new ZipOutputStream(out)) {
            Enumeration<? extends ZipEntry> entries = in.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (isOldSignature(name) || name.startsWith(ORIGINAL_SIGNER_PREFIX)) continue;
                byte[] data = name.equals("AndroidManifest.xml") ? manifest : readAll(in.getInputStream(entry));
                put(zout, name, data, entry.getMethod() == ZipEntry.STORED);
            }
            for (int i = 0; i < originalSigners.size(); i++) {
                put(zout, ORIGINAL_SIGNER_PREFIX + i + ".der", originalSigners.get(i), false);
            }
        }
        return report;
    }

    private static boolean isOldSignature(String name) {
        if (!name.startsWith("META-INF/")) return false;
        return name.equals("META-INF/MANIFEST.MF") || name.endsWith(".SF") || name.endsWith(".RSA")
                || name.endsWith(".DSA") || name.endsWith(".EC");
    }

    private static void put(ZipOutputStream zout, String name, byte[] data, boolean stored) throws IOException {
        ZipEntry entry = new ZipEntry(name);
        entry.setTime(1217592000000L); // fixed stamp, keeps output reproducible
        if (stored) {
            CRC32 crc = new CRC32();
            crc.update(data);
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(data.length);
            entry.setCompressedSize(data.length);
            entry.setCrc(crc.getValue());
        } else {
            entry.setMethod(ZipEntry.DEFLATED);
        }
        zout.putNextEntry(entry);
        zout.write(data);
        zout.closeEntry();
    }

    static byte[] readAll(InputStream in) throws IOException {
        try (InputStream stream = in) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = stream.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        }
    }

    // ---- binary xml ----

    private static final class Attr {
        int offset;
        int ns;
        int name;
        int raw;
        int type;
    }

    private static final class Element {
        String name;
        final List<Attr> attrs = new ArrayList<>();
    }

    static byte[] rewriteManifest(byte[] axml, Report report) throws RepackException {
        return rewriteManifest(axml, report, false);
    }

    static byte[] rewriteManifest(byte[] axml, Report report, boolean optionalWearLib) throws RepackException {
        ByteBuffer buf = ByteBuffer.wrap(axml).order(ByteOrder.LITTLE_ENDIAN);
        if ((buf.getShort(0) & 0xffff) != RES_XML) throw new RepackException("not a binary manifest");
        int pos = buf.getShort(2) & 0xffff;
        int poolPos = -1;
        int poolSize = 0;
        List<Integer> elementChunks = new ArrayList<>();
        while (pos < axml.length) {
            int type = buf.getShort(pos) & 0xffff;
            int size = buf.getInt(pos + 4);
            if (size <= 0) throw new RepackException("bad chunk");
            if (type == RES_STRING_POOL && poolPos < 0) {
                poolPos = pos;
                poolSize = size;
            } else if (type == RES_XML_START_ELEMENT) {
                elementChunks.add(pos);
            }
            pos += size;
        }
        if (poolPos < 0) throw new RepackException("no string pool");
        StringPool pool = new StringPool(buf, poolPos);
        int androidNs = pool.strings.indexOf(ANDROID_NS);

        List<Element> elements = new ArrayList<>();
        for (int chunk : elementChunks) {
            int header = buf.getShort(chunk + 2) & 0xffff;
            int ext = chunk + header;
            Element element = new Element();
            element.name = pool.strings.get(buf.getInt(ext + 4));
            int attrStart = buf.getShort(ext + 8) & 0xffff;
            int attrSize = buf.getShort(ext + 10) & 0xffff;
            int count = buf.getShort(ext + 12) & 0xffff;
            for (int i = 0; i < count; i++) {
                int a = ext + attrStart + i * attrSize;
                Attr attr = new Attr();
                attr.offset = a;
                attr.ns = buf.getInt(a);
                attr.name = buf.getInt(a + 4);
                attr.raw = buf.getInt(a + 8);
                attr.type = buf.get(a + 15) & 0xff;
                element.attrs.add(attr);
            }
            elements.add(element);
        }

        Element manifest = null;
        for (Element e : elements) if (e.name.equals("manifest")) manifest = e;
        if (manifest == null) throw new RepackException("no <manifest>");
        Attr pkgAttr = null;
        for (Attr a : manifest.attrs) if (a.ns == -1 && pool.strings.get(a.name).equals("package")) pkgAttr = a;
        if (pkgAttr == null || pkgAttr.raw < 0) throw new RepackException("no package attribute");
        String old = pool.strings.get(pkgAttr.raw);
        if (old.endsWith(SUFFIX)) throw new RepackException(old + " is already repacked");
        String renamed = old + SUFFIX;
        report.oldPackage = old;
        report.newPackage = renamed;

        Set<String> declared = new HashSet<>();
        for (Element e : elements) {
            if (!e.name.equals("permission") && !e.name.equals("permission-tree") && !e.name.equals("permission-group")) continue;
            for (Attr a : e.attrs) if (isAndroid(a, androidNs) && name(pool, a).equals("name") && a.raw >= 0) declared.add(pool.strings.get(a.raw));
        }
        Map<String, String> perms = new HashMap<>();
        for (String p : declared) {
            String r = rename(p, old, renamed);
            if (!r.equals(p)) perms.put(p, r);
        }
        report.permissions.putAll(perms);

        Map<Integer, String> patches = new LinkedHashMap<>();
        patches.put(pkgAttr.offset, renamed);
        for (Element e : elements) {
            for (Attr a : e.attrs) {
                if (!isAndroid(a, androidNs) || a.type != TYPE_STRING || a.raw < 0) continue;
                String key = name(pool, a);
                String value = pool.strings.get(a.raw);
                if (key.equals("authorities") && e.name.equals("provider")) {
                    StringBuilder fixed = new StringBuilder();
                    for (String part : value.split(";", -1)) {
                        if (fixed.length() > 0) fixed.append(';');
                        fixed.append(rename(part, old, renamed));
                    }
                    if (!fixed.toString().equals(value)) {
                        report.authorities.put(value, fixed.toString());
                        patches.put(a.offset, fixed.toString());
                    }
                } else if (key.equals("name") && perms.containsKey(value) && (e.name.equals("permission")
                        || e.name.equals("permission-tree") || e.name.equals("uses-permission") || e.name.equals("uses-permission-sdk-23"))) {
                    patches.put(a.offset, perms.get(value));
                } else if (PERMISSION_REF_ATTRS.contains(key) && perms.containsKey(value)) {
                    patches.put(a.offset, perms.get(value));
                } else if (key.equals("name") && value.startsWith(".") && COMPONENTS.contains(e.name)) {
                    // relative to the OLD package; pin it before the package moves out from under it
                    report.expanded.add(value);
                    patches.put(a.offset, old + value);
                } else if (key.equals("targetActivity") && value.startsWith(".")) {
                    patches.put(a.offset, old + value);
                } else if (key.equals("sharedUserId")) {
                    throw new RepackException("sharedUserId apps can't be repacked (" + value + ")");
                }
            }
        }

        byte[] out = axml.clone();
        ByteBuffer ob = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        if (optionalWearLib) {
            // the lib only carries button-metadata stubs; without it on the device, required=true just blocks the install
            for (Element e : elements) {
                if (!e.name.equals("uses-library")) continue;
                boolean wear = false;
                Attr required = null;
                for (Attr a : e.attrs) {
                    if (!isAndroid(a, androidNs)) continue;
                    if (name(pool, a).equals("name") && a.raw >= 0 && WEAR_LIB.equals(pool.strings.get(a.raw))) wear = true;
                    if (name(pool, a).equals("required") && a.type == TYPE_BOOLEAN) required = a;
                }
                if (wear && required != null) {
                    ob.putInt(required.offset + 16, 0);
                    report.wearLibMadeOptional = true;
                }
            }
        }
        for (Map.Entry<Integer, String> patch : patches.entrySet()) {
            int idx = pool.add(patch.getValue());
            ob.putInt(patch.getKey() + 8, idx);   // rawValue
            ob.putInt(patch.getKey() + 16, idx);  // typedValue.data
        }
        byte[] newPool = pool.encode();
        byte[] result = new byte[out.length - poolSize + newPool.length];
        System.arraycopy(out, 0, result, 0, poolPos);
        System.arraycopy(newPool, 0, result, poolPos, newPool.length);
        System.arraycopy(out, poolPos + poolSize, result, poolPos + newPool.length, out.length - poolPos - poolSize);
        ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN).putInt(4, result.length);
        return result;
    }

    /** split apks carry the package attr too and must match base */
    static String rename(String value, String old, String renamed) {
        if (value.equals(old) || value.startsWith(old + ".")) return renamed + value.substring(old.length());
        return value;
    }

    private static boolean isAndroid(Attr a, int androidNs) {
        return androidNs >= 0 && a.ns == androidNs;
    }

    private static String name(StringPool pool, Attr a) {
        return pool.strings.get(a.name);
    }

    static final class StringPool {
        final List<String> strings = new ArrayList<>();
        final int flags;
        final boolean utf8;

        StringPool(ByteBuffer buf, int pos) throws RepackException {
            int header = buf.getShort(pos + 2) & 0xffff;
            int count = buf.getInt(pos + 8);
            int styles = buf.getInt(pos + 12);
            flags = buf.getInt(pos + 16);
            int stringsStart = buf.getInt(pos + 20);
            if (styles != 0) throw new RepackException("manifest string pool has styles");
            utf8 = (flags & UTF8_FLAG) != 0;
            for (int i = 0; i < count; i++) {
                int off = pos + stringsStart + buf.getInt(pos + header + i * 4);
                strings.add(utf8 ? readUtf8(buf, off) : readUtf16(buf, off));
            }
        }

        private static String readUtf8(ByteBuffer buf, int p) {
            p += (buf.get(p) & 0x80) != 0 ? 2 : 1; // utf16 length, don't need it
            int n = buf.get(p) & 0xff;
            if ((n & 0x80) != 0) {
                n = ((n & 0x7f) << 8) | (buf.get(p + 1) & 0xff);
                p += 2;
            } else {
                p += 1;
            }
            byte[] bytes = new byte[n];
            for (int i = 0; i < n; i++) bytes[i] = buf.get(p + i);
            return new String(bytes, StandardCharsets.UTF_8);
        }

        private static String readUtf16(ByteBuffer buf, int p) {
            int n = buf.getShort(p) & 0xffff;
            p += 2;
            if ((n & 0x8000) != 0) {
                n = ((n & 0x7fff) << 16) | (buf.getShort(p) & 0xffff);
                p += 2;
            }
            char[] chars = new char[n];
            for (int i = 0; i < n; i++) chars[i] = buf.getChar(p + i * 2);
            return new String(chars);
        }

        int add(String s) {
            strings.add(s);
            return strings.size() - 1;
        }

        byte[] encode() {
            ByteArrayOutputStream blob = new ByteArrayOutputStream();
            int[] offsets = new int[strings.size()];
            for (int i = 0; i < strings.size(); i++) {
                offsets[i] = blob.size();
                String s = strings.get(i);
                if (utf8) {
                    byte[] raw = s.getBytes(StandardCharsets.UTF_8);
                    len8(blob, s.length());
                    len8(blob, raw.length);
                    blob.write(raw, 0, raw.length);
                    blob.write(0);
                } else {
                    len16(blob, s.length());
                    for (int c = 0; c < s.length(); c++) {
                        blob.write(s.charAt(c) & 0xff);
                        blob.write((s.charAt(c) >> 8) & 0xff);
                    }
                    blob.write(0);
                    blob.write(0);
                }
            }
            while (blob.size() % 4 != 0) blob.write(0);
            int header = 28;
            int stringsStart = header + 4 * strings.size();
            int size = stringsStart + blob.size();
            ByteBuffer out = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
            out.putShort((short) RES_STRING_POOL).putShort((short) header).putInt(size).putInt(strings.size())
                    .putInt(0).putInt(flags & ~0x1).putInt(stringsStart).putInt(0); // appended strings, not SORTED anymore
            for (int off : offsets) out.putInt(off);
            out.put(blob.toByteArray());
            return out.array();
        }

        private static void len8(ByteArrayOutputStream out, int n) {
            if (n < 0x80) {
                out.write(n);
            } else {
                out.write(0x80 | (n >> 8));
                out.write(n & 0xff);
            }
        }

        private static void len16(ByteArrayOutputStream out, int n) {
            if (n < 0x8000) {
                out.write(n & 0xff);
                out.write(n >> 8);
            } else {
                int hi = 0x8000 | (n >> 16);
                out.write(hi & 0xff);
                out.write(hi >> 8);
                out.write(n & 0xff);
                out.write((n >> 8) & 0xff);
            }
        }
    }
}
