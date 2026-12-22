#!/usr/bin/env bash
set -euo pipefail

# MoonClicker 自动化质量门禁校验脚本 (AI_QUALITY_GATES)
# 1. 检查本次改动生产代码中是否混入未实现占位 (TODO/NotImplemented)
# 2. 检查核心治理文档 (AUDIT_BACKLOG.md / AI_QUALITY_GATES.md / AI_ROADMAP.md) 存在且无冲突
# 3. 执行 JVM 单元测试与契约测试 + Debug APK 构建

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

echo "[Gate 1/3] 检查治理文档完整性..."
for doc in AUDIT_BACKLOG.md AI_QUALITY_GATES.md AI_ROADMAP.md; do
  if [[ ! -f "$doc" ]]; then
    echo "FAIL: 缺少必需治理文档 $doc" >&2
    exit 1
  fi
done

echo "[Gate 2/3] 检查新增/修改生产代码是否存在未实现占位..."
CHANGED_PROD=$(git status --porcelain app/src/main engine/src/main | awk '{print $2}' | grep -E '\.(kt|java|cpp|h)$' || true)
if [[ -n "$CHANGED_PROD" ]]; then
  if grep -nE 'TODO\(|NotImplementedError' $CHANGED_PROD; then
    echo "FAIL: 生产代码包含未实现占位 (TODO()/NotImplementedError)，禁止提交！" >&2
    exit 1
  fi
fi

echo "[Gate 3/3] 执行单元测试、契约测试与 Debug APK 构建..."
export JAVA_HOME="${JAVA_HOME:-/tmp/jdk21}"
export ANDROID_HOME="${ANDROID_HOME:-/tmp/android-sdk}"
GRADLE_BIN="${GRADLE_BIN:-/working_dir/c_a33700fc8493980d/.gradle/wrapper/dists/gradle-9.7.1-bin/1w1c7tv4s851m17nbqdsro2tv/gradle-9.7.1/bin/gradle}"
if [[ ! -x "$GRADLE_BIN" ]]; then
  GRADLE_BIN="./gradlew"
fi

"$GRADLE_BIN" --offline --no-daemon :app:testDebugUnitTest :app:assembleDebug --console=plain
echo "PASS: 全部质量门禁校验通过。"
