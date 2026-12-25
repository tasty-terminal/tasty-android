# Tasty Android

The Android app for Tasty, built with Kotlin and Jetpack Compose.

## Remote terminals

Choose a saved host under **Remote** and select **Open terminal** for a new interactive SSH shell. The host only needs an SSH server that accepts PTY and shell requests.

Choose **Tasty workspaces** to view the workspaces of a running desktop Tasty. The list uses a read-only request. Selecting a terminal attaches the entire workspace and displays that terminal in a new tab. Other clients cannot attach the same workspace until the lease ends. Closing the tab or putting the app in the background releases the connection. Tap the disconnected tab to reconnect. Reopening a plain SSH shell starts a new shell.

## Requirements

- JDK 21 (`JAVA_HOME` set)
- Android SDK with `platforms;android-37.0` and `build-tools;37.0.0`. Set `ANDROID_HOME`; `local.properties` is not committed.

- Android NDK `30.0.16248370` (`sdkmanager "ndk;30.0.16248370"`).
- Rust through rustup. `rust/rust-toolchain.toml` pins the version and the Android targets, so rustup installs them on the first build.
- cargo-ndk: `cargo install cargo-ndk --locked`.

The Gradle wrapper downloads Gradle itself. On Windows, use `gradlew.bat` (or `./gradlew` from Git Bash).

## Commands

| Purpose | Command |
|---|---|
| Check formatting | `./gradlew spotlessCheck` |
| Fix formatting | `./gradlew spotlessApply` |
| Android Lint | `./gradlew lint` |
| Likely bugs in the Kotlin code (detekt) | `./gradlew detektMain detektTest` |
| Unit tests | `./gradlew test` |
| Debug APK | `./gradlew assembleDebug` (output: `app/build/outputs/apk/debug/app-debug.apk`) |
| Rust format, Clippy, tests | `cargo fmt --all --check`, `cargo clippy --workspace --all-targets --locked -- -D warnings`, `cargo test --workspace --locked` (run in `rust/`) |

Two workflows run the checks:

- `.github/workflows/ci.yml`, the checks of every commit: the Rust checks, then the same five Gradle checks in this order, on every push to `develop`, `release` and `main` and on every pull request into one of them.
- `.github/workflows/release.yml`, the checks of a release: the tag against `main` and `versionName`, the versionCode against the last release tag on `main`, the license notice against the dependencies, security advisories, the release APK build and Lint, and the notice inside that APK. It also signs the release APK with the key in the repository secrets, and on a tag push it publishes the signed APK and the notice in a GitHub Release of the tag. It runs when a `v*` tag is pushed and when run by hand. See [the release steps](docs/dev-guide/release.md).

Formatting uses ktlint through Spotless and covers `*.kt` and `*.kts`. Rules live in `.editorconfig`. ktlint keeps `.editorconfig` cached in the Gradle daemon, so run `./gradlew --stop` after changing it.

Android Lint treats warnings as errors. Checks that only report newer upstream versions are disabled.

Kotlin compiler warnings are errors too. detekt looks for likely bugs in the app and in both kinds of tests; `detekt.yml` holds its rules and says why a rule is off. Run the two tasks above, not the plain `detekt` task: that one reads no types, so it skips most of the rules that find bugs. If a run says "compiler errors found during analysis", its findings are not reliable.

## Rust core

The app runs a local shell through `rust/tasty-mobile-core`, which wraps the desktop app's `tasty-terminal` crate (PTY and terminal emulation) and exposes it to Kotlin with UniFFI. `tasty-terminal` is a git dependency pinned to a commit of github.com/tasty-terminal/tasty; bump `rev` in `rust/Cargo.toml` on purpose.

It also depends on `tasty-net-identity` (the trusted device IDs of remote peers are its TOFU records, kept by the app's file store), a git dependency pinned to the embedded SSH shell commit of github.com/tasty-terminal/tasty-network. To move to a newer commit, set the full sha as `rev` of all three tasty-network crates in `rust/Cargo.toml` (see below) and run `cargo fetch` in `rust/` with the existing `Cargo.lock`. It records the new commit and adds the packages that commit needs, but it can also change the dependency lists of packages already in the lock (for example which `windows-sys` or `getrandom` version they point at); `cargo update -p tasty-net-identity` changes even more, so do not use it for this. Check the `Cargo.lock` diff: keep the changes of `tasty-net-identity`, `tasty-net-frame`, `tasty-net-ffi` and the packages they newly need, and undo the changes to other packages that the new commit does not need. Then run `cargo check --workspace --all-targets --locked` and commit the manifest and `Cargo.lock` together.

The UniFFI bindings of the Tasty network library, `tasty-net-ffi`, come from the same repository and are pinned to the same rev. `tasty-mobile-core` links them as an rlib, so `libtasty_mobile_core.so` carries the exports of both crates and the generator writes the Kotlin of both from it (`uniffi.tasty_net` next to `dev.tasty.android.core`). The app uses `tasty-net-frame` to route terminal input and output by surface ID. Bump all three revs together, in the same commit, so `Cargo.lock` keeps one tasty-network commit. The app opens one `TastyNet` per process over `net` under the no-backup files folder: it makes the device key there on first use and reads it afterwards, so the device ID stays the same as long as that folder does. The app's file peer key store (`file_peer_key_store`, records in `net/peers`) is the trust store `TastyNet` checks and records peers in.

The settings document that the desktop app and this one share comes from github.com/tasty-terminal/tasty-account. `tasty-mobile-core` links its bindings, `tasty-account-ffi`, the same way (`uniffi.tasty_account`). They also hold the client of Tasty Hub. The rev is a commit on its `develop`: it has no tag yet, and until the first one the document can change without a new version number. Before an app that writes these documents is released, move the rev to a tagged commit.

The library has two TLS providers of rustls: aws-lc-rs for the Hub client and ring for the Tasty network. Neither is installed as the default one, because the Hub client would take that instead of its own and lose the post-quantum key exchange. The Hub client leaves the check of a certificate to Android through `rustls-platform-verifier`; `HubTls.init` prepares it and has to succeed before a `HubClient` is made. The classes that crate calls come from its Android library, which is not on Maven Central: `settings.gradle.kts` pins the commit it is downloaded from, and `check<Variant>RustlsVerifier` compares its hash and its version with `Cargo.lock` before each build. Its manifest gives the app a network security configuration that allows plain HTTP to the hosts of certificate revocation lists only.

Which versions `Cargo.lock` may take is in [Dependencies](docs/dev-guide/dependencies.md).

Gradle builds it as part of the app:

- `cargoNdkBuild` builds `libtasty_mobile_core.so` in release mode for `arm64-v8a` and `x86_64`. Pass `-Ptasty.rustAbis=x86_64` to build one ABI while working on an emulator. The release APK packages `arm64-v8a` only.
- `uniffiBindgen` generates the Kotlin bindings (packages `dev.tasty.android.core`, `uniffi.tasty_net` and `uniffi.tasty_account`) into `app/build/generated/source/uniffi`.

## Run on an emulator

```bash
emulator -avd <avd-name> -no-snapshot -no-audio -no-boot-anim &
adb wait-for-device
adb shell 'while [ "$(getprop sys.boot_completed)" != "1" ]; do sleep 2; done'
./gradlew installDebug
adb shell am start -W -n io.github.tasty_terminal.tasty/dev.tasty.android.MainActivity
```

Create an AVD for API 37 first if you have none, for example:

```bash
sdkmanager "system-images;android-37.0;google_apis;x86_64"
avdmanager create avd -n tasty-api37 -k "system-images;android-37.0;google_apis;x86_64"
```

Stop the emulator with `adb emu kill`.
