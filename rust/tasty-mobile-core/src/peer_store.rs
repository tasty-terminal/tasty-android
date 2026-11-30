//! The trusted device IDs of remote Tasty peers (the TOFU records of `tasty-net-identity`),
//! kept as one file per peer.
//!
//! A record is `<dir>/<peer>.id` and holds the device ID as 64 lowercase hex digits and one
//! newline. The first record is published without a hard link: the complete content is written
//! and synced in a temporary file in the same folder, which is then renamed onto the final name
//! with `renameat2(RENAME_NOREPLACE)`. Of several first calls for one peer exactly one renames
//! its file; the others read the record that won. A process that dies before the rename leaves
//! only its temporary file (`.<peer>.<pid>.<n>.<nanos>.tmp`), which no record name can match.
//! The publishing itself is `secret_file`'s.
//!
//! Writing records is supported on Linux and Android only; elsewhere the writes fail with
//! [`PeerFileError::Unsupported`].

use std::error::Error;
use std::fmt;
use std::fs::File;
use std::io::{self, Read};
use std::path::{Path, PathBuf};

use tasty_net_identity::{DeviceId, PeerKeyStore, PeerRef, PinOutcome, StoreError, reregister};

/// The longest peer name, in bytes.
const MAX_PEER_LEN: usize = 64;
/// The file name extension of a record.
const RECORD_EXT: &str = "id";
/// The length of a record: 64 hex digits and a newline.
const RECORD_LEN: usize = 65;

/// A [`PeerKeyStore`] that keeps each peer's record in its own file under one folder.
///
/// The folder is created when the first record is written. Every method can be called from
/// several threads, and from several stores on the same folder, at the same time.
#[derive(Debug, Clone)]
pub(crate) struct FilePeerKeyStore {
    dir: PathBuf,
}

impl FilePeerKeyStore {
    /// A store for the records in `dir`.
    pub(crate) fn new(dir: impl Into<PathBuf>) -> Self {
        Self { dir: dir.into() }
    }

    /// The record path of `peer`, after checking that the name can be a file name.
    fn record_path(&self, peer: &PeerRef) -> Result<PathBuf, PeerFileError> {
        let name = peer.as_str();
        let valid = (1..=MAX_PEER_LEN).contains(&name.len())
            && name
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-');
        if !valid {
            return Err(PeerFileError::InvalidPeer {
                name: name.to_owned(),
            });
        }
        Ok(self.dir.join(format!("{name}.{RECORD_EXT}")))
    }
}

impl PeerKeyStore for FilePeerKeyStore {
    fn get(&self, peer: &PeerRef) -> Result<Option<DeviceId>, StoreError> {
        let path = self.record_path(peer)?;
        Ok(read_record(&path)?)
    }

    fn pin_if_absent(&self, peer: &PeerRef, id: &DeviceId) -> Result<PinOutcome, StoreError> {
        let path = self.record_path(peer)?;
        // Most calls find the record; only a missing one is worth a temporary file.
        if let Some(existing) = read_record(&path)? {
            return Ok(PinOutcome::Existing(existing));
        }
        Ok(write::pin(&self.dir, peer, &path, id)?)
    }

    fn replace(&self, peer: &PeerRef, id: &DeviceId) -> Result<(), StoreError> {
        let path = self.record_path(peer)?;
        Ok(write::replace(&self.dir, peer, &path, id)?)
    }
}

/// Reads the record at `path`. A missing file is `None`; a file in the wrong format is
/// [`PeerFileError::Corrupt`] and is left as it is.
fn read_record(path: &Path) -> Result<Option<DeviceId>, PeerFileError> {
    let file = match File::open(path) {
        Ok(file) => file,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(PeerFileError::io("open", path, e)),
    };
    let mut bytes = Vec::with_capacity(RECORD_LEN + 1);
    // One byte more than a record, so a longer file is noticed without reading all of it.
    file.take(RECORD_LEN as u64 + 1)
        .read_to_end(&mut bytes)
        .map_err(|e| PeerFileError::io("read", path, e))?;
    let corrupt = |reason: &str| PeerFileError::Corrupt {
        path: path.to_owned(),
        reason: reason.to_owned(),
    };
    let hex = match bytes.split_last() {
        Some((b'\n', hex)) if bytes.len() == RECORD_LEN => hex,
        _ => return Err(corrupt("not 64 hex digits and a newline")),
    };
    let hex = std::str::from_utf8(hex).map_err(|_| corrupt("not text"))?;
    hex.parse::<DeviceId>()
        .map(Some)
        .map_err(|e| corrupt(&e.to_string()))
}

/// Why the file store failed. It travels inside [`StoreError`].
#[derive(Debug)]
pub(crate) enum PeerFileError {
    /// The peer name is not 1 to 64 of `A-Z`, `a-z`, `0-9`, `_` and `-`.
    InvalidPeer { name: String },
    /// The record file does not have the expected format. It was not changed.
    Corrupt { path: PathBuf, reason: String },
    /// A file system call failed.
    Io {
        op: &'static str,
        path: PathBuf,
        source: io::Error,
    },
    /// Records cannot be written safely here: the OS or the file system does not offer the
    /// rename that refuses to replace.
    Unsupported { reason: String },
}

impl PeerFileError {
    fn io(op: &'static str, path: &Path, source: io::Error) -> Self {
        Self::Io {
            op,
            path: path.to_owned(),
            source,
        }
    }
}

impl fmt::Display for PeerFileError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidPeer { name } => write!(
                f,
                "peer name {name:?} is not 1 to {MAX_PEER_LEN} of A-Z, a-z, 0-9, _ and -"
            ),
            Self::Corrupt { path, reason } => {
                write!(f, "peer record {} is corrupt: {reason}", path.display())
            }
            Self::Io { op, path, source } => {
                write!(f, "cannot {op} {}: {source}", path.display())
            }
            Self::Unsupported { reason } => write!(f, "cannot write peer records: {reason}"),
        }
    }
}

impl Error for PeerFileError {
    fn source(&self) -> Option<&(dyn Error + 'static)> {
        match self {
            Self::Io { source, .. } => Some(source),
            _ => None,
        }
    }
}

impl From<PeerFileError> for StoreError {
    fn from(error: PeerFileError) -> Self {
        StoreError::new(error)
    }
}

/// The store of the network bindings: the bindings call it during a handshake, on the thread that
/// opened the connection, and the app reads records through it for display.
///
/// `replace` is called only by `TastyNet::reregister_peer`, the user's re-registration after a
/// key change; no connection replaces a record. Every error is
/// [`tasty_net_ffi::PeerStoreError::Failed`] with the file store's message, which names the peer
/// and the record path but holds no secret (device IDs are public keys).
impl tasty_net_ffi::PeerKeyStore for FilePeerKeyStore {
    fn get(&self, peer: String) -> Result<Option<String>, tasty_net_ffi::PeerStoreError> {
        let id = PeerKeyStore::get(self, &PeerRef::new(peer)).map_err(store_failure)?;
        Ok(id.map(|id| id.to_string()))
    }

    fn pin_if_absent(
        &self,
        peer: String,
        device_id: String,
    ) -> Result<tasty_net_ffi::PinResult, tasty_net_ffi::PeerStoreError> {
        let id = parse_id(&device_id)?;
        let outcome =
            PeerKeyStore::pin_if_absent(self, &PeerRef::new(peer), &id).map_err(store_failure)?;
        Ok(match outcome {
            PinOutcome::Inserted => tasty_net_ffi::PinResult::Inserted,
            PinOutcome::Existing(existing) => tasty_net_ffi::PinResult::Existing {
                device_id: existing.to_string(),
            },
        })
    }

    fn replace(
        &self,
        peer: String,
        device_id: String,
    ) -> Result<(), tasty_net_ffi::PeerStoreError> {
        let id = parse_id(&device_id)?;
        PeerKeyStore::replace(self, &PeerRef::new(peer), &id).map_err(store_failure)
    }
}

/// The bindings' error for a store error: the message of the file store error inside it.
fn store_failure(error: StoreError) -> tasty_net_ffi::PeerStoreError {
    tasty_net_ffi::PeerStoreError::Failed {
        reason: error.into_inner().to_string(),
    }
}

fn parse_id(hex: &str) -> Result<DeviceId, tasty_net_ffi::PeerStoreError> {
    hex.parse()
        .map_err(|e| tasty_net_ffi::PeerStoreError::Failed {
            reason: format!("device ID {hex:?}: {e}"),
        })
}

/// The peer key store over the record folder `dir`, for `TastyNet`'s setup and for reading
/// records. The folder is created when the first record is written.
#[uniffi::export]
pub fn file_peer_key_store(dir: String) -> std::sync::Arc<dyn tasty_net_ffi::PeerKeyStore> {
    std::sync::Arc::new(FilePeerKeyStore::new(dir))
}

// Temporary bridge: when tasty-network ships its own UniFFI crate, the exports below move to
// the ffi step of the network plan. Only app records cross the boundary, never tasty-network
// types.

/// The result of [`peer_key_pin_if_absent`].
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PeerPin {
    /// Whether this call recorded the given ID. Of several first calls for one peer only one
    /// gets `true`.
    pub inserted: bool,
    /// The recorded device ID as 64 lowercase hex digits: the given one when `inserted`,
    /// otherwise the one that was already there (it may differ from the given one).
    pub device_id: String,
}

/// Why a peer record could not be read or written. Branch on the variant; `reason` is a
/// message for logs.
#[derive(Debug, PartialEq, Eq, uniffi::Error)]
pub enum PeerKeyError {
    /// The peer name is not 1 to 64 of `A-Z`, `a-z`, `0-9`, `_` and `-`.
    InvalidPeer { reason: String },
    /// The given device ID is not 64 lowercase hex digits of a valid public key.
    InvalidDeviceId { reason: String },
    /// The record file does not have the expected format. It is left as it is.
    Corrupt { reason: String },
    /// A file system call failed.
    Io { reason: String },
    /// Records cannot be written here: the rename that refuses to replace is not offered.
    Unsupported { reason: String },
}

impl fmt::Display for PeerKeyError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidPeer { reason }
            | Self::InvalidDeviceId { reason }
            | Self::Corrupt { reason }
            | Self::Io { reason }
            | Self::Unsupported { reason } => f.write_str(reason),
        }
    }
}

impl Error for PeerKeyError {}

/// The app error for a store error. Kept private so the public API names no tasty-network
/// type.
fn peer_key_error(error: StoreError) -> PeerKeyError {
    match error.into_inner().downcast::<PeerFileError>() {
        Ok(error) => {
            let reason = error.to_string();
            match *error {
                PeerFileError::InvalidPeer { .. } => PeerKeyError::InvalidPeer { reason },
                PeerFileError::Corrupt { .. } => PeerKeyError::Corrupt { reason },
                PeerFileError::Io { .. } => PeerKeyError::Io { reason },
                PeerFileError::Unsupported { .. } => PeerKeyError::Unsupported { reason },
            }
        }
        // The file store raises only its own errors.
        Err(other) => PeerKeyError::Io {
            reason: other.to_string(),
        },
    }
}

fn parse_device_id(hex: &str) -> Result<DeviceId, PeerKeyError> {
    hex.parse().map_err(|e| PeerKeyError::InvalidDeviceId {
        reason: format!("device ID {hex:?}: {e}"),
    })
}

/// The recorded device ID of `peer` in the store folder `dir`, or `None` when it has no record.
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn peer_key_get(dir: String, peer: String) -> Result<Option<String>, PeerKeyError> {
    let id = FilePeerKeyStore::new(dir)
        .get(&PeerRef::new(peer))
        .map_err(peer_key_error)?;
    Ok(id.map(|id| id.to_string()))
}

/// Records `device_id` for `peer` in the store folder `dir` when the peer has no record, and
/// otherwise returns the record unchanged. The folder is created when missing.
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn peer_key_pin_if_absent(
    dir: String,
    peer: String,
    device_id: String,
) -> Result<PeerPin, PeerKeyError> {
    let id = parse_device_id(&device_id)?;
    let outcome = FilePeerKeyStore::new(dir)
        .pin_if_absent(&PeerRef::new(peer), &id)
        .map_err(peer_key_error)?;
    Ok(match outcome {
        PinOutcome::Inserted => PeerPin {
            inserted: true,
            device_id: id.to_string(),
        },
        PinOutcome::Existing(existing) => PeerPin {
            inserted: false,
            device_id: existing.to_string(),
        },
    })
}

/// The user's explicit re-registration: records `device_id` for `peer` in the store folder
/// `dir`, replacing any record. Only a user action may call this, never a connection.
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn peer_key_reregister(
    dir: String,
    peer: String,
    device_id: String,
) -> Result<(), PeerKeyError> {
    let id = parse_device_id(&device_id)?;
    reregister(&FilePeerKeyStore::new(dir), &PeerRef::new(peer), &id).map_err(peer_key_error)
}

#[cfg(any(target_os = "linux", target_os = "android"))]
mod write {
    use std::io;
    use std::path::Path;

    use tasty_net_identity::{DeviceId, PeerRef, PinOutcome};

    use super::{PeerFileError, read_record};
    use crate::secret_file::{self, Published, SecretFileError};

    impl From<SecretFileError> for PeerFileError {
        fn from(error: SecretFileError) -> Self {
            match error {
                SecretFileError::Io { op, path, source } => Self::Io { op, path, source },
                SecretFileError::Unsupported { reason } => Self::Unsupported { reason },
            }
        }
    }

    /// Publishes the record of `id` at `path` unless one is there
    /// ([`secret_file::publish_new`]).
    pub(super) fn pin(
        dir: &Path,
        peer: &PeerRef,
        path: &Path,
        id: &DeviceId,
    ) -> Result<PinOutcome, PeerFileError> {
        match secret_file::publish_new(dir, peer.as_str(), path, record_content(id).as_bytes())? {
            Published::Inserted => Ok(PinOutcome::Inserted),
            // Another call published first; its record is complete once it has a name.
            Published::Exists => match read_record(path)? {
                Some(existing) => Ok(PinOutcome::Existing(existing)),
                None => Err(PeerFileError::io(
                    "read the record that won",
                    path,
                    io::ErrorKind::NotFound.into(),
                )),
            },
        }
    }

    /// Replaces the record at `path` with the record of `id` ([`secret_file::replace`]).
    pub(super) fn replace(
        dir: &Path,
        peer: &PeerRef,
        path: &Path,
        id: &DeviceId,
    ) -> Result<(), PeerFileError> {
        Ok(secret_file::replace(
            dir,
            peer.as_str(),
            path,
            record_content(id).as_bytes(),
        )?)
    }

    /// The content of the record for `id`.
    fn record_content(id: &DeviceId) -> String {
        format!("{id}\n")
    }
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
mod write {
    use std::path::Path;

    use tasty_net_identity::{DeviceId, PeerRef, PinOutcome};

    use super::PeerFileError;

    fn unsupported() -> PeerFileError {
        PeerFileError::Unsupported {
            reason: "unsupported: records are written on Linux and Android only".to_owned(),
        }
    }

    pub(super) fn pin(
        _dir: &Path,
        _peer: &PeerRef,
        _path: &Path,
        _id: &DeviceId,
    ) -> Result<PinOutcome, PeerFileError> {
        Err(unsupported())
    }

    pub(super) fn replace(
        _dir: &Path,
        _peer: &PeerRef,
        _path: &Path,
        _id: &DeviceId,
    ) -> Result<(), PeerFileError> {
        Err(unsupported())
    }
}

#[cfg(test)]
mod tests {
    use std::sync::{Arc, Barrier};
    use std::thread;
    use std::time::{SystemTime, UNIX_EPOCH};

    use tasty_net_identity::{DeviceKey, check_peer};

    use super::*;

    /// A fresh test folder, removed with everything in it on drop. Its `peers` folder does not
    /// exist yet, so the first write also creates the store folder.
    struct TempDir(PathBuf);

    impl TempDir {
        fn new(name: &str) -> Self {
            let nanos = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|d| d.as_nanos())
                .unwrap_or_default();
            let parent = std::env::temp_dir().join(format!(
                "tasty-mobile-core-peers-{name}-{}-{nanos}",
                std::process::id()
            ));
            std::fs::create_dir(&parent).expect("create the test folder");
            Self(parent)
        }

        fn store_dir(&self) -> PathBuf {
            self.0.join("peers")
        }

        fn store(&self) -> FilePeerKeyStore {
            FilePeerKeyStore::new(self.store_dir())
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ignored = std::fs::remove_dir_all(&self.0);
        }
    }

    fn id(seed: u8) -> DeviceId {
        DeviceKey::from_seed([seed; 32]).id()
    }

    /// The record file content for `id`, written the way the store writes it.
    fn record_content(id: &DeviceId) -> String {
        format!("{id}\n")
    }

    fn peer(name: &str) -> PeerRef {
        PeerRef::new(name)
    }

    fn file_error(error: StoreError) -> PeerFileError {
        *error
            .into_inner()
            .downcast::<PeerFileError>()
            .expect("a file store error")
    }

    /// Writes `content` as the record of `name`, creating the store folder.
    fn write_raw(dir: &TempDir, name: &str, content: &[u8]) -> PathBuf {
        std::fs::create_dir_all(dir.store_dir()).expect("create the store folder");
        let path = dir.store_dir().join(format!("{name}.id"));
        std::fs::write(&path, content).expect("write the record");
        path
    }

    #[test]
    fn an_unknown_peer_has_no_record() {
        let dir = TempDir::new("unknown");
        assert_eq!(dir.store().get(&peer("p1")).expect("get"), None);
    }

    #[test]
    fn invalid_peer_names_are_refused() {
        let dir = TempDir::new("names");
        let store = dir.store();
        let long = "a".repeat(MAX_PEER_LEN + 1);
        for name in [
            "",
            ".",
            "..",
            "a.b",
            "a/b",
            "a\\b",
            " a",
            "한",
            long.as_str(),
        ] {
            let error = file_error(store.get(&peer(name)).expect_err(name));
            assert!(
                matches!(error, PeerFileError::InvalidPeer { .. }),
                "{name:?}: {error}"
            );
            let error = file_error(store.pin_if_absent(&peer(name), &id(1)).expect_err(name));
            assert!(
                matches!(error, PeerFileError::InvalidPeer { .. }),
                "{name:?}: {error}"
            );
            let error = file_error(store.replace(&peer(name), &id(1)).expect_err(name));
            assert!(
                matches!(error, PeerFileError::InvalidPeer { .. }),
                "{name:?}: {error}"
            );
        }
        let longest = "Z9_-".repeat(MAX_PEER_LEN / 4);
        assert_eq!(store.get(&peer(&longest)).expect("longest name"), None);
        assert!(!dir.store_dir().exists());
    }

    #[test]
    fn a_corrupt_record_is_reported_and_kept() {
        let dir = TempDir::new("corrupt");
        let valid = record_content(&id(1));
        let mut not_text = vec![0xff; 64];
        not_text.push(b'\n');
        let cases: Vec<Vec<u8>> = vec![
            b"not a device id\n".to_vec(),
            valid.as_bytes()[..64].to_vec(),
            valid.to_uppercase().into_bytes(),
            format!("{valid}\n").into_bytes(),
            not_text,
            Vec::new(),
        ];
        for (i, content) in cases.iter().enumerate() {
            let name = format!("p{i}");
            let path = write_raw(&dir, &name, content);
            let error = file_error(dir.store().get(&peer(&name)).expect_err(&name));
            assert!(
                matches!(error, PeerFileError::Corrupt { .. }),
                "{i}: {error}"
            );
            assert_eq!(&std::fs::read(&path).expect("read"), content, "{i}");
        }
    }

    #[test]
    fn a_record_written_elsewhere_is_read() {
        let dir = TempDir::new("read");
        write_raw(&dir, "p1", record_content(&id(7)).as_bytes());
        assert_eq!(dir.store().get(&peer("p1")).expect("get"), Some(id(7)));
    }

    #[cfg_attr(
        any(target_os = "linux", target_os = "android"),
        ignore = "the write path"
    )]
    #[test]
    fn writes_are_unsupported_off_linux() {
        let dir = TempDir::new("unsupported");
        let store = dir.store();
        let error = file_error(store.pin_if_absent(&peer("p1"), &id(1)).expect_err("pin"));
        assert!(
            matches!(error, PeerFileError::Unsupported { .. }),
            "{error}"
        );
        let error = file_error(store.replace(&peer("p1"), &id(1)).expect_err("replace"));
        assert!(
            matches!(error, PeerFileError::Unsupported { .. }),
            "{error}"
        );
        assert!(!dir.store_dir().exists());
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "writes records with renameat2, Linux and Android only"
    )]
    #[test]
    fn the_first_pin_inserts_and_the_next_finds_it() {
        let dir = TempDir::new("pin");
        let store = dir.store();
        assert_eq!(
            store.pin_if_absent(&peer("p1"), &id(1)).expect("first"),
            PinOutcome::Inserted
        );
        assert_eq!(
            store.pin_if_absent(&peer("p1"), &id(1)).expect("again"),
            PinOutcome::Existing(id(1))
        );
        assert_eq!(store.get(&peer("p1")).expect("get"), Some(id(1)));
        let path = dir.store_dir().join("p1.id");
        assert_eq!(
            std::fs::read_to_string(&path).expect("read"),
            record_content(&id(1))
        );
        // Another store on the same folder sees the same record.
        assert_eq!(
            dir.store().get(&peer("p1")).expect("other store"),
            Some(id(1))
        );
        // The folders made for the record are private, and no temporary file is left.
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = |p: &Path| std::fs::metadata(p).expect("metadata").permissions().mode();
            assert_eq!(mode(&dir.store_dir()) & 0o777, 0o700);
            assert_eq!(mode(&path) & 0o777, 0o600);
        }
        assert_eq!(entries(&dir), vec!["p1.id".to_owned()]);
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "writes records with renameat2, Linux and Android only"
    )]
    #[test]
    fn the_first_pin_creates_the_missing_folders() {
        let dir = TempDir::new("folders");
        let (net, peers) = (dir.0.join("net"), dir.0.join("net").join("peers"));
        let store = FilePeerKeyStore::new(&peers);
        assert_eq!(
            store.pin_if_absent(&peer("p1"), &id(1)).expect("first"),
            PinOutcome::Inserted
        );
        assert_eq!(store.get(&peer("p1")).expect("get"), Some(id(1)));
        assert!(net.is_dir() && peers.is_dir());
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = |p: &Path| std::fs::metadata(p).expect("metadata").permissions().mode();
            assert_eq!(mode(&net) & 0o777, 0o700);
            assert_eq!(mode(&peers) & 0o777, 0o700);
        }
        // Only the folders a call creates are listed (their parents are the ones synced).
        #[cfg(any(target_os = "linux", target_os = "android"))]
        {
            use crate::secret_file;
            let (fresh, inner) = (dir.0.join("fresh"), dir.0.join("fresh").join("peers"));
            assert_eq!(
                secret_file::create_dirs(&inner, &[]).expect("create"),
                vec![fresh.clone(), inner.clone()]
            );
            assert_eq!(
                secret_file::create_dirs(&inner, &[]).expect("again"),
                Vec::<PathBuf>::new()
            );
            let other = fresh.join("other");
            assert_eq!(
                secret_file::create_dirs(&other, &secret_file::parents_to_sync(&other))
                    .expect("one level"),
                vec![other.clone()]
            );
            assert_eq!(
                secret_file::create_dirs(&peers, &[]).expect("existing"),
                Vec::<PathBuf>::new()
            );
        }
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "writes records with renameat2, Linux and Android only"
    )]
    #[test]
    fn every_publish_syncs_the_two_levels_above_the_folder() {
        #[cfg(any(target_os = "linux", target_os = "android"))]
        {
            use crate::secret_file;
            let dir = TempDir::new("parents");
            let peers = dir.0.join("net").join("peers");
            assert_eq!(
                secret_file::parents_to_sync(&peers),
                vec![dir.0.join("net"), dir.0.clone()]
            );
            assert_eq!(
                secret_file::parents_to_sync(Path::new("/a/b")),
                vec![PathBuf::from("/a"), PathBuf::from("/")]
            );
            assert_eq!(
                secret_file::parents_to_sync(Path::new("/peers")),
                vec![PathBuf::from("/")]
            );
            assert_eq!(
                secret_file::parents_to_sync(Path::new("/")),
                Vec::<PathBuf>::new()
            );
            assert_eq!(
                secret_file::parents_to_sync(Path::new("net/peers")),
                vec![PathBuf::from("net"), PathBuf::from(".")]
            );
            assert_eq!(
                secret_file::parents_to_sync(Path::new("peers")),
                vec![PathBuf::from(".")]
            );
            // A folder made by someone else is synced above all the same: the publish
            // into an existing folder goes through the same path and succeeds.
            std::fs::create_dir_all(&peers).expect("create the folders");
            let store = FilePeerKeyStore::new(&peers);
            assert_eq!(
                store.pin_if_absent(&peer("p1"), &id(1)).expect("pin"),
                PinOutcome::Inserted
            );
            store.replace(&peer("p1"), &id(2)).expect("replace");
            assert_eq!(store.get(&peer("p1")).expect("get"), Some(id(2)));
        }
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "writes records with renameat2, Linux and Android only"
    )]
    #[test]
    fn a_pin_with_another_id_keeps_the_record() {
        let dir = TempDir::new("keep");
        let store = dir.store();
        store.pin_if_absent(&peer("p1"), &id(1)).expect("first");
        let path = dir.store_dir().join("p1.id");
        let before = std::fs::read(&path).expect("read");
        assert_eq!(
            store.pin_if_absent(&peer("p1"), &id(2)).expect("other id"),
            PinOutcome::Existing(id(1))
        );
        assert_eq!(std::fs::read(&path).expect("read"), before);
        let verdict = check_peer(&store, &peer("p1"), &id(2)).expect("check");
        assert!(!verdict.is_accepted(), "{verdict:?}");
        assert_eq!(store.get(&peer("p1")).expect("get"), Some(id(1)));
        // Peers are independent.
        assert_eq!(
            store.pin_if_absent(&peer("p2"), &id(2)).expect("p2"),
            PinOutcome::Inserted
        );
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "writes records with renameat2, Linux and Android only"
    )]
    #[test]
    fn reregister_replaces_the_record() {
        let dir = TempDir::new("reregister");
        let store = dir.store();
        store.pin_if_absent(&peer("p1"), &id(1)).expect("first");
        reregister(&store, &peer("p1"), &id(2)).expect("reregister");
        assert_eq!(store.get(&peer("p1")).expect("get"), Some(id(2)));
        assert_eq!(
            store.pin_if_absent(&peer("p1"), &id(1)).expect("old id"),
            PinOutcome::Existing(id(2))
        );
        // A peer without a record can be registered directly.
        reregister(&store, &peer("p2"), &id(3)).expect("new peer");
        assert_eq!(store.get(&peer("p2")).expect("get"), Some(id(3)));
        assert_eq!(entries(&dir), vec!["p1.id".to_owned(), "p2.id".to_owned()]);
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "writes records with renameat2, Linux and Android only"
    )]
    #[test]
    fn a_pin_keeps_a_corrupt_record() {
        let dir = TempDir::new("pin-corrupt");
        let path = write_raw(&dir, "p1", b"broken\n");
        let error = file_error(
            dir.store()
                .pin_if_absent(&peer("p1"), &id(1))
                .expect_err("corrupt"),
        );
        assert!(matches!(error, PeerFileError::Corrupt { .. }), "{error}");
        assert_eq!(std::fs::read(&path).expect("read"), b"broken\n");
        assert_eq!(entries(&dir), vec!["p1.id".to_owned()]);
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "writes records with renameat2, Linux and Android only"
    )]
    #[test]
    fn a_left_temporary_file_is_ignored() {
        let dir = TempDir::new("leftover");
        // What a process that died before its rename leaves behind.
        std::fs::create_dir_all(dir.store_dir()).expect("create the store folder");
        let left = dir.store_dir().join(".p1.1.0.0.tmp");
        std::fs::write(&left, record_content(&id(9))).expect("write");
        let store = dir.store();
        assert_eq!(store.get(&peer("p1")).expect("get"), None);
        assert_eq!(
            store.pin_if_absent(&peer("p1"), &id(1)).expect("pin"),
            PinOutcome::Inserted
        );
        assert_eq!(store.get(&peer("p1")).expect("get"), Some(id(1)));
        assert!(left.exists());
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "writes records with renameat2, Linux and Android only"
    )]
    #[test]
    fn threads_pinning_at_once_insert_once() {
        const THREADS: usize = 8;
        let dir = TempDir::new("race");
        let barrier = Arc::new(Barrier::new(THREADS));
        let handles: Vec<_> = (0..THREADS)
            .map(|i| {
                let (barrier, store) = (Arc::clone(&barrier), dir.store());
                thread::spawn(move || {
                    let mine = id(u8::try_from(i).expect("small") + 1);
                    barrier.wait();
                    (mine, store.pin_if_absent(&peer("p1"), &mine))
                })
            })
            .collect();
        let results: Vec<_> = handles
            .into_iter()
            .map(|h| {
                let (mine, outcome) = h.join().expect("thread");
                (mine, outcome.expect("pin"))
            })
            .collect();
        let winners: Vec<_> = results
            .iter()
            .filter(|(_, outcome)| *outcome == PinOutcome::Inserted)
            .map(|(mine, _)| *mine)
            .collect();
        assert_eq!(winners.len(), 1, "{results:?}");
        let winner = winners[0];
        // Every other call got the winner's ID, not its own.
        assert_eq!(
            results
                .iter()
                .filter(|(_, o)| *o == PinOutcome::Existing(winner))
                .count(),
            THREADS - 1,
            "{results:?}"
        );
        assert_eq!(dir.store().get(&peer("p1")).expect("get"), Some(winner));
        assert_eq!(entries(&dir), vec!["p1.id".to_owned()]);
    }

    #[test]
    fn the_exports_report_their_errors() {
        let dir = TempDir::new("exports");
        let store_dir = dir.store_dir().to_string_lossy().into_owned();
        let valid = id(1).to_string();
        for bad in ["", "zz", valid.to_uppercase().as_str(), &valid[..63]] {
            let error =
                peer_key_pin_if_absent(store_dir.clone(), "p1".into(), bad.into()).expect_err(bad);
            assert!(
                matches!(error, PeerKeyError::InvalidDeviceId { .. }),
                "{bad:?}: {error}"
            );
            let error =
                peer_key_reregister(store_dir.clone(), "p1".into(), bad.into()).expect_err(bad);
            assert!(
                matches!(error, PeerKeyError::InvalidDeviceId { .. }),
                "{bad:?}: {error}"
            );
        }
        let error = peer_key_get(store_dir.clone(), "a/b".into()).expect_err("peer");
        assert!(matches!(error, PeerKeyError::InvalidPeer { .. }), "{error}");
        let error = peer_key_pin_if_absent(store_dir.clone(), "a.b".into(), valid.clone())
            .expect_err("peer");
        assert!(matches!(error, PeerKeyError::InvalidPeer { .. }), "{error}");
        assert_eq!(
            peer_key_get(store_dir.clone(), "p1".into()).expect("get"),
            None
        );
        write_raw(&dir, "p2", b"broken\n");
        let error = peer_key_get(store_dir, "p2".into()).expect_err("corrupt");
        assert!(matches!(error, PeerKeyError::Corrupt { .. }), "{error}");
        assert!(!dir.store_dir().join("p1.id").exists());
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "writes records with renameat2, Linux and Android only"
    )]
    #[test]
    fn the_exports_pin_and_reregister() {
        let dir = TempDir::new("exports-write");
        let store_dir = dir.store_dir().to_string_lossy().into_owned();
        let (first, second) = (id(1).to_string(), id(2).to_string());
        let pin = |hex: &str| {
            peer_key_pin_if_absent(store_dir.clone(), "p1".into(), hex.into()).expect("pin")
        };
        assert_eq!(
            pin(&first),
            PeerPin {
                inserted: true,
                device_id: first.clone()
            }
        );
        assert_eq!(
            pin(&second),
            PeerPin {
                inserted: false,
                device_id: first.clone()
            }
        );
        peer_key_reregister(store_dir.clone(), "p1".into(), second.clone()).expect("reregister");
        assert_eq!(
            peer_key_get(store_dir.clone(), "p1".into()).expect("get"),
            Some(second.clone())
        );
        assert_eq!(
            pin(&first),
            PeerPin {
                inserted: false,
                device_id: second
            }
        );
    }

    /// The bindings' store over the store folder of `dir`.
    fn bindings_store(dir: &TempDir) -> Arc<dyn tasty_net_ffi::PeerKeyStore> {
        file_peer_key_store(dir.store_dir().to_string_lossy().into_owned())
    }

    /// The network bindings over the key folder `key_dir`, with `store` as their trust store.
    fn bindings(
        key_dir: &Path,
        store: &Arc<dyn tasty_net_ffi::PeerKeyStore>,
    ) -> Arc<tasty_net_ffi::TastyNet> {
        let config = tasty_net_ffi::TastyNetConfig {
            key_dir: key_dir.to_string_lossy().into_owned(),
            instance_id: "test".into(),
            caps: vec![],
            p2p: None,
            settings: vec![],
        };
        tasty_net_ffi::TastyNet::new(config, Some(Arc::clone(store))).expect("open the bindings")
    }

    fn failure_reason(error: tasty_net_ffi::PeerStoreError) -> String {
        let tasty_net_ffi::PeerStoreError::Failed { reason } = error;
        reason
    }

    #[test]
    fn the_bindings_store_reports_its_errors() {
        let dir = TempDir::new("bindings-errors");
        let store = bindings_store(&dir);
        let valid = id(1).to_string();
        for bad in ["", "zz", valid.to_uppercase().as_str(), &valid[..63]] {
            let reason =
                failure_reason(store.pin_if_absent("p1".into(), bad.into()).expect_err(bad));
            assert!(reason.contains("device ID"), "{bad:?}: {reason}");
            let reason = failure_reason(store.replace("p1".into(), bad.into()).expect_err(bad));
            assert!(reason.contains("device ID"), "{bad:?}: {reason}");
        }
        let reason = failure_reason(store.get("a/b".into()).expect_err("peer"));
        assert!(reason.contains("peer name"), "{reason}");
        let reason = failure_reason(
            store
                .pin_if_absent("a.b".into(), valid.clone())
                .expect_err("peer"),
        );
        assert!(reason.contains("peer name"), "{reason}");
        assert_eq!(store.get("p1".into()).expect("get"), None);
        write_raw(&dir, "p2", b"broken\n");
        let reason = failure_reason(store.get("p2".into()).expect_err("corrupt"));
        assert!(reason.contains("corrupt"), "{reason}");
        assert!(!dir.store_dir().join("p1.id").exists());
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "writes records with renameat2, Linux and Android only"
    )]
    #[test]
    fn the_bindings_reregister_through_the_store_they_were_given() {
        let dir = TempDir::new("bindings-write");
        let store = bindings_store(&dir);
        let net = bindings(&dir.0.join("key"), &store);
        let (first, second) = (id(1).to_string(), id(2).to_string());
        assert_eq!(
            store
                .pin_if_absent("p1".into(), first.clone())
                .expect("pin"),
            tasty_net_ffi::PinResult::Inserted
        );
        assert_eq!(
            store
                .pin_if_absent("p1".into(), second.clone())
                .expect("pin again"),
            tasty_net_ffi::PinResult::Existing {
                device_id: first.clone()
            }
        );
        net.reregister_peer("p1".into(), second.clone())
            .expect("reregister");
        assert_eq!(store.get("p1".into()).expect("get"), Some(second.clone()));
        assert_eq!(
            store.pin_if_absent("p1".into(), first).expect("old id"),
            tasty_net_ffi::PinResult::Existing { device_id: second }
        );
        // The bindings wrote the file store's record, in its format.
        assert_eq!(
            dir.store().get(&peer("p1")).expect("file store"),
            Some(id(2))
        );
        let reason = failure_reason(
            net.reregister_peer("p1".into(), "zz".into())
                .expect_err("bad ID"),
        );
        assert!(!reason.is_empty());
        assert_eq!(entries(&dir), vec!["p1.id".to_owned()]);
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "writes records with renameat2, Linux and Android only"
    )]
    #[test]
    fn one_folder_keeps_the_device_key_and_the_records() {
        let dir = TempDir::new("one-folder");
        let key_dir = dir.0.join("net");
        let store = file_peer_key_store(key_dir.join("peers").to_string_lossy().into_owned());
        let net = bindings(&key_dir, &store);
        let device_id = net.device_id();
        store
            .pin_if_absent("p1".into(), id(1).to_string())
            .expect("pin");
        let key_file = key_dir.join(tasty_net_identity::DEVICE_KEY_FILE);
        let (key, record) = (
            std::fs::read(&key_file).expect("read the key"),
            std::fs::read(key_dir.join("peers").join("p1.id")).expect("read the record"),
        );
        drop(net);
        let again = bindings(&key_dir, &store);
        assert_eq!(again.device_id(), device_id);
        assert_eq!(std::fs::read(&key_file).expect("read the key again"), key);
        assert_eq!(
            std::fs::read(key_dir.join("peers").join("p1.id")).expect("read the record again"),
            record
        );
        assert_eq!(
            store.get("p1".into()).expect("get"),
            Some(id(1).to_string())
        );
    }

    /// The sorted names in the store folder.
    fn entries(dir: &TempDir) -> Vec<String> {
        let mut names: Vec<_> = std::fs::read_dir(dir.store_dir())
            .expect("read the store folder")
            .map(|e| e.expect("entry").file_name().to_string_lossy().into_owned())
            .collect();
        names.sort();
        names
    }
}
