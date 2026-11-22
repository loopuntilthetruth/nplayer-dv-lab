// nplabdv.c — Dolby Vision MIME 改写（dlsym 拦截版）
//
// ## 为什么改成 hook dlsym
//
// 前两版都失败了，教训写在下面，别再走回头路：
//
// 【1.214】覆写 libnplayer 的 GOT 槽 0x7ef90 → SIGSEGV
//   那槽不是 linker 填的 GOT，而是 nPlayer 运行时 dlopen+dlsym
//   自己填的一批函数指针变量。它的写法是三步：
//     ldr x9,[x9,#0xf90]   ; 取「变量的地址」
//     bl  dlsym
//     str x0,[x9]          ; 写进变量
//   我把 0x7ef90 改成自己的函数地址，第二步读到的就是我的代码地址，
//   第三步往代码段写 -> SEGV_ACCERR。崩在 init_media_codec+412。
//
// 【1.216】改 0x7f178（真正的变量，.bss，不在 RELRO 内）
//   不崩了，但日志显示：hook 在 22:12:50 才装上，
//   而解码器在 22:12:44 就创建完了 —— 太晚，拦不到本次播放。
//   根因：只能等 nPlayer 把变量填好才能替换，而那一刻解码器已建。
//
// 【本版】hook dlsym（libnplayer 的 GOT 槽 0x7e390，JUMP_SLOT）
//   nPlayer 每次解析符号都要经过这里。我在它第一次 dlsym 之前就装好，
//   它 dlsym("AMediaCodec_createDecoderByType") 拿到的直接是我的实现。
//   不依赖「等变量非空」，因此没有时机问题。
//
// ## 关键细节
//
// · 只改 libnplayer 的 GOT 槽，**不改自己库的**。
//   本 so 里的 dlsym 从 libdl 导入，自己的 GOT 没被改，
//   所以 wrapper 内部可以安全地调 dlsym。
// · GOT 槽 0x7e390 在 .got 段，被 GNU_RELRO 覆盖，需 mprotect 解保护。
//   设备实测（OPPO PKJ110 / Android 17）mprotect 可成功，无 W^X 拦截。
// · 开关默认关。关时 wrapper 原样透传，行为与原生完全一致。
// · dlsym 会被调用几百次，wrapper 只做一次 strcmp，开销可忽略。

#define LOG_TAG "nplabdv"
#include <android/log.h>
#include <dlfcn.h>
#include <link.h>
#include <string.h>
#include <unistd.h>
#include <sys/mman.h>
#include <stdint.h>
#include <stdatomic.h>
#include <pthread.h>
#include <stdio.h>
#include <stdarg.h>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static const char* const kTargetSo = "libnplayer.media.android.so";

// libnplayer.media.android.so 里 dlsym 的 GOT 槽（R_AARCH64_JUMP_SLOT）
#define GOT_DLSYM   0x07e390

static atomic_int g_enabled   = 0;
static atomic_int g_installed = 0;

// ---------------------------------------------------------------------------
// 落盘日志（logcat 缓冲区极易被冲掉，关键状态写文件）
// ---------------------------------------------------------------------------

static pthread_mutex_t g_flog_lock = PTHREAD_MUTEX_INITIALIZER;

static void flog(const char* fmt, ...) {
    pthread_mutex_lock(&g_flog_lock);
    FILE* fp = fopen("/sdcard/Download/nplab-dv.log", "a");
    if (fp) {
        va_list ap;
        va_start(ap, fmt);
        vfprintf(fp, fmt, ap);
        va_end(ap);
        fputc(10, fp);
        fclose(fp);
    }
    pthread_mutex_unlock(&g_flog_lock);
}

// ---------------------------------------------------------------------------
// 真正的 createDecoderByType 与我们的实现
// ---------------------------------------------------------------------------

typedef void* (*fn_create_by_type)(const char*);

static fn_create_by_type g_real_create_by_type = NULL;

static void* hook_create_by_type(const char* mime) {
    // 记录每一次实际收到的 MIME —— 不改判定，只为看清 nPlayer 到底传了什么
    flog("native: createDecoderByType(%s)", mime ? mime : "(null)");

    if (mime && strcmp(mime, "video/hevc") == 0 && atomic_load(&g_enabled)) {
        LOGI("[dv] 改写 MIME: video/hevc -> video/dolby-vision");
        flog("native: 改写 MIME -> video/dolby-vision");
        if (g_real_create_by_type) {
            void* r = g_real_create_by_type("video/dolby-vision");
            if (r) return r;
            flog("native: video/dolby-vision 创建失败，回退");
        }
    }
    return g_real_create_by_type ? g_real_create_by_type(mime) : NULL;
}

// ---------------------------------------------------------------------------
// dlsym wrapper
// ---------------------------------------------------------------------------

typedef void* (*fn_create_by_name)(const char*);
typedef void* (*fn_dlsym)(void*, const char*);

static fn_create_by_name g_real_create_by_name = NULL;

static void* hook_create_by_name(const char* comp) {
    flog("native: createCodecByName(%s)", comp ? comp : "(null)");

    // nPlayer 不走 createDecoderByType，而是硬编码组件名
    // （实测只见到 c2.qti.hevc.decoder）。开关打开时换成 DV 解码器。
    // 用前缀匹配而不是全等：不同机型/版本可能是 c2.qti.hevc.decoder.secure
    // 或别的硬件 HEVC 名，只要以 hevc.decoder 结尾的都替换。
    if (comp && atomic_load(&g_enabled) && g_real_create_by_name) {
        const char* tail = strstr(comp, "hevc.decoder");
        if (tail && tail[12] == 0) {
            flog("native: 替换组件 -> c2.qti.dv.decoder");
            void* r = g_real_create_by_name("c2.qti.dv.decoder");
            if (r) {
                flog("native: DV 解码器创建成功");
                return r;
            }
            flog("native: DV 解码器创建失败，回退原组件");
        }
    }
    return g_real_create_by_name ? g_real_create_by_name(comp) : NULL;
}

static fn_dlsym g_real_dlsym = NULL;

static void* my_dlsym(void* handle, const char* name) {
    if (name && strcmp(name, "AMediaCodec_createDecoderByType") == 0) {
        if (!g_real_create_by_type && g_real_dlsym) {
            g_real_create_by_type =
                (fn_create_by_type) g_real_dlsym(handle, name);
            flog("native: 捕获 createDecoderByType 真函数 %p",
                 (void*) g_real_create_by_type);
        }
        return (void*) hook_create_by_type;
    }
    // 有些路径按组件名创建（如 c2.qti.hevc.decoder），也记一笔便于判断走哪条
    if (name && strcmp(name, "AMediaCodec_createCodecByName") == 0) {
        if (!g_real_create_by_name && g_real_dlsym) {
            g_real_create_by_name =
                (fn_create_by_name) g_real_dlsym(handle, name);
            flog("native: 捕获 createCodecByName 真函数 %p",
                 (void*) g_real_create_by_name);
        }
        return (void*) hook_create_by_name;
    }
    return g_real_dlsym ? g_real_dlsym(handle, name) : NULL;
}

// ---------------------------------------------------------------------------

struct find_ctx { const char* want; uintptr_t base; };

static int phdr_cb(struct dl_phdr_info* info, size_t size, void* data) {
    (void) size;
    struct find_ctx* c = (struct find_ctx*) data;
    if (!info->dlpi_name || !info->dlpi_name[0]) return 0;
    const char* p = strrchr(info->dlpi_name, '/');
    const char* name = p ? p + 1 : info->dlpi_name;
    if (strcmp(name, c->want) == 0) {
        c->base = info->dlpi_addr;
        return 1;
    }
    return 0;
}

static uintptr_t find_base(const char* so_name) {
    struct find_ctx c = { so_name, 0 };
    dl_iterate_phdr(phdr_cb, &c);
    return c.base;
}

static int make_writable(void* addr) {
    long pg = sysconf(_SC_PAGESIZE);
    if (pg <= 0) return -1;
    uintptr_t start = (uintptr_t) addr & ~(uintptr_t) (pg - 1);
    if (mprotect((void*) start, (size_t) pg, PROT_READ | PROT_WRITE) != 0) {
        flog("native: mprotect 失败 @%p", (void*) start);
        return -1;
    }
    return 0;
}

static int try_install(void) {
    if (atomic_load(&g_installed)) return 0;

    uintptr_t base = find_base(kTargetSo);
    if (!base) {
        static int w = 0;
        if (!w) { w = 1; flog("native: 找不到 %s（等它加载）", kTargetSo); }
        return -1;
    }

    void** slot = (void**) (base + GOT_DLSYM);
    void* cur = *slot;
    if (!cur) return -1;

    g_real_dlsym = (fn_dlsym) cur;

    if (make_writable(slot) != 0) return -1;
    *slot = (void*) my_dlsym;

    if (*slot != (void*) my_dlsym) {
        flog("native: GOT 写入未生效");
        return -1;
    }

    atomic_store(&g_installed, 1);
    LOGI("[dv] dlsym 已接管，原=%p", cur);
    flog("native: dlsym hook 安装完成 base=%p 原=%p", (void*) base, cur);
    return 0;
}

static void* retry_thread(void* arg) {
    (void) arg;
    for (int i = 0; i < 900; i++) {
        if (try_install() == 0) return NULL;
        usleep(50 * 1000);
    }
    flog("native: 安装超时放弃");
    return NULL;
}

// ---------------------------------------------------------------------------
// JNI
// ---------------------------------------------------------------------------

#include <jni.h>

JNIEXPORT void JNICALL
Java_com_nplayerlab_dv_NpDvHook_setEnabled(JNIEnv* env, jclass clazz, jboolean on) {
    (void) env; (void) clazz;
    atomic_store(&g_enabled, on ? 1 : 0);
    LOGI("[dv] 开关 -> %s", on ? "开" : "关");
    flog("native: 开关=%s", on ? "开" : "关");
}

JNIEXPORT jboolean JNICALL
Java_com_nplayerlab_dv_NpDvHook_isEnabled(JNIEnv* env, jclass clazz) {
    (void) env; (void) clazz;
    return atomic_load(&g_enabled) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_nplayerlab_dv_NpDvHook_isHooked(JNIEnv* env, jclass clazz) {
    (void) env; (void) clazz;
    return atomic_load(&g_installed) ? JNI_TRUE : JNI_FALSE;
}

__attribute__((constructor))
static void on_load(void) {
    LOGI("[dv] libnplabdv 已加载（dlsym 拦截版）");
    flog("native: libnplabdv 已加载（dlsym 拦截版）");
    pthread_t th;
    pthread_create(&th, NULL, retry_thread, NULL);
    pthread_detach(th);
}
