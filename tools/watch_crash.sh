#!/bin/bash
# 持续监视真我 GT6 上 nPlayer 的崩溃与 hook 行为
# 用法: bash tools/watch_crash.sh
ADB="C:/Users/luoji/.workbuddy/binaries/android-sdk/platform-tools/adb.exe"
S="${1:-1029920b}"
OUT="D:/Documents/vibe_coding/nplayer-lab/out/watch-$(date +%H%M%S).log"

echo "开始监视 $S -> $OUT"
echo "按 Ctrl+C 结束"

# -b all 覆盖 main/system/crash/events，避免崩溃日志被冲掉
"$ADB" -s "$S" logcat -b all -v time 2>/dev/null | while IFS= read -r line; do
  case "$line" in
    *nplabdv*|*FATAL*|*AndroidRuntime*|*nplayer*|*DEBUG*|*tombstone*|*SIGSEGV*|*SIGABRT*)
      echo "$line" | tee -a "$OUT" ;;
  esac
done
