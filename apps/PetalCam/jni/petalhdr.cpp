/*
 * Copyright (C) 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 *
 * PetalCam HDR+ pipeline, native.
 *
 * The valuable half of the camera: the multi-frame raw merge, demosaic,
 * colour rendering and tone mapping. It is a faithful port of the Java
 * reference (RawBurst / RawRender / DngFile), kept byte-for-byte comparable
 * so the host test can prove the two agree, then compiled to aarch64 and
 * shipped encrypted. One C ABI entry point; everything else is static.
 *
 * It takes a list of DNG file paths (the burst), an optional preview frame
 * for the exposure/contrast reference, and writes an ARGB_8888 result.
 */

#include <cstdint>
#include <cstring>
#include <cstdio>
#include <cstdlib>
#include <cmath>
#include <vector>
#include <string>
#include <algorithm>
#include <thread>
#include <atomic>
#include <memory>
#include <chrono>
#include <fcntl.h>
#include <unistd.h>
#include <sys/mman.h>
#include <sys/stat.h>

namespace {

// ---------------------------------------------------------------- parallel

int hw_threads() {
    unsigned n = std::thread::hardware_concurrency();
    if (n < 2) n = 2;
    if (n > 8) n = 8;
    return (int) n;
}

// run body(from,to) over [0,n) split into row chunks across threads
template <class F>
void parallel_rows(int n, int chunk, F body) {
    if (n <= 0) return;
    if (chunk < 1) chunk = 1;
    if (n <= chunk) { body(0, n); return; }
    int nt = hw_threads();
    std::atomic<int> next{0};
    auto worker = [&]() {
        for (;;) {
            int s = next.fetch_add(chunk);
            if (s >= n) break;
            body(s, std::min(n, s + chunk));
        }
    };
    std::vector<std::thread> ts;
    for (int i = 1; i < nt; i++) ts.emplace_back(worker);
    worker();
    for (auto& t : ts) t.join();
}

// ---------------------------------------------------------------- DNG read
//
// Minimal uncompressed-DNG reader (what Android's DngCreator writes). Only
// the fields the renderer needs; samples are read on demand from the mmap'd
// bytes. Mirrors DngFile.java.

struct GainMap {
    int pointsV = 0, pointsH = 0;
    double spacingV = 1, spacingH = 1, originV = 0, originH = 0;
    std::vector<float> gains;
    float at(double rv, double rh) const {
        double gv = (rv - originV) / spacingV;
        double gh = (rh - originH) / spacingH;
        gv = std::max(0.0, std::min((double) pointsV - 1, gv));
        gh = std::max(0.0, std::min((double) pointsH - 1, gh));
        int v0 = (int) gv, h0 = (int) gh;
        int v1 = std::min(pointsV - 1, v0 + 1), h1 = std::min(pointsH - 1, h0 + 1);
        float fv = (float) (gv - v0), fh = (float) (gh - h0);
        float a = gains[v0 * pointsH + h0], b = gains[v0 * pointsH + h1];
        float c = gains[v1 * pointsH + h0], d = gains[v1 * pointsH + h1];
        return (a * (1 - fh) + b * fh) * (1 - fv) + (c * (1 - fh) + d * fh) * fv;
    }
};

// read-only file mapping: frames live in the page cache, not the app's
// heap, so a 15-frame night burst doesn't pin ~400 MB of anonymous memory
struct MapBuf {
    std::shared_ptr<uint8_t> p; size_t n = 0;
    const uint8_t* data() const { return p.get(); }
    size_t size() const { return n; }
    uint8_t operator[](size_t i) const { return p.get()[i]; }
};

struct Dng {
    MapBuf bytes;                    // whole file (mapped)
    bool le = true;
    int width = 0, height = 0;       // active area
    int fullW = 0;
    int offX = 0, offY = 0;
    int cfa[4] = {0, 1, 1, 2};
    float black[4] = {0, 0, 0, 0};
    float white = 1023;
    float neutral[3] = {1, 1, 1};
    float colorMatrix1[9], colorMatrix2[9];
    float forwardMatrix1[9], forwardMatrix2[9];
    bool hasCm1 = false, hasCm2 = false, hasFm1 = false, hasFm2 = false;
    int illum1 = 21, illum2 = 17;
    float noiseS = 0, noiseO = 0;
    GainMap gainMaps[4];
    bool hasGainMaps = false;
    int iso = 0;
    double exposureS = 0, fNumber = 0;
    bool contiguous = true;
    uint64_t dataStart = 0;
    std::vector<uint16_t> copy;      // when strips not contiguous

    uint16_t raw(int x, int y) const {
        int xx = x + offX, yy = y + offY;
        if (contiguous) {
            uint64_t p = dataStart + 2ull * ((uint64_t) yy * fullW + xx);
            const uint8_t* b = bytes.data() + p;
            return le ? (uint16_t)(b[0] | (b[1] << 8)) : (uint16_t)((b[0] << 8) | b[1]);
        }
        return copy[(uint64_t) yy * fullW + xx];
    }
    // bulk copy of active-area rows [y0,y0+rows) into dst (width wide)
    void rows(int y0, int rows, uint16_t* dst) const {
        if (contiguous) {
            for (int r = 0; r < rows; r++) {
                uint64_t p = dataStart + 2ull * ((uint64_t)(y0 + r + offY) * fullW + offX);
                const uint8_t* b = bytes.data() + p;
                if (le) {
                    std::memcpy(dst + (size_t) r * width, b, (size_t) width * 2);
                } else {
                    uint16_t* o = dst + (size_t) r * width;
                    for (int x = 0; x < width; x++) o[x] = (uint16_t)((b[2*x]<<8)|b[2*x+1]);
                }
            }
        } else {
            for (int r = 0; r < rows; r++)
                std::memcpy(dst + (size_t) r * width,
                            copy.data() + (uint64_t)(y0 + r + offY) * fullW + offX,
                            (size_t) width * 2);
        }
    }
    float scale(int pos) const { return 1.0f / (white - black[pos]); }
    static int pos(int x, int y) { return ((y & 1) << 1) | (x & 1); }
    float norm(int x, int y) const {
        int p = pos(x, y);
        return (raw(x, y) - black[p]) / (white - black[p]);
    }
};

// --- TIFF plumbing -------------------------------------------------------

struct Buf {
    const uint8_t* p; size_t n; bool le;
    uint16_t u16(size_t o) const { return le ? (p[o]|(p[o+1]<<8)) : ((p[o]<<8)|p[o+1]); }
    int16_t  s16(size_t o) const { return (int16_t) u16(o); }
    uint32_t u32(size_t o) const {
        return le ? (p[o]|(p[o+1]<<8)|(p[o+2]<<16)|((uint32_t)p[o+3]<<24))
                  : ((uint32_t)p[o]<<24)|(p[o+1]<<16)|(p[o+2]<<8)|p[o+3];
    }
    int32_t s32(size_t o) const { return (int32_t) u32(o); }
    // DNG GainMap opcode blob is always big-endian
    uint32_t be32(size_t o) const { return ((uint32_t)p[o]<<24)|(p[o+1]<<16)|(p[o+2]<<8)|p[o+3]; }
    float befloat(size_t o) const { uint32_t v=be32(o); float f; std::memcpy(&f,&v,4); return f; }
    double bedouble(size_t o) const {
        uint64_t v=0; for(int i=0;i<8;i++) v=(v<<8)|p[o+i]; double d; std::memcpy(&d,&v,8); return d;
    }
};

struct Entry { int type=0; uint64_t count=0; uint64_t valueOff=0; bool present=false; };

static int type_size(int t) {
    switch (t) { case 3: case 8: return 2; case 4: case 9: case 11: return 4;
                 case 5: case 10: case 12: return 8; default: return 1; }
}

static double entry_value(const Buf& b, int type, uint64_t at) {
    switch (type) {
        case 1: case 7: return b.p[at];
        case 6: return (int8_t) b.p[at];
        case 3: return b.u16(at);
        case 8: return b.s16(at);
        case 4: return b.u32(at);
        case 9: return b.s32(at);
        case 5: { double num=b.u32(at), den=b.u32(at+4); return den==0?0:num/den; }
        case 10:{ double num=b.s32(at), den=b.s32(at+4); return den==0?0:num/den; }
        case 11:{ uint32_t v=b.u32(at); float f; std::memcpy(&f,&v,4); return f; }
        case 12:{ uint64_t v=0; for(int i=0;i<8;i++) v|=(uint64_t)b.p[at+i]<<(b.le?8*i:8*(7-i));
                  double d; std::memcpy(&d,&v,8); return d; }
        default: return 0;
    }
}

typedef std::vector<std::pair<int, Entry>> Ifd;  // tag-sorted entries (linear search, small)

static const Entry* find(const Ifd& ifd, int tag) {
    for (auto& e : ifd) if (e.first == tag) return &e.second;
    return nullptr;
}

static Ifd read_ifd(const Buf& b, uint64_t off) {
    Ifd m;
    int n = b.u16(off);
    for (int i = 0; i < n; i++) {
        uint64_t e = off + 2 + (uint64_t) i * 12;
        int tag = b.u16(e);
        Entry en; en.present = true;
        en.type = b.u16(e + 2);
        en.count = b.u32(e + 4);
        uint64_t size = en.count * type_size(en.type);
        en.valueOff = size <= 4 ? e + 8 : b.u32(e + 8);
        m.emplace_back(tag, en);
    }
    return m;
}

static double first(const Buf& b, const Entry* e, double def) {
    if (!e || e->count == 0) return def;
    return entry_value(b, e->type, e->valueOff);
}
static std::vector<double> doubles(const Buf& b, const Entry* e) {
    std::vector<double> o;
    if (!e) return o;
    int sz = type_size(e->type);
    o.resize(e->count);
    for (uint64_t i = 0; i < e->count; i++) o[i] = entry_value(b, e->type, e->valueOff + i*sz);
    return o;
}
static std::vector<uint8_t> raw_bytes(const Buf& b, const Entry* e) {
    std::vector<uint8_t> o;
    if (!e) return o;
    uint64_t len = e->count * type_size(e->type);
    o.resize(len);
    for (uint64_t i = 0; i < len; i++) o[i] = b.p[e->valueOff + i];
    return o;
}
static void mat9(const Buf& b, const Entry* e, float* out, bool& has) {
    auto d = doubles(b, e);
    if (d.size() == 9) { for (int i=0;i<9;i++) out[i]=(float)d[i]; has=true; }
}

static bool is_cfa(const Buf& b, const Ifd& ifd) {
    return (int) first(b, find(ifd, 262), 0) == 32803 && (int) first(b, find(ifd, 254), 0) == 0;
}

static void parse_gainmaps(const std::vector<uint8_t>& ops, Dng& d) {
    if (ops.size() < 4) return;
    Buf b{ops.data(), ops.size(), false};
    uint32_t count = b.be32(0);
    size_t pos = 4;
    std::vector<GainMap> maps;
    std::vector<int> tops, lefts, rpitch, cpitch;
    for (uint32_t i = 0; i < count && pos + 16 <= ops.size(); i++) {
        uint32_t id = b.be32(pos);
        uint32_t len = b.be32(pos + 12);
        size_t s = pos + 16;
        if (id == 9 && len >= 76) {
            int top = (int) b.be32(s), left = (int) b.be32(s+4);
            int rp = std::max(1u, b.be32(s+24)), cp = std::max(1u, b.be32(s+28));
            GainMap g;
            g.pointsV = b.be32(s+32); g.pointsH = b.be32(s+36);
            g.spacingV = b.bedouble(s+40); g.spacingH = b.bedouble(s+48);
            g.originV = b.bedouble(s+56); g.originH = b.bedouble(s+64);
            uint32_t planes = b.be32(s+72);
            size_t gp = s + 76;
            g.gains.resize((size_t) g.pointsV * g.pointsH);
            for (size_t k = 0; k < g.gains.size(); k++) {
                g.gains[k] = b.befloat(gp); gp += 4u * planes;
            }
            maps.push_back(std::move(g));
            tops.push_back(top); lefts.push_back(left); rpitch.push_back(rp); cpitch.push_back(cp);
        }
        pos = s + len;
    }
    if (maps.empty()) return;
    bool set[4] = {false,false,false,false};
    for (size_t i = 0; i < maps.size(); i++) {
        if (rpitch[i] == 2 && cpitch[i] == 2) {
            int y = (tops[i] - d.offY) & 1, x = (lefts[i] - d.offX) & 1;
            d.gainMaps[(y<<1)|x] = maps[i]; set[(y<<1)|x] = true;
        } else if (rpitch[i] == 1 && cpitch[i] == 1) {
            for (int k=0;k<4;k++) if(!set[k]){ d.gainMaps[k]=maps[i]; set[k]=true; }
        }
    }
    d.hasGainMaps = set[0]&&set[1]&&set[2]&&set[3];
}

static bool load_dng(const char* path, Dng& d) {
    int fd = ::open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    struct stat st;
    if (::fstat(fd, &st) != 0 || st.st_size < 16) { ::close(fd); return false; }
    size_t sz = (size_t) st.st_size;
    void* m = ::mmap(nullptr, sz, PROT_READ, MAP_PRIVATE, fd, 0);
    ::close(fd);
    if (m == MAP_FAILED) return false;
    ::madvise(m, sz, MADV_SEQUENTIAL);
    d.bytes.p = std::shared_ptr<uint8_t>((uint8_t*) m, [sz](uint8_t* q) { ::munmap(q, sz); });
    d.bytes.n = sz;
    if (d.bytes[0]=='I'&&d.bytes[1]=='I') d.le = true;
    else if (d.bytes[0]=='M'&&d.bytes[1]=='M') d.le = false;
    else return false;
    Buf b{d.bytes.data(), d.bytes.size(), d.le};
    uint64_t ifd0 = b.u32(4);
    Ifd root = read_ifd(b, ifd0);
    const Ifd* rawp = nullptr;
    Ifd sub;
    if (is_cfa(b, root)) rawp = &root;
    else {
        const Entry* se = find(root, 330);
        if (se) { for (double off : doubles(b, se)) { Ifd s2 = read_ifd(b, (uint64_t) off);
                    if (is_cfa(b, s2)) { sub = std::move(s2); rawp = &sub; break; } } }
    }
    if (!rawp) return false;
    // merged metadata view: raw IFD overrides root
    Ifd meta = root;
    for (auto& e : *rawp) meta.emplace_back(e);  // later wins in find()? no, find returns first
    // find() returns first; make raw entries take priority by searching raw first
    auto M = [&](int tag)->const Entry*{ const Entry* e=find(*rawp,tag); return e?e:find(root,tag); };

    int bits = (int) first(b, M(258), 16);
    int comp = (int) first(b, M(259), 1);
    if (bits != 16 || comp != 1) return false;
    d.fullW = (int) first(b, M(256), 0);
    int fullH = (int) first(b, M(257), 0);
    d.width = d.fullW; d.height = fullH;
    auto active = doubles(b, M(50829));
    if (active.size() == 4) {
        d.offY=(int)active[0]; d.offX=(int)active[1];
        d.height=(int)active[2]-d.offY; d.width=(int)active[3]-d.offX;
    }
    auto cfa = raw_bytes(b, M(33422));
    if (cfa.size() < 4) return false;
    for (int i=0;i<4;i++){ int yy=((i>>1)+d.offY)&1, xx=((i&1)+d.offX)&1; d.cfa[i]=cfa[yy*2+xx]; }
    auto blk = doubles(b, M(50714));
    for (int i=0;i<4;i++){
        if (blk.empty()) d.black[i]=0;
        else if (blk.size()>=4){ int yy=((i>>1)+d.offY)&1, xx=((i&1)+d.offX)&1; d.black[i]=(float)blk[yy*2+xx]; }
        else d.black[i]=(float)blk[0];
    }
    d.white = (float) first(b, M(50717), 1023);
    auto n = doubles(b, M(50728));
    if (n.size()>=3 && n[1]>0){ d.neutral[0]=(float)(n[0]/n[1]); d.neutral[1]=1; d.neutral[2]=(float)(n[2]/n[1]); }
    mat9(b, M(50721), d.colorMatrix1, d.hasCm1);
    mat9(b, M(50722), d.colorMatrix2, d.hasCm2);
    mat9(b, M(50964), d.forwardMatrix1, d.hasFm1);
    mat9(b, M(50965), d.forwardMatrix2, d.hasFm2);
    d.illum1 = (int) first(b, M(50778), 21);
    d.illum2 = (int) first(b, M(50779), 17);
    auto np = doubles(b, M(51041));
    if (np.size()>=2){ double s=0,o=0; int pr=np.size()/2; for(int i=0;i<pr;i++){s+=np[2*i];o+=np[2*i+1];} d.noiseS=(float)(s/pr); d.noiseO=(float)(o/pr); }
    // exif sub-ifd for iso/exposure
    const Entry* exifPtr = M(34665);
    Ifd exif = exifPtr ? read_ifd(b, (uint64_t) first(b, exifPtr, 0)) : Ifd();
    auto E = [&](int tag)->const Entry*{ const Entry* e=find(exif,tag); return e?e:M(tag); };
    d.iso = (int) first(b, E(34855), 0);
    auto et = doubles(b, E(33434)); d.exposureS = et.empty()?0:et[0];
    auto fn = doubles(b, E(33437)); d.fNumber = fn.empty()?0:fn[0];
    auto ops = raw_bytes(b, M(51009));
    if (!ops.empty()) parse_gainmaps(ops, d);
    // strips
    auto offs = doubles(b, M(273));
    auto cnts = doubles(b, M(279));
    if (offs.empty()) return false;
    bool contig = true;
    for (size_t i=0;i+1<offs.size();i++) if ((uint64_t)offs[i]+(uint64_t)cnts[i]!=(uint64_t)offs[i+1]){contig=false;break;}
    if (contig) { d.contiguous=true; d.dataStart=(uint64_t)offs[0]; }
    else {
        d.contiguous=false; d.copy.resize((size_t)d.fullW*fullH);
        size_t p=0;
        for (size_t i=0;i<offs.size();i++){ uint64_t o=(uint64_t)offs[i], c=(uint64_t)cnts[i];
            for (uint64_t k=0;k<c/2 && p<d.copy.size();k++) d.copy[p++]=b.u16(o+2*k); }
    }
    return true;
}

// -------------------------------------------------------------- matrices

static void mat_mul(const float* a, const float* b, float* o) {
    for (int r=0;r<3;r++) for(int c=0;c<3;c++)
        o[r*3+c]=a[r*3]*b[c]+a[r*3+1]*b[3+c]+a[r*3+2]*b[6+c];
}
static void mat_inv(const float* m, float* out) {
    float a=m[0],b=m[1],c=m[2],d=m[3],e=m[4],f=m[5],g=m[6],h=m[7],i=m[8];
    float A=e*i-f*h, B=-(d*i-f*g), C=d*h-e*g;
    float det=a*A+b*B+c*C;
    if (std::fabs(det)<1e-9f){ float I[9]={1,0,0,0,1,0,0,0,1}; std::memcpy(out,I,36); return; }
    float k=1.0f/det;
    out[0]=A*k; out[1]=-(b*i-c*h)*k; out[2]=(b*f-c*e)*k;
    out[3]=B*k; out[4]=(a*i-c*g)*k;  out[5]=-(a*f-c*d)*k;
    out[6]=C*k; out[7]=-(a*h-b*g)*k; out[8]=(a*e-b*d)*k;
}

static const float XYZ50_TO_SRGB[9] = {
    3.1338561f,-1.6168667f,-0.4906146f, -0.9787684f,1.9161415f,0.0334540f,
    0.0719453f,-0.2289914f,1.4052427f };

static void illuminant_xyz(int ill, float* o) {
    switch (ill) {
        case 17: case 3:  o[0]=1.0985f;o[1]=1;o[2]=0.3558f; break;
        case 20:          o[0]=0.9568f;o[1]=1;o[2]=0.9215f; break;
        case 22:          o[0]=0.9497f;o[1]=1;o[2]=1.2264f; break;
        case 23:          o[0]=0.9642f;o[1]=1;o[2]=0.8251f; break;
        case 2: case 14: case 15: o[0]=0.9918f;o[1]=1;o[2]=0.6739f; break;
        default:          o[0]=0.9504f;o[1]=1;o[2]=1.0888f; break;
    }
}
static void neutral_for(const float* cm, int ill, float* out) {
    float xyz[3]; illuminant_xyz(ill, xyz);
    float nn[3] = { cm[0]*xyz[0]+cm[1]*xyz[1]+cm[2]*xyz[2],
                    cm[3]*xyz[0]+cm[4]*xyz[1]+cm[5]*xyz[2],
                    cm[6]*xyz[0]+cm[7]*xyz[1]+cm[8]*xyz[2] };
    float g = std::max(1e-6f, nn[1]);
    out[0]=std::max(1e-4f,nn[0]/g); out[1]=1; out[2]=std::max(1e-4f,nn[2]/g);
}
static float illuminant_blend(const Dng& d) {
    if (!d.hasCm1 || !d.hasCm2) return 0;
    float n1[3], n2[3]; neutral_for(d.colorMatrix1,d.illum1,n1); neutral_for(d.colorMatrix2,d.illum2,n2);
    double r1=std::log(n1[0]/n1[2]), r2=std::log(n2[0]/n2[2]), ra=std::log(d.neutral[0]/d.neutral[2]);
    if (std::fabs(r2-r1)<1e-6) return 0;
    double t=(ra-r1)/(r2-r1); return (float)std::max(0.0,std::min(1.0,t));
}
static void blend9(const float* a, bool ha, const float* b, bool hb, float t, float* out, bool& has) {
    if (!ha && !hb){ has=false; return; }
    if (!hb){ std::memcpy(out,a,36); has=true; return; }
    if (!ha){ std::memcpy(out,b,36); has=true; return; }
    for(int i=0;i<9;i++) out[i]=a[i]*(1-t)+b[i]*t; has=true;
}
static void camera_to_xyz(const Dng& d, float* out) {
    float t = illuminant_blend(d);
    float fm[9]; bool hfm=false; blend9(d.forwardMatrix1,d.hasFm1,d.forwardMatrix2,d.hasFm2,t,fm,hfm);
    if (hfm){ std::memcpy(out,fm,36); return; }
    float cm[9]; bool hcm=false; blend9(d.colorMatrix1,d.hasCm1,d.colorMatrix2,d.hasCm2,t,cm,hcm);
    if (!hcm){ float inv[9]; mat_inv(XYZ50_TO_SRGB,inv); std::memcpy(out,inv,36); return; }
    float m[9]; mat_inv(cm, m);
    const float* nn = d.neutral;
    float wx1 = m[0]*nn[0]+m[1]*nn[1]+m[2]*nn[2];
    (void)wx1;
    float wy = m[3]*nn[0]+m[4]*nn[1]+m[5]*nn[2];
    float k = 1.0f/std::max(1e-6f,wy);
    for (int r=0;r<3;r++) for(int c=0;c<3;c++) out[r*3+c]=m[r*3+c]*nn[c]*k;
}

// -------------------------------------------------------------- tone LUTs

static float TO_LIN[256];
static uint8_t TO_SRGB[4096];
static bool luts_ready = false;
static void init_luts() {
    if (luts_ready) return;
    for (int i=0;i<256;i++){ float c=i/255.0f; TO_LIN[i]= c<=0.04045f? c/12.92f : std::pow((c+0.055f)/1.055f,2.4f); }
    for (int i=0;i<4096;i++){ float l=i/4095.0f; float c= l<=0.0031308f? l*12.92f : 1.055f*std::pow(l,1/2.4f)-0.055f;
        TO_SRGB[i]=(uint8_t)std::lround(std::max(0.0f,std::min(1.0f,c))*255.0f); }
    luts_ready = true;
}
static const float KNEE = 0.6f;
static float rolloff(float x){ if(x<=KNEE)return x; float s=1-KNEE; return KNEE+s*(1-std::exp(-(x-KNEE)/s)); }
// Display look, applied in linear light after exposure: a gentle S on
// luminance (deeper shadows, brighter mids, colour ratios kept) and a
// vibrance lift that boosts dull colours more than already-strong ones.
// Colorimetric renders read flat and grey next to any phone camera.
static const float LOOK_SAT = 1.14f;
static inline void look(float& r, float& g, float& b, float contrast){
    float y=0.2126f*r+0.7152f*g+0.0722f*b; if(y<=1e-6f) return;
    // S-curve in a perceptual (cube-root-ish) space around mid grey
    float e=std::cbrt(std::min(y,4.0f)); const float pivot=0.5647f; // cbrt(0.18)
    float e2 = e<pivot ? pivot*std::pow(e/pivot, contrast) : e + (e-pivot)*(contrast-1.0f)*0.35f;
    float y2=e2*e2*e2; float k=y2/y; r*=k; g*=k; b*=k; y=y2;
    float mx=std::max(r,std::max(g,b)), mn=std::min(r,std::min(g,b));
    float chroma = mx>1e-6f ? (mx-mn)/mx : 0.0f;              // 0 grey .. 1 pure
    float s = 1.0f + (LOOK_SAT-1.0f)*(1.0f-chroma);           // vibrance
    r=std::max(0.0f, y+(r-y)*s); g=std::max(0.0f, y+(g-y)*s); b=std::max(0.0f, y+(b-y)*s);
}
static int enc(float lin){ int i=(int)(std::max(0.0f,std::min(1.0f,lin))*4095.0f+0.5f); return TO_SRGB[i]; }
static int lumab(int c){ return (((c>>16)&255)*77+((c>>8)&255)*150+(c&255)*29)>>8; }

static float quantile(std::vector<float>& a, float q) {
    if (a.empty()) return 0;
    size_t k = std::min(a.size()-1, (size_t)(q*(a.size()-1)));
    std::nth_element(a.begin(), a.begin()+k, a.end());
    return a[k];
}
static float preview_median_linear(const uint8_t* rgba, int w, int h) {
    std::vector<float> ys; ys.reserve((size_t)w*h);
    for (int i=0;i<w*h;i++){ const uint8_t* p=rgba+4*i;
        ys.push_back(0.2126f*TO_LIN[p[0]]+0.7152f*TO_LIN[p[1]]+0.0722f*TO_LIN[p[2]]); }
    return std::max(0.002f, quantile(ys, 0.5f));
}

} // namespace

// ============================================================ merge+render

namespace {

struct Planes { int qw=0, qh=0; std::vector<float> p[4]; int frames=0; };

static float quad(const Dng& d, int qx, int qy) {
    int x=qx*2,y=qy*2;
    return 0.25f*(d.norm(x,y)+d.norm(x+1,y)+d.norm(x,y+1)+d.norm(x+1,y+1));
}

static int sharpest(const std::vector<Dng>& fr, std::vector<double>* scores=nullptr) {
    int best=0; double bs=-1;
    if (scores) scores->assign(fr.size(), 0.0);
    for (size_t i=0;i<fr.size();i++){ const Dng& d=fr[i];
        int qw=d.width/2, qh=d.height/2;
        double sum=0, noise=0;
            int n=0;
            // Estimate noise from mixed differences, insensitive to straight edges.
            for(int y=2;y<qh-2;y+=7) for(int x=2;x<qw-2;x+=7){
                double cross=quad(d,x,y)-quad(d,x+1,y)-quad(d,x,y+1)+quad(d,x+1,y+1);
                noise+=std::min(0.025,std::abs(cross));
                n++;
            }
            double sigma=0.627*noise/std::max(1,n);
            n=0;
            for(int y=2;y<qh-2;y+=3) for(int x=2;x<qw-2;x+=3){
                double c=quad(d,x,y);
                double dx=quad(d,x+1,y)-quad(d,x-1,y);
                double dy=quad(d,x,y+1)-quad(d,x,y-1);
                double wideX=quad(d,x+2,y)-quad(d,x-2,y);
                double wideY=quad(d,x,y+2)-quad(d,x,y-2);
                double energy=std::max(0.0,dx*wideX+dy*wideY-12*sigma*sigma);
                if(c<0.98) sum+=std::min(0.04,energy);
                n++;
            }
            double score=sum/(std::max(1,n)*(1+80*sigma));
            double s=score; if(scores)(*scores)[i]=s; if(s>bs){bs=s;best=(int)i;}
    }
    return best;
}

// --- alignment (quad-luma byte plane) ------------------------------------

// 16-bit: in a near-black night frame an 8-bit plane collapses to a few
// grey levels and tiles lock onto noise; 16 bits keep the real gradients
typedef uint16_t AP;
static const float AP_MAX = 65535.0f;
static const float AP_UNIT = 257.0f;   // one old 8-bit step, for thresholds
static std::vector<AP> align_plane(const Dng& d, int lw, int lh, int ls, float gain) {
    std::vector<AP> out((size_t)lw*lh);
    int W=d.width;
    float sc[4],bk[4]; for(int c=0;c<4;c++){sc[c]=d.scale(c)*0.25f;bk[c]=d.black[c];}
    parallel_rows(lh, 32, [&](int y0,int y1){
        std::vector<uint16_t> band((size_t)W*2*ls);
        for (int y=y0;y<y1;y++){ d.rows(y*2*ls, 2*ls, band.data());
            for (int x=0;x<lw;x++){ float s=0;
                for (int j=0;j<ls;j++){ int r0=(j*2)*W, r1=r0+W;
                    for (int i=0;i<ls;i++){ int xx=(x*ls+i)*2;
                        s+=((band[r0+xx])-bk[0])*sc[0]+((band[r0+xx+1])-bk[1])*sc[1]
                          +((band[r1+xx])-bk[2])*sc[2]+((band[r1+xx+1])-bk[3])*sc[3]; } }
                s/=ls*ls; float g=std::sqrt(std::max(0.0f,std::min(1.0f,s*gain)));
                out[(size_t)y*lw+x]=(AP)std::lround(g*AP_MAX); } }
    });
    return out;
}

// 3x3 box blur: night frames are mostly noise at pixel scale, the
// structure alignment needs is coarser
static void blur3(std::vector<AP>& a, int w, int h) {
    std::vector<AP> t(a.size());
    parallel_rows(h, 64, [&](int y0,int y1){ for(int y=y0;y<y1;y++){ const AP* r=&a[(size_t)y*w];
        for(int x=0;x<w;x++){ int x0=std::max(0,x-1),x1=std::min(w-1,x+1); t[(size_t)y*w+x]=(AP)((r[x0]+r[x]+r[x1])/3); } } });
    parallel_rows(h, 64, [&](int y0,int y1){ for(int y=y0;y<y1;y++){ int ya=std::max(0,y-1),yb=std::min(h-1,y+1);
        for(int x=0;x<w;x++) a[(size_t)y*w+x]=(AP)((t[(size_t)ya*w+x]+t[(size_t)y*w+x]+t[(size_t)yb*w+x])/3); } });
}

static float noise_sigma(const std::vector<AP>& l, int w, int h) {
    std::vector<int> hist(65536,0); long n=0;
    for (int y=1;y<h-1;y+=2) for(int x=1;x<w-1;x+=2){ int i=y*w+x; int c=l[i];
        int m=(l[i-1]+l[i+1]+l[i-w]+l[i+w])>>2; hist[std::min(65535,std::abs(c-m))]++; n++; }
    long half=n/2,acc=0; int med=0;
    for (int i=0;i<65536;i++){ acc+=hist[i]; if(acc>=half){med=i;break;} }
    return std::max(0.5f*AP_UNIT, med*1.4826f/1.118f);
}
static float parabola(long l, long c, long r){ double den=l-2.0*c+r; if(den<=0)return 0; double off=0.5*(l-r)/den; return (float)std::max(-0.5,std::min(0.5,off)); }
static int coarse_shift(const std::vector<int>& a, const std::vector<int>& b, int w, int h, int* ox,int* oy){
    int m=12; long best=0x7fffffffffffffffLL; int bx=0,by=0;
    for (int dy=-m;dy<=m;dy++) for(int dx=-m;dx<=m;dx++){ long cost=0;
        for (int y=m;y<h-m;y+=2){ int ra=y*w, rb=(y+dy)*w+dx;
            for(int x=m;x<w-m;x+=2) cost+=std::abs(a[ra+x]-b[rb+x]); }
        cost=(long)std::lround(cost*(1.0+0.01*(std::abs(dx)+std::abs(dy))));
        if(cost<best){best=cost;bx=dx;by=dy;} }
    *ox=bx;*oy=by; return 0;
}
static std::vector<int> thumb(const std::vector<AP>& l, int w, int h){
    int tw=w/8,th=h/8; std::vector<int> t((size_t)tw*th);
    for(int y=0;y<th;y++)for(int x=0;x<tw;x++){ int s=0;
        for(int j=0;j<8;j++){int r=(y*8+j)*w+x*8; for(int i=0;i<8;i++)s+=l[r+i];}
        t[y*tw+x]=s>>6; }
    return t;
}
// returns false if match poor
static bool fine_shift(const std::vector<AP>& a,const std::vector<AP>& b,int w,int h,int cx,int cy,int range,float* out){
    int tile=std::min(256,std::min(w,h)/3); int left=(w-tile)/2,top=(h-tile)/2;
    if(left+cx-range<0||top+cy-range<0||left+cx+range+tile>w||top+cy+range+tile>h){out[0]=cx;out[1]=cy;return true;}
    int span=2*range+1; std::vector<long> cost(span*span); long best=0x7fffffffffffffffLL; int bi=range,bj=range,ns=0;
    for(int j=0;j<span;j++)for(int i=0;i<span;i++){ int dx=cx+i-range,dy=cy+j-range; long c=0,cnt=0;
        for(int y=0;y<tile;y+=2){ int ra=(top+y)*w+left, rb=(top+y+dy)*w+left+dx;
            for(int x=0;x<tile;x+=2){c+=std::abs(a[ra+x]-b[rb+x]);cnt++;} }
        ns=(int)cnt; cost[j*span+i]=c; if(c<best){best=c;bi=i;bj=j;} }
    if(ns>0 && best/(float)ns>40.0f*AP_UNIT) return false;
    float sx = (bi>0&&bi<span-1)?parabola(cost[bj*span+bi-1],cost[bj*span+bi],cost[bj*span+bi+1]):0;
    float sy = (bj>0&&bj<span-1)?parabola(cost[(bj-1)*span+bi],cost[bj*span+bi],cost[(bj+1)*span+bi]):0;
    out[0]=cx+bi-range+sx; out[1]=cy+bj-range+sy; return true;
}

// per-patch flow on the quad-luma plane. mirrors BurstMerger.localFlow with
// lscale=ls and perD=ls, so shifts come back in decoded (quad) px.
struct Flow {
    int tx=0,ty=0; float tileD=0; std::vector<float> dx,dy,ok; float badShare=0; int maxDev=0;
    void at(float u,float v,float* out) const {
        float gx=u/tileD-0.5f, gy=v/tileD-0.5f;
        int x0=(int)std::floor(gx), y0=(int)std::floor(gy);
        float fx=gx-x0, fy=gy-y0; float sdx=0,sdy=0,sok=0,sw=0;
        for(int j=0;j<=1;j++){int yy=std::max(0,std::min(ty-1,y0+j)); float wy=j==0?1-fy:fy;
            for(int i=0;i<=1;i++){int xx=std::max(0,std::min(tx-1,x0+i)); float w=wy*(i==0?1-fx:fx);
                int t=yy*tx+xx; sdx+=w*dx[t]; sdy+=w*dy[t]; sok+=w*ok[t]; sw+=w; } }
        out[0]=sdx/sw; out[1]=sdy/sw; out[2]=sok/sw;
    }
};
static const int TILE=32, TILE_SEARCH=3;
static const float MAX_MOVING_SHARE=0.35f;

static Flow local_flow(const std::vector<AP>& a,const std::vector<AP>& b,int w,int h,float gX,float gY,int lscale,int perD,float sigmaL){
    Flow f; f.tx=std::max(1,w/TILE); f.ty=std::max(1,h/TILE); f.tileD=(float)TILE*perD;
    int nt=f.tx*f.ty; f.dx.resize(nt); f.dy.resize(nt); f.ok.resize(nt);
    float gx=gX/lscale, gy=gY/lscale; int gxi=(int)std::lround(gx), gyi=(int)std::lround(gy);
    float limit=2.2f*1.6f*sigmaL+4.0f*AP_UNIT, flatStd=1.5f*sigmaL+1.5f*AP_UNIT;
    int span=2*TILE_SEARCH+1; std::vector<long> cost(span*span);
    int bad=0,textured=0; float maxDev=0;
    for(int ty=0;ty<f.ty;ty++)for(int tx=0;tx<f.tx;tx++){ int t=ty*f.tx+tx; int x0=tx*TILE,y0=ty*TILE;
        f.dx[t]=gx*perD; f.dy[t]=gy*perD; f.ok[t]=1;
        double mean=0,sq=0; for(int y=0;y<TILE;y+=2){int row=(y0+y)*w+x0; for(int x=0;x<TILE;x+=2){double v=a[row+x];mean+=v;sq+=v*v;}}
        int cnt=(TILE/2)*(TILE/2); mean/=cnt; double sd=std::sqrt(std::max(0.0,sq/cnt-mean*mean));
        if(sd<flatStd) continue; textured++;
        long best=0x7fffffffffffffffLL; int bi=TILE_SEARCH,bj=TILE_SEARCH; bool inside=true;
        for(int j=0;j<span&&inside;j++)for(int i=0;i<span;i++){int ox=gxi+i-TILE_SEARCH,oy=gyi+j-TILE_SEARCH;
            if(x0+ox<0||y0+oy<0||x0+ox+TILE>w||y0+oy+TILE>h){inside=false;break;}
            long c=0; for(int y=0;y<TILE;y+=2){int ra=(y0+y)*w+x0, rb=(y0+y+oy)*w+x0+ox;
                for(int x=0;x<TILE;x+=2)c+=std::abs(a[ra+x]-b[rb+x]);}
            cost[j*span+i]=c; if(c<best){best=c;bi=i;bj=j;} }
        if(!inside) continue;
        if(best/(float)cnt>limit){ f.ok[t]=0; bad++; continue; }
        float sx=(bi>0&&bi<span-1)?parabola(cost[bj*span+bi-1],cost[bj*span+bi],cost[bj*span+bi+1]):0;
        float sy=(bj>0&&bj<span-1)?parabola(cost[(bj-1)*span+bi],cost[bj*span+bi],cost[(bj+1)*span+bi]):0;
        float lx=gxi+bi-TILE_SEARCH+sx, ly=gyi+bj-TILE_SEARCH+sy;
        f.dx[t]=lx*perD; f.dy[t]=ly*perD;
        maxDev=std::max(maxDev,std::max(std::fabs(lx-gx),std::fabs(ly-gy))*perD);
    }
    f.badShare=textured>0?bad/(float)textured:0; f.maxDev=(int)std::ceil(maxDev)+1;
    return f;
}

// Motion / misalignment mask on smoothed proxies. The per-pixel noise test
// in the merge is loose at high ISO (it has to be, single pixels are that
// noisy), so a moving person or a slightly-off edge slips through and
// blends in as a ghost. On a 3x3-smoothed proxy the noise is ~3x lower, so
// "differs from the base frame" can be judged far more strictly. The
// threshold comes from the frame pair itself (median difference = noise),
// then the mask is grown so ghost fringes go too.
static std::vector<float> motion_mask(const std::vector<AP>& baseB, const std::vector<AP>& fl,
        int lw, int lh, int ls, const Flow& flow) {
    std::vector<AP> fb=fl; blur3(fb,lw,lh); blur3(fb,lw,lh);
    std::vector<float> d((size_t)lw*lh, 0.0f);
    parallel_rows(lh,32,[&](int y0,int y1){ float loc[3];
        for(int y=y0;y<y1;y++)for(int x=0;x<lw;x++){
            flow.at((float)(x*ls+ls*0.5f),(float)(y*ls+ls*0.5f),loc);
            float sx=x+loc[0]/ls, sy=y+loc[1]/ls; size_t i=(size_t)y*lw+x;
            if(sx<0||sy<0||sx>lw-1.001f||sy>lh-1.001f){ d[i]=-1; continue; }
            int x0=(int)sx,y0q=(int)sy; float fx=sx-x0,fy=sy-y0q;
            const AP* r0=&fb[(size_t)y0q*lw]; const AP* r1=&fb[(size_t)(y0q+1)*lw];
            float v=(r0[x0]*(1-fx)+r0[x0+1]*fx)*(1-fy)+(r1[x0]*(1-fx)+r1[x0+1]*fx)*fy;
            d[i]=std::fabs(v-(float)baseB[i]); } });
    // noise depends on brightness (read noise dominates the shadows), so
    // the threshold is learned per brightness bin; edges get extra slack
    // for sub-pixel alignment error
    const int NB=24; std::vector<std::vector<float>> bins(NB);
    auto binOf=[&](AP v){ return std::min(NB-1,(int)(v*(float)NB/65536.0f)); };
    for(size_t i=0;i<d.size();i+=7) if(d[i]>=0) bins[binOf(baseB[i])].push_back(d[i]);
    std::vector<float> sdB(NB,0.0f); float last=0;
    for(int b=0;b<NB;b++){ if(bins[b].size()>=64){ sdB[b]=1.4826f*quantile(bins[b],0.5f); last=sdB[b]; } else sdB[b]=-1; }
    // fill empty bins from neighbours
    for(int b=0;b<NB;b++) if(sdB[b]<0){ float v=-1; for(int k=1;k<NB&&v<0;k++){ if(b-k>=0&&sdB[b-k]>=0)v=sdB[b-k]; else if(b+k<NB&&sdB[b+k]>=0)v=sdB[b+k]; } sdB[b]=v<0?last:v; }
    // a bin can't be quieter than half the typical bin: the proxy saturates
    // in bright areas, which would otherwise read as "no noise at all"
    { std::vector<float> pop; for(int b=0;b<NB;b++) if(bins[b].size()>=64) pop.push_back(sdB[b]);
      float floorSd = pop.empty()?0.0f:0.5f*quantile(pop,0.5f);
      for(int b=0;b<NB;b++) sdB[b]=std::max(sdB[b],floorSd); }
    std::vector<uint8_t> m((size_t)lw*lh,0), g((size_t)lw*lh,0);
    parallel_rows(lh,64,[&](int y0,int y1){ for(int y=y0;y<y1;y++)for(int x=0;x<lw;x++){ size_t i=(size_t)y*lw+x;
        if(d[i]<0 || baseB[i]>=64000) continue;   // saturated proxy: can't judge
        int xl=std::max(0,x-1),xr=std::min(lw-1,x+1),yu=std::max(0,y-1),yd=std::min(lh-1,y+1);
        float grad=std::max(std::fabs((float)baseB[(size_t)y*lw+xr]-baseB[(size_t)y*lw+xl]),
                            std::fabs((float)baseB[(size_t)yd*lw+x]-baseB[(size_t)yu*lw+x]))*0.5f;
        float thr=3.5f*sdB[binOf(baseB[i])]+0.35f*grad+1.0f*AP_UNIT;
        m[i]= d[i]>thr ? 1 : 0; } });
    // drop isolated hits (noise), keep blobs (motion): need 3+ of 3x3
    std::vector<uint8_t> c=m;
    parallel_rows(lh,64,[&](int y0,int y1){ for(int y=y0;y<y1;y++)for(int x=0;x<lw;x++){ size_t i=(size_t)y*lw+x; if(!c[i]) continue; int n=0;
        for(int j=-1;j<=1;j++)for(int k=-1;k<=1;k++){int yy=y+j,xx=x+k; if(yy>=0&&yy<lh&&xx>=0&&xx<lw) n+=c[(size_t)yy*lw+xx];}
        m[i]= n>=3; } });
    // grow by 2 px (separable max)
    const int R=2;
    parallel_rows(lh,64,[&](int y0,int y1){ for(int y=y0;y<y1;y++)for(int x=0;x<lw;x++){ uint8_t v=0;
        for(int k=-R;k<=R&&!v;k++){int xx=x+k; if(xx>=0&&xx<lw) v=m[(size_t)y*lw+xx];} g[(size_t)y*lw+x]=v; } });
    parallel_rows(lh,64,[&](int y0,int y1){ for(int y=y0;y<y1;y++)for(int x=0;x<lw;x++){ uint8_t v=0;
        for(int k=-R;k<=R&&!v;k++){int yy=y+k; if(yy>=0&&yy<lh) v=g[(size_t)yy*lw+x];} m[(size_t)y*lw+x]=v; } });
    // feather: a hard cut-out leaves seams between merged and single-frame
    // areas (ragged patches on faces); blur the mask into a 0..1 weight
    std::vector<float> wgt((size_t)lw*lh), t((size_t)lw*lh);
    for(size_t i=0;i<wgt.size();i++) wgt[i]= m[i]?0.0f:1.0f;
    const int F=3;
    for(int pass=0;pass<2;pass++){
        parallel_rows(lh,64,[&](int y0,int y1){ for(int y=y0;y<y1;y++)for(int x=0;x<lw;x++){ float s2=0; int n=0;
            for(int k=-F;k<=F;k++){int xx=x+k; if(xx>=0&&xx<lw){s2+=wgt[(size_t)y*lw+xx];n++;}} t[(size_t)y*lw+x]=s2/n; } });
        parallel_rows(lh,64,[&](int y0,int y1){ for(int y=y0;y<y1;y++)for(int x=0;x<lw;x++){ float s2=0; int n=0;
            for(int k=-F;k<=F;k++){int yy=y+k; if(yy>=0&&yy<lh){s2+=t[(size_t)yy*lw+x];n++;}} wgt[(size_t)y*lw+x]=s2/n; } });
    }
    // the mask was already grown 3 px, so the feather fades inside that
    // margin and the moving core itself stays at ~0
    return wgt;
}

static float mean_quad(const Dng& d,int qw,int qh){ double s=0; long n=0;
    for(int y=0;y<qh;y+=8)for(int x=0;x<qw;x+=8){s+=quad(d,x,y);n++;} return (float)(s/std::max(1L,n)); }

// Where motion left only one or two frames, the result is as grainy as a
// single frame while everything around it is clean: faces turn into ragged
// noisy patches inside smooth surroundings. Like HDR+/Night Sight, denoise
// those pixels spatially, harder the fewer frames they got, with an
// edge-aware (cross-bilateral) filter so eyes and outlines keep their shape.
static void denoise_sparse(Planes& pl, const std::vector<float>& cnt, int merged, float ns, float no) {
    if (merged < 2 && ns<=0 && no<=0) return;
    int qw=pl.qw, qh=pl.qh; size_t nq=(size_t)qw*qh;
    std::vector<float> L(nq), G(nq);
    for(size_t i=0;i<nq;i++) L[i]=0.25f*(pl.p[0][i]+pl.p[1][i]+pl.p[2][i]+pl.p[3][i]);
    // guide: 3x3 mean of luma, so weights aren't driven by the noise itself
    parallel_rows(qh,64,[&](int y0,int y1){ for(int y=y0;y<y1;y++)for(int x=0;x<qw;x++){ float s2=0; int n=0;
        for(int j=-1;j<=1;j++)for(int k=-1;k<=1;k++){int yy=y+j,xx=x+k; if(yy>=0&&yy<qh&&xx>=0&&xx<qw){s2+=L[(size_t)yy*qw+xx];n++;}}
        G[(size_t)y*qw+x]=s2/n; } });
    std::vector<float> outp[4]; for(int c=0;c<4;c++) outp[c]=pl.p[c];
    const float target=(float)std::max(2,std::min(merged,6));
    const int R=2; float gs[2*R+1]; for(int k=-R;k<=R;k++) gs[k+R]=std::exp(-(k*k)/(2.0f*1.6f*1.6f));
    parallel_rows(qh,32,[&](int y0,int y1){ for(int y=y0;y<y1;y++)for(int x=0;x<qw;x++){ size_t i=(size_t)y*qw+x;
        float n=std::max(1.0f,cnt[i]); if(n>=target-0.25f) continue;
        float a=std::min(1.0f,(target/n-1.0f)/(target-1.0f));          // 0 fully merged .. 1 single frame
        // Keep coherent local texture, especially at moving edges.
        float variation=0;
        if(x>0 && y>0 && x+1<qw && y+1<qh)
            variation=std::max(std::fabs(G[i-1]-G[i+1]),std::fabs(G[i-qw]-G[i+qw]));
        float var=std::max(1e-7f,ns*std::max(0.0f,G[i])+no)/n*0.25f;   // noise of this quad mean
        a *= (merged==1?0.27f:0.74f)/(1.0f+variation*variation/(6*var+1e-6f));
        float sr=2.2f*std::sqrt(var)+1e-4f, inv2=1.0f/(2*sr*sr);
        float acc[4]={0,0,0,0}, wsum=0;
        for(int j=-R;j<=R;j++){ int yy=y+j; if(yy<0||yy>=qh) continue;
            for(int k=-R;k<=R;k++){ int xx=x+k; if(xx<0||xx>=qw) continue; size_t q=(size_t)yy*qw+xx;
                float d=G[q]-G[i]; float w=gs[j+R]*gs[k+R]*std::exp(-d*d*inv2);
                for(int c=0;c<4;c++) acc[c]+=w*pl.p[c][q]; wsum+=w; } }
        // A common residual across CFA sites carries luminance texture.
        float common=0;
        for(int c=0;c<4;c++) common+=0.25f*(acc[c]/wsum-pl.p[c][i]);
        for(int c=0;c<4;c++) outp[c][i]=pl.p[c][i]+a*(acc[c]/wsum-pl.p[c][i]-0.65f*common);
    } });
    for(int c=0;c<4;c++) pl.p[c].swap(outp[c]);
}

static Planes merge(std::vector<Dng>& fr, int base, bool night=false) {
    Dng& b=fr[base]; int qw=b.width/2, qh=b.height/2; size_t nq=(size_t)qw*qh;
    // Estimate per-site noise from the median diagonal Haar residual of quad means.
    // Four independent quarter-weight samples cancel the 2x Haar noise gain.
    if(!(b.noiseS>0 || b.noiseO>0) && qw>8 && qh>8){
        std::vector<float> residual;
        for(int y=1;y<qh-1;y+=7)for(int x=1;x<qw-1;x+=7)
            residual.push_back(std::fabs(quad(b,x,y)-quad(b,x+1,y)-quad(b,x,y+1)+quad(b,x+1,y+1)));
        float noise=std::clamp(1.4826f*quantile(residual,0.5f),0.00025f,0.025f);
        b.noiseS=0; b.noiseO=noise*noise;
    }
    Planes out; out.qw=qw; out.qh=qh;
    std::vector<float> sum[4]; for(int c=0;c<4;c++) sum[c].assign(nq,0.0f);
    std::vector<float> cnt(nq,0.0f);   // accumulated weight
    float bs[4],bk[4]; for(int c=0;c<4;c++){bs[c]=b.scale(c);bk[c]=b.black[c];}
    parallel_rows(qh, 32, [&](int y0,int y1){ int W=b.width;
        std::vector<uint16_t> band((size_t)W*2*(y1-y0)); b.rows(y0*2,2*(y1-y0),band.data());
        for(int qy=y0;qy<y1;qy++){ int r0=(qy-y0)*2*W, r1=r0+W;
            for(int qx=0;qx<qw;qx++){ size_t i=(size_t)qy*qw+qx; int x=qx*2;
                sum[0][i]=(band[r0+x]-bk[0])*bs[0]; sum[1][i]=(band[r0+x+1]-bk[1])*bs[1];
                sum[2][i]=(band[r1+x]-bk[2])*bs[2]; sum[3][i]=(band[r1+x+1]-bk[3])*bs[3];
                cnt[i]=1.0f; } }
    });
    int merged=1;
    // every frame is judged against the BASE frame, never the running
    // average: against the average, one wrongly accepted frame (background
    // where a head was) drags the mean and makes the next one pass too, until
    // the face is painted over by background
    std::vector<float> ref[4];
    if (fr.size()>1) for(int c=0;c<4;c++) ref[c]=sum[c];
    if (fr.size()>1){
        int ls=1; while((long)(qw/ls)*(qh/ls)>4000000L) ls*=2;
        int lw=qw/ls, lh=qh/ls;
        float mean=mean_quad(b,qw,qh); float gain=std::max(1.0f,std::min(64.0f,0.25f/std::max(1e-4f,mean)));
        // dark frames: smooth the proxy so tiles match structure, not grain
        bool smooth = night || gain >= 8.0f;
        auto baseL=align_plane(b,lw,lh,ls,gain); if(smooth) blur3(baseL,lw,lh);
        float sigmaL=noise_sigma(baseL,lw,lh);
        std::vector<AP> baseB=baseL; blur3(baseB,lw,lh); blur3(baseB,lw,lh);
        auto bt=thumb(baseL,lw,lh); int tw=lw/8;
        for (size_t k=0;k<fr.size();k++){ if((int)k==base) continue; Dng& f=fr[k];
            if(f.width!=b.width||f.height!=b.height) continue;
            // brightness of this frame vs the base: AE lock isn't always exact,
            // and a brighter frame leaves visible seams where it's left out
            float fgain=std::max(0.8f,std::min(1.25f, mean/std::max(1e-6f,mean_quad(f,qw,qh))));
            auto fl=align_plane(f,lw,lh,ls,gain*fgain); if(smooth) blur3(fl,lw,lh); auto ft=thumb(fl,lw,lh);
            int cx,cy; coarse_shift(bt,ft,tw,lh/8,&cx,&cy);
            float g[2]; if(!fine_shift(baseL,fl,lw,lh,cx*8,cy*8,6,g)){ continue; }
            Flow flow=local_flow(baseL,fl,lw,lh,g[0],g[1],1,ls,sigmaL);
            if(flow.badShare>MAX_MOVING_SHARE) continue;
            std::vector<float> still=motion_mask(baseB,fl,lw,lh,ls,flow);
            if(getenv("PETAL_DEBUG")){ double mm=0; for(auto v:still) mm+=1.0-v; fprintf(stderr,"frame %zu masked %.1f%% gain %.3f\n",k,100.0*mm/still.size(),fgain); }
            float gxq=g[0]*ls, gyq=g[1]*ls; (void)gxq;(void)gyq;
            float ns=b.noiseS, no=b.noiseO; int W=f.width;
            float fsc[4],fbk[4]; for(int c=0;c<4;c++){fsc[c]=f.scale(c)*fgain;fbk[c]=f.black[c];}
            parallel_rows(qh,32,[&](int y0,int y1){
                int pad=flow.maxDev+3; int qTop=std::max(0,(int)std::floor(y0+gyq)-pad);
                int qBot=std::min(qh,(int)std::ceil(y1+gyq)+pad+1); if(qBot<=qTop) return;
                int top=qTop*2; int rowsN=std::min(f.height,qBot*2)-top;
                std::vector<uint16_t> band((size_t)W*rowsN); f.rows(top,rowsN,band.data());
                float loc[3], v[4];
                for(int qy=y0;qy<y1;qy++)for(int qx=0;qx<qw;qx++){ flow.at(qx,qy,loc);
                    if(loc[2]<0.5f) continue;
                    float wm=still[(size_t)std::min(lh-1,qy/ls)*lw+std::min(lw-1,qx/ls)];
                    if(wm<0.01f) continue;
                    float sx=qx+loc[0], sy=qy+loc[1];
                    if(sx<0||sy<qTop||sx>qw-1||sy>qBot-2) continue;
                    int x0=(int)sx, yq0=(int)sy; int x1=std::min(qw-1,x0+1), yq1=std::min(qBot-1,yq0+1);
                    float fx=sx-x0, fy=sy-yq0;
                    // Suppress jitter in an otherwise integer-aligned burst.
                    auto snap=[](float z){return z<0.08f?0.f:z>0.92f?1.f:z;};
                    fx=snap(fx);fy=snap(fy); float w00=(1-fx)*(1-fy),w10=fx*(1-fy),w01=(1-fx)*fy,w11=fx*fy;
                    int ra=(yq0*2-top)*W, rb=(yq1*2-top)*W, xa=x0*2, xb=x1*2;
                    for(int c=0;c<4;c++){int ox=c&1,oy=(c>>1)*W;
                        float a=band[ra+oy+xa+ox],bb=band[ra+oy+xb+ox],cc=band[rb+oy+xa+ox],dd=band[rb+oy+xb+ox];
                        v[c]=((a*w00+bb*w10+cc*w01+dd*w11)-fbk[c])*fsc[c]; }
                    size_t i=(size_t)qy*qw+qx; float n=cnt[i];
                    float mq=0.25f*(ref[0][i]+ref[1][i]+ref[2][i]+ref[3][i]);
                    float vq=0.25f*(v[0]+v[1]+v[2]+v[3]);
                    float var=std::max(1e-7f,ns*std::max(0.0f,mq)+no);
                    // difference of two single frames: twice the variance
                    float sq=std::sqrt(var*0.25f*2.0f);
                    float lim=4*std::sqrt(var*2.0f)+0.006f;
                    // soft robustness: full weight while the frame agrees,
                    // fading out (not a hard cut) as it disagrees
                    float r=std::fabs(vq-mq)/(3*sq+0.004f);
                    for(int c=0;c<4;c++) r=std::max(r,std::fabs(v[c]-ref[c][i])/lim);
                    float wn= r<=0.6f?1.0f : r>=1.4f?0.0f : 1.0f-(r-0.6f)/0.8f;
                    float w=wn*wm; if(w<0.01f) continue;
                    for(int c=0;c<4;c++) sum[c][i]+=w*v[c]; cnt[i]=n+w;
                }
            });
            merged++;
        }
    }
    out.frames=merged;
    for(int c=0;c<4;c++) out.p[c]=std::move(sum[c]);
    parallel_rows(qh,32,[&](int y0,int y1){ for(size_t i=(size_t)y0*qw;i<(size_t)y1*qw;i++){
        float inv=1.0f/std::max(1.0f,cnt[i]); for(int c=0;c<4;c++) out.p[c][i]*=inv; } });
    denoise_sparse(out, cnt, merged, b.noiseS, b.noiseO);
    return out;
}

// --- black-level refinement ---------------------------------------------
// The DNG's black level is one number per channel for the whole burst; at
// high ISO the true floor drifts a little per channel, and white balance
// then multiplies red/blue's error ~2x: the purple cast in night shadows.
// Make the darkest part of the scene neutral by nudging each channel's
// floor, capped to a fraction of a percent of white so real colour is safe.
static void refine_black(Planes& pl, const Dng& m) {
    int qw=pl.qw, qh=pl.qh; if(qw<16||qh<16) return;
    float wb[4]; for(int p=0;p<4;p++) wb[p]=1.0f/std::max(1e-3f,m.neutral[m.cfa[p]]);
    // the two green sites have independent noise: one picks the darkest
    // blocks, the other measures them (picking and measuring on the same
    // samples would bias green low and invent a cast)
    int gA=-1,gB=-1; for(int c=0;c<4;c++) if(m.cfa[c]==1){ if(gA<0) gA=c; else gB=c; }
    if(gA<0||gB<0) return;
    // 8x8-block means (denoised); darkness judged on green, which the
    // red/blue floor error doesn't touch
    int bw=qw/8, bh=qh/8; std::vector<float> gl((size_t)bw*bh); std::vector<float> ch[4];
    for(int c=0;c<4;c++) ch[c].resize((size_t)bw*bh);
    parallel_rows(bh,16,[&](int y0,int y1){ for(int by=y0;by<y1;by++)for(int bx=0;bx<bw;bx++){
        float s[4]={0,0,0,0};
        for(int j=0;j<8;j++)for(int i=0;i<8;i++){ size_t q=(size_t)(by*8+j)*qw+bx*8+i; for(int c=0;c<4;c++) s[c]+=pl.p[c][q]; }
        size_t k=(size_t)by*bw+bx;
        for(int c=0;c<4;c++) ch[c][k]=s[c]/64;
        gl[k]=ch[gA][k]; } });
    std::vector<float> tmp=gl; float cut=quantile(tmp,0.02f);
    // only where the darkest part really is at the sensor floor (night
    // shadows); a dim-but-coloured dark area in a normal shot is left alone
    if(cut>0.002f) return;
    double sum[4]={0,0,0,0}; long n=0;
    for(size_t k=0;k<gl.size();k++) if(gl[k]<=cut){ for(int c=0;c<4;c++) sum[c]+=ch[c][k]*wb[c]; n++; }
    if(n<16) return;
    // the measuring green is the reference: least WB gain, least error
    double g=sum[gB]/n;
    for(int c=0;c<4;c++){ if(m.cfa[c]==1) continue;
        double excess=(sum[c]/n-g)/wb[c];           // in normalised raw units
        float off=(float)std::max(-0.0015, std::min(0.004, excess));
        if(getenv("PETAL_DEBUG")) fprintf(stderr,"black ch%d cut %.5f excess %.5f off %.5f\n",c,cut,excess,off);
        if(std::fabs(off)<1e-5f) continue;
        float* pp=pl.p[c].data(); size_t nq=(size_t)qw*qh;
        parallel_rows(qh,64,[&](int y0,int y1){ for(size_t i=(size_t)y0*qw;i<(size_t)y1*qw&&i<nq;i++) pp[i]-=off; });
    }
}

// --- exposure / tone shared by both renders ------------------------------
// Photo: match the viewfinder. Night: the viewfinder is itself dark, so aim
// for a bright-night look instead (shadows readable, sky still dark) and
// never go darker than what was on screen.
// A rational shoulder retains differences between luminous surfaces even
// above reference white. Scale RGB together to avoid coloured fringes.
static inline float nightShoulder(float peak){
    constexpr float knee=0.28f, span=0.68f;
    float d=peak-knee;
    return d<=0 ? peak : knee+span*d/(span+d);
}
static const float NIGHT_TARGET = 0.085f;   // linear median, ~sRGB 82/255
static float exposure_gain(std::vector<float>& ys, const uint8_t* prev,int pw,int ph,bool night){
    float med=quantile(ys,0.5f); float target=prev?preview_median_linear(prev,pw,ph):(night?NIGHT_TARGET:0.18f);
    if(night) target=std::max(target, NIGHT_TARGET);
    std::vector<float> ys2=ys; float p99=quantile(ys2,0.995f);
    float ex=med>1e-5f?target/med:1.0f;
    // night lets lamps clip a little more (they're points of light)
    if(p99>1e-5f) ex=std::min(ex,(night?4.0f:2.5f)/p99);
    return std::max(0.25f,std::min(night?48.0f:16.0f,ex));
}
// black point after exposure: the darkest ~0.3% goes to (near) black so the
// shot doesn't sit under a grey veil; capped so dim detail survives
static float black_point(std::vector<float>& ys, float ex, bool night){
    float lo=quantile(ys,0.003f)*ex;
    return std::max(0.0f,std::min(night?0.012f:0.006f, lo*0.8f));
}
static inline float apply_bp(float v,float bp){ return bp>0?std::max(0.0f,(v-bp)/(1.0f-bp)):v; }

// --- render: superpixel path (big sensors) + full demosaic path ----------


static void render_superpixel(Planes& pl, const Dng& m, const uint8_t* prev, int pw, int ph,
                              std::vector<uint8_t>& out, int& ow, int& oh, bool night=false) {
    int qw=pl.qw, qh=pl.qh; ow=qw; oh=qh;
    float wb[4]; for(int p=0;p<4;p++) wb[p]=1.0f/std::max(1e-3f,m.neutral[m.cfa[p]]);
    float cam2srgb[9], c2x[9]; camera_to_xyz(m,c2x); mat_mul(XYZ50_TO_SRGB,c2x,cam2srgb);
    std::vector<float> rgb((size_t)qw*qh*3);
    parallel_rows(qh,32,[&](int y0,int y1){
        for(int qy=y0;qy<y1;qy++){ double rv=(qy+0.5)/qh;
            for(int qx=0;qx<qw;qx++){ size_t i=(size_t)qy*qw+qx; double rh=(qx+0.5)/qw;
                float c[3]={0,0,0}; int n[3]={0,0,0};
                for(int p=0;p<4;p++){ float shade=m.hasGainMaps?m.gainMaps[p].at(rv,rh):1.0f;
                    // negatives kept: clipping noise at 0 before WB biases R/B up (purple shadows)
                    float v=std::max(-0.01f,pl.p[p][i])*shade*wb[p]; int ch=m.cfa[p];
                    c[ch]+=std::min(v,shade); n[ch]++; }
                size_t o=i*3; rgb[o]=c[0]/std::max(1,n[0]); rgb[o+1]=c[1]/std::max(1,n[1]); rgb[o+2]=c[2]/std::max(1,n[2]); } }
    });
    // exposure
    int px=qw*qh; int step=std::max(1,px/200000); std::vector<float> ys;
    for(int i=0;i<px;i+=step){ size_t o=(size_t)i*3; float r=rgb[o],g=rgb[o+1],b=rgb[o+2];
        float sr=cam2srgb[0]*r+cam2srgb[1]*g+cam2srgb[2]*b, sg=cam2srgb[3]*r+cam2srgb[4]*g+cam2srgb[5]*b, sb=cam2srgb[6]*r+cam2srgb[7]*g+cam2srgb[8]*b;
        ys.push_back(std::max(0.0f,0.2126f*sr+0.7152f*sg+0.0722f*sb)); }
    float ex=exposure_gain(ys,prev,pw,ph,night); float bp=black_point(ys,ex,night);
    const float lookC = night ? 1.06f : 1.10f;
    out.assign((size_t)qw*qh*4,0);
    parallel_rows(qh,32,[&](int y0,int y1){
        for(int y=y0;y<y1;y++)for(int x=0;x<qw;x++){ size_t o=((size_t)y*qw+x)*3;
            float r=rgb[o],g=rgb[o+1],b=rgb[o+2];
            float sr=std::max(0.0f,(cam2srgb[0]*r+cam2srgb[1]*g+cam2srgb[2]*b)*ex);
            float sg=std::max(0.0f,(cam2srgb[3]*r+cam2srgb[4]*g+cam2srgb[5]*b)*ex);
            float sb=std::max(0.0f,(cam2srgb[6]*r+cam2srgb[7]*g+cam2srgb[8]*b)*ex);
            sr=apply_bp(sr,bp); sg=apply_bp(sg,bp); sb=apply_bp(sb,bp);
            look(sr,sg,sb,lookC);
            float mx=std::max(sr,std::max(sg,sb)); if(mx>(night?0.28f:KNEE)){float k=(night?nightShoulder(mx):rolloff(mx))/mx;sr*=k;sg*=k;sb*=k;}
            uint8_t* d=out.data()+((size_t)y*qw+x)*4; d[0]=enc(sr);d[1]=enc(sg);d[2]=enc(sb);d[3]=255; }
    });
}


// --- full-size Malvar-He-Cutler demosaic render --------------------------

static inline float mirror_at(const float* m,int w,int h,int x,int y){
    if(x<0)x=-x; if(y<0)y=-y; if(x>=w)x=2*w-2-x; if(y>=h)y=2*h-2-y; return m[(size_t)y*w+x];
}
static void demosaic_px(const float* m,int w,int h,int x,int y,const int* cfa,float* rgb){
    int c=cfa[Dng::pos(x,y)];
    float C,n1,s1,w1,e1,n2,s2,w2,e2,nw,ne,sw,se;
    if(x>=2&&y>=2&&x<w-2&&y<h-2){ size_t i=(size_t)y*w+x;
        C=m[i];n1=m[i-w];s1=m[i+w];w1=m[i-1];e1=m[i+1];n2=m[i-2*w];s2=m[i+2*w];w2=m[i-2];e2=m[i+2];
        nw=m[i-w-1];ne=m[i-w+1];sw=m[i+w-1];se=m[i+w+1];
    } else {
        C=mirror_at(m,w,h,x,y);n1=mirror_at(m,w,h,x,y-1);s1=mirror_at(m,w,h,x,y+1);
        w1=mirror_at(m,w,h,x-1,y);e1=mirror_at(m,w,h,x+1,y);n2=mirror_at(m,w,h,x,y-2);
        s2=mirror_at(m,w,h,x,y+2);w2=mirror_at(m,w,h,x-2,y);e2=mirror_at(m,w,h,x+2,y);
        nw=mirror_at(m,w,h,x-1,y-1);ne=mirror_at(m,w,h,x+1,y-1);sw=mirror_at(m,w,h,x-1,y+1);se=mirror_at(m,w,h,x+1,y+1);
    }
    if(c==1){ int rowColour=cfa[Dng::pos(x+1,y)];
        float horiz=(5*C+4*(w1+e1)-(w2+e2)-(nw+ne+sw+se)+0.5f*(n2+s2))/8.0f;
        float vert =(5*C+4*(n1+s1)-(n2+s2)-(nw+ne+sw+se)+0.5f*(w2+e2))/8.0f;
        rgb[1]=C; if(rowColour==0){rgb[0]=horiz;rgb[2]=vert;}else{rgb[2]=horiz;rgb[0]=vert;}
    } else {
        // Directional green reconstruction with a smooth transition on flat areas.
        float dh=std::fabs(w1-e1)+std::fabs(2*C-w2-e2);
        float dv=std::fabs(n1-s1)+std::fabs(2*C-n2-s2);
        float gh=(w1+e1)*0.5f+(2*C-w2-e2)*0.25f;
        float gv=(n1+s1)*0.5f+(2*C-n2-s2)*0.25f;
        float g=((dv+0.008f)*gh+(dh+0.008f)*gv)/(dh+dv+0.016f);
        g=std::clamp(g,std::min({n1,s1,w1,e1})-0.006f,std::max({n1,s1,w1,e1})+0.006f);
        float other=(6*C+2*(nw+ne+sw+se)-1.5f*(n2+s2+w2+e2))/8.0f;
        rgb[1]=g; if(c==0){rgb[0]=C;rgb[2]=other;}else{rgb[2]=C;rgb[0]=other;}
    }
}

// slope-limited 60% luma histogram match to the preview (mirrors RawRender)
// Smooth, bounded local exposure adjustment in linear light. Use a sparse
// metering grid to avoid allocating a second full-resolution luminance plane.
struct LocalTone {
    int cols,rows;
    std::vector<float> gain;
    LocalTone(const std::vector<float>& mosaic,int w,int h,float exposure,bool night)
        :cols((w+127)/128),rows((h+127)/128),gain(cols*rows,1.f){
        for(int j=0;j<rows;j++)for(int i=0;i<cols;i++){
            double sum=0; int count=0;
            for(int y=j*128;y+1<std::min(h,j*128+128);y+=8)
                for(int x=i*128;x+1<std::min(w,i*128+128);x+=8){
                    size_t k=(size_t)y*w+x;
                    sum+=std::clamp((mosaic[k]+mosaic[k+1]+mosaic[k+w]+mosaic[k+w+1])*exposure*0.25f,0.f,1.f);
                    count++;
                }
            float avg=sum/std::max(1,count);
            float lift=std::clamp((0.16f-avg)*1.1f,-0.085f,night?0.07f:0.14f);
            gain[j*cols+i]=1+lift*std::min(1.f,avg/0.04f);
        }
    }
    float at(int x,int y)const{
        float u=std::max(0.f,x/128.f-0.5f),v=std::max(0.f,y/128.f-0.5f);
        int i=(int)u,j=(int)v;
        auto row=[&](int r){int a=r*cols+i;return gain[a]+(u-i)*(gain[r*cols+std::min(cols-1,i+1)]-gain[a]);};
        float t=row(j);return t+(v-j)*(row(std::min(rows-1,j+1))-t);
    }
};
static void render_full(Planes& pl,const Dng& m,const uint8_t* prev,int pw,int ph,
                        std::vector<uint8_t>& out,int& ow,int& oh,bool night=false){
    int W=pl.qw*2, H=pl.qh*2, qw=pl.qw; ow=W; oh=H;
    float wb[4]; for(int p=0;p<4;p++) wb[p]=1.0f/std::max(1e-3f,m.neutral[m.cfa[p]]);
    std::vector<float> mos((size_t)W*H);
    parallel_rows(H,32,[&](int y0,int y1){ for(int y=y0;y<y1;y++){ double rv=(y+0.5)/H; int qy=y>>1;
        for(int x=0;x<W;x++){ int p=Dng::pos(x,y); float v=pl.p[p][(size_t)qy*qw+(x>>1)];
            float shade=m.hasGainMaps?m.gainMaps[p].at(rv,(x+0.5)/W):1.0f; float ceil=shade;
            // negatives kept until after the colour matrix (no clipped-noise bias)
            // mild negatives only: big ones overshoot in the demosaic (black dots on edges)
            float mm=std::max(-0.01f,v)*shade*wb[p]; mos[(size_t)y*W+x]=std::min(mm,ceil); } } });
    for(int c=0;c<4;c++) pl.p[c].clear();
    float cam2srgb[9],c2x[9]; camera_to_xyz(m,c2x); mat_mul(XYZ50_TO_SRGB,c2x,cam2srgb);
    const int* cfa=m.cfa;
    // exposure
    int step=std::max(2,(int)std::sqrt((double)W*H/200000.0))&~1; std::vector<float> ys;
    for(int y=0;y+1<H;y+=step)for(int x=0;x+1<W;x+=step){ float c[3]={0,0,0}; int cnt[3]={0,0,0};
        for(int j=0;j<2;j++)for(int i=0;i<2;i++){int ch=cfa[Dng::pos(x+i,y+j)];c[ch]+=mos[(size_t)(y+j)*W+x+i];cnt[ch]++;}
        for(int k=0;k<3;k++)c[k]/=std::max(1,cnt[k]);
        float sr=cam2srgb[0]*c[0]+cam2srgb[1]*c[1]+cam2srgb[2]*c[2],sg=cam2srgb[3]*c[0]+cam2srgb[4]*c[1]+cam2srgb[5]*c[2],sb=cam2srgb[6]*c[0]+cam2srgb[7]*c[1]+cam2srgb[8]*c[2];
        ys.push_back(std::max(0.0f,0.2126f*sr+0.7152f*sg+0.0722f*sb)); }
    float ex=exposure_gain(ys,prev,pw,ph,night); float bp=black_point(ys,ex,night);
    const float lookC = night ? 1.06f : 1.10f;
    LocalTone local(mos,W,H,ex,night);
    out.assign((size_t)W*H*4,0);
    parallel_rows(H,32,[&](int y0,int y1){ float rgb[3];
        for(int y=y0;y<y1;y++)for(int x=0;x<W;x++){ demosaic_px(mos.data(),W,H,x,y,cfa,rgb);
            float localGain=local.at(x,y);
            for(float& channel:rgb) channel*=localGain;
            float r=rgb[0],g=rgb[1],b=rgb[2];
            float sr=std::max(0.0f,(cam2srgb[0]*r+cam2srgb[1]*g+cam2srgb[2]*b)*ex);
            float sg=std::max(0.0f,(cam2srgb[3]*r+cam2srgb[4]*g+cam2srgb[5]*b)*ex);
            float sb=std::max(0.0f,(cam2srgb[6]*r+cam2srgb[7]*g+cam2srgb[8]*b)*ex);
            sr=apply_bp(sr,bp); sg=apply_bp(sg,bp); sb=apply_bp(sb,bp);
            look(sr,sg,sb,lookC);
            float mx=std::max(sr,std::max(sg,sb)); if(mx>(night?0.28f:KNEE)){float k=(night?nightShoulder(mx):rolloff(mx))/mx;sr*=k;sg*=k;sb*=k;}
            uint8_t* d=out.data()+((size_t)y*W+x)*4; d[0]=enc(sr);d[1]=enc(sg);d[2]=enc(sb);d[3]=255; } });

}

} // namespace


// ============================================================ viewfinder match
//
// The viewfinder frame is the phone's own tuned rendering (its colour
// profile, white balance preference, contrast). We keep our detail and
// noise and borrow its colour and tone: find where the viewfinder sits in
// our frame (rotation + centre crop + small offset, by gradient
// correlation on thumbnails), fit a luminance tone curve and a 3x3 colour
// matrix from ours to it in linear light, then apply that to the full
// image. Weak matches blend back toward our own render.

namespace {

struct LinImg { int w=0,h=0; std::vector<float> p; // rgb
    void at(float x,float y,float* o) const {
        x=std::max(0.0f,std::min((float)w-1.001f,x)); y=std::max(0.0f,std::min((float)h-1.001f,y));
        int x0=(int)x,y0=(int)y; float fx=x-x0,fy=y-y0;
        const float* a=&p[((size_t)y0*w+x0)*3]; const float* b=a+3; const float* c=a+(size_t)w*3; const float* d=c+3;
        for(int k=0;k<3;k++) o[k]=(a[k]*(1-fx)+b[k]*fx)*(1-fy)+(c[k]*(1-fx)+d[k]*fx)*fy; }
};

static LinImg shrink_lin(const uint8_t* rgba,int w,int h,int maxSide){
    int f=std::max(1,(std::max(w,h)+maxSide-1)/maxSide);
    LinImg o; o.w=w/f; o.h=h/f; o.p.assign((size_t)o.w*o.h*3,0.0f);
    parallel_rows(o.h,8,[&](int y0,int y1){ for(int y=y0;y<y1;y++)for(int x=0;x<o.w;x++){ float s[3]={0,0,0};
        for(int j=0;j<f;j++){ const uint8_t* r=rgba+(((size_t)(y*f+j))*w+x*f)*4; for(int i=0;i<f;i++){ s[0]+=TO_LIN[r[4*i]]; s[1]+=TO_LIN[r[4*i+1]]; s[2]+=TO_LIN[r[4*i+2]]; } }
        float n=1.0f/(f*f); float* d=&o.p[((size_t)y*o.w+x)*3]; d[0]=s[0]*n; d[1]=s[1]*n; d[2]=s[2]*n; } });
    return o;
}

struct Geo { int rot=0; float s=1, ox=0, oy=0, score=-1; };

// viewfinder pixel (u,v) in [0,1)^2 -> our small-image coords
static inline void vf_map(const Geo& g,int W,int H,float pa,float u,float v,float* x,float* y){
    float RW = (g.rot&1)? (float)H:(float)W, RH=(g.rot&1)?(float)W:(float)H;
    float cw,ch; if(RW/RH>pa){ ch=RH; cw=RH*pa; } else { cw=RW; ch=RW/pa; }
    cw*=g.s; ch*=g.s;
    float X = RW*0.5f+g.ox*RW - cw*0.5f + u*cw, Y = RH*0.5f+g.oy*RH - ch*0.5f + v*ch;
    switch(g.rot){
        case 0: *x=X; *y=Y; break;
        case 1: *x=Y; *y=H-1-X; break;          // ours rotated 90 cw
        case 2: *x=W-1-X; *y=H-1-Y; break;
        default: *x=W-1-Y; *y=X; break;
    }
}

static float luma_l(const float* c){ return 0.2126f*c[0]+0.7152f*c[1]+0.0722f*c[2]; }

static void grad_thumb(const std::vector<float>& l,int w,int h,std::vector<float>& g){
    g.assign((size_t)w*h,0.0f);
    for(int y=1;y<h-1;y++)for(int x=1;x<w-1;x++){ size_t i=(size_t)y*w+x;
        float gx=l[i+1]-l[i-1], gy=l[i+w]-l[i-w]; g[i]=std::sqrt(gx*gx+gy*gy); }
}
static float ncc(const std::vector<float>& a,const std::vector<float>& b){
    double ma=0,mb=0; size_t n=a.size(); for(size_t i=0;i<n;i++){ma+=a[i];mb+=b[i];} ma/=n; mb/=n;
    double sab=0,saa=0,sbb=0; for(size_t i=0;i<n;i++){ double da=a[i]-ma, db=b[i]-mb; sab+=da*db; saa+=da*da; sbb+=db*db; }
    return (saa>0&&sbb>0)? (float)(sab/std::sqrt(saa*sbb)) : -1.0f;
}

static Geo find_geo(const LinImg& ours,const LinImg& pv){
    const int tw=96; int th=std::max(16,(int)std::lround(tw*(float)pv.h/pv.w)); float pa=(float)pv.w/pv.h;
    std::vector<float> pl((size_t)tw*th), gp, gl, tl((size_t)tw*th);
    for(int y=0;y<th;y++)for(int x=0;x<tw;x++){ float c[3]; pv.at((x+0.5f)/tw*pv.w-0.5f,(y+0.5f)/th*pv.h-0.5f,c); pl[(size_t)y*tw+x]=std::sqrt(luma_l(c)); }
    grad_thumb(pl,tw,th,gp);
    auto score=[&](const Geo& g){ for(int y=0;y<th;y++)for(int x=0;x<tw;x++){ float sx,sy,c[3];
            vf_map(g,ours.w,ours.h,pa,(x+0.5f)/tw,(y+0.5f)/th,&sx,&sy); ours.at(sx,sy,c); tl[(size_t)y*tw+x]=std::sqrt(luma_l(c)); }
        grad_thumb(tl,tw,th,gl); return ncc(gl,gp); };
    Geo best;
    for(int r=0;r<4;r++) for(float s=1.0f;s>0.22f;s*=0.96f){ Geo g; g.rot=r; g.s=s; g.score=score(g); if(g.score>best.score) best=g; }
    // refine scale + offset around the best
    for(int it=0;it<2;it++){ float step=it==0?0.02f:0.007f; Geo b0=best;
        for(int j=-3;j<=3;j++)for(int i=-3;i<=3;i++)for(int k=-1;k<=1;k++){ Geo g=b0; g.ox+=i*step; g.oy+=j*step; g.s*=1.0f+k*step;
            if(g.s>1.0f) continue; g.score=score(g); if(g.score>best.score) best=g; } }
    return best;
}

struct Match { bool ok=false; float alpha=0, score=0; float M[9]={1,0,0,0,1,0,0,0,1}; float tone[64]; };

// tone ratio as a function of log2 luminance, 64 bins over [-12, 1]
static inline float tone_at(const float* t,float y){
    float lg=std::log2(std::max(y,1e-5f)); float f=(lg+12.0f)/13.0f*63.0f; f=std::max(0.0f,std::min(63.0f,f));
    int i=(int)f; int j=std::min(63,i+1); float a=f-i; return t[i]*(1-a)+t[j]*a; }

static bool solve3(double A[3][3],double b[3],double x[3]){
    double d=A[0][0]*(A[1][1]*A[2][2]-A[1][2]*A[2][1])-A[0][1]*(A[1][0]*A[2][2]-A[1][2]*A[2][0])+A[0][2]*(A[1][0]*A[2][1]-A[1][1]*A[2][0]);
    if(std::fabs(d)<1e-12) return false;
    for(int c=0;c<3;c++){ double B[3][3]; for(int r=0;r<3;r++)for(int k=0;k<3;k++) B[r][k]=(k==c)?b[r]:A[r][k];
        x[c]=(B[0][0]*(B[1][1]*B[2][2]-B[1][2]*B[2][1])-B[0][1]*(B[1][0]*B[2][2]-B[1][2]*B[2][0])+B[0][2]*(B[1][0]*B[2][1]-B[1][1]*B[2][0]))/d; }
    return true;
}

static Match fit_match(const LinImg& ours,const LinImg& pv,const Geo& g){
    Match m; for(int i=0;i<64;i++) m.tone[i]=1.0f; m.score=g.score;
    if(g.score<0.45f) return m;
    const int fw=200; int fh=std::max(16,(int)std::lround(fw*(float)pv.h/pv.w)); float pa=(float)pv.w/pv.h;
    std::vector<float> O,P,Wt; O.reserve((size_t)fw*fh*3); P.reserve((size_t)fw*fh*3);
    std::vector<float> pl((size_t)fw*fh); std::vector<float> pc((size_t)fw*fh*3), oc((size_t)fw*fh*3);
    for(int y=0;y<fh;y++)for(int x=0;x<fw;x++){ size_t i=(size_t)y*fw+x; float u=(x+0.5f)/fw, v=(y+0.5f)/fh, sx,sy;
        pv.at(u*pv.w-0.5f,v*pv.h-0.5f,&pc[i*3]); vf_map(g,ours.w,ours.h,pa,u,v,&sx,&sy); ours.at(sx,sy,&oc[i*3]); pl[i]=std::sqrt(luma_l(&pc[i*3])); }
    for(int y=1;y<fh-1;y++)for(int x=1;x<fw-1;x++){ size_t i=(size_t)y*fw+x;
        float gx=pl[i+1]-pl[i-1], gy=pl[i+fw]-pl[i-fw]; if(std::sqrt(gx*gx+gy*gy)>0.06f) continue;   // edges: misalignment
        const float* p=&pc[i*3]; const float* o=&oc[i*3];
        float mxp=std::max(p[0],std::max(p[1],p[2])), mxo=std::max(o[0],std::max(o[1],o[2]));
        if(mxp>0.92f||mxo>0.92f) continue;                                             // clipped
        if(luma_l(p)<0.002f||luma_l(o)<0.002f) continue;                                // black: no colour info
        for(int k=0;k<3;k++){ O.push_back(o[k]); P.push_back(p[k]); } }
    size_t n=O.size()/3; if(n<400) return m;
    // 1) tone: median luminance ratio per log-luma bin
    std::vector<std::vector<float>> bins(64);
    for(size_t i=0;i<n;i++){ float yo=luma_l(&O[i*3]), yp=luma_l(&P[i*3]);
        float f=(std::log2(yo)+12.0f)/13.0f*63.0f; int b=std::max(0,std::min(63,(int)std::lround(f))); bins[b].push_back(yp/yo); }
    float t[64]; bool have[64]; int nh=0;
    for(int b=0;b<64;b++){ have[b]=bins[b].size()>=12; if(have[b]){ t[b]=quantile(bins[b],0.5f); nh++; } }
    if(nh<3) return m;
    for(int b=0;b<64;b++) if(!have[b]){ int l=b,r=b; while(l>=0&&!have[l])l--; while(r<64&&!have[r])r++;
        t[b]= l<0? t[r] : r>=64? t[l] : t[l]+(t[r]-t[l])*(b-l)/(float)(r-l); }
    // smooth, limit, and keep the tone curve y*t(y) monotonic
    float ts[64]; for(int b=0;b<64;b++){ float s2=0,w2=0; for(int k=-3;k<=3;k++){ int j=std::max(0,std::min(63,b+k)); float w=4-std::abs(k); s2+=t[j]*w; w2+=w; } ts[b]=std::max(0.5f,std::min(2.0f,s2/w2)); }
    for(int b=1;b<64;b++){ float yb=std::exp2(b/63.0f*13.0f-12.0f), ya=std::exp2((b-1)/63.0f*13.0f-12.0f);
        if(yb*ts[b]<ya*ts[b-1]) ts[b]=ya*ts[b-1]/yb; }
    std::memcpy(m.tone,ts,sizeof(ts));
    // 2) colour matrix on tone-matched pairs, relative-error weights, IRLS (Huber)
    std::vector<float> wv(n,1.0f); float M[9]={1,0,0,0,1,0,0,0,1};
    for(int it=0;it<4;it++){
        double A[3][3]={{0}}, B[3][3]={{0}};
        for(size_t i=0;i<n;i++){ const float* o=&O[i*3]; const float* p=&P[i*3]; float k=tone_at(ts,luma_l(o));
            float a[3]={o[0]*k,o[1]*k,o[2]*k}; float yp=luma_l(p); float w=wv[i]/((yp+0.01f)*(yp+0.01f));
            for(int r=0;r<3;r++)for(int c=0;c<3;c++) A[r][c]+=w*a[r]*a[c];
            for(int ch=0;ch<3;ch++)for(int r=0;r<3;r++) B[ch][r]+=w*a[r]*p[ch]; }
        for(int ch=0;ch<3;ch++){ double x[3]; double bb[3]={B[ch][0],B[ch][1],B[ch][2]}; if(!solve3(A,bb,x)) return m; for(int c=0;c<3;c++) M[ch*3+c]=(float)x[c]; }
        // Huber re-weight on relative residual
        std::vector<float> res(n);
        for(size_t i=0;i<n;i++){ const float* o=&O[i*3]; const float* p=&P[i*3]; float k=tone_at(ts,luma_l(o)); float a[3]={o[0]*k,o[1]*k,o[2]*k};
            float e=0; for(int ch=0;ch<3;ch++){ float q=M[ch*3]*a[0]+M[ch*3+1]*a[1]+M[ch*3+2]*a[2]-p[ch]; e+=q*q; } res[i]=std::sqrt(e)/(luma_l(p)+0.01f); }
        std::vector<float> rr=res; float sc=1.4826f*quantile(rr,0.5f)+1e-4f;
        for(size_t i=0;i<n;i++){ float z=res[i]/(1.5f*sc); wv[i]= z<=1?1.0f:1.0f/z; }
    }
    // guard rails: bounded off-diagonals, sane neutral response
    for(int r=0;r<3;r++)for(int c=0;c<3;c++){ float& v=M[r*3+c]; float id=r==c?1.0f:0.0f; v=id+std::max(-0.6f,std::min(0.6f,v-id)); }
    for(int r=0;r<3;r++){ float s3=M[r*3]+M[r*3+1]+M[r*3+2]; if(!std::isfinite(s3)||s3<0.3f) return m; if(s3<0.7f||s3>1.45f){ float k=std::max(0.7f,std::min(1.45f,s3))/s3; for(int c=0;c<3;c++) M[r*3+c]*=k; } }
    std::memcpy(m.M,M,sizeof(M));
    m.alpha = 0.55f*std::max(0.0f,std::min(1.0f,(g.score-0.45f)/0.2f));
    m.ok = m.alpha>0.01f;
    return m;
}

static void apply_match(std::vector<uint8_t>& rgba,int w,int h,const Match& m){
    float a=m.alpha; float M[9]; for(int i=0;i<9;i++){ float id=(i%4==0)?1.0f:0.0f; M[i]=id+a*(m.M[i]-id); }
    // luminance -> gain LUT over the 8-bit-derived range
    std::vector<float> lut(4096);   // shared by the worker threads
    for(int i=0;i<4096;i++){ float y=(i+0.5f)/4096.0f; lut[i]=1.0f+a*(tone_at(m.tone,y)-1.0f); }
    parallel_rows(h,32,[&](int y0,int y1){ for(int y=y0;y<y1;y++)for(int x=0;x<w;x++){ uint8_t* d=rgba.data()+((size_t)y*w+x)*4;
        float r=TO_LIN[d[0]],g=TO_LIN[d[1]],b=TO_LIN[d[2]]; float yl=0.2126f*r+0.7152f*g+0.0722f*b;
        float k=lut[std::min(4095,(int)(yl*4096.0f))]; r*=k; g*=k; b*=k;
        float r2=M[0]*r+M[1]*g+M[2]*b, g2=M[3]*r+M[4]*g+M[5]*b, b2=M[6]*r+M[7]*g+M[8]*b;
        r2=std::max(0.0f,r2); g2=std::max(0.0f,g2); b2=std::max(0.0f,b2);
        float mx=std::max(r2,std::max(g2,b2)); if(mx>1.0f){ float kk=1.0f/mx; r2*=kk; g2*=kk; b2*=kk; }
        d[0]=enc(r2); d[1]=enc(g2); d[2]=enc(b2); } });
}

} // namespace

// ================================================================ C ABI

// Fuse output copy, edge-limited luma and shadow chroma cleanup.
// Separate source and destination allow independent parallel strips.
// Compare distributions on the same centre crop. Preview supplies statistics
// only. Preserve the capture's texture, highlights and saturated colours.
struct PreviewTone {
    int offset[256]={};
    int tint[3]={};
    bool active=false;
    struct Stats {
        int hist[256]={}, count=0, light=0, sum[3]={};
        int percentile(int p)const{
            int n=0;
            for(int i=0;i<256;i++)if((n+=hist[i])*100>=p*count)return i;
            return 255;
        }
        void sample(const uint8_t* data,int w,int h,float aspect){
            int cw=std::min(w,int(h*aspect)),ch=std::min(h,int(w/aspect));
            int step=std::max(1,std::max(cw,ch)/320);
            for(int y=(h-ch)/2;y<(h+ch)/2;y+=step)
            for(int x=(w-cw)/2;x<(w+cw)/2;x+=step){
                auto p=data+4*(y*w+x);
                int l=(77*p[0]+150*p[1]+29*p[2])>>8;
                hist[l]++;count++;
                if(l>145 && l<224 && std::max({p[0],p[1],p[2]})-std::min({p[0],p[1],p[2]})<60){
                    for(int c=0;c<3;c++)sum[c]+=p[c]-l;
                    light++;
                }
            }
        }
    };
    void fit(const uint8_t* image,int w,int h,const uint8_t* prev,int pw,int ph){
        if(!prev||pw<64||ph<64)return;
        Stats a,b;
        float ratio=float(std::max(pw,ph))/std::min(pw,ph);
        a.sample(image,w,h,w>=h?ratio:1/ratio);
        b.sample(prev,pw,ph,float(pw)/ph);
        if(b.percentile(95)<65 || b.percentile(10)>215)return;
        int dark=a.percentile(25), bright=a.percentile(80);
        if(bright-dark<65 || b.percentile(80)-b.percentile(25)<60)return;
        int low=std::clamp(dark,30,90),high=std::clamp(bright,145,205);
        float d=std::clamp((b.percentile(25)-dark)*0.70f,-0.48f*low,0.f);
        float u=std::clamp((b.percentile(80)-bright)*0.55f,-14.f,0.f);
        for(int i=0;i<256;i++){
            float v=i<low?d*i/low:i<high?d+(u-d)*(i-low)/(high-low):u*std::max(0,235-i)/(235-high);
            offset[i]=int(std::round(v));
        }
        if(a.light>a.count/12 && b.light>b.count/12){
            for(int c=0;c<3;c++)tint[c]=std::clamp(int(std::round(0.55f*(float(b.sum[c])/b.light-float(a.sum[c])/a.light))),-8,8);
        }
        active=true;
    }
};

static void finish_rgba(const uint8_t* src,uint8_t* dst,int w,int h,int flags,const PreviewTone* match=nullptr){
    const bool night=flags&1, pure=flags&2, smooth=flags&4;
    if(pure || w<3 || h<3){std::memcpy(dst,src,(size_t)w*h*4);return;}
    const int stride=w*4;
    auto y8=[](const uint8_t* p){return (77*p[0]+150*p[1]+29*p[2])>>8;};
    parallel_rows(h,32,[&](int from,int to){
        for(int y=from;y<to;y++){
            auto row=src+stride*y;
            auto out=dst+stride*y;
            if(!y || y==h-1){std::memcpy(out,row,stride);continue;}
            std::memcpy(out,row,4);
            std::memcpy(out+stride-4,row+stride-4,4);
            for(int x=1;x<w-1;x++){
                auto p=row+x*4;
                int l=y8(p), sum=0, rgb[3]={}, n=0, lo=l, hi=l, all=0;
                int limit=(night?20:12)+(l<65?6:0);
                for(int delta:{-stride,-4,4,stride}){
                    auto q=p+delta;
                    int v=y8(q);
                    lo=std::min(lo,v); hi=std::max(hi,v); all+=v;
                    if(std::abs(v-l)>limit)continue;
                    sum+=v; n++;
                    for(int c=0;c<3;c++)rgb[c]+=q[c];
                }
                int detail=l*n-sum;
                int lift=0;
                if(n>=3 && (night||smooth||l<65))lift=-detail/(smooth?8:12);
                else if(!night && !smooth && n==4 && std::abs(detail)>20)lift=detail/28;
                // Increase slope only inside an existing transition. Flats,
                // isolated dots and local extrema receive no extra contrast.
                if(night && !smooth && l>54 && l<223 && hi-lo>24 && lo<l && l<hi){
                    int residual=4*l-all;
                    int delta=std::max(0,std::abs(residual)-12)/18;
                    int cap=std::min({5,(l-54)/4,(223-l)/4});
                    lift=std::clamp(residual<0?-delta:delta,std::max(-cap,lo-l),std::min(cap,hi-l));
                }
                // Preserve coherent detail across a wider transition, without
                // adding overshoot at its endpoints or lifting shadow noise.
                if(night && !smooth && l>65 && l<220 && x>=3 && x<w-3 && y>=3 && y<h-3){
                    int wide=4*l-y8(p-12)-y8(p+12)-y8(p-3*stride)-y8(p+3*stride);
                    if(hi-lo>=10 && lo<l && l<hi && std::abs(wide)>32){
                        int cap=std::min({8,(l-65)/3,(220-l)/3});
                        int d=(wide>0?wide-32:wide+32)/14;
                        if(std::abs(d)>std::abs(lift) && d*(4*l-all)>=0)
                            lift=std::clamp(d,std::max(-cap,lo-l),std::min(cap,hi-l));
                    }
                }
                int neutral=0;
                if(match){
                    int spread=std::max({p[0],p[1],p[2]})-std::min({p[0],p[1],p[2]});
                    neutral=std::clamp(100-spread,0,50)*std::clamp(std::min(l-80,235-l),0,36);
                    if(l>95 && l<208 && hi-lo>18 && lo<l && hi>l && !smooth){
                        int diff=4*l-all;
                        if(std::abs(diff/11)>std::abs(lift))lift=std::clamp(diff/11,std::max(-7,lo-l),std::min(7,hi-l));
                    }
                }
                // Common chroma gain around luma, tapered near gamut limits.
                int gain=0;
                if(night && !smooth && l>54 && l<217){
                    int mx=std::max({p[0],p[1],p[2]}), mn=std::min({p[0],p[1],p[2]});
                    gain=std::max(0,std::min({32,mx-mn-18,l-54,217-l,255-mx,mn}));
                }
                for(int c=0;c<3;c++){
                    int chroma=(rgb[c]-sum-n*(p[c]-l))/(night||smooth?6:10);
                    int value=p[c]+lift+chroma+(p[c]-l)*gain/128;
                    // Attenuate isolated colour speckles only near the noise floor.
                    if(night && l<72 && n>=2){
                        int fade=(72-l)*std::max(0,48-std::abs(value-l));
                        value+=(l+lift-value)*fade/4096;
                    }
                    if(match){
                        value+=match->offset[l]*p[c]/std::max(l,1);
                        value+=match->tint[c]*neutral/1800;
                    }
                    out[x*4+c]=(uint8_t)std::clamp(value,0,255);
                }
                out[x*4+3]=255;
            }
        }
    });
}

extern "C" {

// Writes ARGB (R,G,B,A per pixel) into out (caller-sized maxOut bytes).
// flags: bit 0 = night. info (may be null): frames merged, frames dropped as
// blurred, align+merge ms, render ms, viewfinder match score %, match strength %.
// Returns 1 on success and sets *ow,*oh; 0 on any failure (caller falls back).
__attribute__((visibility("default")))
int petal_process(const char* const* paths, int n,
                  const uint8_t* preview, int pw, int ph, int flags,
                  uint8_t* out, int maxOut, int* ow, int* oh, int* info) {
    if (n <= 0 || !paths || !out || !ow || !oh) return 0;
    bool night = (flags & 1) != 0;
    auto now = [](){ return std::chrono::steady_clock::now(); };
    auto ms = [](std::chrono::steady_clock::time_point a, std::chrono::steady_clock::time_point b){
        return (int) std::chrono::duration_cast<std::chrono::milliseconds>(b-a).count(); };
    auto t0 = now();
    init_luts();
    std::vector<int> indices; std::vector<Dng> fr;
    for (int i=0;i<n;i++){ Dng d; if(load_dng(paths[i],d)){indices.push_back(i); fr.push_back(std::move(d));} }
    if (fr.empty()) return 0;
    // big sensors: three frames do most of the cleaning
    if ((long)fr[0].width*fr[0].height > 20000000L && fr.size()>3) fr.resize(3);
    std::vector<double> sc;
    int base = fr.size()>1 ? sharpest(fr, &sc) : 0;
    if(info) info[6]=indices[base];
    int dropped = 0;
    // drop frames clearly blurrier than the typical frame (the hand moved
    // during them): under 70% of the median sharpness. Keep at least 3.
    if (fr.size() > 3 && !sc.empty()) {
        if (getenv("PETAL_DEBUG")) for(size_t i=0;i<sc.size();i++) fprintf(stderr,"sharp %zu %.4g\n",i,sc[i]);
        // judged against the median frame, not the best: one lucky frame
        // shouldn't get the rest thrown out
        std::vector<double> sorted=sc; std::sort(sorted.begin(),sorted.end());
        double thr = 0.7*sorted[sorted.size()/2]; std::vector<Dng> keep; int nb = 0;
        std::vector<int> order(fr.size()); for(size_t i=0;i<order.size();i++) order[i]=(int)i;
        std::sort(order.begin(), order.end(), [&](int a,int b){ return sc[a]>sc[b]; });
        std::vector<bool> ok(fr.size(), false);
        for (size_t r=0;r<order.size();r++){ int i=order[r];
            if ((int)r < 3 || sc[i] >= thr) ok[i]=true; else dropped++; }
        for (size_t i=0;i<fr.size();i++) if(ok[i]){ if((int)i==base) nb=(int)keep.size(); keep.push_back(std::move(fr[i])); }
        fr.swap(keep); base = nb;
    }
    Planes pl = merge(fr, base, night);
    refine_black(pl, fr[base]);
    auto t1 = now();
    std::vector<uint8_t> rgba; int rw,rh;
    bool big = (long)pl.qw*pl.qh*4 > 20000000L;
    int merged = pl.frames;
    const uint8_t* reference=night?nullptr:preview;
    if (big) render_superpixel(pl, fr[base], reference, pw, ph, rgba, rw, rh, night);
    else      render_full(pl, fr[base], reference, pw, ph, rgba, rw, rh, night);
    // borrow the phone's own colour and tone from the viewfinder (Photo;
    // the night viewfinder is too dark and noisy to be a colour reference)
    Match vm;
    if (preview && pw >= 64 && ph >= 64 && !night) {
        LinImg small = shrink_lin(rgba.data(), rw, rh, 384);
        LinImg pvl = shrink_lin(preview, pw, ph, 480);
        Geo g = find_geo(small, pvl);
        vm = fit_match(small, pvl, g);
        if (getenv("PETAL_DEBUG")) fprintf(stderr,"vf match rot=%d s=%.3f off=%.3f,%.3f score=%.3f alpha=%.2f M=[%.2f %.2f %.2f|%.2f %.2f %.2f|%.2f %.2f %.2f]\n",
            g.rot,g.s,g.ox,g.oy,g.score,vm.alpha,vm.M[0],vm.M[1],vm.M[2],vm.M[3],vm.M[4],vm.M[5],vm.M[6],vm.M[7],vm.M[8]);
        if (vm.ok) apply_match(rgba, rw, rh, vm);
    }
    if ((long)rw*rh*4 > maxOut) return 0;
    PreviewTone tone;
    if(night && preview)tone.fit(rgba.data(),rw,rh,preview,pw,ph);
    finish_rgba(rgba.data(),out,rw,rh,flags,tone.active?&tone:nullptr);
    *ow=rw; *oh=rh;
    if (info) { info[0]=merged; info[1]=dropped; info[2]=ms(t0,t1); info[3]=ms(t1,now());
                info[4]=tone.active?-1:(int)std::lround(vm.score*100); info[5]=(int)std::lround(vm.alpha*100); }
    return 1;
}

// identity marker the loader checks after decrypt, so a corrupt/forged blob
// is caught before any pointer is called
__attribute__((visibility("default")))
int petal_abi() { return 0x50484434; } // 'PHD4' (info has 7 ints)

}
