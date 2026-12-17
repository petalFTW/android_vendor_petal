/*
 * Copyright (C) 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.petalos.cam.capture.raw;

import androidx.annotation.Nullable;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the uncompressed DNGs Android's DngCreator writes (what CameraX
 * produces for a RAW capture). The raw samples are memory-mapped, not
 * copied, so a burst of 12 MP frames costs no heap.
 *
 * Everything the renderer needs comes from the file itself, i.e. from the
 * exact capture: black/white level, CFA layout, as-shot white balance,
 * colour and forward matrices, noise profile, lens shading gain maps,
 * orientation and the shot's ISO / exposure / aperture.
 */
public final class DngFile {

    // TIFF / DNG / EXIF tags we read
    private static final int T_SUBFILE = 254;
    private static final int T_WIDTH = 256;
    private static final int T_HEIGHT = 257;
    private static final int T_BITS = 258;
    private static final int T_COMPRESSION = 259;
    private static final int T_PHOTOMETRIC = 262;
    private static final int T_STRIP_OFFSETS = 273;
    private static final int T_ORIENTATION = 274;
    private static final int T_STRIP_COUNTS = 279;
    private static final int T_SUBIFDS = 330;
    private static final int T_EXIF_IFD = 34665;
    private static final int T_EXPOSURE = 33434;
    private static final int T_FNUMBER = 33437;
    private static final int T_ISO = 34855;
    private static final int T_CFA_DIM = 33421;
    private static final int T_CFA = 33422;
    private static final int T_BLACK = 50714;
    private static final int T_WHITE = 50717;
    private static final int T_CM1 = 50721;
    private static final int T_CM2 = 50722;
    private static final int T_NEUTRAL = 50728;
    private static final int T_ILLUM1 = 50778;
    private static final int T_ILLUM2 = 50779;
    private static final int T_ACTIVE = 50829;
    private static final int T_FM1 = 50964;
    private static final int T_FM2 = 50965;
    private static final int T_OPCODES2 = 51009;
    private static final int T_NOISE = 51041;

    /** Raw size (after ActiveArea). */
    public int width;
    public int height;
    /** cfa[(y & 1) * 2 + (x & 1)] = 0 R, 1 G, 2 B. */
    public final int[] cfa = new int[4];
    /** Black level per CFA position (same indexing as cfa). */
    public final float[] black = new float[4];
    public float white = 1023f;
    /** As-shot camera neutral, G normalised to 1. */
    public float[] neutral = {1f, 1f, 1f};
    @Nullable public float[] colorMatrix1;
    @Nullable public float[] colorMatrix2;
    @Nullable public float[] forwardMatrix1;
    @Nullable public float[] forwardMatrix2;
    public int illuminant1 = 21;
    public int illuminant2 = 17;
    /** Per-channel noise model on normalised values: variance = s * x + o. */
    public float noiseS = 0f;
    public float noiseO = 0f;
    /** Lens shading gain maps, one per CFA position, or null. */
    @Nullable public GainMap[] gainMaps;
    public int orientation = 1;
    public int iso;
    public double exposureS;
    public double fNumber;

    private ByteBuffer mData;
    private boolean mContiguous;
    private long mDataStart;
    private int mRowStride;   // in samples
    private int mOffX;
    private int mOffY;
    private short[] mCopy;    // only when strips aren't contiguous
    private int mFullW;

    /** One DNG GainMap opcode (lens shading for one CFA plane). */
    public static final class GainMap {
        public int top;
        public int left;
        public int rowPitch;
        public int colPitch;
        public int pointsV;
        public int pointsH;
        public double spacingV;
        public double spacingH;
        public double originV;
        public double originH;
        public float[] gains;

        /** Bilinear gain at relative position (rv, rh), each 0..1 over the image. */
        public float at(double rv, double rh) {
            double gv = (rv - originV) / spacingV;
            double gh = (rh - originH) / spacingH;
            gv = Math.max(0, Math.min(pointsV - 1, gv));
            gh = Math.max(0, Math.min(pointsH - 1, gh));
            int v0 = (int) gv;
            int h0 = (int) gh;
            int v1 = Math.min(pointsV - 1, v0 + 1);
            int h1 = Math.min(pointsH - 1, h0 + 1);
            float fv = (float) (gv - v0);
            float fh = (float) (gh - h0);
            float a = gains[v0 * pointsH + h0];
            float b = gains[v0 * pointsH + h1];
            float c = gains[v1 * pointsH + h0];
            float d = gains[v1 * pointsH + h1];
            return (a * (1 - fh) + b * fh) * (1 - fv) + (c * (1 - fh) + d * fh) * fv;
        }
    }

    private static final class Entry {
        int type;
        long count;
        long valueOffset; // absolute offset of the value bytes
    }

    private DngFile() {
    }

    public static DngFile open(File f) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(f, "r");
             FileChannel ch = raf.getChannel()) {
            MappedByteBuffer map = ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size());
            return parse(map);
        }
    }

    /** For tests: parse an in-memory file. */
    public static DngFile parse(ByteBuffer buf) throws IOException {
        DngFile d = new DngFile();
        buf = buf.duplicate();
        byte b0 = buf.get(0);
        byte b1 = buf.get(1);
        if (b0 == 'I' && b1 == 'I') {
            buf.order(ByteOrder.LITTLE_ENDIAN);
        } else if (b0 == 'M' && b1 == 'M') {
            buf.order(ByteOrder.BIG_ENDIAN);
        } else {
            throw new IOException("not a TIFF/DNG");
        }
        long ifd0 = buf.getInt(4) & 0xFFFFFFFFL;
        Map<Integer, Entry> root = readIfd(buf, ifd0);

        // the raw image is the CFA IFD: IFD0 or one of its SubIFDs
        Map<Integer, Entry> raw = isCfa(buf, root) ? root : null;
        if (raw == null && root.containsKey(T_SUBIFDS)) {
            for (long off : longs(buf, root.get(T_SUBIFDS))) {
                Map<Integer, Entry> sub = readIfd(buf, off);
                if (isCfa(buf, sub)) {
                    raw = sub;
                    break;
                }
            }
        }
        if (raw == null) {
            throw new IOException("no CFA image in DNG");
        }
        // metadata may sit in IFD0 or the raw IFD; raw IFD wins
        Map<Integer, Entry> meta = new HashMap<>(root);
        meta.putAll(raw);

        int bits = (int) first(buf, raw.get(T_BITS), 16);
        int comp = (int) first(buf, raw.get(T_COMPRESSION), 1);
        if (bits != 16 || comp != 1) {
            throw new IOException("unsupported DNG: bits=" + bits + " compression=" + comp);
        }
        d.mFullW = (int) first(buf, raw.get(T_WIDTH), 0);
        int fullH = (int) first(buf, raw.get(T_HEIGHT), 0);
        d.width = d.mFullW;
        d.height = fullH;
        double[] active = doubles(buf, meta.get(T_ACTIVE));
        if (active != null && active.length == 4) {
            d.mOffY = (int) active[0];
            d.mOffX = (int) active[1];
            d.height = (int) active[2] - d.mOffY;
            d.width = (int) active[3] - d.mOffX;
        }

        // CFA
        byte[] cfa = bytes(buf, meta.get(T_CFA));
        if (cfa == null || cfa.length < 4) {
            throw new IOException("no CFA pattern");
        }
        for (int i = 0; i < 4; i++) {
            int yy = ((i >> 1) + d.mOffY) & 1;
            int xx = ((i & 1) + d.mOffX) & 1;
            d.cfa[i] = cfa[yy * 2 + xx] & 0xFF;
        }
        double[] blk = doubles(buf, meta.get(T_BLACK));
        for (int i = 0; i < 4; i++) {
            if (blk == null || blk.length == 0) {
                d.black[i] = 0f;
            } else if (blk.length >= 4) {
                int yy = ((i >> 1) + d.mOffY) & 1;
                int xx = ((i & 1) + d.mOffX) & 1;
                d.black[i] = (float) blk[yy * 2 + xx];
            } else {
                d.black[i] = (float) blk[0];
            }
        }
        d.white = (float) first(buf, meta.get(T_WHITE), 1023);
        double[] n = doubles(buf, meta.get(T_NEUTRAL));
        if (n != null && n.length >= 3 && n[1] > 0) {
            d.neutral = new float[]{(float) (n[0] / n[1]), 1f, (float) (n[2] / n[1])};
        }
        d.colorMatrix1 = floats(buf, meta.get(T_CM1));
        d.colorMatrix2 = floats(buf, meta.get(T_CM2));
        d.forwardMatrix1 = floats(buf, meta.get(T_FM1));
        d.forwardMatrix2 = floats(buf, meta.get(T_FM2));
        d.illuminant1 = (int) first(buf, meta.get(T_ILLUM1), 21);
        d.illuminant2 = (int) first(buf, meta.get(T_ILLUM2), 17);
        double[] np = doubles(buf, meta.get(T_NOISE));
        if (np != null && np.length >= 2) {
            // one (S, O) pair, or one per colour channel: average them
            double s = 0;
            double o = 0;
            int pairs = np.length / 2;
            for (int i = 0; i < pairs; i++) {
                s += np[2 * i];
                o += np[2 * i + 1];
            }
            d.noiseS = (float) (s / pairs);
            d.noiseO = (float) (o / pairs);
        }
        d.orientation = (int) first(buf, meta.get(T_ORIENTATION), 1);
        Entry exifPtr = meta.get(T_EXIF_IFD);
        Map<Integer, Entry> exif = exifPtr != null ? readIfd(buf, (long) first(buf, exifPtr, 0)) : meta;
        Map<Integer, Entry> shot = new HashMap<>(meta);
        shot.putAll(exif);
        d.iso = (int) first(buf, shot.get(T_ISO), 0);
        double[] et = doubles(buf, shot.get(T_EXPOSURE));
        d.exposureS = et != null && et.length > 0 ? et[0] : 0;
        double[] fn = doubles(buf, shot.get(T_FNUMBER));
        d.fNumber = fn != null && fn.length > 0 ? fn[0] : 0;

        byte[] ops = bytes(buf, meta.get(T_OPCODES2));
        if (ops != null) {
            d.gainMaps = parseGainMaps(ops, d);
        }

        // sample data
        long[] offs = longs(buf, raw.get(T_STRIP_OFFSETS));
        long[] cnts = longs(buf, raw.get(T_STRIP_COUNTS));
        if (offs.length == 0) {
            throw new IOException("no strips");
        }
        boolean contiguous = true;
        for (int i = 0; i + 1 < offs.length; i++) {
            if (offs[i] + cnts[i] != offs[i + 1]) {
                contiguous = false;
                break;
            }
        }
        d.mData = buf;
        d.mRowStride = d.mFullW;
        if (contiguous) {
            d.mContiguous = true;
            d.mDataStart = offs[0];
        } else {
            d.mCopy = new short[d.mFullW * fullH];
            int p = 0;
            for (int i = 0; i < offs.length; i++) {
                for (long k = 0; k < cnts[i] / 2 && p < d.mCopy.length; k++) {
                    d.mCopy[p++] = buf.getShort((int) (offs[i] + 2 * k));
                }
            }
        }
        return d;
    }

    /** CFA position index of (x, y): 0..3. */
    public static int pos(int x, int y) {
        return ((y & 1) << 1) | (x & 1);
    }

    /** Raw sample at (x, y), 0..white, black not subtracted. */
    public int raw(int x, int y) {
        int xx = x + mOffX;
        int yy = y + mOffY;
        if (mContiguous) {
            return mData.getShort((int) (mDataStart + 2L * ((long) yy * mRowStride + xx)))
                    & 0xFFFF;
        }
        return mCopy[yy * mRowStride + xx] & 0xFFFF;
    }

    /**
     * Bulk copy of raw rows [y0, y0 + rows) of the active area into dst
     * (row-major, {@link #width} wide). One bulk read per row instead of a
     * bounds-checked call per sample: this is the hot path of the merge.
     * Thread-safe: each call works on its own view of the mapping.
     */
    public void rows(int y0, int rows, short[] dst) {
        if (mContiguous) {
            ByteBuffer b = mData.duplicate().order(mData.order());
            for (int r = 0; r < rows; r++) {
                long pos = mDataStart + 2L * ((long) (y0 + r + mOffY) * mRowStride + mOffX);
                b.position((int) pos);
                b.asShortBuffer().get(dst, r * width, width);
            }
        } else {
            for (int r = 0; r < rows; r++) {
                System.arraycopy(mCopy, (y0 + r + mOffY) * mRowStride + mOffX, dst, r * width,
                        width);
            }
        }
    }

    /** Multiplier taking (raw - black) to 0..1, per CFA position. */
    public float scale(int pos) {
        return 1f / (white - black[pos]);
    }

    /** Black-subtracted sample normalised to 0..1 (may slightly exceed). */
    public float norm(int x, int y) {
        int p = pos(x, y);
        return (raw(x, y) - black[p]) / (white - black[p]);
    }

    // ---- GainMap opcodes (always big-endian, DNG 1.3 spec) ----------------

    @Nullable
    private static GainMap[] parseGainMaps(byte[] ops, DngFile d) {
        ByteBuffer b = ByteBuffer.wrap(ops).order(ByteOrder.BIG_ENDIAN);
        int count = b.getInt();
        List<GainMap> maps = new ArrayList<>();
        for (int i = 0; i < count && b.remaining() >= 16; i++) {
            int id = b.getInt();
            b.getInt(); // version
            b.getInt(); // flags
            int len = b.getInt();
            int start = b.position();
            if (id == 9 && len >= 76) {
                GainMap g = new GainMap();
                g.top = b.getInt();
                g.left = b.getInt();
                b.getInt(); // bottom
                b.getInt(); // right
                b.getInt(); // plane
                b.getInt(); // planes
                g.rowPitch = Math.max(1, b.getInt());
                g.colPitch = Math.max(1, b.getInt());
                g.pointsV = b.getInt();
                g.pointsH = b.getInt();
                g.spacingV = b.getDouble();
                g.spacingH = b.getDouble();
                g.originV = b.getDouble();
                g.originH = b.getDouble();
                int planes = b.getInt();
                g.gains = new float[g.pointsV * g.pointsH];
                for (int k = 0; k < g.gains.length; k++) {
                    g.gains[k] = b.getFloat();
                    for (int p = 1; p < planes; p++) {
                        b.getFloat();
                    }
                }
                maps.add(g);
            }
            b.position(start + len);
        }
        if (maps.isEmpty()) {
            return null;
        }
        // one map per CFA position (pitch 2, top/left 0 or 1)
        GainMap[] out = new GainMap[4];
        for (GainMap g : maps) {
            if (g.rowPitch == 2 && g.colPitch == 2) {
                int y = (g.top - d.mOffY) & 1;
                int x = (g.left - d.mOffX) & 1;
                out[(y << 1) | x] = g;
            } else if (g.rowPitch == 1 && g.colPitch == 1) {
                for (int k = 0; k < 4; k++) {
                    if (out[k] == null) out[k] = g;
                }
            }
        }
        for (GainMap g : out) {
            if (g == null) {
                return null;
            }
        }
        return out;
    }

    // ---- TIFF plumbing ------------------------------------------------------

    private static boolean isCfa(ByteBuffer b, Map<Integer, Entry> ifd) {
        return first(b, ifd.get(T_PHOTOMETRIC), 0) == 32803
                && first(b, ifd.get(T_SUBFILE), 0) == 0;
    }

    private static Map<Integer, Entry> readIfd(ByteBuffer b, long off) {
        Map<Integer, Entry> m = new HashMap<>();
        int n = b.getShort((int) off) & 0xFFFF;
        for (int i = 0; i < n; i++) {
            int e = (int) off + 2 + i * 12;
            int tag = b.getShort(e) & 0xFFFF;
            Entry en = new Entry();
            en.type = b.getShort(e + 2) & 0xFFFF;
            en.count = b.getInt(e + 4) & 0xFFFFFFFFL;
            long size = en.count * typeSize(en.type);
            en.valueOffset = size <= 4 ? e + 8 : (b.getInt(e + 8) & 0xFFFFFFFFL);
            m.put(tag, en);
        }
        return m;
    }

    private static int typeSize(int t) {
        switch (t) {
            case 3: case 8: return 2;
            case 4: case 9: case 11: return 4;
            case 5: case 10: case 12: return 8;
            default: return 1;
        }
    }

    private static double value(ByteBuffer b, int type, long at) {
        int p = (int) at;
        switch (type) {
            case 1: case 7: return b.get(p) & 0xFF;
            case 6: return b.get(p);
            case 3: return b.getShort(p) & 0xFFFF;
            case 8: return b.getShort(p);
            case 4: return b.getInt(p) & 0xFFFFFFFFL;
            case 9: return b.getInt(p);
            case 5: {
                double num = b.getInt(p) & 0xFFFFFFFFL;
                double den = b.getInt(p + 4) & 0xFFFFFFFFL;
                return den == 0 ? 0 : num / den;
            }
            case 10: {
                double num = b.getInt(p);
                double den = b.getInt(p + 4);
                return den == 0 ? 0 : num / den;
            }
            case 11: return b.getFloat(p);
            case 12: return b.getDouble(p);
            default: return 0;
        }
    }

    private static double first(ByteBuffer b, @Nullable Entry e, double def) {
        if (e == null || e.count == 0) {
            return def;
        }
        return value(b, e.type, e.valueOffset);
    }

    @Nullable
    private static double[] doubles(ByteBuffer b, @Nullable Entry e) {
        if (e == null) {
            return null;
        }
        double[] out = new double[(int) e.count];
        int sz = typeSize(e.type);
        for (int i = 0; i < out.length; i++) {
            out[i] = value(b, e.type, e.valueOffset + (long) i * sz);
        }
        return out;
    }

    @Nullable
    private static float[] floats(ByteBuffer b, @Nullable Entry e) {
        double[] d = doubles(b, e);
        if (d == null) {
            return null;
        }
        float[] f = new float[d.length];
        for (int i = 0; i < d.length; i++) {
            f[i] = (float) d[i];
        }
        return f;
    }

    private static long[] longs(ByteBuffer b, @Nullable Entry e) {
        double[] d = doubles(b, e);
        if (d == null) {
            return new long[0];
        }
        long[] l = new long[d.length];
        for (int i = 0; i < d.length; i++) {
            l[i] = (long) d[i];
        }
        return l;
    }

    @Nullable
    private static byte[] bytes(ByteBuffer b, @Nullable Entry e) {
        if (e == null) {
            return null;
        }
        byte[] out = new byte[(int) (e.count * typeSize(e.type))];
        for (int i = 0; i < out.length; i++) {
            out[i] = b.get((int) e.valueOffset + i);
        }
        return out;
    }
}
