#!/usr/bin/env bash
# Creates the persistent debug-signing key used by the GitHub Actions "Debug APK" job and writes the four
# values you must store as GitHub repository secrets. Works in Termux (pkg install openjdk-17) and on Linux/macOS.
#
#   bash scripts/make-debug-keystore.sh [output-folder]        (default: ~/otg-signing, OUTSIDE the repository)
#
# The key is created as a JKS file with ONE password for both the keystore and the key. That avoids the most
# common failure: a PKCS12 keystore whose key password differs from its store password.
#
# KEEP otg-debug.jks SAFE (back it up somewhere private, never commit it). If you lose it, APKs built later can no
# longer update the one installed on your tablet; you would have to uninstall and reinstall once.
set -euo pipefail

OUT_DIR="${1:-$HOME/otg-signing}"
ALIAS="otgdebug"
JKS="$OUT_DIR/otg-debug.jks"
SECRETS="$OUT_DIR/github-secrets.txt"

command -v keytool >/dev/null 2>&1 || { echo "keytool not found. In Termux run: pkg install openjdk-17" >&2; exit 1; }
command -v base64  >/dev/null 2>&1 || { echo "base64 not found." >&2; exit 1; }
if [ -e "$JKS" ]; then
  echo "$JKS already exists. Not overwriting it: it is your signing identity." >&2
  exit 1
fi
mkdir -p "$OUT_DIR"
chmod 700 "$OUT_DIR"

# 24 random bytes -> base64 -> drop the symbols that are awkward in shells and web forms. No pipe is closed early, so
# this is safe under "set -o pipefail".
PASS="$(head -c 24 /dev/urandom | base64 | tr -d '/+=\n')"
[ "${#PASS}" -ge 20 ] || { echo "Could not generate a password." >&2; exit 1; }

# keytool prints a long "JKS is a proprietary format" warning on every call. Show its output only if it fails.
kt() { local out; out="$(keytool "$@" 2>&1)" || { echo "$out" >&2; return 1; }; KT_OUT="$out"; }

export OTG_PASS="$PASS"
umask 077
kt -genkeypair -keystore "$JKS" -storetype JKS -alias "$ALIAS" \
  -keyalg RSA -keysize 2048 -validity 36500 \
  -dname "CN=OTG Fastboot Flasher debug, O=Personal, C=IN" \
  -storepass:env OTG_PASS -keypass:env OTG_PASS

# Prove the result works before telling the user to rely on it.
kt -list -keystore "$JKS" -storepass:env OTG_PASS -alias "$ALIAS"
FINGERPRINT="$(printf '%s\n' "$KT_OUT" | grep -i 'SHA-256' || true)"
kt -certreq -keystore "$JKS" -storepass:env OTG_PASS -alias "$ALIAS" -keypass:env OTG_PASS -file "$OUT_DIR/.check.csr"
rm -f "$OUT_DIR/.check.csr"

B64="$(base64 < "$JKS" | tr -d '\n')"
{
  echo "Create these four repository secrets on GitHub"
  echo "(repository > Settings > Secrets and variables > Actions > New repository secret):"
  echo
  echo "OTG_KEYSTORE_PASSWORD"
  echo "$PASS"
  echo
  echo "OTG_KEY_PASSWORD"
  echo "$PASS"
  echo
  echo "OTG_KEY_ALIAS"
  echo "$ALIAS"
  echo
  echo "OTG_KEYSTORE_B64   (one very long line, copy all of it)"
  echo "$B64"
} > "$SECRETS"

echo "Created:"
echo "  $JKS             your signing key. BACK IT UP. Never commit or share it."
echo "  $SECRETS   the four secret values to paste into GitHub. Delete it after you have pasted them."
echo
echo "Certificate fingerprint of the new key (for your records; the APK build prints the same value):"
echo "  $FINGERPRINT"
