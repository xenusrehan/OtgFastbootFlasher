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
4. **Download** opens the APK address in the browser. The app does not install anything itself.

## What it does not do, and limits
- It never sends a device identifier, firmware, log, account or token. It follows no redirects, reads at most 1 MB, and only
  offers `https://github.com/<repo>/releases/download/...` addresses.
- **The repository must be public.** The app sends no login, so GitHub answers 404 for a private repository.
- Android installs an update only if it is signed with the same key as the installed app (your persistent key from
  `docs/CI_SIGNING.md`). An APK built with GitHub's temporary key cannot update one signed with yours.
- The first version that contains the updater has to be installed by hand once.
- Only the default branch publishes, and each publish replaces the previous release, so old builds are not kept there.
- It cannot tell whether a build is good. A build that passed CI can still be wrong; read the notes first.
