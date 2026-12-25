//! Prepares the certificate check of the Tasty Hub client.
//!
//! The HTTP client of `tasty-account-hub` checks certificates with `rustls-platform-verifier`, which
//! asks Android and needs the app's `Context` for it. Checking a certificate before that is set
//! panics. UniFFI cannot carry a `Context`, so this is the one JNI function of the library; Kotlin
//! reaches it through `System.loadLibrary`, while the UniFFI bindings open the library with JNA.
//!
//! No default `CryptoProvider` of rustls is installed here or anywhere else in the app: the Hub
//! client would take it instead of aws-lc-rs, and lose the post-quantum key exchange with it.

use std::sync::atomic::{AtomicBool, Ordering};

use jni::EnvUnowned;
use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JClass, JObject};
use jni::sys::jboolean;

/// Whether the certificate check has its `Context`.
static READY: AtomicBool = AtomicBool::new(false);

/// `HubTls.initNative(Context)` of the app: gives the certificate check the application `Context`,
/// and returns true. A failure is thrown as a `RuntimeException`. Calling it again changes nothing.
// SAFETY: the name is that of one Kotlin method, and nothing else in the library has it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_tasty_android_hub_HubTls_initNative<'caller>(
    mut env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    context: JObject<'caller>,
) -> jboolean {
    env.with_env(|env| -> jni::errors::Result<jboolean> {
        rustls_platform_verifier::android::init_with_env(env, context)?;
        READY.store(true, Ordering::Release);
        Ok(true)
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// Whether `HubTls.init` has prepared the certificate check in this copy of the library. A
/// `HubClient` must not be made before: its first HTTPS request would panic.
#[uniffi::export]
pub fn hub_tls_ready() -> bool {
    READY.load(Ordering::Acquire)
}
