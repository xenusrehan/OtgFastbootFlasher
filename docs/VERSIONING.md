# Changing the app version

Edit **`version.properties`** (repository root). That is the only place.

```
versionName=0.2.5
versionCode=5
```

- `versionName` is what you read. Use any text, normally `major.minor.patch`.
- `versionCode` is a whole number that must only go **up**. Android refuses to install an APK with a lower
  `versionCode` than the one installed. Raise it by 1 for every version you install.

What follows automatically: the APK's version, the **Version** line on the app's *Settings and diagnostics* screen,
and the version Android shows in its app info.

## Build identifier

Builds made by GitHub add the build number and commit to the name, for example `0.2.4+b57.a1b2c3d`:
`57` is the run number shown on the GitHub Actions page, `a1b2c3d` is the commit. A build made on a computer
without GitHub shows only `0.2.4`. This lets you tell two builds apart even if nobody changed `versionName`,
and match an installed app to a specific run.

## One-time setup (already done if `app/build.gradle.kts` mentions `version.properties`)

From the repository folder in Termux: `bash scripts/apply-version-source.sh`, then review with
`git diff app/build.gradle.kts`, commit and push. The script edits only the version lines and refuses to touch the
file if it does not look as expected.
