# Tasty Android

The Android app for Tasty, built with Kotlin and Jetpack Compose.

## Remote terminals

Choose a saved host under **Remote** and select **Open terminal** for a new interactive SSH shell. The host only needs an SSH server that accepts PTY and shell requests.

Choose **Tasty workspaces** to view the workspaces of a running desktop Tasty. The list uses a read-only request. Selecting a terminal attaches the entire workspace and displays that terminal in a new tab. Other clients cannot attach the same workspace until the lease ends. Closing the tab or putting the app in the background releases the connection. Tap the disconnected tab to reconnect. Reopening a plain SSH shell starts a new shell.

## Mouse input

On buttons and menu items, a right-click performs the long-press action. For example, right-click a workspace or a terminal tab to open its menu without switching to it. A right-click on a control with no long-press action does nothing. This rule applies only to buttons and menus. Terminal content, text fields and document viewers keep their own input behavior.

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
| Unit tests | `./gradlew testDebugUnitTest` |
| Debug APK | `./gradlew assembleDebug` (output: `app/build/outputs/apk/debug/app-debug.apk`) |
| Rust format, Clippy, tests | `cargo fmt --all --check`, `cargo clippy --workspace --all-targets --locked -- -D warnings`, `cargo test --workspace --locked` (run in `rust/`) |

Debug builds also have a second launcher, an experiment that pairs with a PC on the same network by QR code: see [the pairing lab](docs/dev-guide/pairing-lab.md) (in Korean).

While developing, every build and check uses the debug profile, because it is quicker. The checks on GitHub (`ci.yml` and `release.yml`) start automatically only when a version tag (`v*`) is pushed; otherwise they run only when started by hand (`workflow_dispatch`). The release profile is built only by the release checks in `release.yml`, and when you run `./gradlew assembleRelease` yourself because you need a fast terminal.

Two workflows run the checks:

- `.github/workflows/ci.yml`: the Rust checks, then the five Gradle checks of the table (all but "Fix formatting"), in the debug profile. It runs when a `v*` tag is pushed and when run by hand. It does not run on branch pushes or pull requests, so running the commands above locally before a push is the only check of that push. The pre-commit hook checks something only in a clone that sets `tasty.localCheck`.
- `.github/workflows/release.yml`, the checks of a release: the tag against `main` and `versionName`, the versionCode against the last release tag on `main`, the license notice against the dependencies, security advisories, the release APK build and Lint, and the notice inside that APK. It also signs the release APK with the key in the repository secrets, and on a tag push it publishes the signed APK and the notice in a GitHub Release of the tag. It runs when a `v*` tag is pushed and when run by hand. See [the release steps](docs/dev-guide/release.md).

Formatting uses ktlint through Spotless and covers `*.kt` and `*.kts`. Rules live in `.editorconfig`. ktlint keeps `.editorconfig` cached in the Gradle daemon, so run `./gradlew --stop` after changing it.

Android Lint treats warnings as errors. Checks that only report newer upstream versions are disabled.

Kotlin compiler warnings are errors too. detekt looks for likely bugs in the app and in both kinds of tests; `detekt.yml` holds its rules and says why a rule is off. Run the two tasks above, not the plain `detekt` task: that one reads no types, so it skips most of the rules that find bugs. If a run says "compiler errors found during analysis", its findings are not reliable.

## Rust core

The app runs a local shell through `rust/tasty-mobile-core`, which wraps the desktop app's `tasty-terminal` crate (PTY and terminal emulation) and exposes it to Kotlin with UniFFI. `tasty-terminal` is a git dependency pinned to a commit of github.com/tasty-terminal/tasty; bump `rev` in `rust/Cargo.toml` on purpose.

It also depends on `tasty-net-identity` (the trusted device IDs of remote peers are its TOFU records, kept by the app's file store), a git dependency pinned to the embedded SSH shell commit of github.com/tasty-terminal/tasty-network. To move to a newer commit, set the full sha as `rev` of all three tasty-network crates in `rust/Cargo.toml` (see below) and run `cargo fetch` in `rust/` with the existing `Cargo.lock`. It records the new commit and adds the packages that commit needs, but it can also change the dependency lists of packages already in the lock (for example which `windows-sys` or `getrandom` version they point at); `cargo update -p tasty-net-identity` changes even more, so do not use it for this. Check the `Cargo.lock` diff: keep the changes of `tasty-net-identity`, `tasty-net-frame`, `tasty-net-ffi` and the packages they newly need, and undo the changes to other packages that the new commit does not need. Then run `cargo check --workspace --all-targets --locked` and commit the manifest and `Cargo.lock` together.

The UniFFI bindings of the Tasty network library, `tasty-net-ffi`, come from the same repository and are pinned to the same rev. `tasty-mobile-core` links them as an rlib, so `libtasty_mobile_core.so` carries the exports of both crates and the generator writes the Kotlin of both from it (`uniffi.tasty_net` next to `dev.tasty.android.core`). The app uses `tasty-net-frame` to route terminal input and output by surface ID. Bump all three revs together, in the same commit, so `Cargo.lock` keeps one tasty-network commit. The app opens one `TastyNet` per process over `net` under the no-backup files folder: it makes the device key there on first use and reads it afterwards, so the device ID stays the same as long as that folder does. The one exception is the debug-only [pairing lab](docs/dev-guide/pairing-lab.md), which opens a second one over the same folder while it verifies a connection. The app's file peer key store (`file_peer_key_store`, records in `net/peers`) is the trust store `TastyNet` checks and records peers in.

The settings document that the desktop app and this one share comes from github.com/tasty-terminal/tasty-account. `tasty-mobile-core` links its bindings, `tasty-account-ffi`, the same way (`uniffi.tasty_account`), without the default feature `hub`, so the Hub client and its HTTP and TLS crates are not in the app. The rev is a commit on its `develop`: it has no tag yet, and until the first one the document can change without a new version number. Before an app that writes these documents is released, move the rev to a tagged commit.

Which versions `Cargo.lock` may take is in [Dependencies](docs/dev-guide/dependencies.md).

Gradle builds it as part of the app:

- `cargoNdkBuildDebug` (debug variant, unit tests, device tests) builds `libtasty_mobile_core.so` in the debug profile and `cargoNdkBuildRelease` (release variant) in the release profile, for `arm64-v8a` and `x86_64`, into `app/build/rust/<debug|release>/jniLibs`. The terminal of the debug variant is slow; for a fast one, build the release variant (`./gradlew assembleRelease`). Pass `-Ptasty.rustAbis=x86_64` to build one ABI while working on an emulator. The release APK packages `arm64-v8a` only.
- `uniffiBindgenDebug` and `uniffiBindgenRelease` generate the Kotlin bindings (packages `dev.tasty.android.core`, `uniffi.tasty_net` and `uniffi.tasty_account`) into `app/build/generated/source/uniffi/<debug|release>`.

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
