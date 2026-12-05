#!/usr/bin/env bash
# Payload 在线提取 · 安卓 App 构建脚本（JDK + Kotlin 编译器 + Android build-tools，无需 Gradle）
#
# 目录约定（可用环境变量 TOOLCHAIN 指向别的位置，默认是仓库旁边的 _dl）:
#   $TOOLCHAIN/jdk/*/bin/java                       JDK 17
#   $TOOLCHAIN/kotlin-compiler-embeddable-*.jar    Kotlin 编译器，依赖同目录下的
#                                                   kotlin-stdlib / kotlin-reflect / kotlin-script-runtime /
#                                                   kotlin-daemon-embeddable / kotlinx-coroutines-core-jvm /
#                                                   annotations / trove4j
#   $TOOLCHAIN/plat/android-34/android.jar
#   $TOOLCHAIN/bt/android-*/                        Android build-tools（aapt2、zipalign、lib/d8.jar、lib/apksigner.jar）
#   $TOOLCHAIN/libs/                                commons-compress、xz、brotli-dec、zstd-jni-*-android-classes.jar，
#                                                   以及桌面测试用的 zstd-jni-*-win.jar
#   $TOOLCHAIN/zstd_jni/<abi>/libzstd-jni-*.so      ZSTD 原生库（取自 zstd-jni 的 AAR: jni/<abi>/）
#
# 用法:
#   ./build.sh                      编译 + 打包 + 对齐（未签名）
#   ./build.sh sign                 再用 KS_PATH / KS_ALIAS / KS_PASS 指定的密钥签名（密钥与口令不要写进仓库）
#   ./build.sh test                 编译并运行桌面 JVM 测试
#   ./build.sh meizu <链接> [分区]   魅族固件诊断：下载入口链接 -> 换址 -> 提取分区并校验 SHA-256
#   ./build.sh real <链接>          用含 boot.img 条目的真实 OTA 链接做一次真实提取
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
TC="${TOOLCHAIN:-"$ROOT/../_dl"}"
OUT="$TC/out"
DIST="$ROOT/dist"
MODE="${1:-build}"

case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) WIN=1; CPSEP=';' ;; *) WIN=0; CPSEP=':' ;; esac
EXE=""; [ "$WIN" = 1 ] && EXE=".exe"
# Windows 下把路径转成 C:/... 形式，Git Bash 才不会改动带盘符的参数
mx() { if [ "$WIN" = 1 ]; then cygpath -m "$1"; else echo "$1"; fi; }
cpof() { local r="" d; for d in "$@"; do r="${r:+$r$CPSEP}$(mx "$d")"; done; echo "$r"; }

JAVA_BIN="$(ls "$TC"/jdk/*/bin/java$EXE 2>/dev/null | head -n 1)"
[ -n "$JAVA_BIN" ] || { echo "找不到 JDK: $TC/jdk/*/bin/java"; exit 1; }
JAR_BIN="${JAVA_BIN%/java$EXE}/jar$EXE"
BT="$(ls -d "$TC"/bt/android-* 2>/dev/null | head -n 1)"
[ -n "$BT" ] || { echo "找不到 build-tools: $TC/bt/android-*"; exit 1; }
AJ="$(ls "$TC"/plat/android-*/android.jar 2>/dev/null | head -n 1)"
[ -n "$AJ" ] || { echo "找不到 android.jar: $TC/plat/android-*/android.jar"; exit 1; }
AAPT2="$BT/aapt2$EXE"; ZIPALIGN="$BT/zipalign$EXE"

KOTLIN_DEPS=( "$TC"/kotlin-compiler-embeddable-*.jar "$TC"/kotlin-stdlib-*.jar "$TC"/kotlin-reflect-*.jar \
    "$TC"/kotlin-script-runtime-*.jar "$TC"/kotlin-daemon-embeddable-*.jar "$TC"/kotlinx-coroutines-core-jvm-*.jar \
    "$TC"/annotations-*.jar "$TC"/trove4j-*.jar )
STDLIB=( "$TC"/kotlin-stdlib-*.jar )
APP_LIBS=( "$TC"/libs/commons-compress-*.jar "$TC"/libs/xz-*.jar "$TC"/libs/brotli-dec-*.jar \
    "$TC"/libs/zstd-jni-*-android-classes.jar )
CP_TEST="$(cpof "$OUT/classes" "${STDLIB[@]}" "$TC"/libs/commons-compress-*.jar "$TC"/libs/xz-*.jar \
    "$TC"/libs/brotli-dec-*.jar "$TC"/libs/zstd-jni-*-win.jar)"
MODE_ARGS=("${@:2}")
SIGNED=0

compile() {
    echo "== Kotlin 编译"
    rm -rf "$OUT"; mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/stage/lib"
    # 1. 资源 + 清单 -> base.apk，同时生成 R.java
    "$AAPT2" compile --dir "$ROOT/app/src/main/res" -o "$OUT/res.zip"
    "$AAPT2" link -o "$OUT/base.apk" -I "$(mx "$AJ")" \
        --manifest "$ROOT/app/src/main/AndroidManifest.xml" --java "$OUT/gen" \
        --min-sdk-version 26 --target-sdk-version 34 "$(mx "$OUT/res.zip")"
    # 2. Kotlin -> class（R.java 一并交给编译器解析，常量会被内联）
    local srcs=() f rjava libs=()
    while IFS= read -r f; do srcs+=("$f"); done < <(find "$ROOT/app/src/main" -name '*.kt')
    if [ "$MODE" != build ] && [ "$MODE" != sign ]; then
        while IFS= read -r f; do srcs+=("$f"); done < <(find "$ROOT/app/src/test" -name '*.kt')
    fi
    rjava="$(find "$OUT/gen" -name 'R.java' | head -n 1)"
    for f in "${APP_LIBS[@]}"; do libs+=("$(mx "$f")"); done
    "$JAVA_BIN" -cp "$(cpof "${KOTLIN_DEPS[@]}")" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
        -no-stdlib \
        -cp "$(cpof "${STDLIB[@]}" "$AJ" "${APP_LIBS[@]}")" \
        -d "$(mx "$OUT/classes")" "${srcs[@]}" "$rjava"
    "$JAR_BIN" cf "$OUT/classes.jar" -C "$OUT/classes" .
    echo "   classes.jar: $(stat -c %s "$OUT/classes.jar" 2>/dev/null || wc -c < "$OUT/classes.jar") 字节"
}

package() {
    echo "== dex"
    # 应用自身的 class + 全部运行时依赖（Kotlin 标准库也在内，漏掉的话安装能成功但一运行就崩）
    local libs=() j
    for j in "${STDLIB[@]}" "${APP_LIBS[@]}"; do libs+=("$(mx "$j")"); done
    # build-tools 34 自带的 D8 (R8 8.2) 处理这些依赖库时会内部空指针崩溃，优先用 libs 下的新版 R8
    local d8jar; d8jar="$(ls "$TC"/libs/r8-*.jar 2>/dev/null | head -n 1)"
    [ -n "$d8jar" ] || d8jar="$BT/lib/d8.jar"
    if ! "$JAVA_BIN" -Xmx2g -cp "$(mx "$d8jar")" com.android.tools.r8.D8 --release --min-api 26 \
        --lib "$(mx "$AJ")" --output "$(mx "$OUT/dex")" "$(mx "$OUT/classes.jar")" "${libs[@]}" > "$OUT/d8.log" 2>&1; then
        echo "D8 失败，日志末尾:"; tail -n 25 "$OUT/d8.log"; exit 1
    fi
    grep -E "^(Warning|Error): " "$OUT/d8.log" | sort | uniq -c | head -n 12 || true
    echo "== 打包"
    cp "$OUT"/dex/classes*.dex "$OUT/stage/"
    local abi so
    for abi in arm64-v8a armeabi-v7a x86 x86_64; do
        so="$(ls "$TC"/zstd_jni/"$abi"/libzstd-jni-*.so 2>/dev/null | head -n 1)"
        [ -n "$so" ] || { echo "缺少 $TC/zstd_jni/$abi/libzstd-jni-*.so（从 zstd-jni 的 AAR 里取 jni/$abi/）"; exit 1; }
        mkdir -p "$OUT/stage/lib/$abi"; cp "$so" "$OUT/stage/lib/$abi/"
    done
    # dex 与原生库都以不压缩方式放入（与已发布版本一致）
    ( cd "$OUT/stage" && "$JAR_BIN" uf0 "$(mx "$OUT/base.apk")" classes.dex lib )
    local ver; ver="$(grep -o 'versionName="[^"]*"' "$ROOT/app/src/main/AndroidManifest.xml" | cut -d'"' -f2)"
    mkdir -p "$DIST"
    "$ZIPALIGN" -f 4 "$OUT/base.apk" "$OUT/aligned.apk"
    if [ "$SIGNED" = 1 ]; then
        "$JAVA_BIN" -jar "$(mx "$BT/lib/apksigner.jar")" sign --ks "$(mx "$KS_PATH")" \
            --ks-key-alias "$KS_ALIAS" --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
            --out "$OUT/signed.apk" "$OUT/aligned.apk"
        "$JAVA_BIN" -jar "$(mx "$BT/lib/apksigner.jar")" verify --print-certs "$OUT/signed.apk" | head -n 3
        cp "$OUT/signed.apk" "$DIST/PayloadExtractor-v$ver.apk"
    else
        cp "$OUT/aligned.apk" "$DIST/PayloadExtractor-v$ver-unsigned.apk"
    fi
    ( cd "$DIST" && ls -la PayloadExtractor-v"$ver"*.apk )
}

case "$MODE" in
    build) compile; package ;;
    sign)
        : "${KS_PATH:?需要 KS_PATH / KS_ALIAS / KS_PASS}" "${KS_ALIAS:?需要 KS_PATH / KS_ALIAS / KS_PASS}" \
            "${KS_PASS:?需要 KS_PATH / KS_ALIAS / KS_PASS}"
        SIGNED=1; compile; package ;;
    test) compile; echo "== 桌面 JVM 测试"; "$JAVA_BIN" -cp "$CP_TEST" test.DesktopTestKt ;;
    meizu) compile; "$JAVA_BIN" -cp "$CP_TEST" test.MeizuDiagKt ${MODE_ARGS[@]+"${MODE_ARGS[@]}"} ;;
    real) compile; "$JAVA_BIN" -cp "$CP_TEST" test.DesktopTestKt ${MODE_ARGS[@]+"${MODE_ARGS[@]}"} ;;
    *) echo "用法: $0 [build|sign|test|meizu <链接> [分区]|real <链接>]"; exit 2 ;;
esac
