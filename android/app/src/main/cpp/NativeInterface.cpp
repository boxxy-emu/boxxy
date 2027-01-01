#include <vector>
#include <jni.h>
#include <android/native_window_jni.h>
#include <android/log.h>
#include <string>
#include <unistd.h>
#define SDL_MAIN_HANDLED
#include <SDL3/SDL.h>
#include <SDL3/SDL_main.h>
#include "xemu_android.h"
#include "xemu_hud_stub.h"

#define LOG_TAG "xemu-android"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

static std::string jstringToString(JNIEnv* env, jstring jstr) {
    if (!jstr) return "";
    const char* chars = env->GetStringUTFChars(jstr, nullptr);
    std::string s(chars);
    env->ReleaseStringUTFChars(jstr, chars);
    return s;
}

extern "C" {

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_startEmulation(
    JNIEnv *env, jclass clazz, jobject surface,
    jstring configPath, jstring mcpxPath, jstring biosPath,
    jstring hddPath, jstring isoPath, jstring renderer,
    jstring hookLibDir, jstring driverDir, jstring driverName) {

    LOGI("NativeInterface.startEmulation called");
    // SDL_SetMainReady() tells SDL that app init is complete without SDLActivity.
    SDL_SetMainReady();

    std::string c_config       = jstringToString(env, configPath);
    std::string c_mcpx         = jstringToString(env, mcpxPath);
    std::string c_bios         = jstringToString(env, biosPath);
    std::string c_hdd          = jstringToString(env, hddPath);
    std::string c_iso          = jstringToString(env, isoPath);
    std::string c_renderer     = jstringToString(env, renderer);
    std::string c_hook_lib_dir = jstringToString(env, hookLibDir);
    std::string c_driver_dir   = jstringToString(env, driverDir);
    std::string c_driver_name  = jstringToString(env, driverName);

    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    if (!window) {
        LOGI("Failed to obtain ANativeWindow.");
        return;
    }

    LOGI("Starting xemu with System Files:");
    LOGI("  Config:   %s", c_config.c_str());
    LOGI("  MCPX:     %s", c_mcpx.c_str());
    LOGI("  BIOS:     %s", c_bios.c_str());
    LOGI("  HDD:      %s", c_hdd.c_str());
    LOGI("  ISO:      %s", c_iso.empty() ? "(none)" : c_iso.c_str());
    LOGI("  Renderer: %s", c_renderer.empty() ? "(default)" : c_renderer.c_str());
    LOGI("  Driver:   %s/%s", c_driver_dir.empty() ? "(system)" : c_driver_dir.c_str(),
                               c_driver_name.empty() ? "" : c_driver_name.c_str());

    xemu_android_start(
        c_config.c_str(),
        c_mcpx.c_str(),
        c_bios.c_str(),
        c_hdd.c_str(),
        c_iso.c_str(),
        c_renderer.empty() ? nullptr : c_renderer.c_str(),
        c_hook_lib_dir.empty() ? nullptr : c_hook_lib_dir.c_str(),
        c_driver_dir.empty() ? nullptr : c_driver_dir.c_str(),
        c_driver_name.empty() ? nullptr : c_driver_name.c_str(),
        window
    );
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_stopEmulation(JNIEnv *env, jclass clazz) {
    xemu_android_stop();
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_pauseEmulation(JNIEnv *env, jclass clazz) {
    xemu_android_vm_pause();
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_resumeEmulation(JNIEnv *env, jclass clazz) {
    xemu_android_vm_resume();
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_flushBlockDevices(JNIEnv *env, jclass clazz) {
    xemu_android_flush_block_devices();
}

JNIEXPORT jint JNICALL
Java_com_boxxy_NativeInterface_getRenderedFrameCount(JNIEnv *env, jclass clazz) {
    return xemu_android_get_rendered_frame_count();
}

JNIEXPORT jint JNICALL
Java_com_boxxy_NativeInterface_getWorstFrameTimeMs(JNIEnv *env, jclass clazz) {
    return xemu_android_get_worst_frame_time_ms();
}

JNIEXPORT jint JNICALL
Java_com_boxxy_NativeInterface_getSlowFrameCount(JNIEnv *env, jclass clazz) {
    return xemu_android_get_slow_frame_count();
}

JNIEXPORT jint JNICALL
Java_com_boxxy_NativeInterface_getCompiledShaderCount(JNIEnv *env, jclass clazz) {
    return xemu_android_get_compiled_shader_count();
}

JNIEXPORT jlong JNICALL
Java_com_boxxy_NativeInterface_getMsSinceShaderCompile(JNIEnv *env, jclass clazz) {
    return xemu_android_ms_since_shader_compile();
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_setSurface(JNIEnv *env, jclass clazz, jobject surface) {
    if (surface == nullptr) {
        xemu_android_surface_destroyed();
    } else {
        ANativeWindow *window = ANativeWindow_fromSurface(env, surface);
        if (!window) {
            LOGI("setSurface: ANativeWindow_fromSurface returned null");
            return;
        }
        xemu_android_surface_created(window);
    }
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_sendButtonDown(JNIEnv *env, jclass clazz, jint mask) {
    xemu_android_set_button((uint32_t)mask, 1);
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_sendButtonUp(JNIEnv *env, jclass clazz, jint mask) {
    xemu_android_set_button((uint32_t)mask, 0);
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_sendAxis(JNIEnv *env, jclass clazz, jint axis, jint value) {
    xemu_android_set_axis(axis, (int16_t)value);
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_requestExit(JNIEnv *env, jclass clazz) {
    xemu_android_request_exit();
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_setAspectRatio(JNIEnv *env, jclass clazz, jint ratio) {
    xemu_hud_set_aspect_ratio((int)ratio);
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_setBrightness(JNIEnv *env, jclass clazz, jint percent) {
    xemu_hud_set_brightness((int)percent);
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_setFilterNearest(JNIEnv *env, jclass clazz, jboolean nearest) {
    xemu_hud_set_filter_nearest((bool)nearest);
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_setAccurateMemoryOrdering(JNIEnv *env, jclass clazz,
                                                       jboolean enabled) {
    xemu_android_set_accurate_mem_ordering((bool)enabled);
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_setLdapr(JNIEnv *env, jclass clazz,
                                        jboolean enabled) {
    xemu_android_set_ldapr((bool)enabled);
}

JNIEXPORT jboolean JNICALL
Java_com_boxxy_NativeInterface_isInputReady(JNIEnv *env, jclass clazz) {
    return xemu_android_input_ready() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_setFastBoot(JNIEnv *env, jclass clazz,
                                           jboolean enabled) {
    xemu_android_set_fast_boot((bool)enabled);
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_setAsyncShaders(JNIEnv *env, jclass clazz,
                                               jboolean enabled) {
    xemu_android_set_async_shaders((bool)enabled);
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_setShaderRecipes(JNIEnv *env, jclass clazz,
                                                jstring game, jstring build) {
    xemu_android_set_shader_recipes(jstringToString(env, game).c_str(),
                                    jstringToString(env, build).c_str());
}

JNIEXPORT jint JNICALL
Java_com_boxxy_NativeInterface_getShaderPrepareProgress(JNIEnv *env, jclass clazz) {
    return xemu_android_shader_prepare_progress();
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_skipShaderPrepare(JNIEnv *env, jclass clazz) {
    xemu_android_skip_shader_prepare();
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_setWidescreen(JNIEnv *env, jclass clazz,
                                             jboolean enabled) {
    xemu_android_set_widescreen((bool)enabled);
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_setWidescreenLive(JNIEnv *env, jclass clazz,
                                                 jboolean enabled) {
    xemu_android_set_widescreen_live((bool)enabled);
}

JNIEXPORT jboolean JNICALL
Java_com_boxxy_NativeInterface_isWidescreen(JNIEnv *env, jclass clazz) {
    return xemu_android_widescreen_enabled();
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_setX87Rounding(JNIEnv *env, jclass clazz,
                                              jboolean enabled) {
    xemu_android_set_x87_rounding((bool)enabled);
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_setSurfaceScale(JNIEnv *env, jclass clazz, jint scale) {
    xemu_android_set_surface_scale((unsigned int)scale);
}

/*
 * Returns null on success, or the reason it failed.
 *
 * Reporting the outcome through the return value rather than a separate getter
 * keeps it to one call, so there is no window in which another save could
 * overwrite the stored message before it is read.
 */
JNIEXPORT jstring JNICALL
Java_com_boxxy_NativeInterface_saveState(JNIEnv *env, jclass clazz, jstring name) {
    std::string s = jstringToString(env, name);
    if (xemu_android_save_state(s.c_str())) {
        return nullptr;
    }
    return env->NewStringUTF(xemu_android_last_state_error());
}

/* Game companions: copy guest RAM into [out] (a direct ByteBuffer), from
 * [addr].  False outside RAM or before the machine exists. */
JNIEXPORT jboolean JNICALL
Java_com_boxxy_NativeInterface_readGuestRam(JNIEnv *env, jclass clazz, jlong addr, jobject out, jint len) {
    void *dst = env->GetDirectBufferAddress(out);
    if (!dst || len < 0 || env->GetDirectBufferCapacity(out) < len) {
        return JNI_FALSE;
    }
    return xemu_android_guest_ram_read((uint64_t)addr, dst, (uint64_t)len) ? JNI_TRUE : JNI_FALSE;
}

/* Game mods: patch guest memory at virtual address [va] (xemu_android_patch_guest).
 * [current], if not null, gets the bytes that were there.  Blocks up to 2 s. */
JNIEXPORT jint JNICALL
Java_com_boxxy_NativeInterface_patchGuest(JNIEnv *env, jclass clazz, jlong va, jbyteArray expect,
                                          jbyteArray bytes, jboolean checkOnly, jbyteArray current) {
    jsize len = env->GetArrayLength(bytes);
    if (len <= 0 || env->GetArrayLength(expect) != len ||
        (current && env->GetArrayLength(current) < len)) {
        return XEMU_PATCH_UNAVAILABLE;
    }
    jbyte *e = env->GetByteArrayElements(expect, nullptr);
    jbyte *b = env->GetByteArrayElements(bytes, nullptr);
    uint8_t cur[4096];
    int r = xemu_android_patch_guest((uint64_t)va, (const uint8_t *)e, (const uint8_t *)b,
                                     (uint32_t)len, checkOnly, len <= 4096 ? cur : nullptr);
    env->ReleaseByteArrayElements(expect, e, JNI_ABORT);
    env->ReleaseByteArrayElements(bytes, b, JNI_ABORT);
    if (current && len <= 4096) {
        env->SetByteArrayRegion(current, 0, len, (const jbyte *)cur);
    }
    return r;
}

/* One of a mod's images (nv2a_add_texture_replacement); before emulation
 * starts.  [rects] has four numbers for each part of it to use. */
extern "C" bool nv2a_add_texture_replacement(unsigned int color_format, unsigned int width,
                                             unsigned int height, uint64_t hash, unsigned int scale,
                                             const int *rects, int num_rects,
                                             const uint8_t *pixels, size_t size);

JNIEXPORT jboolean JNICALL
Java_com_boxxy_NativeInterface_addTexture(JNIEnv *env, jclass clazz, jint format, jint width,
                                          jint height, jlong hash, jint scale, jintArray rects,
                                          jbyteArray pixels) {
    std::vector<jint> r(env->GetArrayLength(rects));
    std::vector<jbyte> p(env->GetArrayLength(pixels));
    env->GetIntArrayRegion(rects, 0, (jsize)r.size(), r.data());
    env->GetByteArrayRegion(pixels, 0, (jsize)p.size(), p.data());
    if (width <= 0 || height <= 0 || scale <= 0 || r.size() % 4) {
        return false;
    }
    return nv2a_add_texture_replacement(format, width, height, (uint64_t)hash, scale, r.data(),
                                        (int)(r.size() / 4), (const uint8_t *)p.data(), p.size());
}

/* One of the game's textures to sharpen; before emulation starts. */
extern "C" bool nv2a_add_texture_sharpening(unsigned int color_format, unsigned int width,
                                            unsigned int height, uint64_t hash, bool marks);

JNIEXPORT jboolean JNICALL
Java_com_boxxy_NativeInterface_sharpenTexture(JNIEnv *env, jclass clazz, jint format, jint width,
                                              jint height, jlong hash, jboolean marks) {
    return width > 0 && height > 0 &&
           nv2a_add_texture_sharpening(format, width, height, (uint64_t)hash, marks);
}

/* The game's mods, for when a save state is loaded (xemu_android_set_mods).
 * One element per patch; [original] and [patched] hold all their bytes, end
 * to end. */
JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_setMods(JNIEnv *env, jclass clazz, jintArray mod, jbooleanArray on,
                                       jlongArray va, jintArray len, jbyteArray original,
                                       jbyteArray patched) {
    jsize n = env->GetArrayLength(va);
    jsize total = env->GetArrayLength(original);
    if (env->GetArrayLength(mod) != n || env->GetArrayLength(on) != n ||
        env->GetArrayLength(len) != n || env->GetArrayLength(patched) != total) {
        return;
    }
    std::vector<jint> mods(n), lens(n);
    std::vector<jboolean> ons(n);
    std::vector<jlong> vas(n);
    std::vector<jbyte> from(total), to(total);
    env->GetIntArrayRegion(mod, 0, n, mods.data());
    env->GetIntArrayRegion(len, 0, n, lens.data());
    env->GetBooleanArrayRegion(on, 0, n, ons.data());
    env->GetLongArrayRegion(va, 0, n, vas.data());
    env->GetByteArrayRegion(original, 0, total, from.data());
    env->GetByteArrayRegion(patched, 0, total, to.data());

    std::vector<XemuModPatch> patches(n);
    jsize at = 0;
    for (jsize i = 0; i < n; i++) {
        if (lens[i] <= 0 || lens[i] > XEMU_PATCH_MAX || lens[i] > total - at) {
            return;
        }
        patches[i].va = (uint64_t)vas[i];
        patches[i].len = (uint32_t)lens[i];
        patches[i].mod = mods[i];
        patches[i].on = ons[i];
        patches[i].original = (const uint8_t *)from.data() + at;
        patches[i].patched = (const uint8_t *)to.data() + at;
        at += lens[i];
    }
    xemu_android_set_mods(patches.data(), n);
}

/* Diagnostics (debuggable builds only): guest physical memory. */
JNIEXPORT jbyteArray JNICALL
Java_com_boxxy_NativeInterface_debugReadPhys(JNIEnv *env, jclass clazz, jlong addr, jint len) {
    if (len <= 0 || len > (64 << 20)) {
        return nullptr;
    }
    jbyteArray out = env->NewByteArray(len);
    if (!out) {
        return nullptr;
    }
    jbyte *buf = env->GetByteArrayElements(out, nullptr);
    xemu_android_debug_read_phys((uint64_t)addr, buf, (uint64_t)len);
    env->ReleaseByteArrayElements(out, buf, 0);
    return out;
}

/* Returns null on success, or the reason it failed. */
JNIEXPORT jstring JNICALL
Java_com_boxxy_NativeInterface_loadState(JNIEnv *env, jclass clazz, jstring name,
                                         jboolean keepPlace) {
    std::string s = jstringToString(env, name);
    if (xemu_android_load_state(s.c_str(), (bool)keepPlace)) {
        return nullptr;
    }
    return env->NewStringUTF(xemu_android_last_state_error());
}

/* Returns null on success, or the reason it failed. */
JNIEXPORT jstring JNICALL
Java_com_boxxy_NativeInterface_undoLoad(JNIEnv *env, jclass clazz) {
    if (xemu_android_undo_load()) {
        return nullptr;
    }
    return env->NewStringUTF(xemu_android_last_state_error());
}

JNIEXPORT jint JNICALL
Java_com_boxxy_NativeInterface_getUndoState(JNIEnv *env, jclass clazz) {
    return xemu_android_undo_state();
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_dropUndo(JNIEnv *env, jclass clazz) {
    xemu_android_undo_drop();
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_pruneStates(JNIEnv *env, jclass clazz) {
    xemu_android_prune_states();
}

/* Returns null on success, or the reason it failed. */
JNIEXPORT jstring JNICALL
Java_com_boxxy_NativeInterface_deleteState(JNIEnv *env, jclass clazz, jstring name) {
    std::string s = jstringToString(env, name);
    if (xemu_android_delete_state(s.c_str())) {
        return nullptr;
    }
    return env->NewStringUTF(xemu_android_last_state_error());
}

JNIEXPORT jintArray JNICALL
Java_com_boxxy_NativeInterface_getRumble(JNIEnv *env, jclass clazz) {
    uint16_t l = 0, r = 0;
    xemu_android_get_rumble(&l, &r);
    jintArray result = env->NewIntArray(2);
    jint vals[2] = { (jint)l, (jint)r };
    env->SetIntArrayRegion(result, 0, 2, vals);
    return result;
}

JNIEXPORT jintArray JNICALL
Java_com_boxxy_NativeInterface_getFrameTimeHistory(JNIEnv *env, jclass clazz) {
    int buf[60];
    int count = 0;
    xemu_android_get_frame_time_history(buf, 60, &count);
    jintArray result = env->NewIntArray(count);
    if (count > 0) {
        env->SetIntArrayRegion(result, 0, count, (jint *)buf);
    }
    return result;
}

JNIEXPORT jint JNICALL
Java_com_boxxy_NativeInterface_getPgraphSyncWaitMs(JNIEnv *env, jclass clazz) {
    return (jint)xemu_android_get_pgraph_sync_wait_ms();
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_setHrtf(JNIEnv *env, jclass clazz,
                                      jboolean enabled) {
    xemu_android_set_hrtf((bool)enabled);
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_startBenchmark(JNIEnv *env, jclass clazz,
                                             jint frames) {
    xemu_android_benchmark_start((int)frames);
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_setResumeLaunch(JNIEnv *env, jclass clazz,
                                              jboolean resume) {
    xemu_android_set_resume_launch((bool)resume);
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_setSkipBootAnim(JNIEnv *env, jclass clazz,
                                              jboolean enabled) {
    xemu_android_set_skip_boot_anim((bool)enabled);
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_setNetwork(JNIEnv *env, jclass clazz,
                                         jboolean enabled, jstring dns) {
    const char *d = dns ? env->GetStringUTFChars(dns, nullptr) : nullptr;
    xemu_android_set_network((bool)enabled, d);
    if (d) {
        env->ReleaseStringUTFChars(dns, d);
    }
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_setNetForward(JNIEnv *env, jclass clazz,
                                            jint host_port, jint guest_port) {
    xemu_android_set_net_forward((int)host_port, (int)guest_port);
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_setDnsRedirect(JNIEnv *env, jclass clazz, jint port) {
    xemu_android_set_dns_redirect((int)port);
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_setEjectOnReset(JNIEnv *env, jclass clazz, jboolean enabled) {
    xemu_android_set_eject_on_reset(enabled);
}

JNIEXPORT jstring JNICALL
Java_com_boxxy_NativeInterface_getXboxLiveStatus(JNIEnv *env, jclass clazz) {
    char buf[128];
    xemu_xboxlive_status(buf, sizeof(buf));
    return env->NewStringUTF(buf);
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_setVoiceWorkers(JNIEnv *env, jclass clazz,
                                              jint n) {
    xemu_android_set_voice_workers((int)n);
}

JNIEXPORT void JNICALL
Java_com_boxxy_NativeInterface_frameprofMark(JNIEnv *env, jclass clazz,
                                            jboolean starting) {
    xemu_android_frameprof_mark(starting ? 1 : 0);
}

JNIEXPORT jobjectArray JNICALL
Java_com_boxxy_NativeInterface_listStates(JNIEnv *env, jclass clazz) {
    char **names = nullptr;
    int n = xemu_android_list_states(&names);

    jclass stringClass = env->FindClass("java/lang/String");
    jobjectArray result = env->NewObjectArray(n, stringClass, nullptr);
    for (int i = 0; i < n; i++) {
        jstring jstr = env->NewStringUTF(names[i] ? names[i] : "");
        env->SetObjectArrayElement(result, i, jstr);
        env->DeleteLocalRef(jstr);
    }
    xemu_android_free_state_names(names, n);
    return result;
}

} // extern "C"
