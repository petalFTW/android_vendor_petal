/*
 * Copyright (C) 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 *
 * The unencrypted stub. It is the only native code loaded normally; it holds
 * the decryptor and the loader, never the pipeline algorithm. At first use
 * it:
 *   1. derives the AES key from an embedded salt mixed with the app's own
 *      signing-certificate hash (passed from Java) — a differently-signed or
 *      repackaged app derives the wrong key and cannot decrypt the blob;
 *   2. AES-256-CTR decrypts the pipeline blob (shipped as an asset) in memory;
 *   3. loads it from an anonymous in-memory fd (no plaintext .so on disk),
 *      falling back to a private 0600 temp file that is unlinked immediately;
 *   4. verifies the ABI marker, resolves petal_process, and caches it.
 * Any failure leaves the function pointer null, and Java falls back to the
 * phone's own JPEG capture (which is not PetalCam's IP).
 */

#include <jni.h>
#include <algorithm>
#include <android/log.h>
#include <dlfcn.h>
#include <unistd.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <cstdint>
#include <cstring>
#include <cstdio>
#include <vector>
#include <mutex>
#include <string>

#include "aes.h"
#include "sha256.h"

#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "PetalHdrLoader", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "PetalHdrLoader", __VA_ARGS__)

#ifdef PETAL_DIRECT
extern "C" int petal_process(const char* const*,int,const uint8_t*,int,int,int,uint8_t*,int,int*,int*,int*);
#else
namespace {

// Build-time salt. Split into pieces and recombined so it isn't one obvious
// string in the binary. The encrypt tool uses the same 32 bytes.
const uint8_t SALT_A[16] = {
    0x9e,0x3f,0xa1,0x27,0x58,0xc4,0x0b,0xd6,0x11,0x7a,0xe2,0x4c,0x83,0x95,0x60,0xff};
const uint8_t SALT_B[16] = {
    0x2d,0x74,0xbb,0x08,0x5e,0xc1,0x37,0x9a,0x46,0xd3,0x1f,0x8b,0x72,0xa0,0x5d,0xe9};

typedef int (*process_fn)(const char* const*, int, const uint8_t*, int, int, int,
                          uint8_t*, int, int*, int*, int*);
typedef int (*abi_fn)();

std::once_flag g_once;
process_fn g_process = nullptr;
void* g_handle = nullptr;

void derive_key(const uint8_t* certHash, int certLen, uint8_t key[32]) {
    petalsha::Ctx c; petalsha::init(c);
    petalsha::update(c, SALT_A, 16);
    petalsha::update(c, certHash, certLen > 0 ? certLen : 0);
    petalsha::update(c, SALT_B, 16);
    petalsha::final(c, key);
}

// anonymous in-memory fd (memfd_create); -1 if unavailable
int mem_fd() {
#ifdef __NR_memfd_create
    int fd = (int) syscall(__NR_memfd_create, "p", 1u /*MFD_CLOEXEC*/);
    return fd;
#else
    return -1;
#endif
}

void* load_decrypted(const uint8_t* blob, size_t n, const char* cacheDir) {
    // blob = [16-byte IV][ciphertext]
    if (n <= 16) return nullptr;
    std::vector<uint8_t> so(blob + 16, blob + n);
    // key already applied by caller via decrypt_into(); here `so` is plaintext
    // try memfd first
    int fd = mem_fd();
    bool viaMem = fd >= 0;
    char path[64];
    if (viaMem) {
        if (write(fd, so.data(), so.size()) != (ssize_t) so.size()) { close(fd); return nullptr; }
        snprintf(path, sizeof(path), "/proc/self/fd/%d", fd);
    } else {
        // private temp file, 0600, unlinked right after dlopen opens it
        snprintf(path, sizeof(path), "%s/.phdr.%d", cacheDir ? cacheDir : "/data/local/tmp",
                 (int) getpid());
        fd = open(path, O_RDWR | O_CREAT | O_TRUNC, 0600);
        if (fd < 0) return nullptr;
        if (write(fd, so.data(), so.size()) != (ssize_t) so.size()) { close(fd); unlink(path); return nullptr; }
    }
    void* h = dlopen(path, RTLD_NOW | RTLD_LOCAL);
    if (!viaMem) unlink(path);   // the open handle keeps the inode alive
    close(fd);
    if (!h) { LOGW("dlopen failed: %s", dlerror() ? dlerror() : "?"); return nullptr; }
    abi_fn abi = (abi_fn) dlsym(h, "petal_abi");
    if (!abi || abi() != 0x50484434) { LOGW("abi mismatch"); dlclose(h); return nullptr; }
    return h;
}

} // namespace
#endif
extern "C" JNIEXPORT jboolean JNICALL
Java_org_petalos_cam_capture_raw_NativeHdr_linked(JNIEnv*, jclass) {
#ifdef PETAL_DIRECT
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT jintArray JNICALL
Java_org_petalos_cam_capture_raw_NativeHdr_process(
        JNIEnv* env, jclass,
        jobjectArray paths, jbyteArray blob, jbyteArray certHash,
        jbyteArray preview, jint pw, jint ph, jint flags, jintArray outDim) {

#ifdef PETAL_DIRECT
    auto g_process = &petal_process;
#else
    // one-time decrypt + load
    std::call_once(g_once, [&]() {
        jsize bn = env->GetArrayLength(blob);
        if (bn <= 16) return;
        std::vector<uint8_t> data(bn);
        env->GetByteArrayRegion(blob, 0, bn, (jbyte*) data.data());
        jsize cn = env->GetArrayLength(certHash);
        std::vector<uint8_t> cert(cn);
        if (cn > 0) env->GetByteArrayRegion(certHash, 0, cn, (jbyte*) cert.data());
        uint8_t key[32]; derive_key(cert.data(), cn, key);
        // decrypt ciphertext (after the 16-byte IV) in place
        petalaes::ctr_xor(key, data.data(), data.data() + 16, bn - 16);
        std::memset(key, 0, 32);
        g_handle = load_decrypted(data.data(), bn, nullptr);
        std::fill(data.begin(), data.end(), 0);
        if (g_handle) g_process = (process_fn) dlsym(g_handle, "petal_process");
        if (g_process) LOG("pipeline ready");
    });

    if (!g_process) return nullptr;
#endif

    try {
    int n = env->GetArrayLength(paths);
    if (n <= 0) return nullptr;
    std::vector<std::string> store(n);
    std::vector<const char*> cpaths(n);
    for (int i = 0; i < n; i++) {
        jstring s = (jstring) env->GetObjectArrayElement(paths, i);
        const char* c = env->GetStringUTFChars(s, nullptr);
        store[i] = c;
        env->ReleaseStringUTFChars(s, c);
        env->DeleteLocalRef(s);
        cpaths[i] = store[i].c_str();
    }
    std::vector<uint8_t> prev;
    const uint8_t* prevPtr = nullptr;
    if (preview && pw > 0 && ph > 0) {
        jsize pn = env->GetArrayLength(preview);
        prev.resize(pn);
        env->GetByteArrayRegion(preview, 0, pn, (jbyte*) prev.data());
        prevPtr = prev.data();
    }
    // output is at most ~12.6 MP (binned) or the sensor's normal size; cap
    // at 16 MP RGBA so we never try to allocate a 200 MB scratch buffer
    const int maxOut = 16 * 1024 * 1024 * 4;
    std::vector<uint8_t> out;
    try {
        out.resize((size_t) maxOut);
    } catch (...) {
        return nullptr;
    }
    int ow = 0, oh = 0;
    int info[7] = {};
    int ok = g_process(cpaths.data(), n, prevPtr, pw, ph, (int) flags, out.data(), maxOut,
                       &ow, &oh, info);
    if (!ok || ow <= 0 || oh <= 0) return nullptr;

    // w, h, frames merged, dropped as blurred, merge ms, render ms, vf score %, vf strength %
    jint dims[9] = { ow, oh, info[0], info[1], info[2], info[3], info[4], info[5], info[6] };
    env->SetIntArrayRegion(outDim, 0, std::min(9, (int) env->GetArrayLength(outDim)), dims);
    jintArray res = env->NewIntArray(ow * oh);
    if (!res) return nullptr;
    // pack RGBA bytes into ARGB ints for Bitmap.setPixels
    constexpr int chunk = 8192;
    jint px[chunk];
    for (int start=0; start<ow*oh; start+=chunk) {
        int count=std::min(chunk,ow*oh-start);
        for(int i=0;i<count;i++){
            const uint8_t* p=out.data()+4*(start+i);
            px[i]=(jint)(0xff000000u | (p[0]<<16) | (p[1]<<8) | p[2]);
        }
        env->SetIntArrayRegion(res,start,count,px);
        if(env->ExceptionCheck()) return nullptr;
    }
    return res;
    } catch (...) { return nullptr; }
}

// cheap probe Java calls to know whether native is even present
extern "C" JNIEXPORT jboolean JNICALL
Java_org_petalos_cam_capture_raw_NativeHdr_available(JNIEnv*, jclass) {
    return JNI_TRUE;
}
