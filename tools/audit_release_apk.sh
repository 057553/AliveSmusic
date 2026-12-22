#!/bin/sh
# 安装包资源审计：版本、体积、资源/代码占比、重复或 macOS 元数据文件。
set -eu
APK="${1:?usage: $0 path/to/app.apk}"
SDK="${ANDROID_HOME:-/Volumes/AndroidStudio/AndroidSDK}"
AAPT="${SDK}/build-tools/36.0.0/aapt2"
echo "== identity =="
"$AAPT" dump badging "$APK" | sed -n '1p;/^application-label:/p;/^native-code:/p'
echo "== size =="
ls -lh "$APK" | awk '{print $5, $9}'
shasum -a 256 "$APK"
echo "== payload =="
unzip -l "$APK" | awk '
  NR>3 && $4 != "" {
    n++; total += $1
    if ($4 ~ /^res\//) {rn++; rs += $1}
    else if ($4 ~ /^assets\//) {an++; as += $1}
    else if ($4 ~ /\.dex$/) {dn++; ds += $1}
    else if ($4 ~ /^lib\//) {ln++; ls += $1}
  }
  END {
    printf "files=%d total=%d\nres=%d(%d) assets=%d(%d) dex=%d(%d) lib=%d(%d)\n", n,total,rn,rs,an,as,dn,ds,ln,ls
  }'
echo "== junk check (expect empty) =="
unzip -l "$APK" | grep -E '(^|/)(\._|\.DS_Store|__MACOSX)' || true
