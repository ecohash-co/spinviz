#include <jni.h>
#include <android/log.h>
#include <cstdint>
#include <cstring>
#include <deque>
#include <mutex>
#include <string>

#include <vector>

#include "projectM-4/core.h"
#include "projectM-4/audio.h"
#include "projectM-4/render_opengl.h"
#include "projectM-4/parameters.h"
#include "projectM-4/memory.h"
#include "projectM-4/logging.h"
#include "projectM-4/playlist_core.h"
#include "projectM-4/playlist_playback.h"
#include "projectM-4/playlist_items.h"
#include "projectM-4/playlist_memory.h"

#define TAG "ProjectMBridge"
#define LIB_TAG "ProjectMLib"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

// ----------------------------------------------------------------------------
// libprojectM diagnostic capture via the library's own log callback.
//
// The library routes LOG_ERROR/WARN/INFO through a globally-registered
// function pointer (see src/libprojectM/Logging.hpp in the projectm-upstream
// submodule). We register a single process-wide callback that forwards each
// message to Android logcat under tag "ProjectMLib" AND pushes it into an
// in-process ring buffer. The Kotlin side drains the buffer per preset via
// nativeDrainLogs() and attaches the result to each index.jsonl record.
// ----------------------------------------------------------------------------

namespace {

constexpr size_t kMaxLogEntries = 512;

std::mutex g_log_mutex;
std::deque<std::string> g_log_buffer;
bool g_callback_installed = false;

// Mirror of projectm_log_level for pretty-printing. Values must match the
// enum in include/projectM-4/types.h exactly.
const char* levelName(projectm_log_level level) {
    switch (level) {
        case PROJECTM_LOG_LEVEL_NOTSET:      return "NOTSET";
        case PROJECTM_LOG_LEVEL_TRACE:       return "TRACE";
        case PROJECTM_LOG_LEVEL_DEBUG:       return "DEBUG";
        case PROJECTM_LOG_LEVEL_INFO: return "INFO";
        case PROJECTM_LOG_LEVEL_WARN:     return "WARN";
        case PROJECTM_LOG_LEVEL_ERROR:       return "ERROR";
        case PROJECTM_LOG_LEVEL_FATAL:       return "FATAL";
    }
    return "UNKNOWN";
}

android_LogPriority androidPriority(projectm_log_level level) {
    switch (level) {
        case PROJECTM_LOG_LEVEL_TRACE:       return ANDROID_LOG_VERBOSE;
        case PROJECTM_LOG_LEVEL_DEBUG:       return ANDROID_LOG_DEBUG;
        case PROJECTM_LOG_LEVEL_INFO: return ANDROID_LOG_INFO;
        case PROJECTM_LOG_LEVEL_WARN:     return ANDROID_LOG_WARN;
        case PROJECTM_LOG_LEVEL_ERROR:       return ANDROID_LOG_ERROR;
        case PROJECTM_LOG_LEVEL_FATAL:       return ANDROID_LOG_FATAL;
        default:                             return ANDROID_LOG_INFO;
    }
}

void projectmLogCallback(const char* message, projectm_log_level level, void* /*userData*/) {
    if (!message) return;
    std::string formatted = std::string(levelName(level)) + ": " + message;

    __android_log_write(androidPriority(level), LIB_TAG, formatted.c_str());

    std::lock_guard<std::mutex> lock(g_log_mutex);
    if (g_log_buffer.size() >= kMaxLogEntries) {
        g_log_buffer.pop_front();
    }
    g_log_buffer.push_back(std::move(formatted));
}

// Maps the Kotlin-side min-level integer (1=TRACE..6=FATAL) onto the
// projectm_log_level enum. Out-of-range values clamp to WARNING.
projectm_log_level toProjectmLevel(int minLevel) {
    switch (minLevel) {
        case 1: return PROJECTM_LOG_LEVEL_TRACE;
        case 2: return PROJECTM_LOG_LEVEL_DEBUG;
        case 3: return PROJECTM_LOG_LEVEL_INFO;
        case 4: return PROJECTM_LOG_LEVEL_WARN;
        case 5: return PROJECTM_LOG_LEVEL_ERROR;
        case 6: return PROJECTM_LOG_LEVEL_FATAL;
        default: return PROJECTM_LOG_LEVEL_WARN;
    }
}

}  // namespace

extern "C" {

// --- Core lifecycle ---

JNIEXPORT jlong JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativeCreate(JNIEnv*, jobject) {
    auto handle = projectm_create();
    if (!handle) {
        LOGE("projectm_create() returned NULL — GL context may not be current");
        return 0;
    }
    LOGI("projectM instance created: %p", handle);
    return reinterpret_cast<jlong>(handle);
}

JNIEXPORT void JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativeDestroy(JNIEnv*, jobject, jlong handle) {
    if (handle != 0) {
        projectm_destroy(reinterpret_cast<projectm_handle>(handle));
        LOGI("projectM instance destroyed");
    }
}

// --- Rendering ---

JNIEXPORT void JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativeSetWindowSize(JNIEnv*, jobject,
        jlong handle, jint width, jint height) {
    projectm_set_window_size(reinterpret_cast<projectm_handle>(handle),
                             static_cast<size_t>(width),
                             static_cast<size_t>(height));
}

JNIEXPORT void JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativeRenderFrame(JNIEnv*, jobject, jlong handle) {
    projectm_opengl_render_frame(reinterpret_cast<projectm_handle>(handle));
}

// --- Audio ---

JNIEXPORT void JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativeAddPcmInt16(JNIEnv* env, jobject,
        jlong handle, jshortArray samples, jint count, jint channels) {
    // GetPrimitiveArrayCritical lets the VM hand us the backing array directly
    // (no copy) when it can, which GetShortArrayElements does not guarantee.
    // The critical region is tiny (a single synchronous projectm_pcm_add_int16
    // that only reads the buffer) so we honor the "no JNI calls / no blocking
    // while critical" rule. JNI_ABORT: we never write back.
    auto* buf = static_cast<jshort*>(env->GetPrimitiveArrayCritical(samples, nullptr));
    if (buf != nullptr) {
        projectm_pcm_add_int16(reinterpret_cast<projectm_handle>(handle),
                               buf, static_cast<unsigned int>(count),
                               static_cast<projectm_channels>(channels));
        env->ReleasePrimitiveArrayCritical(samples, buf, JNI_ABORT);
    }
}

// --- Parameters ---

JNIEXPORT void JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativeSetPresetDuration(JNIEnv*, jobject,
        jlong handle, jdouble seconds) {
    projectm_set_preset_duration(reinterpret_cast<projectm_handle>(handle), seconds);
}

JNIEXPORT void JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativeSetSoftCutDuration(JNIEnv*, jobject,
        jlong handle, jdouble seconds) {
    projectm_set_soft_cut_duration(reinterpret_cast<projectm_handle>(handle), seconds);
}

JNIEXPORT void JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativeSetHardCutEnabled(JNIEnv*, jobject,
        jlong handle, jboolean enabled) {
    projectm_set_hard_cut_enabled(reinterpret_cast<projectm_handle>(handle), enabled);
}

JNIEXPORT void JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativeSetBeatSensitivity(JNIEnv*, jobject,
        jlong handle, jfloat sensitivity) {
    projectm_set_beat_sensitivity(reinterpret_cast<projectm_handle>(handle), sensitivity);
}

JNIEXPORT void JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativeSetMeshSize(JNIEnv*, jobject,
        jlong handle, jint width, jint height) {
    projectm_set_mesh_size(reinterpret_cast<projectm_handle>(handle),
                           static_cast<size_t>(width),
                           static_cast<size_t>(height));
}

JNIEXPORT void JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativeSetFps(JNIEnv*, jobject,
        jlong handle, jint fps) {
    projectm_set_fps(reinterpret_cast<projectm_handle>(handle), fps);
}

JNIEXPORT void JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativeSetPresetLocked(JNIEnv*, jobject,
        jlong handle, jboolean locked) {
    projectm_set_preset_locked(reinterpret_cast<projectm_handle>(handle), locked);
}

JNIEXPORT void JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativeSetTextureSearchPaths(JNIEnv* env, jobject,
        jlong handle, jobjectArray paths) {
    if (handle == 0 || paths == nullptr) return;
    jsize n = env->GetArrayLength(paths);
    std::vector<std::string> owned;
    owned.reserve(n);
    std::vector<const char*> c_paths;
    c_paths.reserve(n);
    for (jsize i = 0; i < n; ++i) {
        auto jstr = static_cast<jstring>(env->GetObjectArrayElement(paths, i));
        if (!jstr) continue;
        const char* utf = env->GetStringUTFChars(jstr, nullptr);
        owned.emplace_back(utf);
        env->ReleaseStringUTFChars(jstr, utf);
        env->DeleteLocalRef(jstr);
        c_paths.push_back(owned.back().c_str());
    }
    projectm_set_texture_search_paths(reinterpret_cast<projectm_handle>(handle),
                                      c_paths.data(),
                                      c_paths.size());
    LOGI("Set %zu texture search path(s)", c_paths.size());
}

// --- Playlist ---

JNIEXPORT jlong JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativePlaylistCreate(JNIEnv*, jobject, jlong pmHandle) {
    auto playlist = projectm_playlist_create(reinterpret_cast<projectm_handle>(pmHandle));
    LOGI("Playlist created: %p", playlist);
    return reinterpret_cast<jlong>(playlist);
}

JNIEXPORT void JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativePlaylistDestroy(JNIEnv*, jobject, jlong plHandle) {
    if (plHandle != 0) {
        projectm_playlist_destroy(reinterpret_cast<projectm_playlist_handle>(plHandle));
    }
}

JNIEXPORT jint JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativePlaylistAddPath(JNIEnv* env, jobject,
        jlong plHandle, jstring path, jboolean recurse, jboolean allowDupes) {
    const char* pathStr = env->GetStringUTFChars(path, nullptr);
    auto count = projectm_playlist_add_path(
        reinterpret_cast<projectm_playlist_handle>(plHandle),
        pathStr, recurse, allowDupes);
    LOGI("Added %u presets from path: %s", count, pathStr);
    env->ReleaseStringUTFChars(path, pathStr);
    return static_cast<jint>(count);
}

JNIEXPORT void JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativePlaylistClear(JNIEnv*, jobject, jlong plHandle) {
    projectm_playlist_clear(reinterpret_cast<projectm_playlist_handle>(plHandle));
}

JNIEXPORT void JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativePlaylistSetShuffle(JNIEnv*, jobject,
        jlong plHandle, jboolean shuffle) {
    projectm_playlist_set_shuffle(reinterpret_cast<projectm_playlist_handle>(plHandle), shuffle);
}

JNIEXPORT jint JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativePlaylistNext(JNIEnv*, jobject,
        jlong plHandle, jboolean hardCut) {
    return static_cast<jint>(projectm_playlist_play_next(
        reinterpret_cast<projectm_playlist_handle>(plHandle), hardCut));
}

JNIEXPORT jint JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativePlaylistPrevious(JNIEnv*, jobject,
        jlong plHandle, jboolean hardCut) {
    return static_cast<jint>(projectm_playlist_play_previous(
        reinterpret_cast<projectm_playlist_handle>(plHandle), hardCut));
}

JNIEXPORT jint JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativePlaylistSize(JNIEnv*, jobject, jlong plHandle) {
    return static_cast<jint>(projectm_playlist_size(
        reinterpret_cast<projectm_playlist_handle>(plHandle)));
}

JNIEXPORT jint JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativePlaylistGetPosition(JNIEnv*, jobject,
        jlong plHandle) {
    return static_cast<jint>(projectm_playlist_get_position(
        reinterpret_cast<projectm_playlist_handle>(plHandle)));
}

JNIEXPORT jint JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativePlaylistSetPosition(JNIEnv*, jobject,
        jlong plHandle, jint position, jboolean hardCut) {
    return static_cast<jint>(projectm_playlist_set_position(
        reinterpret_cast<projectm_playlist_handle>(plHandle),
        static_cast<uint32_t>(position), hardCut));
}

JNIEXPORT jboolean JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativePlaylistRemove(JNIEnv*, jobject,
        jlong plHandle, jint index) {
    return static_cast<jboolean>(projectm_playlist_remove_preset(
        reinterpret_cast<projectm_playlist_handle>(plHandle),
        static_cast<uint32_t>(index)));
}

JNIEXPORT jstring JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativePlaylistGetItem(JNIEnv* env, jobject,
        jlong plHandle, jint index) {
    char* item = projectm_playlist_item(
        reinterpret_cast<projectm_playlist_handle>(plHandle),
        static_cast<uint32_t>(index));
    if (!item) return nullptr;
    jstring result = env->NewStringUTF(item);
    projectm_playlist_free_string(item);
    return result;
}

// ----------------------------------------------------------------------------
// Log bridge JNI entry points
// ----------------------------------------------------------------------------

/**
 * Install libprojectM's log callback + set the minimum level. Idempotent —
 * re-registering the callback is a no-op, but the level is updated each call
 * so capture tools can tighten/loosen verbosity without rebuilding.
 */
JNIEXPORT void JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativeInstallLogCallback(JNIEnv*, jobject,
        jint minLevel) {
    projectm_log_level level = toProjectmLevel(static_cast<int>(minLevel));
    projectm_set_log_level(level, /*current_thread_only=*/false);
    if (!g_callback_installed) {
        projectm_set_log_callback(&projectmLogCallback,
                                  /*current_thread_only=*/false,
                                  /*user_data=*/nullptr);
        g_callback_installed = true;
        LOGI("libprojectM log callback installed (min level=%s)", levelName(level));
    } else {
        LOGI("libprojectM log level updated (%s)", levelName(level));
    }
}

/**
 * Drain the in-process ring buffer of captured stderr lines.
 */
JNIEXPORT jobjectArray JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativeDrainLogs(JNIEnv* env, jobject) {
    std::deque<std::string> snapshot;
    {
        std::lock_guard<std::mutex> lock(g_log_mutex);
        snapshot.swap(g_log_buffer);
    }
    jclass stringClass = env->FindClass("java/lang/String");
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(snapshot.size()), stringClass, nullptr);
    for (size_t i = 0; i < snapshot.size(); ++i) {
        jstring s = env->NewStringUTF(snapshot[i].c_str());
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), s);
        env->DeleteLocalRef(s);
    }
    return arr;
}

/**
 * Return libprojectM's version string (exported as of 4.x). Useful for
 * deciding whether to ship a newer binary.
 */
JNIEXPORT jstring JNICALL
Java_com_sendspin_projectm_ProjectMBridge_nativeGetProjectMVersion(JNIEnv* env, jobject) {
    const char* v = projectm_get_version_string();
    return env->NewStringUTF(v ? v : "unknown");
}

} // extern "C"
