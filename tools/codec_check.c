// codec_check.c — 直接在设备上问 libffmpeg：这些 codec_id 有没有解码器
//
// 为什么需要它：静态分析看到 ff_eac3_decoder 符号存在、也在 codec_list 里，
// 但运行时 nPlayer 就是不建音频解码器。符号在 ≠ avcodec_find_decoder 能查到
// （比如被 --disable-decoder 从 codec_list 里排除掉、或者注册表被裁剪）。
// 唯一确定的办法是把库真正加载起来，调一次 API。
//
// 编译：
//   aarch64-linux-android28-clang -O2 -o codec_check codec_check.c -ldl -llog
// 运行（需 root，因为要读 /data/app 下的 so）：
//   adb push codec_check /data/local/tmp/ && adb shell su -c /data/local/tmp/codec_check <so路径>

#include <dlfcn.h>
#include <stdio.h>
#include <string.h>
#include <stdlib.h>

typedef void* (*fn_find_decoder)(int);
typedef void* (*fn_find_by_name)(const char*);

// AVCodec 头部（ABI 稳定）
typedef struct {
    const char* name;
    const char* long_name;
    int         type;   // 0=video 1=audio 2=data 3=subtitle
    int         id;
} AVCodecHead;

#define ID_MP3     0x15001
#define ID_AAC     0x15002
#define ID_AC3     0x15003
#define ID_DTS     0x15004
#define ID_MLP     0x15006
#define ID_EAC3    0x15028
#define ID_TRUEHD  0x1502f
#define ID_FLAC    0x1500c
#define ID_HEVC    0xad

int main(int argc, char** argv) {
    const char* path = argc > 1 ? argv[1] : "libffmpeg.so";

    printf("=== libffmpeg 解码器自检 ===\n");
    printf("target: %s\n\n", path);

    void* h = dlopen(path, RTLD_NOW | RTLD_LOCAL);
    if (!h) {
        printf("dlopen 失败: %s\n", dlerror());
        return 1;
    }
    printf("dlopen OK\n\n");

    fn_find_decoder find = (fn_find_decoder) dlsym(h, "avcodec_find_decoder");
    fn_find_by_name by_name = (fn_find_by_name) dlsym(h, "avcodec_find_decoder_by_name");

    printf("avcodec_find_decoder         = %p\n", (void*) find);
    printf("avcodec_find_decoder_by_name = %p\n\n", (void*) by_name);

    if (!find) {
        printf("!! 拿不到 avcodec_find_decoder\n");
        return 1;
    }

    struct {
        int id;
        const char* label;
    } tbl[] = {
        {ID_AAC,    "AAC    0x15002"},
        {ID_AC3,    "AC3    0x15003"},
        {ID_DTS,    "DTS    0x15004"},
        {ID_MLP,    "MLP    0x15006"},
        {ID_EAC3,   "EAC3   0x15028  <== 目标"},
        {ID_TRUEHD, "TRUEHD 0x1502f"},
        {ID_FLAC,   "FLAC   0x1500c"},
        {ID_HEVC,   "HEVC   0xad"},
    };

    printf("--- avcodec_find_decoder(id) ---\n");
    for (unsigned i = 0; i < sizeof(tbl) / sizeof(tbl[0]); i++) {
        void* p = find(tbl[i].id);
        if (p) {
            AVCodecHead* c = (AVCodecHead*) p;
            printf("  %-24s -> %-14p  name=%s type=%d id=0x%x\n",
                   tbl[i].label, p, c->name ? c->name : "?", c->type, c->id);
        } else {
            printf("  %-24s -> NULL  <<< 查不到解码器\n", tbl[i].label);
        }
    }

    if (by_name) {
        printf("\n--- avcodec_find_decoder_by_name ---\n");
        const char* names[] = {"eac3", "ac3", "truehd", "mlp", "dca", "aac"};
        for (unsigned i = 0; i < sizeof(names) / sizeof(names[0]); i++) {
            void* p = by_name(names[i]);
            if (p) {
                AVCodecHead* c = (AVCodecHead*) p;
                printf("  \"%s\" -> %p  id=0x%x type=%d\n", names[i], p, c->id, c->type);
            } else {
                printf("  \"%s\" -> NULL\n", names[i]);
            }
        }
    }

    printf("\n=== done ===\n");
    return 0;
}
