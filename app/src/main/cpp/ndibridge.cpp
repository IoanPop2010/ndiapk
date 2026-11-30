// Thin JNI bridge over libndi.so (loaded dynamically).
// Gives full control over NDIlib_source_t (name + URL), so the app can connect
// directly to "IP:port" without relying on NDI's own mDNS discovery.

#include <jni.h>
#include <dlfcn.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>

#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "ndi/Processing.NDI.Lib.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "ndibridge", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "ndibridge", __VA_ARGS__)

namespace {

struct Api {
    decltype(&NDIlib_initialize) initialize = nullptr;
    decltype(&NDIlib_version) version = nullptr;
    decltype(&NDIlib_find_create_v2) find_create_v2 = nullptr;
    decltype(&NDIlib_find_destroy) find_destroy = nullptr;
    decltype(&NDIlib_find_wait_for_sources) find_wait = nullptr;
    decltype(&NDIlib_find_get_current_sources) find_get = nullptr;
    decltype(&NDIlib_recv_create_v3) recv_create_v3 = nullptr;
    decltype(&NDIlib_recv_destroy) recv_destroy = nullptr;
    decltype(&NDIlib_recv_capture_v2) recv_capture_v2 = nullptr;
    decltype(&NDIlib_recv_free_video_v2) free_video_v2 = nullptr;
    decltype(&NDIlib_recv_free_audio_v2) free_audio_v2 = nullptr;
    decltype(&NDIlib_recv_free_metadata) free_metadata = nullptr;
};

Api api;
bool g_ready = false;
std::string g_error;
std::mutex g_init_mutex;

template <typename T>
bool sym(void* h, const char* name, T& out) {
    out = reinterpret_cast<T>(dlsym(h, name));
    if (!out) { g_error = std::string("lipsește simbolul ") + name; return false; }
    return true;
}

struct Receiver {
    NDIlib_recv_instance_t recv = nullptr;
    std::mutex winMutex;
    ANativeWindow* window = nullptr;
    int bufW = 0, bufH = 0;
    std::string name, url, recvName;
};

inline uint8_t clamp8(int v) { return (uint8_t)(v < 0 ? 0 : (v > 255 ? 255 : v)); }

// Copies a frame into the window buffer as RGBA_8888.
void blit(Receiver* r, const NDIlib_video_frame_v2_t& f) {
    std::lock_guard<std::mutex> lk(r->winMutex);
    if (!r->window || !f.p_data || f.xres <= 0 || f.yres <= 0) return;
    if (r->bufW != f.xres || r->bufH != f.yres) {
        ANativeWindow_setBuffersGeometry(r->window, f.xres, f.yres, WINDOW_FORMAT_RGBA_8888);
        r->bufW = f.xres; r->bufH = f.yres;
    }
    ANativeWindow_Buffer buf;
    if (ANativeWindow_lock(r->window, &buf, nullptr) != 0) return;

    const int w = f.xres < buf.width ? f.xres : buf.width;
    const int h = f.yres < buf.height ? f.yres : buf.height;
    const int srcStride = f.line_stride_in_bytes;
    uint8_t* dst = static_cast<uint8_t*>(buf.bits);
    const int dstStride = buf.stride * 4;

    switch (f.FourCC) {
        case NDIlib_FourCC_video_type_RGBA:
        case NDIlib_FourCC_video_type_RGBX:
            for (int y = 0; y < h; y++)
                memcpy(dst + y * dstStride, f.p_data + y * srcStride, (size_t)w * 4);
            break;
        case NDIlib_FourCC_video_type_BGRA:
        case NDIlib_FourCC_video_type_BGRX:
            for (int y = 0; y < h; y++) {
                const uint8_t* s = f.p_data + y * srcStride;
                uint8_t* d = dst + y * dstStride;
                for (int x = 0; x < w; x++, s += 4, d += 4) {
                    d[0] = s[2]; d[1] = s[1]; d[2] = s[0]; d[3] = 255;
                }
            }
            break;
        case NDIlib_FourCC_video_type_UYVY:
        case NDIlib_FourCC_video_type_UYVA:
            for (int y = 0; y < h; y++) {
                const uint8_t* s = f.p_data + y * srcStride;
                uint8_t* d = dst + y * dstStride;
                for (int x = 0; x + 1 < w; x += 2, s += 4, d += 8) {
                    const int u = s[0] - 128, y0 = s[1] - 16, v = s[2] - 128, y1 = s[3] - 16;
                    const int c0 = 298 * y0, c1 = 298 * y1;
                    const int rr = 459 * v, gg = -55 * u - 136 * v, bb = 541 * u;   // BT.709
                    d[0] = clamp8((c0 + rr + 128) >> 8); d[1] = clamp8((c0 + gg + 128) >> 8);
                    d[2] = clamp8((c0 + bb + 128) >> 8); d[3] = 255;
                    d[4] = clamp8((c1 + rr + 128) >> 8); d[5] = clamp8((c1 + gg + 128) >> 8);
                    d[6] = clamp8((c1 + bb + 128) >> 8); d[7] = 255;
                }
            }
            break;
        default:
            break;
    }
    ANativeWindow_unlockAndPost(r->window);
}

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_ro_ioanpop_ndimonitor_NdiNative_load(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lk(g_init_mutex);
    if (g_ready) return nullptr;
    void* h = dlopen("libndi.so", RTLD_NOW | RTLD_LOCAL);
    if (!h) {
        const char* e = dlerror();
        g_error = std::string("dlopen libndi.so: ") + (e ? e : "?");
        LOGE("%s", g_error.c_str());
        return env->NewStringUTF(g_error.c_str());
    }
    bool ok = sym(h, "NDIlib_initialize", api.initialize)
           && sym(h, "NDIlib_version", api.version)
           && sym(h, "NDIlib_find_create_v2", api.find_create_v2)
           && sym(h, "NDIlib_find_destroy", api.find_destroy)
           && sym(h, "NDIlib_find_wait_for_sources", api.find_wait)
           && sym(h, "NDIlib_find_get_current_sources", api.find_get)
           && sym(h, "NDIlib_recv_create_v3", api.recv_create_v3)
           && sym(h, "NDIlib_recv_destroy", api.recv_destroy)
           && sym(h, "NDIlib_recv_capture_v2", api.recv_capture_v2)
           && sym(h, "NDIlib_recv_free_video_v2", api.free_video_v2)
           && sym(h, "NDIlib_recv_free_audio_v2", api.free_audio_v2)
           && sym(h, "NDIlib_recv_free_metadata", api.free_metadata);
    if (!ok) { LOGE("%s", g_error.c_str()); return env->NewStringUTF(g_error.c_str()); }
    if (!api.initialize()) {
        g_error = "NDIlib_initialize a eșuat (CPU nesuportat?)";
        return env->NewStringUTF(g_error.c_str());
    }
    g_ready = true;
    LOGI("NDI ready: %s", api.version());
    return nullptr;
}

JNIEXPORT jstring JNICALL
Java_ro_ioanpop_ndimonitor_NdiNative_version(JNIEnv* env, jclass) {
    if (!g_ready) return env->NewStringUTF("");
    const char* v = api.version();
    return env->NewStringUTF(v ? v : "");
}

// ---------------- Finder ----------------

JNIEXPORT jlong JNICALL
Java_ro_ioanpop_ndimonitor_NdiNative_findCreate(JNIEnv* env, jclass, jstring jExtraIps) {
    if (!g_ready) return 0;
    std::string extra;
    if (jExtraIps) {
        const char* c = env->GetStringUTFChars(jExtraIps, nullptr);
        extra = c; env->ReleaseStringUTFChars(jExtraIps, c);
    }
    NDIlib_find_create_t cfg;
    cfg.show_local_sources = true;
    cfg.p_groups = nullptr;
    cfg.p_extra_ips = extra.empty() ? nullptr : extra.c_str();
    return (jlong)(intptr_t)api.find_create_v2(&cfg);
}

JNIEXPORT void JNICALL
Java_ro_ioanpop_ndimonitor_NdiNative_findDestroy(JNIEnv*, jclass, jlong h) {
    if (g_ready && h) api.find_destroy((NDIlib_find_instance_t)(intptr_t)h);
}

// Returns [name0, url0, name1, url1, ...]
JNIEXPORT jobjectArray JNICALL
Java_ro_ioanpop_ndimonitor_NdiNative_findSources(JNIEnv* env, jclass, jlong h, jint timeoutMs) {
    jclass strCls = env->FindClass("java/lang/String");
    if (!g_ready || !h) return env->NewObjectArray(0, strCls, nullptr);
    auto f = (NDIlib_find_instance_t)(intptr_t)h;
    api.find_wait(f, (uint32_t)timeoutMs);
    uint32_t n = 0;
    const NDIlib_source_t* s = api.find_get(f, &n);
    jobjectArray arr = env->NewObjectArray((jsize)(n * 2), strCls, nullptr);
    for (uint32_t i = 0; i < n; i++) {
        jstring jn = env->NewStringUTF(s[i].p_ndi_name ? s[i].p_ndi_name : "");
        jstring ju = env->NewStringUTF(s[i].p_url_address ? s[i].p_url_address : "");
        env->SetObjectArrayElement(arr, (jsize)(i * 2), jn);
        env->SetObjectArrayElement(arr, (jsize)(i * 2 + 1), ju);
        env->DeleteLocalRef(jn); env->DeleteLocalRef(ju);
    }
    return arr;
}

// ---------------- Receiver ----------------

JNIEXPORT jlong JNICALL
Java_ro_ioanpop_ndimonitor_NdiNative_recvCreate(JNIEnv* env, jclass, jstring jName, jstring jUrl,
                                                 jboolean lowBandwidth) {
    if (!g_ready) return 0;
    auto* r = new Receiver();
    auto take = [&](jstring js) -> std::string {
        if (!js) return {};
        const char* c = env->GetStringUTFChars(js, nullptr);
        std::string s(c); env->ReleaseStringUTFChars(js, c); return s;
    };
    r->name = take(jName);
    r->url = take(jUrl);
    r->recvName = "NDI Monitor Android";

    NDIlib_recv_create_v3_t cfg;
    cfg.source_to_connect_to.p_ndi_name = r->name.empty() ? nullptr : r->name.c_str();
    cfg.source_to_connect_to.p_url_address = r->url.empty() ? nullptr : r->url.c_str();
    cfg.color_format = NDIlib_recv_color_format_RGBX_RGBA;
    cfg.bandwidth = lowBandwidth ? NDIlib_recv_bandwidth_lowest : NDIlib_recv_bandwidth_highest;
    cfg.allow_video_fields = false;
    cfg.p_ndi_recv_name = r->recvName.c_str();

    r->recv = api.recv_create_v3(&cfg);
    LOGI("recv_create name='%s' url='%s' -> %p", r->name.c_str(), r->url.c_str(), r->recv);
    if (!r->recv) { delete r; return 0; }
    return (jlong)(intptr_t)r;
}

JNIEXPORT void JNICALL
Java_ro_ioanpop_ndimonitor_NdiNative_recvSetSurface(JNIEnv* env, jclass, jlong h, jobject surface) {
    auto* r = (Receiver*)(intptr_t)h;
    if (!r) return;
    std::lock_guard<std::mutex> lk(r->winMutex);
    if (r->window) { ANativeWindow_release(r->window); r->window = nullptr; }
    r->bufW = r->bufH = 0;
    if (surface) r->window = ANativeWindow_fromSurface(env, surface);
}

JNIEXPORT void JNICALL
Java_ro_ioanpop_ndimonitor_NdiNative_recvDestroy(JNIEnv*, jclass, jlong h) {
    auto* r = (Receiver*)(intptr_t)h;
    if (!r) return;
    {
        std::lock_guard<std::mutex> lk(r->winMutex);
        if (r->window) { ANativeWindow_release(r->window); r->window = nullptr; }
    }
    if (r->recv) api.recv_destroy(r->recv);
    delete r;
}

// info (int[12]):
//  video: 0=w 1=h 2=fourcc 3=frN 4=frD 5=aspect(float bits)
//  audio: 6=sampleRate 7=outChannels 8=samples 9=peakL*1e6 10=peakR*1e6 11=srcChannels
// audioOut receives interleaved float (max 2 ch). Returns NDIlib_frame_type_e.
JNIEXPORT jint JNICALL
Java_ro_ioanpop_ndimonitor_NdiNative_recvCapture(JNIEnv* env, jclass, jlong h, jint timeoutMs,
                                                  jintArray jInfo, jfloatArray jAudio, jboolean wantAudio) {
    auto* r = (Receiver*)(intptr_t)h;
    if (!r || !r->recv) return NDIlib_frame_type_error;

    NDIlib_video_frame_v2_t video;
    NDIlib_audio_frame_v2_t audio;
    NDIlib_frame_type_e t = api.recv_capture_v2(r->recv, &video, &audio, nullptr, (uint32_t)timeoutMs);

    jint info[12] = {0};
    if (t == NDIlib_frame_type_video) {
        blit(r, video);
        info[0] = video.xres; info[1] = video.yres; info[2] = (jint)video.FourCC;
        info[3] = video.frame_rate_N; info[4] = video.frame_rate_D;
        float a = video.picture_aspect_ratio;
        std::memcpy(&info[5], &a, sizeof(float));
        api.free_video_v2(r->recv, &video);
        env->SetIntArrayRegion(jInfo, 0, 6, info);
    } else if (t == NDIlib_frame_type_audio) {
        const int ns = audio.no_samples, nc = audio.no_channels;
        const int outCh = nc >= 2 ? 2 : 1;
        float pl = 0.f, pr = 0.f;
        if (audio.p_data && ns > 0 && nc > 0) {
            const int strideF = audio.channel_stride_in_bytes / (int)sizeof(float);
            const float* L = audio.p_data;
            const float* R = nc >= 2 ? audio.p_data + strideF : L;
            for (int i = 0; i < ns; i++) {
                float l = std::fabs(L[i]), rr = std::fabs(R[i]);
                if (l > pl) pl = l;
                if (rr > pr) pr = rr;
            }
            if (wantAudio && jAudio) {
                jsize cap = env->GetArrayLength(jAudio);
                if (cap >= ns * outCh) {
                    float* out = env->GetFloatArrayElements(jAudio, nullptr);
                    if (outCh == 2) {
                        for (int i = 0; i < ns; i++) { out[2 * i] = L[i]; out[2 * i + 1] = R[i]; }
                    } else {
                        std::memcpy(out, L, sizeof(float) * ns);
                    }
                    env->ReleaseFloatArrayElements(jAudio, out, 0);
                }
            }
        }
        info[6] = audio.sample_rate; info[7] = outCh; info[8] = ns;
        info[9] = (jint)(pl * 1e6f); info[10] = (jint)(pr * 1e6f); info[11] = nc;
        api.free_audio_v2(r->recv, &audio);
        env->SetIntArrayRegion(jInfo, 6, 6, info + 6);
    }
    return (jint)t;
}

} // extern "C"
