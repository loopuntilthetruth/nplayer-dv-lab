// dv_probe.c — 在设备上直接试着以 DV MIME 创建解码器
//
// 为什么需要它：
// 真机日志已确认 nPlayer 硬解时请求的是 "video/hevc"，
// 系统给 c2.qti.hevc.decoder。DV 解码器 c2.qti.dv.decoder 从未被请求。
// 但要判断「改成 video/dolby-vision 能不能成功」，光看 vendor xml 不够 ——
// 必须真的 create + configure 一次，看它接不接受。
//
// 测试四件事：
//   1. 按类型创建 video/dolby-vision 能否成功
//   2. 按名字创建 c2.qti.dv.decoder 能否成功
//   3. configure 时喂 DV 参数能否通过
//   4. 对比视频参数：3840x1604 10bit
//
// 编译：aarch64-linux-android28-clang -O2 -o dv_probe dv_probe.c -lmediandk -llog

#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#include <stdio.h>
#include <string.h>
#include <stdlib.h>

static void try_type(const char* mime) {
    printf("--- createDecoderByType(\"%s\") ---\n", mime);
    AMediaCodec* c = AMediaCodec_createDecoderByType(mime);
    if (!c) {
        printf("    -> NULL（系统拒绝）\n\n");
        return;
    }
    AMediaFormat* f = AMediaFormat_new();
    AMediaFormat_setString(f, AMEDIAFORMAT_KEY_MIME, mime);
    AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_WIDTH, 3840);
    AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_HEIGHT, 1604);
    media_status_t st = AMediaCodec_configure(c, f, NULL, NULL, 0);
    printf("    -> 创建成功, configure(3840x1604) = %d %s\n\n",
           st, st == AMEDIA_OK ? "(OK)" : "(失败)");
    AMediaFormat_delete(f);
    AMediaCodec_delete(c);
}

static void try_name(const char* name) {
    printf("--- createCodecByName(\"%s\") ---\n", name);
    AMediaCodec* c = AMediaCodec_createCodecByName(name);
    if (!c) {
        printf("    -> NULL（不存在或不可用）\n\n");
        return;
    }
    AMediaFormat* f = AMediaFormat_new();
    AMediaFormat_setString(f, AMEDIAFORMAT_KEY_MIME, "video/dolby-vision");
    AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_WIDTH, 3840);
    AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_HEIGHT, 1604);
    media_status_t st = AMediaCodec_configure(c, f, NULL, NULL, 0);
    printf("    -> 创建成功, configure = %d %s\n\n",
           st, st == AMEDIA_OK ? "(OK)" : "(失败)");
    AMediaFormat_delete(f);
    AMediaCodec_delete(c);
}

int main(void) {
    printf("=== Dolby Vision 解码器可用性探测 ===\n\n");

    try_type("video/hevc");
    try_type("video/dolby-vision");
    try_name("c2.qti.dv.decoder");

    // 顺便确认 DV profile 元数据 key 是否被识别
    printf("--- AMediaFormat 是否认识 DV 相关 key ---\n");
    AMediaFormat* f = AMediaFormat_new();
    AMediaFormat_setBuffer(f, "dolby-vision-profile", "\x05", 1);
    const char* s = AMediaFormat_toString(f);
    printf("    toString = %s\n", s ? s : "(null)");

    AMediaFormat_delete(f);

    printf("\n=== done ===\n");
    return 0;
}
