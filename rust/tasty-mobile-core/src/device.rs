//! Tests of the device key folder the app gives the network bindings (`tasty-net-ffi`).
//!
//! The bindings make or read the device key in that folder. Before they did, the app made the
//! key there through `tasty-net-identity`; these tests check that both read the same key, so the
//! device ID of an install stays the same.

use std::fs::OpenOptions;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Barrier};
use std::thread;
use std::time::{SystemTime, UNIX_EPOCH};

use tasty_net_ffi::{IdentityFailureKind, SetupFailure, TastyNet, TastyNetConfig};
use tasty_net_identity::{DEVICE_KEY_FILE, DeviceKey};

/// A fresh test directory, removed with everything in it on drop. Its `keys` folder does not
/// exist yet, so the first call also creates the key directory.
struct TempDir(PathBuf);

impl TempDir {
    fn new(name: &str) -> Self {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or_default();
        let parent = std::env::temp_dir().join(format!(
            "tasty-mobile-core-{name}-{}-{nanos}",
            std::process::id()
        ));
        std::fs::create_dir(&parent).expect("create the test directory");
        Self(parent)
    }

    fn key_dir(&self) -> PathBuf {
        self.0.join("keys")
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ignored = std::fs::remove_dir_all(&self.0);
    }
}

/// The setup the app gives the network bindings, over `key_dir`.
fn config(key_dir: &Path) -> TastyNetConfig {
    TastyNetConfig {
        key_dir: key_dir.to_string_lossy().into_owned(),
        instance_id: "test".into(),
        caps: vec![],
        p2p: None,
        settings: vec![],
    }
}

/// The device ID the bindings read or make in `key_dir`.
fn bindings_id(key_dir: &Path) -> Result<String, SetupFailure> {
    TastyNet::new(config(key_dir), None).map(|net| net.device_id())
}

fn is_device_id(text: &str) -> bool {
    text.len() == 64 && text.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

#[test]
fn the_bindings_read_the_device_id_the_identity_crate_made() {
    let dir = TempDir::new("same-id");
    let made = DeviceKey::load_or_create(&dir.key_dir())
        .expect("make the key")
        .id()
        .to_string();
    let key_file = dir.key_dir().join(DEVICE_KEY_FILE);
    let bytes = std::fs::read(&key_file).expect("read the key file");
    assert_eq!(
        bindings_id(&dir.key_dir()).expect("open the bindings"),
        made
    );
    assert_eq!(std::fs::read(&key_file).expect("read again"), bytes);
}

#[test]
fn the_identity_crate_reads_the_device_id_the_bindings_made() {
    let dir = TempDir::new("same-id-back");
    let made = bindings_id(&dir.key_dir()).expect("open the bindings");
    let read = DeviceKey::load_or_create(&dir.key_dir())
        .expect("read the key")
        .id()
        .to_string();
    assert!(is_device_id(&made), "{made}");
    assert_eq!(made, read);
}

#[test]
fn the_bindings_reload_the_same_device_id() {
    let dir = TempDir::new("reload");
    let first = bindings_id(&dir.key_dir()).expect("create the key");
    let second = bindings_id(&dir.key_dir()).expect("reload the key");
    assert_eq!(first, second);
    assert!(dir.key_dir().join(DEVICE_KEY_FILE).is_file());
    let other = TempDir::new("reload-other");
    assert_ne!(
        bindings_id(&other.key_dir()).expect("another folder"),
        first
    );
}

#[test]
fn threads_opening_the_bindings_at_once_get_the_same_device_id() {
    const THREADS: usize = 8;
    let dir = TempDir::new("race");
    let barrier = Arc::new(Barrier::new(THREADS));
    let handles: Vec<_> = (0..THREADS)
        .map(|_| {
            let (barrier, key_dir) = (Arc::clone(&barrier), dir.key_dir());
            thread::spawn(move || {
                barrier.wait();
                bindings_id(&key_dir)
            })
        })
        .collect();
    let ids: Vec<_> = handles
        .into_iter()
        .map(|h| h.join().expect("thread").expect("open the bindings"))
        .collect();
    assert!(ids.iter().all(|id| *id == ids[0]), "{ids:?}");
}

#[test]
fn a_corrupt_key_file_is_reported_and_kept() {
    let dir = TempDir::new("corrupt");
    bindings_id(&dir.key_dir()).expect("create the key");
    let path = dir.key_dir().join(DEVICE_KEY_FILE);
    // Rewrite the existing file so it stays private and only its contents are wrong.
    let mut file = OpenOptions::new()
        .write(true)
        .truncate(true)
        .open(&path)
        .expect("open the key file");
    file.write_all(b"not a key\n").expect("write");
    drop(file);
    let error = bindings_id(&dir.key_dir()).expect_err("refuse the file");
    assert!(
        matches!(
            error,
            SetupFailure::Identity {
                kind: IdentityFailureKind::Corrupt,
                ..
            }
        ),
        "{error:?}: {error}"
    );
    assert_eq!(std::fs::read(&path).expect("read"), b"not a key\n");
}
