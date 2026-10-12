#!/usr/bin/env bash
# Compiles and tests the pure-Kotlin :core module WITHOUT network access, using the
# Kotlin compiler and JUnit 4 jars that ship inside a local Gradle distribution.
# This is a fallback for offline environments. The normal way is:  ./gradlew :core:test
#
# Usage: scripts/run-core-tests.sh [path-to-gradle-home]   (default: /opt/gradle-8.14.3)
set -euo pipefail
GRADLE_HOME="${1:-/opt/gradle-8.14.3}"
L="$GRADLE_HOME/lib"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${TMPDIR:-/tmp}/otg-core-build"
rm -rf "$OUT"; mkdir -p "$OUT/main" "$OUT/test"

COMPILER_CP="$L/kotlin-compiler-embeddable-2.0.21.jar:$L/kotlin-stdlib-2.0.21.jar:$L/kotlin-script-runtime-2.0.21.jar:$L/kotlin-reflect-2.0.21.jar:$L/kotlin-daemon-embeddable-2.0.21.jar:$L/trove4j-1.0.20200330.jar:$L/annotations-24.0.1.jar:$L/kotlinx-coroutines-core-jvm-1.6.4.jar"
STDLIB="$L/kotlin-stdlib-2.0.21.jar"
JUNIT="$L/junit-4.13.2.jar:$L/hamcrest-core-1.3.jar"

kc() { java -cp "$COMPILER_CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 17 -Werror "$@"; }

echo "== compiling core/main =="
kc -cp "$STDLIB" -d "$OUT/main" $(find "$ROOT/core/src/main" -name '*.kt')
echo "== compiling core/test =="
kc -Xfriend-paths="$OUT/main" -cp "$STDLIB:$JUNIT:$OUT/main" -d "$OUT/test" $(find "$ROOT/core/src/test" -name '*.kt')

CLASSES=$(cd "$OUT/test" && find . -name '*Test.class' | sed 's#^\./##; s#\.class$##; s#/#.#g' | sort | tr '\n' ' ')
echo "== running JUnit =="
java -cp "$STDLIB:$JUNIT:$OUT/main:$OUT/test" org.junit.runner.JUnitCore $CLASSES
