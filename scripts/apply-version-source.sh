#!/usr/bin/env bash
# One-time edit of app/build.gradle.kts so the app version comes from version.properties.
# Safe by design: it checks that the file looks exactly as expected, changes nothing if it does not,
# and can be run again without harm. Review the result with:  git diff app/build.gradle.kts
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
F="$ROOT/app/build.gradle.kts"
V="$ROOT/version.properties"
die() { echo "NOT CHANGED: $*" >&2; exit 1; }

[ -f "$F" ] || die "$F not found. Run this from inside the repository."

if grep -q 'version\.properties' "$F"; then
  echo "Already applied: app/build.gradle.kts already reads version.properties. Nothing to do."
  exit 0
fi

pat_code='^[[:space:]]*versionCode[[:space:]]*=[[:space:]]*[0-9]+[[:space:]]*$'
pat_name='^[[:space:]]*versionName[[:space:]]*=[[:space:]]*"[^"]*"[[:space:]]*$'
pat_app='^val appId[[:space:]]*='
for p in "$pat_code" "$pat_name" "$pat_app"; do
  n="$(grep -cE "$p" "$F" || true)"
  [ "$n" = "1" ] || die "expected exactly one line matching /$p/ in app/build.gradle.kts but found $n. Send me the file and I will adapt the script."
done

# Create version.properties from the values currently in the file if it does not exist yet.
if [ ! -f "$V" ]; then
  code="$(grep -E "$pat_code" "$F" | sed -E 's/[^0-9]//g')"
  name="$(grep -E "$pat_name" "$F" | sed -E 's/^[^"]*"([^"]*)".*$/\1/')"
  printf 'versionName=%s\nversionCode=%s\n' "$name" "$code" > "$V"
  echo "Created version.properties from the current build.gradle.kts values ($name / $code)."
fi

tmp="$(mktemp)"; block="$(mktemp)"
trap 'rm -f "$tmp" "$block"' EXIT
cat > "$block" <<'KTS'
// Single source of truth for the app version: edit version.properties, nothing else (see docs/VERSIONING.md).
// GitHub builds append "+b<run number>.<commit>" so every build identifies itself on the About screen.
val otgVersionProps = java.util.Properties().apply {
    rootProject.file("version.properties").inputStream().use { load(it) }
}
val otgVersionCode: Int = otgVersionProps.getProperty("versionCode").trim().toInt()
val otgBaseName: String = otgVersionProps.getProperty("versionName").trim()
val otgBuildSuffix: String = providers.environmentVariable("GITHUB_RUN_NUMBER").orNull?.let { run ->
    "+b$run." + (providers.environmentVariable("GITHUB_SHA").orNull?.take(7) ?: "local")
} ?: ""
KTS

awk -v blockfile="$block" -v code_re="$pat_code" -v name_re="$pat_name" -v app_re="$pat_app" '
  $0 ~ app_re && !inserted { print; print ""; while ((getline line < blockfile) > 0) print line; inserted = 1; next }
  $0 ~ code_re { match($0, /^[[:space:]]*/); print substr($0, 1, RLENGTH) "versionCode = otgVersionCode"; next }
  $0 ~ name_re { match($0, /^[[:space:]]*/); print substr($0, 1, RLENGTH) "versionName = otgBaseName + otgBuildSuffix"; next }
  { print }
' "$F" > "$tmp"

# Verify the result before replacing the original.
grep -q 'versionCode = otgVersionCode' "$tmp" && grep -q 'versionName = otgBaseName + otgBuildSuffix' "$tmp" \
  && grep -q 'val otgVersionProps' "$tmp" || die "internal check failed; the file was left untouched."
# BuildConfig.VERSION_NAME (used by the About screen) is only generated when this is switched on.
if ! grep -qE '^[[:space:]]*buildConfig[[:space:]]*=[[:space:]]*true' "$tmp"; then
  echo "WARNING: 'buildConfig = true' is missing in buildFeatures { }. The About screen needs it (see PATCH-README)." >&2
fi

cat "$tmp" > "$F"
echo "Done. app/build.gradle.kts now reads version.properties."
echo "From now on, change the version ONLY in version.properties. It currently says: $(grep -v '^#' "$V" | tr '\n' ' ')"
