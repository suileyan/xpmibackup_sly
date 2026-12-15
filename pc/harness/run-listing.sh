#!/usr/bin/env bash
# WebDAV 大目录流式解析测试（纯 Java，零 android 依赖）
# 使用 -Xmx12m 覆盖 44800 个分片条目
set -e
PC_WIN="$(cygpath -m "$(cd "$(dirname "$0")/.." && pwd)")"
APP_SRC="$PC_WIN/../src/app/src/main/java/com/suileyan"
OUT="$PC_WIN/harness/build/listing"

rm -rf "$OUT"
mkdir -p "$OUT"
javac -encoding UTF-8 -d "$OUT" \
  "$APP_SRC/cloud/RemoteEntry.java" \
  "$APP_SRC/comm/BackupRetention.java" \
  "$APP_SRC/comm/WebdavListing.java" \
  "$PC_WIN/harness/WebdavListingT.java"
echo "编译通过"
java -Xmx12m -ea -cp "$OUT" com.suileyan.comm.WebdavListingT
