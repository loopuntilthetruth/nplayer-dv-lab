// nplayer-lab: libffmpeg 解码器探针
//
// 目的：直接在设备上加载 nPlayer 的 libffmpeg.so，验证
//   1) avcodec_find_decoder(0x15028 /*EAC3*/) 到底返回什么
//   2) avcodec_find_decoder_by_name("eac3") 返回什么
//   3) 原厂库的 codec_list 里 eac3 在不在
//
// 为什么需要这个：静态分析已经把范围缩到「codec_id 可能不对」，
// 但猜测不能当结论。这个探针直接问库本身。
//
// 依赖：设备上已装 nPlayer（用来 dlopen 它的 libffmpeg.so）。
//       如果没装，尝试用 app 自带的一份。

#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <stdio.h>
#include <string.h>
#include <stdlib.h>

#define TAG "nplab-probe"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

// FFmpeg 的公开 API 声明（只要函数指针，不需要头文件）
typedef void* (*fn_find_decoder)(int codec_id);
typedef void* (*fn_find_decoder_by_name)(const char* name);

// AVCodec 的前几个字段（ABI 稳定）
typedef struct {
    const char* name;
    const char* long_name;
    int         type;      // 0=video 1=audio 2=data 3=subtitle 4=attachment
    int         id;        // AVCodecID
} AVCodecHead;

// FFmpeg codec id（从 codec_id.h 枚举算出）
#define ID_MP2      0x15000
#define ID_MP3      0x15001
#define ID_AAC      0x15002
#define ID_AC3      0x15003
#define ID_DTS      0x15004
#define ID_MLP      0x15006
#define ID_EAC3     0x15028
#define ID_TRUEHD   0x1502f

static void* try_open(const char* path) {
    void* h = dlopen(path, RTLD_NOW);
    if (!h) {
        LOGI("dlopen 失败 %s: %s", path, dlerror());
    } else {
        LOGI("dlopen OK: %s", path);
    }
    return h;
}

static void probe_one(void* h, const char* sym_find, const char* sym_by_name) {
    fn_find_decoder find = (fn_find_decoder) dlsym(h, sym_find);
    fn_find_decoder_by_name by_name = (fn_find_decoder_by_name) dlsym(h, sym_by_name);

    LOGI("---- 符号解析 ----");
    LOGI("  avcodec_find_decoder        = %p", find);
    LOGI("  avcodec_find_decoder_by_name= %p", by_name);
    if (!find) return;

    struct { int id; const char* label; } tbl[] = {
            {ID_AC3,    "AC3   (0x15003)"},
            {ID_EAC3,   "EAC3  (0x15028)"},
            {ID_TRUEHD, "TRUEHD(0x1502f)"},
            {ID_MLP,    "MLP   (0x15006)"},
            {ID_DTS,    "DTS   (0x15004)"},
            {ID_AAC,    "AAC   (0x15002)"},
            {ID_MP3,    "MP3   (0x15001)"},
    };

    LOGI("---- avcodec_find_decoder(id) ----");
    for (unsigned i = 0; i < sizeof(tbl)/sizeof(tbl[0]); ++i) {
        void* p = find(tbl[i].id);
        if (p) {
            AVCodecHead* c = (AVCodecHead*) p;
            LOGI("  %-16s -> %p  name=%s type=%d id=0x%x",
                 tbl[i].label, p, c->name ? c->name : "?", c->type, c->id);
        } else {
            LOGI("  %-16s -> NULL  ★（这个 id 查不到解码器）", tbl[i].label);
        }
    }

    if (by_name) {
        LOGI("---- avcodec_find_decoder_by_name ----");
        const char* names[] = {"eac3", "ac3", "truehd", "mlp", "dca"};
        for (unsigned i = 0; i < sizeof(names)/sizeof(names[0]); ++i) {
            void* p = by_name(names[i]);
            if (p) {
                AVCodecHead* c = (AVCodecHead*) p;
                LOGI("  \"%s\" -> %p  id=0x%x type=%d", names[i], p, c->id, c->type);
            } else {
                LOGI("  \"%s\" -> NULL", names[i]);
            }
        }
    }
}

JNIEXPORT jstring JNICALL
Java_com_nplayerlab_diag_CodecProbe_probe(JNIEnv* env, jclass cls, jstring apkPath) {
    const char* apk = apkPath ? (*env)->GetStringUTFChars(env, apkPath, NULL) : NULL;

    char out[8192];
    out[0] = '\0';
    LOGI("======== 开始探测 ========");
    if (apk) LOGI("nPlayer APK: %s", apk);

    // nPlayer 的 native 库在 APK 解压后的 lib 目录，已装应用会被提取到
    // /data/app/.../lib/arm64/ 下，通常系统会自动加入 linker namespace。
    // 先试直接按 SONAME 打开（如果 nPlayer 加载过就当已在进程内）。
    void* h = try_open("libffmpeg.so");
    if (!h) {
        // 退路：用 nPlayer 的私有 lib 目录
        const char* cands[] = {
                "/data/app/~~*/lib/arm64/libffmpeg.so",
                "/data/user/0/com.newin.nplayer/lib/libffmpeg.so",
        };
        for (unsigned i = 0; i < sizeof(cands)/sizeof(cands[0]) && !h; ++i) {
            h = try_open(cands[i]);
        }
    }

    if (!h) {
        snprintf(out, sizeof(out), "dlopen libffmpeg.so 失败。\n%s",
                 "需要在 nPlayer 已运行过的同进程里调用，或把 so 放本 app 的 lib 目录。");
        LOGI("%s", out);
        if (apk) (*env)->ReleaseStringUTFChars(env, apkPath, apk);
        return (*env)->NewStringUTF(env, out);
    }

    probe_one(h, "avcodec_find_decoder", "avcodec_find_decoder_by_name");

    snprintf(out, sizeof(out), "探测完成，详见 logcat -s nplab-probe");
    if (apk) (*env)->ReleaseStringUTFChars(env, apkPath, apk);
    return (*env)->NewStringUTF(env, out);
}
