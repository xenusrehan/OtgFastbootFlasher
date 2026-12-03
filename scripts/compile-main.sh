#!/usr/bin/env bash
# Quick compile check of :core main sources (offline). See run-core-tests.sh.
set -euo pipefail
L="${1:-/opt/gradle-8.14.3}/lib"; ROOT="$(cd "$(dirname "$0")/.." && pwd)"; OUT="${TMPDIR:-/tmp}/otg-core-compile"; rm -rf "$OUT"; mkdir -p "$OUT"
java -cp "$L/kotlin-compiler-embeddable-2.0.21.jar:$L/kotlin-stdlib-2.0.21.jar:$L/kotlin-script-runtime-2.0.21.jar:$L/kotlin-reflect-2.0.21.jar:$L/kotlin-daemon-embeddable-2.0.21.jar:$L/trove4j-1.0.20200330.jar:$L/annotations-24.0.1.jar:$L/kotlinx-coroutines-core-jvm-1.6.4.jar" \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 17 -Werror -cp "$L/kotlin-stdlib-2.0.21.jar" -d "$OUT" $(find "$ROOT/core/src/main" -name '*.kt') 2>&1 | { grep -v JAVA_TOOL_OPTIONS || true; }
echo "compile finished (exit status of compiler: ${PIPESTATUS[0]})"
