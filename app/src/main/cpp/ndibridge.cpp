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
#include <cstdlib>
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

struct SendApi {
    decltype(&NDIlib_send_create) create = nullptr;
    decltype(&NDIlib_send_destroy) destroy = nullptr;
    decltype(&NDIlib_send_send_video_v2) video = nullptr;
    decltype(&NDIlib_send_send_audio_v2) audio = nullptr;
    decltype(&NDIlib_send_get_no_connections) connections = nullptr;
    decltype(&NDIlib_send_get_tally) tally = nullptr;
    decltype(&NDIlib_send_get_source_name) source_name = nullptr;
};
SendApi sapi;
bool g_send_ready = false;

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
Java_ro_ioanpop_ndimonitor_NdiNative_load(JNIEnv* env, jclass, jstring jHome, jstring jConfigDir) {
    std::lock_guard<std::mutex> lk(g_init_mutex);
    if (g_ready) return nullptr;
    // NDI reads ndi-config.v1.json from NDI_CONFIG_DIR (or $HOME/.ndi) at initialization.
    if (jHome) {
        const char* c = env->GetStringUTFChars(jHome, nullptr);
        setenv("HOME", c, 1); env->ReleaseStringUTFChars(jHome, c);
    }
    if (jConfigDir) {
        const char* c = env->GetStringUTFChars(jConfigDir, nullptr);
        setenv("NDI_CONFIG_DIR", c, 1); env->ReleaseStringUTFChars(jConfigDir, c);
    }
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
    {
        std::string keep = g_error;
        g_send_ready = sym(h, "NDIlib_send_create", sapi.create)
                    && sym(h, "NDIlib_send_destroy", sapi.destroy)
                    && sym(h, "NDIlib_send_send_video_v2", sapi.video)
                    && sym(h, "NDIlib_send_send_audio_v2", sapi.audio)
                    && sym(h, "NDIlib_send_get_no_connections", sapi.connections)
                    && sym(h, "NDIlib_send_get_tally", sapi.tally)
                    && sym(h, "NDIlib_send_get_source_name", sapi.source_name);
        if (!g_send_ready) LOGE("send API unavailable: %s", g_error.c_str());
        g_error = keep;
    }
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

// ---------------- Sender ----------------

struct Sender {
    NDIlib_send_instance_t s = nullptr;
    std::string name;
    std::vector<uint8_t> video;
    std::vector<float> audio;
};

JNIEXPORT jlong JNICALL
Java_ro_ioanpop_ndimonitor_NdiNative_sendCreate(JNIEnv* env, jclass, jstring jName) {
    if (!g_ready || !g_send_ready) return 0;
    auto* snd = new Sender();
    const char* c = env->GetStringUTFChars(jName, nullptr);
    snd->name = c; env->ReleaseStringUTFChars(jName, c);
    NDIlib_send_create_t cfg;
    cfg.p_ndi_name = snd->name.c_str();
    cfg.p_groups = nullptr;
    cfg.clock_video = false;   // the camera paces frames
    cfg.clock_audio = false;
    snd->s = sapi.create(&cfg);
    LOGI("send_create '%s' -> %p", snd->name.c_str(), snd->s);
    if (!snd->s) { delete snd; return 0; }
    return (jlong)(intptr_t)snd;
}

JNIEXPORT void JNICALL
Java_ro_ioanpop_ndimonitor_NdiNative_sendDestroy(JNIEnv*, jclass, jlong h) {
    auto* snd = (Sender*)(intptr_t)h;
    if (!snd) return;
    if (snd->s) sapi.destroy(snd->s);
    delete snd;
}

JNIEXPORT jstring JNICALL
Java_ro_ioanpop_ndimonitor_NdiNative_sendSourceName(JNIEnv* env, jclass, jlong h) {
    auto* snd = (Sender*)(intptr_t)h;
    if (!snd || !snd->s) return env->NewStringUTF("");
    const NDIlib_source_t* src = sapi.source_name(snd->s);
    return env->NewStringUTF(src && src->p_ndi_name ? src->p_ndi_name : "");
}

JNIEXPORT jstring JNICALL
Java_ro_ioanpop_ndimonitor_NdiNative_sendSourceUrl(JNIEnv* env, jclass, jlong h) {
    auto* snd = (Sender*)(intptr_t)h;
    if (!snd || !snd->s) return env->NewStringUTF("");
    const NDIlib_source_t* src = sapi.source_name(snd->s);
    return env->NewStringUTF(src && src->p_url_address ? src->p_url_address : "");
}

JNIEXPORT jint JNICALL
Java_ro_ioanpop_ndimonitor_NdiNative_sendConnections(JNIEnv*, jclass, jlong h) {
    auto* snd = (Sender*)(intptr_t)h;
    if (!snd || !snd->s) return 0;
    return sapi.connections(snd->s, 0);
}

// bit0 = program, bit1 = preview
JNIEXPORT jint JNICALL
Java_ro_ioanpop_ndimonitor_NdiNative_sendTally(JNIEnv*, jclass, jlong h) {
    auto* snd = (Sender*)(intptr_t)h;
    if (!snd || !snd->s) return 0;
    NDIlib_tally_t t;
    t.on_program = false; t.on_preview = false;
    sapi.tally(snd->s, &t, 0);
    return (t.on_program ? 1 : 0) | (t.on_preview ? 2 : 0);
}

// YUV_420_888 (CameraX ImageProxy planes) -> NV12, optional 180° rotation.
JNIEXPORT void JNICALL
Java_ro_ioanpop_ndimonitor_NdiNative_sendVideoYuv(JNIEnv* env, jclass, jlong h,
        jobject yBuf, jint yRowStride, jint yPixelStride,
        jobject uBuf, jobject vBuf, jint uvRowStride, jint uvPixelStride,
        jint width, jint height, jboolean rotate180, jint frN, jint frD) {
    auto* snd = (Sender*)(intptr_t)h;
    if (!snd || !snd->s || width <= 0 || height <= 0) return;
    const auto* Y = static_cast<const uint8_t*>(env->GetDirectBufferAddress(yBuf));
    const auto* U = static_cast<const uint8_t*>(env->GetDirectBufferAddress(uBuf));
    const auto* V = static_cast<const uint8_t*>(env->GetDirectBufferAddress(vBuf));
    if (!Y || !U || !V) return;
    const jlong yCap = env->GetDirectBufferCapacity(yBuf);
    const jlong uCap = env->GetDirectBufferCapacity(uBuf);
    const jlong vCap = env->GetDirectBufferCapacity(vBuf);

    const int w = width & ~1, hgt = height & ~1;
    const size_t ySize = (size_t)w * hgt;
    snd->video.resize(ySize + ySize / 2);
    uint8_t* dY = snd->video.data();
    uint8_t* dUV = dY + ySize;

    // Luma
    for (int y = 0; y < hgt; y++) {
        const int sy = rotate180 ? (hgt - 1 - y) : y;
        const uint8_t* srow = Y + (jlong)sy * yRowStride;
        uint8_t* drow = dY + (size_t)y * w;
        if (!rotate180 && yPixelStride == 1 && (jlong)sy * yRowStride + w <= yCap) {
            memcpy(drow, srow, (size_t)w);
        } else {
            for (int x = 0; x < w; x++) {
                const int sx = rotate180 ? (w - 1 - x) : x;
                const jlong off = (jlong)sy * yRowStride + (jlong)sx * yPixelStride;
                drow[x] = off < yCap ? Y[off] : 16;
            }
        }
    }
    // Chroma (interleaved U,V)
    const int cw = w / 2, ch = hgt / 2;
    for (int y = 0; y < ch; y++) {
        const int sy = rotate180 ? (ch - 1 - y) : y;
        uint8_t* drow = dUV + (size_t)y * w;
        for (int x = 0; x < cw; x++) {
            const int sx = rotate180 ? (cw - 1 - x) : x;
            const jlong off = (jlong)sy * uvRowStride + (jlong)sx * uvPixelStride;
            drow[2 * x]     = off < uCap ? U[off] : 128;
            drow[2 * x + 1] = off < vCap ? V[off] : 128;
        }
    }

    NDIlib_video_frame_v2_t f;
    f.xres = w; f.yres = hgt;
    f.FourCC = NDIlib_FourCC_video_type_NV12;
    f.frame_rate_N = frN; f.frame_rate_D = frD;
    f.picture_aspect_ratio = (float)w / (float)hgt;
    f.frame_format_type = NDIlib_frame_format_type_progressive;
    f.timecode = NDIlib_send_timecode_synthesize;
    f.p_data = dY;
    f.line_stride_in_bytes = w;
    f.p_metadata = nullptr;
    sapi.video(snd->s, &f);
}

// Interleaved float PCM -> planar NDI audio.
JNIEXPORT void JNICALL
Java_ro_ioanpop_ndimonitor_NdiNative_sendAudio(JNIEnv* env, jclass, jlong h, jfloatArray jData,
                                                jint samples, jint channels, jint rate) {
    auto* snd = (Sender*)(intptr_t)h;
    if (!snd || !snd->s || samples <= 0 || channels <= 0) return;
    if (env->GetArrayLength(jData) < samples * channels) return;
    snd->audio.resize((size_t)samples * channels);
    float* in = env->GetFloatArrayElements(jData, nullptr);
    for (int c = 0; c < channels; c++)
        for (int i = 0; i < samples; i++)
            snd->audio[(size_t)c * samples + i] = in[i * channels + c];
    env->ReleaseFloatArrayElements(jData, in, JNI_ABORT);

    NDIlib_audio_frame_v2_t a;
    a.sample_rate = rate;
    a.no_channels = channels;
    a.no_samples = samples;
    a.timecode = NDIlib_send_timecode_synthesize;
    a.p_data = snd->audio.data();
    a.channel_stride_in_bytes = samples * (int)sizeof(float);
    a.p_metadata = nullptr;
    sapi.audio(snd->s, &a);
}

} // extern "C"
