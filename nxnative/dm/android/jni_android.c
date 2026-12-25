// Android port: the app's adapter (the :play process). One libdmhost.so per game (build.py --play): the
// neutral core (front_android.c) statically linked with this file, so the JNI surface and the host travel
// together and the linker never resolves between two of the player's games. Java (com.nx.android.game.Native)
// hands over the Surface, raw input as snapshots (front_input.h's plain-data entries — a plain Activity has
// no AInputQueue), the lifecycle and the start parameters; the core answers exactly as it does for the
// NativeActivity APK. There are no APK assets for the game here: the gamepad's theme and the overlay's font
// come from the pack's own folder (overlay_theme.c's file fallback). The app's own Compose layer over the
// surface is the assistant only — the core draws the gamepad and every panel itself.
//
// The JNI surface is small on purpose: start / setSurface / motion / key / lifecycle / the audio routing.
// The game's settings are files (the app writes settings.txt and env.txt rows before the start); the
// in-game panels are the core's own.
#include "dm.h"
#include "front_input.h"
#include "jni_android.h"   // B route: dm_java_event, dm_java_input, pad/window/lifecycle entries, DM_FRONT_CAPS_* (after front_input.h: its DM_FRONT_CAPS_EXTERNAL enum must be declared first)
#include <android/input.h>
#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <android/log.h>
#include <string.h>

extern void dm_audio_route_device(int32_t id);   // hle_audio.c: the live output streams move to that device at once
extern int32_t dm_aaudio_get_device(void);       // audiotoolbox_aaudio.c: the output device in force (0 = the system's own)
extern void dm_perf_game_mode(int mode);         // perf_android.c: the Android game mode (2 = performance) picks the pacing policy

// ---- Route A (7-tab drawer): the new JNI entries' backends. They live in B route's files
// (front_player.c, dm_framegen.c, hle_cheats.c, gfx_vk_present.c); dm_java_event and the pad /
// window / lifecycle entries now come from jni_android.h (included above, after front_input.h —
// the order matters: front_input.h's DM_FRONT_CAPS_EXTERNAL enum must be declared first).
// The declarations below are the ones no header covers (dm_menu_*, dm_present_sample,
// dm_fg_*, dm_cheats_*).
int dm_java_input(const dm_java_event *e);   // one event into the game (1 consumed, as handle_event returns)
int dm_menu_get(int what);   // front_player.c: the menu rows' current values (0 overlay, 1 opacity, 2 rumble, 4 docked, 5 super resolution, 6 fill screen, 7 sharpness)
void dm_menu_overlay_set(int); void dm_menu_opacity_set(int); void dm_menu_rumble_set(int);
void dm_menu_sr_set(int); void dm_menu_stretch_set(int); void dm_menu_sharp_set(int);
void dm_menu_mode_set(int); void dm_menu_edit_open(void);
void dm_present_sample(uint64_t out[5]);   // gfx_vk_present.c: the performance HUD's counters
char *dm_menu_saves(void); void dm_menu_export(void); int dm_menu_import(const char *name);
int dm_menu_export_note(char *out, int cap); int dm_menu_state(void);
char *dm_pad_layout_json(void);
void dm_pad_mapping_set(const char *spec);
void dm_pad_release_all(void);
void dm_pad_prefs(int shown, int opacity);
void dm_pad_devices(int count);
void dm_pad_input(uint64_t buttons, int32_t lx, int32_t ly, int32_t rx, int32_t ry,
                  const int32_t *ids, const float *xs, const float *ys, int n);
void dm_pad_layout_set(int ctl, float x, float y, float size);
void dm_pad_layout_reset(void);
void dm_pad_layout_save(void);
void dm_app_hold(int on);
char *dm_text_request_json(void);
void dm_text_result(int ok, const char *text);
void dm_fg_set(int on, int multiplier, int target_rate, int flow_pct);
int dm_fg_status(char *buf, int n);
int dm_cheats_count(void);
int dm_cheats_row(int i, const char **name, int *on, const char **why);
const char *dm_cheats_build(void);
int dm_cheats_set(int i, int on);
int dm_cheats_open(const char *dir);
void dm_cheats_close(void);

static int jx(JNIEnv *E) { if (!(*E)->ExceptionCheck(E)) return 0; (*E)->ExceptionClear(E); return 1; }

// The launcher's env rows (KEY=VALUE; the frame rate pin, the GPU's clock, the motion switches) go in before
// the host's own env.txt read — the pack's own rows win, the launcher's are the defaults it started with.
static void start_env(JNIEnv *E, jobjectArray rows) {
    if (!rows) return;
    jsize n = (*E)->GetArrayLength(E, rows);
    for (jsize k = 0; k < n; k++) {
        jstring row = (jstring)(*E)->GetObjectArrayElement(E, rows, k);
        const char *r = row ? (*E)->GetStringUTFChars(E, row, NULL) : NULL;
        if (r) { char key[128] = {0}; const char *eq = strchr(r, '='); if (eq && (size_t)(eq - r) < sizeof key) { memcpy(key, r, (size_t)(eq - r)); setenv(key, eq + 1, 1); } }
        if (r) (*E)->ReleaseStringUTFChars(E, row, r);
        if (row) (*E)->DeleteLocalRef(E, row);
    }
}

JNIEXPORT jboolean JNICALL
Java_com_nx_android_game_Native_start(JNIEnv *E, jclass c, jstring pack, jstring internal, jstring title_id, jint dpi,
                                      jobjectArray env, jobject ctx) {
    (void)c;
    // 存档与临时目录按游戏分开：title id 进环境，dm_front_boot 的 DM_SAVE/DM_TEMP 子目录用它（settings.tsv 的
    // DM_GAME_ID 行说的就是它）。上游的 NativeActivity 一包一游戏，没有这个 env，那里的存档就是平铺的。
    if (title_id) { const char *t = (*E)->GetStringUTFChars(E, title_id, NULL);
                    if (t) { setenv("DM_GAME_ID", t, 1); (*E)->ReleaseStringUTFChars(E, title_id, t); } }
    start_env(E, env);
    const char *p = pack ? (*E)->GetStringUTFChars(E, pack, NULL) : NULL;
    const char *i = internal ? (*E)->GetStringUTFChars(E, internal, NULL) : NULL;
    if (!p || !i) { if ((*E)->ExceptionCheck(E)) (*E)->ExceptionClear(E); LOG("[RED] [adapter] start without the pack or the app folder"); return JNI_FALSE; }
    // the hosting context: the activity object (Java callbacks: the audio menu, the IME's readKeyboard) and
    // its assets; the VM from the environment; the platform's SDK level for the storage-permission checks
    JavaVM *vm = NULL; if ((*E)->GetJavaVM(E, &vm) != JNI_OK) { if (p) (*E)->ReleaseStringUTFChars(E, pack, p); return JNI_FALSE; }
    jobject assets_obj = NULL; AAssetManager *assets = NULL;
    jclass cc = (*E)->GetObjectClass(E, ctx);
    jmethodID ga = cc ? (*E)->GetMethodID(E, cc, "getAssets", "()Landroid/content/res/AssetManager;") : NULL;
    if (ga && !jx(E)) assets_obj = (*E)->CallObjectMethod(E, ctx, ga);
    if ((*E)->ExceptionCheck(E)) (*E)->ExceptionClear(E);
    if (assets_obj) assets = AAssetManager_fromJava(E, assets_obj);
    if (assets_obj) (*E)->DeleteLocalRef(E, assets_obj);
    if (cc) (*E)->DeleteLocalRef(E, cc);
    int32_t sdk = 0; { jclass v = (*E)->FindClass(E, "android/os/Build$VERSION");
        jfieldID f = v ? (*E)->GetStaticFieldID(E, v, "SDK_INT", "I") : NULL;
        if (f && !jx(E)) sdk = (*E)->GetStaticIntField(E, v, f); if (v) (*E)->DeleteLocalRef(E, v); }
    int rc = dm_front_boot(p, i, dpi, sdk, vm, E, ctx, assets);
    if (p) (*E)->ReleaseStringUTFChars(E, pack, p);
    if (i) (*E)->ReleaseStringUTFChars(E, internal, i);
    return rc == 0 ? JNI_TRUE : JNI_FALSE;   // non-zero: the save import asked to end — Java finishes without starting
}

// The Surface is here (the reference passes over: held until the surface is gone).
static ANativeWindow *g_held;

JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_setSurface(JNIEnv *E, jclass c, jobject surface) {
    (void)c;
    if (g_held) { dm_front_window_destroyed(); ANativeWindow_release(g_held); g_held = NULL; }
    if (!surface) return;
    ANativeWindow *w = ANativeWindow_fromSurface(E, surface);   // our reference; the window itself passes over owned
    if (!w) { if ((*E)->ExceptionCheck(E)) (*E)->ExceptionClear(E); dm_front_window_destroyed(); return; }
    g_held = w;
    dm_front_window_created(w);
}

// The external display (a wired one: the tablet's USB-C in DP alt mode, a dock). The app's presentation hands
// over its Surface: the game is drawn there and the phone becomes the gamepad. A null Surface means the display
// is gone: the game goes back to the phone's window. The reference passes over owned, as setSurface's does.
JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_externalSurface(JNIEnv *E, jclass c, jobject surface) {
    (void)c;
    if (!surface) { dm_front_external_window(NULL); return; }
    ANativeWindow *w = ANativeWindow_fromSurface(E, surface);
    if (!w) { if ((*E)->ExceptionCheck(E)) (*E)->ExceptionClear(E); dm_front_external_window(NULL); return; }
    dm_front_external_window(w);
}

JNIEXPORT jboolean JNICALL
Java_com_nx_android_game_Native_motion(JNIEnv *E, jclass c, jint source, jint device, jint action, jintArray ids, jfloatArray xs, jfloatArray ys, jfloatArray axis) {
    (void)c;
    jint n = ids ? (*E)->GetArrayLength(E, ids) : 0;
    jint ni = xs ? (*E)->GetArrayLength(E, xs) : 0, ny = ys ? (*E)->GetArrayLength(E, ys) : 0;
    if (ni < n) n = ni; if (ny < n) n = ny; if (n > 16) n = 16;
    jint *idv = n && ids ? (*E)->GetIntArrayElements(E, ids, NULL) : NULL;
    jfloat *xv = n && xs ? (*E)->GetFloatArrayElements(E, xs, NULL) : NULL, *yv = n && ys ? (*E)->GetFloatArrayElements(E, ys, NULL) : NULL;
    jboolean consumed;
    if ((source & AINPUT_SOURCE_TOUCHSCREEN) == AINPUT_SOURCE_TOUCHSCREEN) {
        dm_front_pointer p[16];
        for (jint k = 0; k < n; k++) { p[k].id = idv ? idv[k] : 0; p[k].x = xv ? xv[k] : 0; p[k].y = yv ? yv[k] : 0; }
        consumed = dm_front_pointers(source, device, action & AMOTION_EVENT_ACTION_MASK,
                                     (int32_t)(action >> AMOTION_EVENT_ACTION_POINTER_INDEX_SHIFT), p, (int)n) ? JNI_TRUE : JNI_FALSE;
    } else {   // a controller's axes (the Java side carries X Y Z RZ LTRIGGER RTRIGGER HAT_X HAT_Y then BRAKE GAS RX RY)
        jfloat *av = axis && (*E)->GetArrayLength(E, axis) >= 10 ? (*E)->GetFloatArrayElements(E, axis, NULL) : NULL;
        float a[8] = {0};
        if (av) { for (int k = 0; k < 8; k++) a[k] = av[k];
                  if (a[4] == 0) a[4] = av[8]; if (a[5] == 0) a[5] = av[9];   // BRAKE/GAS stand in for the triggers when they read zero
                  (*E)->ReleaseFloatArrayElements(E, axis, av, JNI_ABORT); }
        consumed = dm_front_axes(source, device, a) ? JNI_TRUE : JNI_FALSE;
    }
    if (idv) (*E)->ReleaseIntArrayElements(E, ids, idv, JNI_ABORT);
    if (xv) (*E)->ReleaseFloatArrayElements(E, xs, xv, JNI_ABORT);
    if (yv) (*E)->ReleaseFloatArrayElements(E, ys, yv, JNI_ABORT);
    return consumed;
}

JNIEXPORT jboolean JNICALL
Java_com_nx_android_game_Native_key(JNIEnv *E, jclass c, jint device, jint source, jint code, jint action, jint meta, jint repeat) {
    (void)E; (void)c;
    return dm_front_key(source, device, code, action, repeat, meta) ? JNI_TRUE : JNI_FALSE;
}

// The activity's lifecycle (0 pause, 1 resume, 2 window focus, 3 window unfocus — GameActivity's own numbering).
JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_lifecycle(JNIEnv *E, jclass c, jint ev) {
    (void)E; (void)c;
    if (ev == 0) dm_front_pause();
    else if (ev == 1) dm_front_resume();
    else dm_front_focus(ev == 2 ? 1 : 2);
}

// The audio output the player picked in the host menu's own dialog (openAudioMenu on the activity): the live
// output streams move to that device at once. 0 = the system's own choice.
JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_audioSet(JNIEnv *E, jclass c, jint id) {
    (void)E; (void)c;
    dm_audio_route_device(id);
}
JNIEXPORT jint JNICALL
Java_com_nx_android_game_Native_audioGet(JNIEnv *E, jclass c) {
    (void)E; (void)c;
    return dm_aaudio_get_device();
}

// The system's game mode (2 = performance): the pacing policy lets the game's own timing speak in that mode.
JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_perfGameMode(JNIEnv *E, jclass c, jint mode) {
    (void)E; (void)c;
    dm_perf_game_mode(mode);
}

// The front end's capabilities: the app asks right after loading the host. A host built with an older front has no such entry (the call raises
// UnsatisfiedLinkError), and the app then treats the pack as one built before the external display.
JNIEXPORT jint JNICALL
Java_com_nx_android_game_Native_frontCaps(JNIEnv *E, jclass c) {
    (void)E; (void)c;
    return dm_front_caps();
}

// ---- Route A (7-tab drawer): the 35 new JNI entries (from android-tip, verbatim) ----

JNIEXPORT jboolean JNICALL
Java_com_nx_android_game_Native_keyScan(JNIEnv *E, jclass c, jint device, jint source, jint code, jint scan, jint action, jint meta, jint repeat) {
    (void)E; (void)c;
    dm_java_event e; memset(&e, 0, sizeof e);
    e.type = AINPUT_EVENT_TYPE_KEY; e.source = source; e.device = device;
    e.key_code = code; e.key_scan = scan; e.key_action = action; e.key_meta = meta; e.key_repeat = repeat;
    return dm_java_input(&e) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_padMapping(JNIEnv *E, jclass c, jstring spec) {
    (void)c;
    const char *s = (*E)->GetStringUTFChars(E, spec, NULL);
    dm_pad_mapping_set(s ? s : "");
    if (s) (*E)->ReleaseStringUTFChars(E, spec, s);
}

JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_padReleaseAll(JNIEnv *E, jclass c) {
    (void)E; (void)c;
    dm_pad_release_all();
}

JNIEXPORT jstring JNICALL
Java_com_nx_android_game_Native_menuState(JNIEnv *E, jclass c) {
    (void)E; (void)c;
    int st = dm_menu_state();
    char out[64]; snprintf(out, sizeof out, "%d", st);
    return (*E)->NewStringUTF(E, out);
}

JNIEXPORT jint JNICALL
Java_com_nx_android_game_Native_menuGet(JNIEnv *E, jclass c, jint what) {
    (void)E; (void)c;
    return dm_menu_get(what);
}

JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_menuSet(JNIEnv *E, jclass c, jint what, jdouble v) {
    (void)E; (void)c;
    switch (what) {
    case 0: dm_menu_overlay_set((int)v); break;
    case 1: dm_menu_opacity_set((int)v); break;
    case 2: dm_menu_rumble_set((int)v); break;
    case 4: dm_menu_mode_set((int)v); break;
    case 5: dm_menu_sr_set((int)v); break;
    case 6: dm_menu_stretch_set((int)v); break;
    case 7: dm_menu_sharp_set((int)v); break;
    }
}

JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_menuEditOpen(JNIEnv *E, jclass c) { (void)E; (void)c; dm_menu_edit_open(); }

JNIEXPORT jstring JNICALL
Java_com_nx_android_game_Native_menuSaves(JNIEnv *E, jclass c) {
    (void)E; (void)c;
    char *list = dm_menu_saves();
    jstring out = (*E)->NewStringUTF(E, list ? list : "[]");
    free(list);
    return out;
}

JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_menuExport(JNIEnv *E, jclass c) { (void)E; (void)c; dm_menu_export(); }

JNIEXPORT jboolean JNICALL
Java_com_nx_android_game_Native_menuImport(JNIEnv *E, jclass c, jstring name) {
    (void)E; (void)c;
    const char *n = name ? (*E)->GetStringUTFChars(E, name, NULL) : NULL;
    int ok = dm_menu_import(n);
    if (n) (*E)->ReleaseStringUTFChars(E, name, n);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_nx_android_game_Native_menuExportNote(JNIEnv *E, jclass c) {
    (void)c;
    char buf[128] = {0};
    dm_menu_export_note(buf, (int)sizeof buf);
    return (*E)->NewStringUTF(E, buf);
}

JNIEXPORT jstring JNICALL
Java_com_nx_android_game_Native_padLayout(JNIEnv *E, jclass c) {
    (void)E; (void)c;
    char *j = dm_pad_layout_json();
    jstring out = (*E)->NewStringUTF(E, j ? j : "{}");
    free(j);
    return out;
}

JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_padPrefs(JNIEnv *E, jclass c, jboolean shown, jint opacity) {
    (void)E; (void)c;
    dm_pad_prefs(shown ? 1 : 0, (int)opacity);
}

JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_padDevices(JNIEnv *E, jclass c, jint count) {
    (void)E; (void)c;
    dm_pad_devices((int)count);
}

JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_padInput(JNIEnv *E, jclass c, jlong buttons, jint lx, jint ly, jint rx, jint ry,
                                          jintArray ids, jfloatArray xs, jfloatArray ys) {
    (void)E; (void)c;
    jint n = ids ? (*E)->GetArrayLength(E, ids) : 0;
    jint ni = xs ? (*E)->GetArrayLength(E, xs) : 0, ny = ys ? (*E)->GetArrayLength(E, ys) : 0;
    if (ni < n) n = ni; if (ny < n) n = ny; if (n > 16) n = 16;
    jint *idv = n && ids ? (*E)->GetIntArrayElements(E, ids, NULL) : NULL;
    jfloat *xv = n && xs ? (*E)->GetFloatArrayElements(E, xs, NULL) : NULL, *yv = n && ys ? (*E)->GetFloatArrayElements(E, ys, NULL) : NULL;
    dm_pad_input((uint64_t)buttons, (int32_t)lx, (int32_t)ly, (int32_t)rx, (int32_t)ry, idv, xv, yv, (int)n);
    if (idv) (*E)->ReleaseIntArrayElements(E, ids, idv, JNI_ABORT);
    if (xv) (*E)->ReleaseFloatArrayElements(E, xs, xv, JNI_ABORT);
    if (yv) (*E)->ReleaseFloatArrayElements(E, ys, yv, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_padLayoutSet(JNIEnv *E, jclass c, jint ctl, jfloat x, jfloat y, jfloat size) {
    (void)E; (void)c;
    dm_pad_layout_set((int)ctl, x, y, size);
}

JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_padLayoutReset(JNIEnv *E, jclass c) { (void)E; (void)c; dm_pad_layout_reset(); }

JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_padLayoutSave(JNIEnv *E, jclass c) { (void)E; (void)c; dm_pad_layout_save(); }

JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_hold(JNIEnv *E, jclass c, jboolean on) { (void)E; (void)c; dm_app_hold(on ? 1 : 0); }

JNIEXPORT jlongArray JNICALL
Java_com_nx_android_game_Native_perfSample(JNIEnv *E, jclass c) {
    (void)c;
    uint64_t s[5] = {0, 0, 0, 0, 0};
    dm_present_sample(s);
    jlong v[5];
    for (int i = 0; i < 5; i++) v[i] = (jlong)s[i];
    jlongArray out = (*E)->NewLongArray(E, 5);
    if (!out) return NULL;
    (*E)->SetLongArrayRegion(E, out, 0, 5, v);
    return out;
}

JNIEXPORT jstring JNICALL
Java_com_nx_android_game_Native_textRequest(JNIEnv *E, jclass c) {
    (void)c;
    char *j = dm_text_request_json();
    jstring out = (*E)->NewStringUTF(E, j ? j : "{}");
    free(j);
    return out;
}

JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_textResult(JNIEnv *E, jclass c, jboolean ok, jstring text) {
    (void)E; (void)c;
    const char *t = text ? (*E)->GetStringUTFChars(E, text, NULL) : NULL;
    dm_text_result(ok ? 1 : 0, t ? t : "");
    if (t) (*E)->ReleaseStringUTFChars(E, text, t);
}

JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_frameGenSet(JNIEnv *E, jclass c, jboolean on, jint mult, jint target, jint flow) {
    (void)E; (void)c;
    dm_fg_set(on ? 1 : 0, mult, target, flow);
}

JNIEXPORT jstring JNICALL
Java_com_nx_android_game_Native_frameGenStatus(JNIEnv *E, jclass c) {
    (void)c;
    char buf[256] = {0};
    int st = dm_fg_status(buf, (int)sizeof buf - 16);
    char out[300]; snprintf(out, sizeof out, "%d %s", st, buf);
    return (*E)->NewStringUTF(E, out);
}

JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_motionSet(JNIEnv *E, jclass c, jboolean on, jboolean raw) {
    (void)E; (void)c;
    setenv("DM_MOTION", on ? "1" : "0", 1);
    setenv("DM_MOTION_RAW", raw ? "1" : "0", 1);
}

JNIEXPORT jint JNICALL
Java_com_nx_android_game_Native_motionGet(JNIEnv *E, jclass c) {
    (void)E; (void)c;
    const char *m = getenv("DM_MOTION"), *r = getenv("DM_MOTION_RAW");
    return (m && atoi(m) ? 1 : 0) | (r && atoi(r) ? 2 : 0);
}

JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_perfPinSet(JNIEnv *E, jclass c, jint fps) {
    (void)E; (void)c;
    char v[8];
    snprintf(v, sizeof v, "%d", (int)fps);
    setenv("DM_FPS_PIN", v, 1);
}

JNIEXPORT jint JNICALL
Java_com_nx_android_game_Native_perfPinGet(JNIEnv *E, jclass c) {
    (void)E; (void)c;
    const char *e = getenv("DM_FPS_PIN");
    int v = e ? atoi(e) : 0;
    return v == 60 || v == 40 || v == 30 ? v : 0;   // any other value lets the rate adapt again (fps_pin's rule)
}

JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_gpuTurboSet(JNIEnv *E, jclass c, jstring mode) {
    (void)E; (void)c;
    if (!mode) return;
    const char *m = (*E)->GetStringUTFChars(E, mode, NULL);
    if (m) { setenv("DM_GPU_TURBO", m, 1); (*E)->ReleaseStringUTFChars(E, mode, m); }
}

JNIEXPORT jstring JNICALL
Java_com_nx_android_game_Native_gpuTurboGet(JNIEnv *E, jclass c) {
    (void)c;
    const char *e = getenv("DM_GPU_TURBO");
    const char *out = !e ? "0" : !strcmp(e, "auto") ? "auto" : atoi(e) <= 0 ? "0" : "1";
    return (*E)->NewStringUTF(E, out);
}

JNIEXPORT jstring JNICALL
Java_com_nx_android_game_Native_cheatsList(JNIEnv *E, jclass c) {
    (void)c;
    int n = dm_cheats_count();
    size_t cap = 64 + (size_t)n * 320;
    char *buf = malloc(cap);
    if (!buf) return (*E)->NewStringUTF(E, "[]");
    size_t len = 0;
    len += (size_t)snprintf(buf + len, cap - len, "[");
    for (int i = 0; i < n; i++) {
        const char *name = "", *why = "";
        int on = 0;
        if (!dm_cheats_row(i, &name, &on, &why)) continue;
        len += (size_t)snprintf(buf + len, cap - len, "%s{\"name\":\"", i ? "," : "");
        for (const unsigned char *p = (const unsigned char *)name; *p && len + 8 < cap; p++) {
            if (*p == '"' || *p == '\\') buf[len++] = '\\';
            if (*p < 0x20) { len += (size_t)snprintf(buf + len, cap - len, "\\u%04x", *p); continue; }
            buf[len++] = (char)*p;
        }
        len += (size_t)snprintf(buf + len, cap - len, "\",\"on\":%s,\"why\":\"", on ? "true" : "false");
        for (const unsigned char *p = (const unsigned char *)why; *p && len + 8 < cap; p++) {
            if (*p == '"' || *p == '\\') buf[len++] = '\\';
            if (*p < 0x20) { len += (size_t)snprintf(buf + len, cap - len, "\\u%04x", *p); continue; }
            buf[len++] = (char)*p;
        }
        len += (size_t)snprintf(buf + len, cap - len, "\"}");
    }
    if (len + 2 < cap) { buf[len++] = ']'; buf[len] = 0; } else buf[cap - 1] = 0;
    jstring out = (*E)->NewStringUTF(E, buf);
    free(buf);
    return out;
}

JNIEXPORT jstring JNICALL
Java_com_nx_android_game_Native_cheatsBuild(JNIEnv *E, jclass c) {
    (void)c;
    return (*E)->NewStringUTF(E, dm_cheats_build());
}

JNIEXPORT jint JNICALL
Java_com_nx_android_game_Native_cheatsSet(JNIEnv *E, jclass c, jint index, jboolean on) {
    (void)E; (void)c;
    return dm_cheats_set(index, on ? 1 : 0);
}

JNIEXPORT jint JNICALL
Java_com_nx_android_game_Native_cheatsOpen(JNIEnv *E, jclass c, jstring dir) {
    (void)c;
    if (!dir) return 0;
    const char *d = (*E)->GetStringUTFChars(E, dir, NULL);
    if (!d) return 0;
    int n = dm_cheats_open(d);
    (*E)->ReleaseStringUTFChars(E, dir, d);
    return n;
}

JNIEXPORT void JNICALL
Java_com_nx_android_game_Native_cheatsClose(JNIEnv *E, jclass c) {
    (void)E; (void)c;
    dm_cheats_close();
}
