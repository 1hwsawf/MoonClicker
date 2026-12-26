#!/usr/bin/env bash
set -euo pipefail

# MoonClicker 自动化质量门禁校验脚本 (AI_QUALITY_GATES / AUD-D4)
# Gate 1: 检查核心治理文档与 version.properties 版本格式完整性
# Gate 2: 静态卫生检查（禁止未实现占位 TODO()/NotImplementedError 与空 catch 吞异常）
# Gate 3: MCP Schema 契约快照校验 + 全量 JVM 单元测试与契约测试 (:app:testDebugUnitTest)
# Gate 4: Debug APK 全量编译打包与核心 Native .so 完整性校验 (:app:assembleDebug)

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

echo "[Gate 1/4] 检查治理文档与版本号格式完整性..."
for doc in AUDIT_BACKLOG.md AI_QUALITY_GATES.md AI_ROADMAP.md version.properties docs/mcp-schema-snapshot.json; do
  if [[ ! -f "$doc" ]]; then
    echo "FAIL: 缺少必需治理文档或契约快照 $doc" >&2
    exit 1
  fi
done
if ! grep -qE '^VERSION_CODE=[1-9][0-9]*$' version.properties || ! grep -qE '^VERSION_NAME=[0-9]+\.[0-9]+\.[0-9]+$' version.properties; then
  echo "FAIL: version.properties 格式非法（需包含正整数 VERSION_CODE 与语义化 VERSION_NAME）" >&2
  exit 1
fi

echo "[Gate 2/4] 静态代码卫生检查（占位符 / 空 catch / 安全底线）..."
CHANGED_PROD=$(git status --porcelain app/src/main engine/src/main | awk '{print $2}' | grep -E '\.(kt|java|cpp|h)$' || true)
if [[ -n "$CHANGED_PROD" ]]; then
  if grep -nE 'TODO\(|NotImplementedError' $CHANGED_PROD; then
    echo "FAIL: 生产代码包含未实现占位 (TODO()/NotImplementedError)，禁止提交！" >&2
    exit 1
  fi
  if grep -nE 'catch\s*\([^)]*\)\s*\{\s*\}' $CHANGED_PROD; then
    echo "FAIL: 生产代码包含空 catch 静默吞异常块，请记录日志或显式处理！" >&2
    exit 1
  fi
fi

export JAVA_HOME="${JAVA_HOME:-/tmp/jdk21}"
export ANDROID_HOME="${ANDROID_HOME:-/tmp/android-sdk}"
GRADLE_BIN="${GRADLE_BIN:-/working_dir/c_a33700fc8493980d/.gradle/wrapper/dists/gradle-9.7.1-bin/1w1c7tv4s851m17nbqdsro2tv/gradle-9.7.1/bin/gradle}"
if [[ ! -x "$GRADLE_BIN" ]]; then
  GRADLE_BIN="./gradlew"
fi

# 自动探测 NDK 工具链是否存在：无 NDK 时由 engine/build.gradle.kts 自动切换至 prebuilt-jniLibs
NDK_TOOLCHAIN=$(ls "$ANDROID_HOME"/ndk/*/build/cmake/android.toolchain.cmake 2>/dev/null | head -n 1 || true)
if [[ -z "$NDK_TOOLCHAIN" ]]; then
  echo "INFO: 未检测到本地 NDK 工具链，将由 engine/prebuilt-jniLibs 打包预编译 Native 产物。"
  STUB_STRIP_DIR="$ANDROID_HOME/ndk/27.2.12479018/toolchains/llvm/prebuilt/linux-x86_64/bin"
  if [[ ! -x "$STUB_STRIP_DIR/llvm-strip" && -x "/usr/bin/llvm-strip" ]]; then
    mkdir -p "$STUB_STRIP_DIR"
    ln -sf /usr/bin/llvm-strip "$STUB_STRIP_DIR/llvm-strip"
  fi
fi

echo "[Gate 3/4] 执行 MCP Schema 契约快照校验与全量 JVM 单元测试..."
"$GRADLE_BIN" --offline --no-daemon :app:testDebugUnitTest --console=plain

echo "[Gate 4/4] 执行 Debug APK 全量编译打包与核心 .so 完整性校验..."
"$GRADLE_BIN" --offline --no-daemon :app:assembleDebug --console=plain

python3 - << 'EOF'
import sys, zipfile
apk = "app/build/outputs/apk/debug/app-arm64-v8a-debug.apk"
required = [
    "lib/arm64-v8a/libmoonclicker_native.so",
    "lib/arm64-v8a/libc++_shared.so",
    "lib/arm64-v8a/libpikafish.so",
]
with zipfile.ZipFile(apk) as zf:
    names = set(zf.namelist())
missing = [r for r in required if r not in names]
if missing:
    print(f"FAIL: APK 缺少核心 Native 库: {missing}", file=sys.stderr)
    sys.exit(1)
print("OK: APK 核心 Native 库完整性校验通过:", ", ".join(required))
EOF

echo "PASS: 全部 4 道质量门禁校验通过。"
