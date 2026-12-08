# In-app updates

The app can tell you when a newer build has been pushed to GitHub (Settings and diagnostics, App updates, and a banner on
the Dashboard).

## How it works
1. Every push to the default branch runs the build workflow. After the debug and release APKs are built, the `publish`
   job replaces one GitHub release, tagged `builds`, with this build: both APKs, `SHA256SUMS.txt`, and notes that start
   with machine-readable lines (`build=`, `version=`, `commit=`, `sha256-debug=`, `sha256-release=`) followed by the
   commit message.
2. The app makes one HTTPS GET to `https://api.github.com/repos/<owner>/<repo>/releases/tags/builds`. The repository
   name is injected at build time from `GITHUB_REPOSITORY`; a local build has none, so its update checks are off
   (or pass `-Potg.updateRepo=owner/name`).
3. It compares the published build number with its own (the `b<run>` part of the version shown on the About screen). A
   higher number is offered. The APK that matches the installed variant (debug or release) is chosen.
4. **Download update** downloads the APK inside the app into its private cache folder (`updates/`), with a progress bar and
   a Cancel button. **Install update** then hands the file to Android's package installer, which shows its own
   confirmation screen. The first time, Android asks you to allow "Install unknown apps" for this app (the app declares
   `REQUEST_INSTALL_PACKAGES` for this). **Release page** still opens the release in the browser.
5. When the release notes carry a `sha256-...` line for your variant, the downloaded file is hashed and compared; a
   mismatch discards the file. A file already in the cache is hashed again before it is offered. When the release has no
   hash, the card says **not verified** and offers the install only on Android's signature check.
6. After the update installs, the app deletes the cached APK (`UpdateCleanupReceiver`, on `MY_PACKAGE_REPLACED`).

## What it does not do, and limits
- It never sends a device identifier, firmware, log, account or token.
- The release information request follows no redirects and reads at most 1 MB.
- The APK download only starts from an `https://github.com/<repo>/releases/download/...` address. It follows at most 5
  redirects (GitHub serves the file from its CDN), each of which must be `https`; the redirect targets are not checked
  beyond that. It stops at 100 MiB (104,857,600 bytes) and deletes the partial file on failure or cancel.
- **The SHA-256 is published in the same release as the APK.** It catches a corrupted or truncated download. It does not
  protect against someone who can edit your release; Android's same-key check on install does.
- **The repository must be public.** The app sends no login, so GitHub answers 404 for a private repository.
- Android installs an update only if it is signed with the same key as the installed app (your persistent key from
  `docs/CI_SIGNING.md`). An APK built with GitHub's temporary key cannot update one signed with yours.
- The first version that contains the updater has to be installed by hand once.
- An update must keep the same application id as the installed app. Builds up to 1.5.x used `com.example.otgfastbootflasher`;
  1.6.0 and later use `com.xenus.off`, so an old install cannot be updated in place: it offers the new build, and Android
  installs it as a second app.
- The download and install flow has no automated tests of its own (only the URL checks and the hash comparison do); it
  has not been verified on hardware.
- Only the default branch publishes, and each publish replaces the previous release, so old builds are not kept there.
- It cannot tell whether a build is good. A build that passed CI can still be wrong; read the notes first.
