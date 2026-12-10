# Vendored crates

Copies of crates.io crates that the workspace patches (`[patch.crates-io]` in `../Cargo.toml`).
They are not members of the workspace (`exclude = ["vendor"]`), so its format, lint and test
checks do not run on them.

## rquickjs-sys 0.15.0

The QuickJS bindings of rquickjs (MIT; QuickJS itself is MIT, `rquickjs-sys/quickjs/LICENSE`).

Why: the published crate ships prebuilt Rust bindings for desktop and wasm targets only. For any
other target it needs its `bindgen` feature, which runs libclang while the app builds. Building
the app for Android on Windows with cargo-ndk could not do that (libclang of the NDK not found or
not loadable, and the target given to clang carries no API level). So the two Android bindings
are made once, ahead, and kept here.

What differs from the published crate (`rquickjs-sys-0.15.0.crate`, sha256
`a0204d8d85764c3e52c58764a91cfcd962d4f3eeb7cba6f37f570e86d4c3a940`, the checksum crates.io gives):

- Added: `src/bindings/aarch64-linux-android.rs` and `src/bindings/x86_64-linux-android.rs`.
- Added: `LICENSE`, the license of the rquickjs repository at the commit the crate was published
  from (`65683b3eb73a1818287357ddf2c3fddd23d281d4`, `LICENSE`). The published crate has no license
  file of its own; the app's notices take this one and `quickjs/LICENSE` (`../about.toml`).
- Left out, as no Android build reads them: `vendor/` (a prebuilt wasi libc and its headers, for
  the `wasm32-unknown-unknown` target only), `quickjs/docs/` and `quickjs/tests/`.
- Everything else is byte for byte the published crate.

How the two bindings were made: the crate's own `update-bindings` feature, which runs its
bindgen settings (`build.rs`) and writes `src/bindings/<target>.rs`, in a scratch package that
depends on this copy, built once for each target:

```
cargo build -j 4 --target <arch>-linux-android
```

with, for each target:

- `LIBCLANG_PATH` and `PATH`: the `bin` folder of the NDK's LLVM toolchain
  (`toolchains/llvm/prebuilt/<host>/bin`).
- `CC_<arch>_linux_android`: the NDK's `<arch>-linux-android29-clang`; `AR_<arch>_linux_android`:
  its `llvm-ar`.
- `BINDGEN_EXTRA_CLANG_ARGS_<arch>-linux-android`:
  `--target=<arch>-linux-android29 --sysroot=<the NDK's toolchains/llvm/prebuilt/<host>/sysroot>`.

Versions: bindgen 0.72.1 (with clang-sys 1.9.1 and cc 1.13.0), Android NDK r30 (30.0.16248370)
and its clang 21.0.0 (based on r574158c), run on a Windows host on 2026-12-11. The files were
written with CRLF line ends on that host and are kept with LF.

Compared with the published bindings of the same architecture (`aarch64-unknown-linux-gnu.rs`,
`x86_64-unknown-linux-gnu.rs`): the same but for the names bindgen gives the anonymous enums of
the header (`_bindgen_ty_1` here is `_bindgen_ty_3` there, and so on), which rquickjs does not
use. The two Android files are the same as each other.

To update: take the new published crate, leave out the same folders, and make the two bindings
again the same way.
