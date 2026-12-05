// TinyWorkshop - AAudio output (+ optional input) and the JNI bridge
#include <jni.h>
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <thread>
#include <chrono>
#include <mutex>
#include <string>
#include <vector>
#include "engine.h"
#include "cores.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "TinyWorkshop", __VA_ARGS__)

static Engine *gEngine = nullptr;
static AAudioStream *gStream = nullptr;
static AAudioStream *gIn = nullptr;
static std::mutex gStreamLock;
static std::atomic<int> gSampleRate{48000};
static std::atomic<bool> gWantInput{false};
static std::atomic<AAudioStream *> gInLive{nullptr};
static int gInCh = 2;
static bool gInDrain = true;
static constexpr int MAXF = 8192;
static float gInRaw[MAXF * 2], gInSt[MAXF * 2];

static inline void enableFlushToZero() {
#if defined(__aarch64__)
    uint64_t fpcr;
    asm volatile("mrs %0, fpcr" : "=r"(fpcr));
    asm volatile("msr fpcr, %0" ::"r"(fpcr | (1ull << 24)));
#elif defined(__x86_64__) || defined(__i386__)
    unsigned int csr;
    asm volatile("stmxcsr %0" : "=m"(csr));
    csr |= 0x8040;
    asm volatile("ldmxcsr %0" ::"m"(csr));
#endif
}

static aaudio_data_callback_result_t dataCallback(AAudioStream *, void *, void *audioData, int32_t numFrames) {
    enableFlushToZero();
    float *out = (float *)audioData;
    if (!gEngine) { std::fill(out, out + numFrames * 2, 0.f); return AAUDIO_CALLBACK_RESULT_CONTINUE; }
    const float *in = nullptr;
    AAudioStream *is = gInLive.load(std::memory_order_acquire);
    if (is && numFrames <= MAXF) {
        if (gInDrain) {
            // throw away whatever piled up before we started, so the input isn't late
            for (int k = 0; k < 16; k++) if (AAudioStream_read(is, gInRaw, MAXF / 2, 0) <= 0) break;
            gInDrain = false;
        }
        int32_t got = AAudioStream_read(is, gInRaw, numFrames, 0);
        if (got < 0) got = 0;
        for (int i = 0; i < numFrames; i++) {
            float l = 0, r = 0;
            if (i < got) {
                if (gInCh >= 2) { l = gInRaw[i * gInCh]; r = gInRaw[i * gInCh + 1]; }
                else l = r = gInRaw[i];
            }
            gInSt[i * 2] = l; gInSt[i * 2 + 1] = r;
        }
        in = gInSt;
    }
    gEngine->process(out, in, numFrames);
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static void startStream();
static void errorCallback(AAudioStream *, void *, aaudio_result_t err) {
    LOGI("AAudio error %d, restarting stream", err);
    if (err == AAUDIO_ERROR_DISCONNECTED) std::thread([] { startStream(); }).detach();
}

static void closeInput() {
    gInLive.store(nullptr);
    if (gIn) {
        // give an audio callback that is mid-read time to finish with the stream
        std::this_thread::sleep_for(std::chrono::milliseconds(40));
        AAudioStream_requestStop(gIn);
        AAudioStream_close(gIn);
        gIn = nullptr;
    }
}

static bool openInput(int sr) {
    closeInput();
    for (int ch = 2; ch >= 1; ch--) {
        AAudioStreamBuilder *b = nullptr;
        if (AAudio_createStreamBuilder(&b) != AAUDIO_OK) return false;
        AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_INPUT);
        AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
        AAudioStreamBuilder_setSharingMode(b, AAUDIO_SHARING_MODE_SHARED);
        AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_FLOAT);
        AAudioStreamBuilder_setChannelCount(b, ch);
        AAudioStreamBuilder_setSampleRate(b, sr);
        aaudio_result_t r = AAudioStreamBuilder_openStream(b, &gIn);
        AAudioStreamBuilder_delete(b);
        if (r == AAUDIO_OK) {
            gInCh = AAudioStream_getChannelCount(gIn);
            if (AAudioStream_getSampleRate(gIn) != sr) LOGI("input rate %d differs from output %d", AAudioStream_getSampleRate(gIn), sr);
            AAudioStream_requestStart(gIn);
            gInDrain = true;
            gInLive.store(gIn, std::memory_order_release);
            LOGI("input started: %d ch", gInCh);
            return true;
        }
        gIn = nullptr;
    }
    return false;
}

static void closeStream() {
    closeInput();
    if (gStream) {
        AAudioStream_requestStop(gStream);
        AAudioStream_close(gStream);
        gStream = nullptr;
    }
}

static void startStream() {
    std::lock_guard<std::mutex> lock(gStreamLock);
    closeStream();
    AAudioStreamBuilder *b = nullptr;
    if (AAudio_createStreamBuilder(&b) != AAUDIO_OK) return;
    AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setSharingMode(b, AAUDIO_SHARING_MODE_EXCLUSIVE);
    AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_FLOAT);
    AAudioStreamBuilder_setChannelCount(b, 2);
    AAudioStreamBuilder_setDataCallback(b, dataCallback, nullptr);
    AAudioStreamBuilder_setErrorCallback(b, errorCallback, nullptr);
    aaudio_result_t r = AAudioStreamBuilder_openStream(b, &gStream);
    AAudioStreamBuilder_delete(b);
    if (r != AAUDIO_OK) { LOGI("openStream failed %d", r); gStream = nullptr; return; }
    int32_t sr = AAudioStream_getSampleRate(gStream);
    gSampleRate.store(sr);
    if (!gEngine) gEngine = new Engine((float)sr);
    else if ((float)sr != gEngine->sr) LOGI("sample rate changed to %d; restart the app for best results", sr);
    int32_t burst = AAudioStream_getFramesPerBurst(gStream);
    AAudioStream_setBufferSizeInFrames(gStream, burst * 2);
    if (gWantInput.load()) openInput(sr);
    AAudioStream_requestStart(gStream);
    LOGI("stream started: %d Hz, burst %d", sr, burst);
}

static jobjectArray toJava(JNIEnv *env, const std::vector<std::string> &v) {
    jclass sc = env->FindClass("java/lang/String");
    jobjectArray arr = env->NewObjectArray((jsize)v.size(), sc, nullptr);
    for (size_t i = 0; i < v.size(); i++) {
        jstring s = env->NewStringUTF(v[i].c_str());
        env->SetObjectArrayElement(arr, (jsize)i, s);
        env->DeleteLocalRef(s);
    }
    return arr;
}

// module description for the UI, one line per field (see Defs.kt)
static std::string describe(const ModuleDef &d) {
    std::string s = d.key + "\t" + d.name + "\t" + d.cat + "\t" + std::to_string(d.zone) + "\t" + std::to_string(d.nUser) + "\t" + (d.unique ? "1" : "0") + "\n";
    s += d.help + "\n";
    for (size_t i = 0; i < d.ins.size(); i++) s += (i ? "\t" : "") + d.ins[i].name + "|" + std::to_string(d.ins[i].mod);
    s += "\n";
    for (size_t i = 0; i < d.outs.size(); i++) s += (i ? "\t" : "") + d.outs[i];
    s += "\n";
    for (const auto &p : d.params) {
        std::string ch;
        for (size_t i = 0; i < p.choices.size(); i++) ch += (i ? "|" : "") + p.choices[i];
        s += p.name + "\t" + std::to_string(p.def) + "\t" + std::to_string(p.type) + "\t" + (p.bipolarKnob() ? "1" : "0") + "\t" + ch + "\n";
    }
    return s;
}

#define FN(name) Java_com_tinyworkshop_app_Native_##name

extern "C" {

JNIEXPORT void JNICALL FN(start)(JNIEnv *, jclass) { startStream(); }
JNIEXPORT void JNICALL FN(stop)(JNIEnv *, jclass) { std::lock_guard<std::mutex> lock(gStreamLock); closeStream(); }
JNIEXPORT jint JNICALL FN(sampleRate)(JNIEnv *, jclass) { return gSampleRate.load(); }
JNIEXPORT void JNICALL FN(warmup)(JNIEnv *, jclass) { waves().build(); }

JNIEXPORT jboolean JNICALL FN(setInput)(JNIEnv *, jclass, jboolean on) {
    std::lock_guard<std::mutex> lock(gStreamLock);
    gWantInput.store(on);
    if (!on) { closeInput(); return JNI_TRUE; }
    if (!gStream) return JNI_FALSE;
    return openInput(gSampleRate.load()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jobjectArray JNICALL FN(moduleDefs)(JNIEnv *env, jclass) {
    std::vector<std::string> out;
    for (const auto &d : moduleDefs()) out.push_back(describe(d));
    return toJava(env, out);
}
JNIEXPORT jstring JNICALL FN(paramText)(JNIEnv *env, jclass, jint type, jint p, jfloat v) {
    const auto &defs = moduleDefs();
    if (type < 0 || type >= (int)defs.size() || p < 0 || p >= (int)defs[type].params.size()) return env->NewStringUTF("");
    return env->NewStringUTF(paramTextFor(defs[type].params[p], v).c_str());
}

JNIEXPORT void JNICALL FN(setGraph)(JNIEnv *env, jclass, jintArray ids, jintArray types, jintArray zones, jintArray cables) {
    if (!gEngine) return;
    jsize n = env->GetArrayLength(ids);
    jsize nc = env->GetArrayLength(cables) / 4;
    std::vector<int> a(n), b(n), c(n), d(nc * 4 + 1);
    env->GetIntArrayRegion(ids, 0, n, a.data());
    env->GetIntArrayRegion(types, 0, n, b.data());
    env->GetIntArrayRegion(zones, 0, n, c.data());
    if (nc > 0) env->GetIntArrayRegion(cables, 0, nc * 4, d.data());
    gEngine->setGraph(n, a.data(), b.data(), c.data(), nc, d.data());
}
JNIEXPORT void JNICALL FN(setParam)(JNIEnv *, jclass, jint id, jint p, jfloat v) { if (gEngine) gEngine->setParam(id, p, v); }
JNIEXPORT void JNICALL FN(setSample)(JNIEnv *env, jclass, jint id, jfloatArray L, jfloatArray R, jint n, jint sr) {
    if (!gEngine) return;
    if (n <= 0 || !L) { gEngine->setSample(id, nullptr, nullptr, 0, (float)sr); return; }
    std::vector<float> l(n), r;
    env->GetFloatArrayRegion(L, 0, n, l.data());
    if (R) { r.resize(n); env->GetFloatArrayRegion(R, 0, n, r.data()); }
    gEngine->setSample(id, l.data(), R ? r.data() : nullptr, n, (float)sr);
}
JNIEXPORT jfloat JNICALL FN(nodeOut)(JNIEnv *, jclass, jint id, jint o) { return gEngine ? gEngine->nodeOut(id, o) : 0.f; }
JNIEXPORT void JNICALL FN(setVoices)(JNIEnv *, jclass, jint n) { if (gEngine) gEngine->setVoices(n); }
JNIEXPORT void JNICALL FN(setGlide)(JNIEnv *, jclass, jfloat s) { if (gEngine) gEngine->setGlide(s); }

JNIEXPORT void JNICALL FN(noteOn)(JNIEnv *, jclass, jint id, jfloat pitch, jfloat vel, jfloat x, jfloat y, jfloat z) { if (gEngine) gEngine->noteOn(id, pitch, vel, x, y, z); }
JNIEXPORT void JNICALL FN(touch)(JNIEnv *, jclass, jint id, jfloat pitch, jfloat vel, jfloat x, jfloat y, jfloat z, jfloat slide) { if (gEngine) gEngine->touch(id, pitch, vel, x, y, z, slide); }
JNIEXPORT void JNICALL FN(noteOff)(JNIEnv *, jclass, jint id) { if (gEngine) gEngine->noteOff(id); }
JNIEXPORT void JNICALL FN(panic)(JNIEnv *, jclass) { if (gEngine) gEngine->panic(); }
JNIEXPORT void JNICALL FN(setTilt)(JNIEnv *, jclass, jfloat x, jfloat y) { if (gEngine) gEngine->setTilt(x, y); }

JNIEXPORT void JNICALL FN(tapeCmd)(JNIEnv *, jclass, jint cmd, jint slot) { if (gEngine) gEngine->tapeCmd(cmd, slot); }
JNIEXPORT void JNICALL FN(tapeParam)(JNIEnv *, jclass, jint p, jfloat v) { if (gEngine) gEngine->setTapeParam(p, v); }
JNIEXPORT void JNICALL FN(slotParam)(JNIEnv *, jclass, jint s, jint p, jfloat v) { if (gEngine) gEngine->setSlotParam(s, p, v); }
JNIEXPORT void JNICALL FN(tapeFill)(JNIEnv *env, jclass, jint s, jfloatArray L, jfloatArray R, jint n, jfloat phase) {
    if (!gEngine || n <= 0) return;
    std::vector<float> l(n), r(n);
    env->GetFloatArrayRegion(L, 0, n, l.data());
    if (R) env->GetFloatArrayRegion(R, 0, n, r.data()); else r = l;
    gEngine->tapeFill(s, l.data(), r.data(), n, phase);
}
JNIEXPORT jint JNICALL FN(tapeRead)(JNIEnv *env, jclass, jint s, jint ch, jint start, jint n, jfloatArray dst) {
    if (!gEngine || n <= 0) return 0;
    n = std::min(n, (jint)env->GetArrayLength(dst));
    std::vector<float> tmp(n);
    int got = gEngine->tapeRead(s, ch, start, n, tmp.data());
    if (got > 0) env->SetFloatArrayRegion(dst, 0, got, tmp.data());
    return got;
}
JNIEXPORT jint JNICALL FN(tapeCapacity)(JNIEnv *, jclass) { return gEngine ? gEngine->tape.capFrames : 0; }

JNIEXPORT void JNICALL FN(status)(JNIEnv *env, jclass, jfloatArray out) {
    float s[Engine::STATUS_N] = {0};
    if (gEngine) gEngine->status(s);
    jsize n = std::min<jsize>(Engine::STATUS_N, env->GetArrayLength(out));
    env->SetFloatArrayRegion(out, 0, n, s);
}

} // extern "C"
