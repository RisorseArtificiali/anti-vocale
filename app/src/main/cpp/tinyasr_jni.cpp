/*
 * TASK-1408 (TinyASR 1/4): the JNI bridge over the TinyASR engine
 * (tinyasr.h / tinylid.h, Apache-2.0, built from source at a pinned
 * commit by scripts/build-tinyasr-engine.sh). Deliberately thin, on the
 * whistle_jni pattern: JSON parsing lives on the Kotlin side, the
 * engine's own error strings are relayed verbatim, and everything UTF-8
 * leaves as bytes, never NewStringUTF (the 4-byte-sequence lesson from
 * the whistle review).
 *
 * PROCESS-GLOBAL ENGINE, NO HANDLES ACROSS THE BOUNDARY. The Kotlin
 * object holds no native handle at all: a closed or double-freed handle
 * cannot reach the native side because no handle exists. The engine is
 * one process-global pair (models + language-id model) under a single
 * mutex, so every entry point is serialized; a second load replaces the
 * first (tinyasr_free on the old one) only while no call is in flight.
 *
 * TASK-1409: ONE open file transcription (begin / push / finish /
 * close), also under the engine mutex but held PER PIECE: the backend
 * feeds the audio in pieces and can cancel between them, and a load or
 * free landing between pieces closes the file BEFORE touching the
 * models (the file borrows the models' state; the file always dies
 * first).
 *
 * PANIC=ABORT (upstream profile): a Rust panic aborts the process and
 * cannot be caught. The engine's own robustness was measured in the
 * TASK-1408 spike (robustness-3112): malformed packs and anomalous
 * audio come back as clean errors, not panics, so this bridge adds no
 * re-validation of engine input; it only guards its own null/closed
 * preconditions (no model loaded, no lid model loaded) and relays the
 * engine's written reason.
 */
#include <jni.h>
#include <cstdio>
#include <mutex>
#include <string>
#include <vector>

#include "include/tinyasr.h"
#include "include/tinylid.h"

namespace {

std::mutex g_engine_mutex;
/* g_err has its own small mutex: lastError() must stay readable while a
 * transcription piece holds g_engine_mutex (a watchdog polling the
 * reason parks on g_engine_mutex otherwise). Lock order is always
 * engine -> err, never the reverse. */
std::mutex g_err_mutex;
tinyasr_models *g_models = nullptr;
TinylidModel *g_lid = nullptr;
/* TASK-1409: the ONE open file transcription. NULL when none. The mutex
 * is held PER PIECE (begin / push / finish / close), never across a
 * whole transcription, so a Kotlin cancellation between pieces and a
 * load / free landing between pieces both get the mutex within one
 * piece's decode. Every path that touches g_models first closes (or
 * replaces) g_file: a tinyasr_file holds borrowed state of its models,
 * so the file ALWAYS dies before the models (the load and free arms
 * below, and begin's replace-on-second-start). */
tinyasr_file *g_file = nullptr;

/* The one rule every g_file writer shares: close the open transcription
 * (idempotent). Caller holds g_engine_mutex. */
static void close_open_file() {
    if (g_file != nullptr) {
        tinyasr_file_free(g_file);
        g_file = nullptr;
    }
}

/* Engine-written error reason, valid until the next engine call (the
 * engine mutex guarantees no concurrent write from engine calls;
 * g_err_mutex guards the read). */
char g_err[512] = "";

void set_err(const char *msg) {
    std::lock_guard<std::mutex> lock(g_err_mutex);
    std::snprintf(g_err, sizeof g_err, "%s", msg ? msg : "unknown error");
}

void clear_err() {
    std::lock_guard<std::mutex> lock(g_err_mutex);
    g_err[0] = '\0';
}

std::string jstring_to_std(JNIEnv *env, jstring s) {
    if (s == nullptr) return {};
    const char *chars = env->GetStringUTFChars(s, nullptr);
    if (chars == nullptr) return {};  // OOM; the pending exception propagates
    std::string out(chars);
    env->ReleaseStringUTFChars(s, chars);
    return out;
}

/* UTF-8 bytes out (whistle review F4): Kotlin decodes with
 * String(bytes, UTF_8); NewStringUTF would mangle 4-byte sequences. */
jbyteArray string_as_bytes(JNIEnv *env, const std::string &s) {
    jsize len = static_cast<jsize>(s.size());
    jbyteArray bytes = env->NewByteArray(len);
    if (bytes == nullptr) return nullptr;
    env->SetByteArrayRegion(bytes, 0, len,
        reinterpret_cast<const jbyte *>(s.data()));
    return bytes;
}

/* File bytes in for tinylid_load (it takes a buffer; there is no
 * tinylid_load_file). Reads on the caller's thread; the engine copies. */
bool read_file(const std::string &path, std::vector<uint8_t> &out) {
    FILE *f = std::fopen(path.c_str(), "rb");
    if (f == nullptr) return false;
    std::fseek(f, 0, SEEK_END);
    long n = std::ftell(f);
    std::fseek(f, 0, SEEK_SET);
    if (n <= 0) { std::fclose(f); return false; }
    out.resize(static_cast<size_t>(n));
    size_t got = std::fread(out.data(), 1, out.size(), f);
    std::fclose(f);
    return got == out.size();
}

constexpr size_t kErrLen = sizeof g_err;

/* Drain every ready piece of the OPEN file into the output framing (one
 * JSON array per line; the pieces are JSON documents, so raw newlines
 * inside them are escaped and the line split stays unambiguous).
 * Caller holds g_engine_mutex and g_file != nullptr. */
void drain_pieces(std::string &out) {
    while (const char *piece = tinyasr_file_next(g_file)) {
        if (piece[0] == '\0') continue;  // an empty piece would parse as a blank line
        out += '\n';
        out += piece;
    }
}

}  // namespace

extern "C" {

/*
 * Class:     com_antivocale_app_transcription_TinyAsrNative
 * Method:    loadNative (asrPath, vadPath)Z
 *
 * Loads the recognizer pack from disk via tinyasr_load_file (the
 * streaming loader: the .tzf is read tensor by tensor and never held
 * whole in RAM). Replaces any loaded model. A load while a
 * transcription is open closes the file FIRST (a tinyasr_file borrows
 * its models' state; the file always dies before the models). Returns
 * false on failure; the reason is in lastError() immediately after.
 */
JNIEXPORT jboolean JNICALL
Java_com_antivocale_app_transcription_TinyAsrNative_loadNative(
        JNIEnv *env, jclass, jstring asr_path, jstring vad_path) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    close_open_file();
    std::string asr = jstring_to_std(env, asr_path);
    std::string vad = jstring_to_std(env, vad_path);
    if (asr.empty() || vad.empty()) {
        set_err("pack path missing (asr and vad both required)");
        return JNI_FALSE;
    }
    char err[kErrLen] = "";
    tinyasr_models *m = tinyasr_load_file(asr.c_str(), vad.c_str(), err, kErrLen);
    if (m == nullptr) {
        set_err(err);
        return JNI_FALSE;
    }
    if (g_models != nullptr) tinyasr_free(g_models);
    g_models = m;
    clear_err();
    return JNI_TRUE;
}

/*
 * Class:     com_antivocale_app_transcription_TinyAsrNative
 * Method:    languagesNative ()[Ljava/lang/String;
 *
 * The loaded model's languages (tinyasr_lang order). Empty on any
 * precondition failure; the reason is in lastError().
 */
JNIEXPORT jobjectArray JNICALL
Java_com_antivocale_app_transcription_TinyAsrNative_languagesNative(
        JNIEnv *env, jclass) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    jclass str = env->FindClass("java/lang/String");
    if (str == nullptr) return nullptr;
    if (g_models == nullptr) {
        set_err("no model loaded");
        return env->NewObjectArray(0, str, nullptr);
    }
    jsize n = static_cast<jsize>(tinyasr_lang_count(g_models));
    jobjectArray out = env->NewObjectArray(n, str, nullptr);
    if (out == nullptr) return nullptr;
    for (jsize i = 0; i < n; i++) {
        const char *code = tinyasr_lang(g_models, static_cast<uint32_t>(i));
        // nullptr on an out-of-range i is unreachable under the count above.
        jstring s = env->NewStringUTF(code != nullptr ? code : "");
        if (s == nullptr) return nullptr;  // OOM propagates
        env->SetObjectArrayElement(out, i, s);
        env->DeleteLocalRef(s);
    }
    return out;
}

/*
 * Class:     com_antivocale_app_transcription_TinyAsrNative
 * Method:    beginNative (lang, beam)Ljava/lang/String;
 *
 * TASK-1409: opens ONE piecewise file transcription (the chunked
 * replacement of the removed whole-array transcribeNative: an hour of
 * audio in one FloatArray was ~230MB of heap and the call could not be
 * interrupted). lang: exactly one of languages(); the engine never
 * guesses. beam: the full-context beam width (1 = greedy, 0 = the
 * engine default of 4). A begin while another transcription is open
 * closes that one FIRST (one active transcription; the backend's mutex
 * makes this unreachable in practice, the bridge stays safe anyway).
 * Returns the file's own language code (tinyasr_file_lang, ASCII), or
 * null on failure with the reason in lastError().
 */
JNIEXPORT jstring JNICALL
Java_com_antivocale_app_transcription_TinyAsrNative_beginNative(
        JNIEnv *env, jclass, jstring lang, jint beam) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    if (g_models == nullptr) {
        set_err("no model loaded");
        return nullptr;
    }
    close_open_file();
    std::string language = jstring_to_std(env, lang);
    char err[kErrLen] = "";
    // jint -1 would wrap into a uint32 beam; the engine's 0 is its default.
    int clamped_beam = beam < 0 ? 0 : beam;
    g_file = tinyasr_file_new(g_models, language.c_str(),
                              static_cast<uint32_t>(clamped_beam), err, kErrLen);
    if (g_file == nullptr) {
        set_err(err);
        return nullptr;
    }
    const char *file_lang = tinyasr_file_lang(g_file);
    clear_err();
    return env->NewStringUTF(file_lang != nullptr ? file_lang : "");
}

/*
 * Class:     com_antivocale_app_transcription_TinyAsrNative
 * Method:    pushNative (pcm)[B
 *
 * Feeds one piece of mono 16 kHz float audio to the open transcription
 * (the Kotlin caller sizes the piece, ~30s) and returns every word
 * piece the engine has ready: UTF-8 bytes, one JSON array of
 * {"text","start","end"} word objects per line, times in seconds from
 * the transcription's start. Empty bytes when nothing is ready yet.
 * Null on failure (no open transcription); the reason is in
 * lastError(). The mutex is held only for THIS piece, so a Kotlin
 * cancellation between pieces and a load / free landing between pieces
 * both wait at most one piece.
 */
JNIEXPORT jbyteArray JNICALL
Java_com_antivocale_app_transcription_TinyAsrNative_pushNative(
        JNIEnv *env, jclass, jfloatArray pcm) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    if (g_file == nullptr) {
        set_err("no transcription open");
        return nullptr;
    }
    jsize n = env->GetArrayLength(pcm);
    jfloat *samples = env->GetFloatArrayElements(pcm, nullptr);
    if (samples == nullptr) { set_err("out of memory"); return nullptr; }
    tinyasr_file_push(g_file, samples, static_cast<size_t>(n));
    env->ReleaseFloatArrayElements(pcm, samples, JNI_ABORT);
    std::string out;
    drain_pieces(out);
    clear_err();
    return string_as_bytes(env, out);
}

/*
 * Class:     com_antivocale_app_transcription_TinyAsrNative
 * Method:    finishNative ()[B
 *
 * Ends the audio of the open transcription and returns the final ready
 * word pieces (same line framing as pushNative). The transcription
 * STAYS OPEN: closeNative owns its lifetime, so a Kotlin finally can
 * always close what finish ended. Null on failure (nothing open).
 */
JNIEXPORT jbyteArray JNICALL
Java_com_antivocale_app_transcription_TinyAsrNative_finishNative(
        JNIEnv *env, jclass) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    if (g_file == nullptr) {
        set_err("no transcription open");
        return nullptr;
    }
    tinyasr_file_finish(g_file);
    std::string out;
    drain_pieces(out);
    clear_err();
    return string_as_bytes(env, out);
}

/*
 * Class:     com_antivocale_app_transcription_TinyAsrNative
 * Method:    closeNative ()V
 *
 * Closes the open transcription and releases it. Idempotent; safe at
 * any point (after finish, after a cancelled push sequence, after a
 * failed begin). This is the ONE owner of the file's lifetime next to
 * begin's replace rule.
 */
JNIEXPORT void JNICALL
Java_com_antivocale_app_transcription_TinyAsrNative_closeNative(
        JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    close_open_file();
    clear_err();
}

/*
 * Class:     com_antivocale_app_transcription_TinyAsrNative
 * Method:    setThreadsNative (I)V
 *
 * The engine's recommended parallelism (tinyasr_set_threads on the
 * loaded models, tinylid_set_threads on the loaded lid model; both
 * no-ops when not loaded). The pin-to-big-cores policy that the header
 * recommends around it is a caller concern (TASK-1409).
 */
JNIEXPORT void JNICALL
Java_com_antivocale_app_transcription_TinyAsrNative_setThreadsNative(
        JNIEnv *, jclass, jint threads) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    // jint -1 would wrap to ~4 billion extra worker threads; clamp to the
    // header's documented minimum before the cast.
    if (threads < 1) threads = 1;
    if (g_models != nullptr) tinyasr_set_threads(g_models, static_cast<uint32_t>(threads));
    if (g_lid != nullptr) tinylid_set_threads(g_lid, static_cast<uint32_t>(threads));
}

/*
 * Class:     com_antivocale_app_transcription_TinyAsrNative
 * Method:    lidLoadNative (lidPath, vadPath)Z
 *
 * Loads the language-id model (tinylid.bin) and optionally the Silero
 * VAD bytes (tinylid_set_vad: detection then hears only speech, the
 * header's recommended mode). Replaces any loaded lid model.
 */
JNIEXPORT jboolean JNICALL
Java_com_antivocale_app_transcription_TinyAsrNative_lidLoadNative(
        JNIEnv *env, jclass, jstring lid_path, jstring vad_path) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    std::string lid = jstring_to_std(env, lid_path);
    std::string vad = jstring_to_std(env, vad_path);
    std::vector<uint8_t> bytes;
    if (lid.empty() || !read_file(lid, bytes)) {
        set_err("cannot read lid model file");
        return JNI_FALSE;
    }
    TinylidModel *m = tinylid_load(bytes.data(), bytes.size());
    if (m == nullptr) {
        set_err("not a valid tinylid model");
        return JNI_FALSE;
    }
    if (!vad.empty()) {
        std::vector<uint8_t> vad_bytes;
        if (!read_file(vad, vad_bytes)
            || tinylid_set_vad(m, vad_bytes.data(), vad_bytes.size()) != 0) {
            tinylid_free(m);
            set_err("cannot read Silero VAD file (or not a Silero VAD)");
            return JNI_FALSE;
        }
    }
    if (g_lid != nullptr) tinylid_free(g_lid);
    g_lid = m;
    clear_err();
    return JNI_TRUE;
}

/*
 * Class:     com_antivocale_app_transcription_TinyAsrNative
 * Method:    lidDetectNative (pcm, candidates, pOut)Ljava/lang/String;
 *
 * tinylid_detect: which of candidates ("en,ru,uz-Cyrl") the speech is
 * in; returns the detected code and writes its probability to pOut[0]
 * when pOut is non-null. Returns null when detection itself failed (no
 * lid model, invalid arguments); the reason is in lastError(). "No
 * speech / no candidate known" is NOT a failure: the empty string is
 * returned and true-state preserved, so Kotlin can tell an empty
 * verdict from an error (the spike's wrong-language-looks-like-silence
 * lesson). The engine's codes are ASCII ("en", "uz-Cyrl", per the
 * header), so NewStringUTF is safe for them.
 */
JNIEXPORT jstring JNICALL
Java_com_antivocale_app_transcription_TinyAsrNative_lidDetectNative(
        JNIEnv *env, jclass, jfloatArray pcm, jstring candidates,
        jfloatArray p_out) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    if (g_lid == nullptr) {
        set_err("no lid model loaded");
        return nullptr;
    }
    std::string cand = jstring_to_std(env, candidates);
    char lang[32] = "";
    float p = 0.0f;
    jfloat *samples = env->GetFloatArrayElements(pcm, nullptr);
    if (samples == nullptr) { set_err("out of memory"); return nullptr; }
    int32_t rc = tinylid_detect(
        g_lid, samples, static_cast<size_t>(env->GetArrayLength(pcm)),
        cand.empty() ? nullptr : cand.c_str(), lang, sizeof lang, &p);
    env->ReleaseFloatArrayElements(pcm, samples, JNI_ABORT);
    if (rc < 0) {
        set_err("tinylid_detect invalid arguments");
        return nullptr;
    }
    // rc 0 (no speech / unknown candidate) keeps lang "" - relayed, not
    // an error (the header's contract).
    if (p_out != nullptr && env->GetArrayLength(p_out) > 0) {
        env->SetFloatArrayRegion(p_out, 0, 1, &p);
    }
    clear_err();
    return env->NewStringUTF(lang);
}

/*
 * Class:     com_antivocale_app_transcription_TinyAsrNative
 * Method:    freeNative ()V
 *
 * Releases both models. The open transcription dies FIRST (the
 * file-before-models rule; a free landing between two pieces of a
 * cancelled-during transcription leaves no dangling file). Safe to
 * call twice: the pointers are null after, and the engine's own
 * NULL-tolerant contract covers the rest.
 */
JNIEXPORT void JNICALL
Java_com_antivocale_app_transcription_TinyAsrNative_freeNative(
        JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    close_open_file();
    if (g_models != nullptr) tinyasr_free(g_models);
    g_models = nullptr;
    if (g_lid != nullptr) tinylid_free(g_lid);
    g_lid = nullptr;
    clear_err();
}

/*
 * Class:     com_antivocale_app_transcription_TinyAsrNative
 * Method:    lastErrorNative ()[B
 *
 * The engine's (or the bridge's own precondition) error reason, UTF-8,
 * valid until the next engine call. Empty when the last call succeeded.
 */
JNIEXPORT jbyteArray JNICALL
Java_com_antivocale_app_transcription_TinyAsrNative_lastErrorNative(
        JNIEnv *env, jclass) {
    std::lock_guard<std::mutex> lock(g_err_mutex);
    return string_as_bytes(env, std::string(g_err));
}

}  // extern "C"
