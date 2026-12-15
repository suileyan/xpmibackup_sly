#!/usr/bin/env bash
# 分片上传可靠性测试（纯 Java，零 android 依赖）
# 覆盖 com.suileyan.upload 核心：UploadConfig / UploadLease / DeleteGuard / PartUploadEngine
# 用法：bash pc/harness/run-upload.sh
set -e
PC_WIN="$(cygpath -m "$(cd "$(dirname "$0")/.." && pwd)")"
APP_SRC="$PC_WIN/../src/app/src/main/java/com/suileyan"
OUT="$PC_WIN/harness/build/upload"

# 静态约束：上传可靠性核心包内不得出现 Thread.sleep（竞态一律用背压信号量等待替代）
if grep -rn "Thread\.sleep" "$(cygpath -u "$APP_SRC")/upload/" >/dev/null 2>&1; then
  echo "FAIL: com.suileyan.upload 包内出现 Thread.sleep（禁止用 sleep 解决竞态）"
  exit 1
fi
echo "静态检查通过：upload 包无 Thread.sleep"

rm -rf "$OUT"
mkdir -p "$OUT"
javac -encoding UTF-8 -d "$OUT" \
  "$APP_SRC/comm/BackupCompletion.java" \
  "$PC_WIN/harness/BackupCompletionT.java" \
  "$APP_SRC/cloud/CloudException.java" \
  "$APP_SRC/cloud/RetryPolicy.java" \
  "$APP_SRC/upload/Clock.java" \
  "$APP_SRC/upload/UploadConfig.java" \
  "$APP_SRC/upload/UploadState.java" \
  "$APP_SRC/upload/UploadLease.java" \
  "$APP_SRC/upload/UploadLeaseManager.java" \
  "$APP_SRC/upload/UploadErrorCode.java" \
  "$APP_SRC/upload/UploadError.java" \
  "$APP_SRC/upload/UploadException.java" \
  "$APP_SRC/upload/UploadErrorMapper.java" \
  "$APP_SRC/upload/UploadPaths.java" \
  "$APP_SRC/upload/DeleteDecision.java" \
  "$APP_SRC/upload/DeleteGuard.java" \
  "$APP_SRC/upload/PartHashes.java" \
  "$APP_SRC/upload/PartRestore.java" \
  "$APP_SRC/upload/PartTask.java" \
  "$APP_SRC/upload/PartUploadEngine.java" \
  "$PC_WIN/harness/UploadReliabilityT.java"
echo "编译通过"
java -Dfile.encoding=UTF-8 -cp "$OUT" UploadReliabilityT

java -ea -cp "$OUT" BackupCompletionT
