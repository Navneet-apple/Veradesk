# Building

## Android Studio

1. Install JDK 17 and Android SDK Platform 34, Build-Tools 34.0.0.
2. Open the repository root.
3. Let Gradle sync. The wrapper uses Gradle 8.7.
4. Select the `host` or `controlled` run configuration, or build:

```bash
./gradlew :host:assembleDebug :controlled:assembleDebug
```

Debug APKs are written to:

```text
host/build/outputs/apk/debug/host-debug.apk
controlled/build/outputs/apk/debug/controlled-debug.apk
```

Install with:

```bash
adb install -r host/build/outputs/apk/debug/host-debug.apk
adb install -r controlled/build/outputs/apk/debug/controlled-debug.apk
```

## Versions

- Android Gradle Plugin 8.5.2
- Kotlin 1.9.24
- Gradle 8.7
- compileSdk 34
- minSdk 29
- targetSdk 34
- Java/Kotlin target 17

`local.properties` must point at your SDK:

```properties
sdk.dir=/path/to/Android/Sdk
```

It is intentionally ignored by git.

## Release signing

Create a keystore and configure a release signing config in the module build
files, or build an unsigned release and sign it with `apksigner`. Do not ship
the debug APK for real support work. The controlled app has powerful root
access; protect the signing key accordingly.

## ARM64 Linux / PRoot notes

This repository was built in an Alpine aarch64 PRoot environment without
Android Studio. The Android SDK ships an x86_64 `aapt2`, which cannot run
natively on ARM64. The build used a qemu-x86_64 user-mode wrapper.

If you see an error like `cannot execute binary file: Exec format error` from
`aapt2` on ARM64, install qemu user mode and an x86_64 glibc rootfs, then create
a wrapper:

```bash
#!/bin/sh
export QEMU_LD_PREFIX=/path/to/x86_64/rootfs
export LD_LIBRARY_PATH=/path/to/x86_64/rootfs/lib/x86_64-linux-gnu:/path/to/x86_64/rootfs/usr/lib/x86_64-linux-gnu
exec /path/to/qemu-x86_64 /path/to/aapt2-real "$@"
```

Pass the wrapper to Gradle:

```bash
./gradlew -Pandroid.aapt2FromMavenOverride=/path/to/aapt2-wrapper \
  :host:assembleDebug :controlled:assembleDebug
```

The x86_64 rootfs needs `libc6`, `libstdc++6` and `zlib1g` (or equivalent).
The loader symlink must be valid inside the rootfs, for example:

```text
lib64/ld-linux-x86-64.so.2 -> ../lib/x86_64-linux-gnu/ld-linux-x86-64.so.2
```

AAPT2 is also used for `processDebugResources`; the override must be present for
both compile and assemble tasks.

### Current workspace layout

The development environment used:

```text
/tmp/opencode/vd/toolchain/sysroot/usr/lib/jvm/java-17-openjdk
/tmp/opencode/vd/toolchain/sdk
/tmp/opencode/vd/toolchain/gradle-8.7
/tmp/opencode/vd/x86root
/tmp/opencode/vd/aapt2
/tmp/opencode/vd/aapt2-real
```

Build command used there:

```bash
export JAVA_HOME=/tmp/opencode/vd/toolchain/sysroot/usr/lib/jvm/java-17-openjdk
export PATH="$JAVA_HOME/bin:/tmp/opencode/vd/toolchain/gradle-8.7/bin:$PATH"
export LD_LIBRARY_PATH=/tmp/opencode/vd/toolchain/sysroot/usr/lib:/tmp/opencode/vd/toolchain/sysroot/lib
export ANDROID_HOME=/tmp/opencode/vd/toolchain/sdk
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export GRADLE_OPTS="-Djavax.net.ssl.trustStore=/tmp/opencode/vd/toolchain/jdk/lib/security/cacerts -Djavax.net.ssl.trustStorePassword=changeit"

gradle --no-daemon \
  -Pandroid.aapt2FromMavenOverride=/tmp/opencode/vd/aapt2 \
  :host:assembleDebug :controlled:assembleDebug --console=plain
```

The first configuration takes a few minutes; dependencies are then cached.
Avoid `--offline` until the Gradle and Maven caches are populated.

## Troubleshooting

- **`SDK location not found`**: create `local.properties` with `sdk.dir`.
- **`aapt2` exec format error**: use the wrapper above.
- **`No such file or directory` for the x86_64 loader**: fix the relative loader
  symlink inside the rootfs.
- **TLS/PKIX errors while resolving dependencies**: point Gradle at a valid
  truststore with `GRADLE_OPTS`, or fix the network/proxy.
- **Relay connect timeout**: check the relay port, firewall and that both apps
  use the same room and pairing code.
- **Screen authorization error**: re-open the controlled app, authorize screen
  sharing again, and keep the foreground service running.
