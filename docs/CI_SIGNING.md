# Building the debug APK on GitHub, and keeping the same signature

Every Android APK is signed. Android only lets a new APK **update** an installed one if both are signed with the
same key. GitHub's build machines are thrown away after each run, so by default every build gets a *new* random debug
key, and the second APK you install will be refused ("App not installed as package conflicts with an existing
package") until you uninstall the first one.

The workflow therefore supports an optional, persistent key of your own:

| Secrets set? | What the "Debug APK" job does | Artifact name |
|---|---|---|
| All four | Checks the key early, signs with it | `otg-fastboot-flasher-debug` |
| Missing or incomplete | Still builds, with GitHub's temporary key, and prints a warning | `otg-fastboot-flasher-debug-TEMPORARY-KEY` |
| All four but wrong | Stops in the **Prepare persistent debug signing** step with a plain-words message | (none) |

There are two jobs. **Debug APK** (package `...otgfastbootflasher.debug`) is for testing. **Signed release APK**
(package `...otgfastbootflasher`, minified, artifact `otg-fastboot-flasher-release`) runs on every push as well as on a
manual run, and always needs all four secrets, because an unsigned release APK cannot be installed. The two install
side by side. The release job checks the signature with `apksigner` and records the certificate in `SIGNING.txt`.

The debug job never fails just because the secrets are missing. If it fails, open the run: the **summary** shows the first
errors, and the `build-log` artifact holds the whole log.

## One-time setup (works on a tablet with Termux)

1. In Termux: `pkg install openjdk-17`, then clone or unpack this project and run
   `bash scripts/make-debug-keystore.sh`. It creates `~/otg-signing/otg-debug.jks` (your key) and
   `~/otg-signing/github-secrets.txt` (the four values), outside the repository so they cannot be committed by accident.
2. On GitHub: repository **Settings, Secrets and variables, Actions, New repository secret**. Create
   `OTG_KEYSTORE_PASSWORD`, `OTG_KEY_PASSWORD`, `OTG_KEY_ALIAS` and `OTG_KEYSTORE_B64` with the values from that file.
   `OTG_KEYSTORE_B64` is one very long line; copy all of it.
3. Back up `otg-debug.jks` somewhere private. Delete `github-secrets.txt` afterwards. Never commit either.

## Switching to the persistent key

If an APK signed with a *different* key is already installed (for example one from a run before the secrets existed),
Android refuses the update once. Uninstall the app one time, then install the new APK. This app keeps only its
own settings, a device profile you may have imported, a history of operations and its ADB key (the phone will ask you to
authorise the tablet again), so nothing irreplaceable is lost.
After that, every build signed with the persistent key updates the previous one in place.

To confirm two APKs share a key, compare the `certificate SHA-256 digest` line at the end of `SHA256SUMS.txt` in the
artifact. It is also printed by `make-debug-keystore.sh` as "Certificate fingerprint".
