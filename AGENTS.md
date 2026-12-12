# Veradesk Agent Instructions

## Build policy: never build locally

- Do **not** run `./gradlew`, `gradle`, `assembleDebug`, `compileDebugKotlin`, or the local `aapt2`/JDK toolchain in this workspace.
- Build only through GitHub Actions:
  1. Commit the changes.
  2. Push to GitHub (`git push`).
  3. Trigger/inspect the `Android Build` workflow (`.github/workflows/android.yml`) with `gh` (e.g. `gh workflow run android.yml`, `gh run watch`, `gh run view --log`).
- Report the workflow run URL/status and the produced `host-debug.apk` / `controlled-debug.apk` artifacts instead of local build output.
- Verify changes by code review while waiting for CI; fix failures and push again.
