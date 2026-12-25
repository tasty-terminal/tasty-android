//! The wrapped private keys of the app, one file per key.
//!
//! A key is `<dir>/<name>.wrapped` and holds bytes this store does not read: the app wraps a
//! private key with an Android Keystore key and stores the result here, so no plaintext private
//! key file is ever made. A first store is published with `secret_file::publish_new`
//! (`renameat2(RENAME_NOREPLACE)`), so of several first calls for one name exactly one stores
//! its bytes and a file never holds partial content. [`WrappedKeyDir::replace`] is for secrets that
//! change under one name; it renames over the old file, so a read finds the old bytes or the new
//! ones. A process that dies before the rename
//! leaves only its temporary file (`.<name>.<pid>.<n>.<nanos>.tmp`), which no key name can
//! match and [`WrappedKeyDir::list`] does not return.
//!
//! Storing and deleting keys is supported on Linux and Android only; elsewhere they fail with
//! [`WrappedKeyFileError::Unsupported`].

use std::error::Error;
use std::fmt;
use std::fs::File;
use std::io::{self, Read};
use std::path::{Path, PathBuf};

use crate::file_change::FileChange;

/// The longest key name, in bytes.
const MAX_NAME_LEN: usize = 64;
/// The file name extension of a wrapped key.
const KEY_EXT: &str = "wrapped";
/// The largest wrapped key, in bytes.
///
/// An OpenSSH private key is a few KiB even for the largest RSA keys (about 13 KiB at 16384
/// bits), so a wrapped key never comes near this. The limit bounds what a read loads into
/// memory and refuses content that cannot be a key.
pub(crate) const MAX_WRAPPED_LEN: usize = 64 * 1024;

/// The outcome of [`WrappedKeyDir::put_if_absent`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum PutOutcome {
    /// This call stored its bytes.
    Inserted,
    /// The name already had a key. It was not changed.
    // Off Linux and Android every store fails before an outcome, so only the write path makes
    // this variant.
    #[cfg_attr(not(any(target_os = "linux", target_os = "android")), allow(dead_code))]
    Exists,
}

/// The wrapped keys in one folder. The folder is created private to the app when the first
/// key is stored. Every method can be called from several threads, and from several values on
/// the same folder, at the same time.
#[derive(Debug, Clone)]
pub(crate) struct WrappedKeyDir {
    dir: PathBuf,
}

impl WrappedKeyDir {
    /// The wrapped keys in `dir`.
    pub(crate) fn new(dir: impl Into<PathBuf>) -> Self {
        Self { dir: dir.into() }
    }

    /// The file path of `name`, after checking that the name can be a file name.
    fn key_path(&self, name: &str) -> Result<PathBuf, WrappedKeyFileError> {
        if !is_valid_name(name) {
            return Err(WrappedKeyFileError::InvalidName {
                name: name.to_owned(),
            });
        }
        Ok(self.dir.join(format!("{name}.{KEY_EXT}")))
    }

    /// Stores `bytes` as the key `name` unless the name has a key; an existing key is never
    /// replaced.
    pub(crate) fn put_if_absent(
        &self,
        name: &str,
        bytes: &[u8],
    ) -> Result<PutOutcome, WrappedKeyFileError> {
        let path = self.key_path(name)?;
        check_len(bytes)?;
        write::put(&self.dir, name, &path, bytes)
    }

    /// Stores `bytes` as the key `name`, over the key it may have:
    /// [`FileChange::PublishedUnsynced`] when they are in place but the folder could not be synced
    /// after it, and never [`FileChange::Unchanged`]. An error means the name has what it had.
    pub(crate) fn replace(
        &self,
        name: &str,
        bytes: &[u8],
    ) -> Result<FileChange, WrappedKeyFileError> {
        let path = self.key_path(name)?;
        check_len(bytes)?;
        write::replace(&self.dir, name, &path, bytes)
    }

    /// The bytes of the key `name`, or `None` when it has none. Like [`Self::list`], only a
    /// regular file is a key: a link, a folder or a FIFO with a key name is an
    /// [`WrappedKeyFileError::Io`] error and is not read.
    pub(crate) fn get(&self, name: &str) -> Result<Option<Vec<u8>>, WrappedKeyFileError> {
        let path = self.key_path(name)?;
        let file = match open_regular(&path) {
            Ok(file) => file,
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
            Err(e) => return Err(WrappedKeyFileError::io("open", &path, e)),
        };
        let mut bytes = Vec::new();
        // One byte more than the limit, so a longer file is noticed without reading all of it.
        file.take(MAX_WRAPPED_LEN as u64 + 1)
            .read_to_end(&mut bytes)
            .map_err(|e| WrappedKeyFileError::io("read", &path, e))?;
        if bytes.len() > MAX_WRAPPED_LEN {
            return Err(WrappedKeyFileError::TooLarge { len: None });
        }
        Ok(Some(bytes))
    }

    /// The names of the stored keys, sorted. A missing folder has none. Temporary files, and
    /// any entry that is not a regular file named `<valid name>.wrapped`, are left out.
    pub(crate) fn list(&self) -> Result<Vec<String>, WrappedKeyFileError> {
        let entries = match std::fs::read_dir(&self.dir) {
            Ok(entries) => entries,
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(Vec::new()),
            Err(e) => return Err(WrappedKeyFileError::io("list", &self.dir, e)),
        };
        let mut names = Vec::new();
        for entry in entries {
            let entry = entry.map_err(|e| WrappedKeyFileError::io("list", &self.dir, e))?;
            // A key is a regular file; a folder or a link with a key name is not one.
            let is_file = entry
                .file_type()
                .map_err(|e| WrappedKeyFileError::io("list", &entry.path(), e))?
                .is_file();
            if !is_file {
                continue;
            }
            let file_name = entry.file_name();
            let Some(name) = file_name
                .to_str()
                .and_then(|n| n.strip_suffix(KEY_EXT))
                .and_then(|n| n.strip_suffix('.'))
            else {
                continue;
            };
            if is_valid_name(name) {
                names.push(name.to_owned());
            }
        }
        names.sort();
        Ok(names)
    }

    /// Deletes the key `name`: [`FileChange::Unchanged`] when there was none, and whether the
    /// folder synced after the removal otherwise. An error means the key is still there.
    pub(crate) fn delete(&self, name: &str) -> Result<FileChange, WrappedKeyFileError> {
        let path = self.key_path(name)?;
        write::delete(&self.dir, &path)
    }
}

/// Refuses `bytes` that are too long to store.
fn check_len(bytes: &[u8]) -> Result<(), WrappedKeyFileError> {
    if bytes.len() > MAX_WRAPPED_LEN {
        return Err(WrappedKeyFileError::TooLarge {
            len: Some(bytes.len()),
        });
    }
    Ok(())
}

/// Opens `path` for reading only if it is a regular file. The open does not follow a link
/// (`O_NOFOLLOW`) and does not wait on a FIFO (`O_NONBLOCK`); the type is then checked on the
/// opened handle, so nothing can swap the entry between the check and the read.
#[cfg(unix)]
pub(crate) fn open_regular(path: &Path) -> io::Result<File> {
    use std::os::unix::fs::{FileTypeExt, OpenOptionsExt};

    let file = std::fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)
        .map_err(|e| {
            if e.raw_os_error() == Some(libc::ELOOP) {
                io::Error::other("it is a symbolic link, not a regular file")
            } else {
                e
            }
        })?;
    let file_type = file.metadata()?.file_type();
    if file_type.is_file() {
        return Ok(file);
    }
    let kind = if file_type.is_dir() {
        "a folder"
    } else if file_type.is_fifo() {
        "a FIFO"
    } else {
        "a special file"
    };
    Err(io::Error::other(format!(
        "it is {kind}, not a regular file"
    )))
}

/// Opens `path` for reading only if it is a regular file (not a link or a folder). Off Unix the
/// type is checked before the open; keys are written on Linux and Android only.
#[cfg(not(unix))]
pub(crate) fn open_regular(path: &Path) -> io::Result<File> {
    let file_type = std::fs::symlink_metadata(path)?.file_type();
    if !file_type.is_file() {
        return Err(io::Error::other("it is not a regular file"));
    }
    File::open(path)
}

/// Whether `name` is 1 to 64 of `A-Z`, `a-z`, `0-9`, `_` and `-`.
pub(crate) fn is_valid_name(name: &str) -> bool {
    (1..=MAX_NAME_LEN).contains(&name.len())
        && name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

/// Why the wrapped key store failed.
#[derive(Debug)]
pub(crate) enum WrappedKeyFileError {
    /// The key name is not 1 to 64 of `A-Z`, `a-z`, `0-9`, `_` and `-`.
    InvalidName { name: String },
    /// The bytes to store (`len` is their length), or the file read (`len` is `None`: only the
    /// first bytes past the limit were read), are longer than [`MAX_WRAPPED_LEN`].
    TooLarge { len: Option<usize> },
    /// A file system call failed.
    Io {
        op: &'static str,
        path: PathBuf,
        source: io::Error,
    },
    /// Keys cannot be stored safely here: the OS or the file system does not offer the rename
    /// that refuses to replace.
    Unsupported { reason: String },
}

impl WrappedKeyFileError {
    fn io(op: &'static str, path: &Path, source: io::Error) -> Self {
        Self::Io {
            op,
            path: path.to_owned(),
            source,
        }
    }
}

impl fmt::Display for WrappedKeyFileError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidName { name } => write!(
                f,
                "key name {name:?} is not 1 to {MAX_NAME_LEN} of A-Z, a-z, 0-9, _ and -"
            ),
            Self::TooLarge { len: Some(len) } => write!(
                f,
                "the {len} bytes to store are more than the limit of {MAX_WRAPPED_LEN} bytes"
            ),
            Self::TooLarge { len: None } => write!(
                f,
                "the stored file is more than the limit of {MAX_WRAPPED_LEN} bytes"
            ),
            Self::Io { op, path, source } => {
                write!(f, "cannot {op} {}: {source}", path.display())
            }
            Self::Unsupported { reason } => write!(f, "cannot store wrapped keys: {reason}"),
        }
    }
}

impl Error for WrappedKeyFileError {
    fn source(&self) -> Option<&(dyn Error + 'static)> {
        match self {
            Self::Io { source, .. } => Some(source),
            _ => None,
        }
    }
}

// The exports below are the app's own: the network bindings keep no wrapped keys, so these do
// not move to tasty-net-ffi. Only app records cross the boundary.

/// Why a wrapped key could not be stored, read, listed or deleted. Branch on the variant;
/// `reason` is a message for logs.
#[derive(Debug, PartialEq, Eq, uniffi::Error)]
pub enum WrappedKeyError {
    /// The key name is not 1 to 64 of `A-Z`, `a-z`, `0-9`, `_` and `-`.
    InvalidName { reason: String },
    /// The bytes to store, or the file read, are longer than 64 KiB.
    TooLarge { reason: String },
    /// A file system call failed.
    Io { reason: String },
    /// Keys cannot be stored here: the rename that refuses to replace is not offered.
    Unsupported { reason: String },
}

impl fmt::Display for WrappedKeyError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidName { reason }
            | Self::TooLarge { reason }
            | Self::Io { reason }
            | Self::Unsupported { reason } => f.write_str(reason),
        }
    }
}

impl Error for WrappedKeyError {}

impl From<WrappedKeyFileError> for WrappedKeyError {
    fn from(error: WrappedKeyFileError) -> Self {
        let reason = error.to_string();
        match error {
            WrappedKeyFileError::InvalidName { .. } => Self::InvalidName { reason },
            WrappedKeyFileError::TooLarge { .. } => Self::TooLarge { reason },
            WrappedKeyFileError::Io { .. } => Self::Io { reason },
            WrappedKeyFileError::Unsupported { .. } => Self::Unsupported { reason },
        }
    }
}

/// Stores `bytes` as the key `name` in the folder `dir` unless the name has a key, and returns
/// whether this call stored them. An existing key is never replaced. The folder is created
/// when missing.
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn wrapped_key_put_if_absent(
    dir: String,
    name: String,
    bytes: Vec<u8>,
) -> Result<bool, WrappedKeyError> {
    let outcome = WrappedKeyDir::new(dir).put_if_absent(&name, &bytes)?;
    Ok(outcome == PutOutcome::Inserted)
}

/// Stores `bytes` as the key `name` in the folder `dir`, over the key it may have.
/// [`FileChange::PublishedUnsynced`] when they are in place but the folder could not be synced
/// after it, so a power loss soon after may bring the old ones back; never
/// [`FileChange::Unchanged`]. An error means the name has what it had. The folder is created when
/// missing.
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn wrapped_key_replace(
    dir: String,
    name: String,
    bytes: Vec<u8>,
) -> Result<FileChange, WrappedKeyError> {
    Ok(WrappedKeyDir::new(dir).replace(&name, &bytes)?)
}

/// The bytes of the key `name` in the folder `dir`, or `None` when it has none.
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn wrapped_key_get(dir: String, name: String) -> Result<Option<Vec<u8>>, WrappedKeyError> {
    Ok(WrappedKeyDir::new(dir).get(&name)?)
}

/// The names of the keys in the folder `dir`, sorted; none when the folder is missing.
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn wrapped_key_list(dir: String) -> Result<Vec<String>, WrappedKeyError> {
    Ok(WrappedKeyDir::new(dir).list()?)
}

/// Checks that `name` can name a wrapped key, without touching any file, so the app can refuse
/// a bad name before it uses the Keystore. The rule is the store's own: 1 to 64 of `A-Z`,
/// `a-z`, `0-9`, `_` and `-`.
#[uniffi::export]
pub fn wrapped_key_check_name(name: String) -> Result<(), WrappedKeyError> {
    if is_valid_name(&name) {
        Ok(())
    } else {
        Err(WrappedKeyFileError::InvalidName { name }.into())
    }
}

/// Deletes the key `name` in the folder `dir`. [`FileChange::Unchanged`] when it had none;
/// [`FileChange::PublishedUnsynced`] when the key is gone but the folder could not be synced
/// after it. An error means the key is still there.
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn wrapped_key_delete(dir: String, name: String) -> Result<FileChange, WrappedKeyError> {
    Ok(WrappedKeyDir::new(dir).delete(&name)?)
}

#[cfg(any(target_os = "linux", target_os = "android"))]
mod write {
    use std::path::Path;

    use super::{PutOutcome, WrappedKeyFileError};
    use crate::file_change::FileChange;
    use crate::secret_file::{self, Published, SecretFileError};

    impl From<SecretFileError> for WrappedKeyFileError {
        fn from(error: SecretFileError) -> Self {
            match error {
                SecretFileError::Io { op, path, source } => Self::Io { op, path, source },
                SecretFileError::Unsupported { reason } => Self::Unsupported { reason },
            }
        }
    }

    pub(super) fn put(
        dir: &Path,
        name: &str,
        path: &Path,
        bytes: &[u8],
    ) -> Result<PutOutcome, WrappedKeyFileError> {
        Ok(match secret_file::publish_new(dir, name, path, bytes)? {
            Published::Inserted => PutOutcome::Inserted,
            Published::Exists => PutOutcome::Exists,
        })
    }

    pub(super) fn replace(
        dir: &Path,
        name: &str,
        path: &Path,
        bytes: &[u8],
    ) -> Result<FileChange, WrappedKeyFileError> {
        Ok(secret_file::replace_reporting(dir, name, path, bytes)?.into())
    }

    pub(super) fn delete(dir: &Path, path: &Path) -> Result<FileChange, WrappedKeyFileError> {
        Ok(secret_file::remove_reporting(dir, path)?.into())
    }
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
mod write {
    use std::path::Path;

    use super::{PutOutcome, WrappedKeyFileError};
    use crate::file_change::FileChange;

    fn unsupported() -> WrappedKeyFileError {
        WrappedKeyFileError::Unsupported {
            reason: "unsupported: wrapped keys are written on Linux and Android only".to_owned(),
        }
    }

    pub(super) fn put(
        _dir: &Path,
        _name: &str,
        _path: &Path,
        _bytes: &[u8],
    ) -> Result<PutOutcome, WrappedKeyFileError> {
        Err(unsupported())
    }

    pub(super) fn replace(
        _dir: &Path,
        _name: &str,
        _path: &Path,
        _bytes: &[u8],
    ) -> Result<FileChange, WrappedKeyFileError> {
        Err(unsupported())
    }

    pub(super) fn delete(_dir: &Path, _path: &Path) -> Result<FileChange, WrappedKeyFileError> {
        Err(unsupported())
    }
}

#[cfg(test)]
mod tests {
    use std::sync::{Arc, Barrier};
    use std::thread;
    use std::time::{SystemTime, UNIX_EPOCH};

    use super::*;

    /// A fresh test folder, removed with everything in it on drop. Its `keys` folder does not
    /// exist yet, so the first store also creates it.
    struct TempDir(PathBuf);

    impl TempDir {
        fn new(name: &str) -> Self {
            let nanos = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|d| d.as_nanos())
                .unwrap_or_default();
            let parent = std::env::temp_dir().join(format!(
                "tasty-mobile-core-keys-{name}-{}-{nanos}",
                std::process::id()
            ));
            std::fs::create_dir(&parent).expect("create the test folder");
            Self(parent)
        }

        fn keys_dir(&self) -> PathBuf {
            self.0.join("keys")
        }

        fn store(&self) -> WrappedKeyDir {
            WrappedKeyDir::new(self.keys_dir())
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ignored = std::fs::remove_dir_all(&self.0);
        }
    }

    /// The sorted names in the keys folder.
    fn entries(dir: &TempDir) -> Vec<String> {
        let mut names: Vec<_> = std::fs::read_dir(dir.keys_dir())
            .expect("read the keys folder")
            .map(|e| e.expect("entry").file_name().to_string_lossy().into_owned())
            .collect();
        names.sort();
        names
    }

    /// Writes `content` as the file `file_name` in the keys folder, creating the folder.
    fn write_raw(dir: &TempDir, file_name: &str, content: &[u8]) -> PathBuf {
        std::fs::create_dir_all(dir.keys_dir()).expect("create the keys folder");
        let path = dir.keys_dir().join(file_name);
        std::fs::write(&path, content).expect("write");
        path
    }

    #[test]
    fn an_unknown_name_has_no_key_and_a_missing_folder_lists_none() {
        let dir = TempDir::new("unknown");
        let store = dir.store();
        assert_eq!(store.get("k1").expect("get"), None);
        assert_eq!(store.list().expect("list"), Vec::<String>::new());
        assert!(!dir.keys_dir().exists());
    }

    #[test]
    fn invalid_names_are_refused() {
        let dir = TempDir::new("names");
        let store = dir.store();
        let long = "a".repeat(MAX_NAME_LEN + 1);
        for name in [
            "",
            ".",
            "..",
            "a.b",
            "a/b",
            "a\\b",
            " a",
            "a\0b",
            "한",
            long.as_str(),
        ] {
            let error = store.get(name).expect_err(name);
            assert!(
                matches!(error, WrappedKeyFileError::InvalidName { .. }),
                "{name:?}: {error}"
            );
            let error = store.put_if_absent(name, b"x").expect_err(name);
            assert!(
                matches!(error, WrappedKeyFileError::InvalidName { .. }),
                "{name:?}: {error}"
            );
            let error = store.replace(name, b"x").expect_err(name);
            assert!(
                matches!(error, WrappedKeyFileError::InvalidName { .. }),
                "{name:?}: {error}"
            );
            let error = store.delete(name).expect_err(name);
            assert!(
                matches!(error, WrappedKeyFileError::InvalidName { .. }),
                "{name:?}: {error}"
            );
        }
        let longest = "Z9_-".repeat(MAX_NAME_LEN / 4);
        assert_eq!(store.get(&longest).expect("longest name"), None);
        assert!(!dir.keys_dir().exists());
    }

    #[test]
    fn bytes_over_the_limit_are_refused() {
        let dir = TempDir::new("limit");
        let store = dir.store();
        let error = store
            .put_if_absent("k1", &vec![7; MAX_WRAPPED_LEN + 1])
            .expect_err("too large");
        assert!(
            matches!(error, WrappedKeyFileError::TooLarge { .. }),
            "{error}"
        );
        // The message gives the exact length of the bytes to store.
        assert!(
            error.to_string().contains("65537 bytes to store"),
            "{error}"
        );
        assert!(!dir.keys_dir().exists());
        // A file over the limit put there by something else is refused on read and kept.
        let path = write_raw(&dir, "k2.wrapped", &vec![7; MAX_WRAPPED_LEN + 1]);
        let error = store.get("k2").expect_err("too large");
        assert!(
            matches!(error, WrappedKeyFileError::TooLarge { len: None }),
            "{error}"
        );
        assert!(error.to_string().contains("stored file"), "{error}");
        assert!(path.exists());
    }

    #[test]
    fn a_key_written_elsewhere_is_read_and_listed() {
        let dir = TempDir::new("read");
        write_raw(&dir, "k1.wrapped", b"\x00\x01wrapped");
        write_raw(&dir, "k0.wrapped", b"");
        assert_eq!(
            dir.store().get("k1").expect("get"),
            Some(b"\x00\x01wrapped".to_vec())
        );
        assert_eq!(dir.store().get("k0").expect("get"), Some(Vec::new()));
        assert_eq!(dir.store().list().expect("list"), vec!["k0", "k1"]);
    }

    #[test]
    fn the_list_leaves_out_temporary_and_other_files() {
        let dir = TempDir::new("list");
        // What a process that died before its rename leaves behind, and files of no key.
        for other in [
            ".k1.1.0.0.tmp",
            "k2.id",
            "k3.wrapped.tmp",
            ".wrapped",
            "a.b.wrapped",
            "wrapped",
        ] {
            write_raw(&dir, other, b"x");
        }
        write_raw(&dir, "k4.wrapped", b"x");
        std::fs::create_dir(dir.keys_dir().join("k5.wrapped")).expect("folder");
        assert_eq!(dir.store().list().expect("list"), vec!["k4"]);
        assert_eq!(dir.store().get("k1").expect("get"), None);
    }

    #[test]
    fn the_name_check_export_uses_the_store_rule() {
        let long = "a".repeat(MAX_NAME_LEN + 1);
        for name in ["", ".", "a.b", "a/b", " a", "a\0b", "한", long.as_str()] {
            let error = wrapped_key_check_name(name.into()).expect_err(name);
            assert!(
                matches!(error, WrappedKeyError::InvalidName { .. }),
                "{name:?}: {error}"
            );
        }
        let longest = "Z9_-".repeat(MAX_NAME_LEN / 4);
        for name in ["k", "key-1", "A_b-9", longest.as_str()] {
            wrapped_key_check_name(name.into()).expect(name);
        }
    }

    #[test]
    fn the_exports_report_their_errors() {
        let dir = TempDir::new("exports");
        let keys_dir = dir.keys_dir().to_string_lossy().into_owned();
        let error = wrapped_key_get(keys_dir.clone(), "a/b".into()).expect_err("name");
        assert!(
            matches!(error, WrappedKeyError::InvalidName { .. }),
            "{error}"
        );
        let error =
            wrapped_key_put_if_absent(keys_dir.clone(), "a.b".into(), vec![1]).expect_err("name");
        assert!(
            matches!(error, WrappedKeyError::InvalidName { .. }),
            "{error}"
        );
        let error = wrapped_key_delete(keys_dir.clone(), String::new()).expect_err("name");
        assert!(
            matches!(error, WrappedKeyError::InvalidName { .. }),
            "{error}"
        );
        let error =
            wrapped_key_put_if_absent(keys_dir.clone(), "k1".into(), vec![0; MAX_WRAPPED_LEN + 1])
                .expect_err("size");
        assert!(matches!(error, WrappedKeyError::TooLarge { .. }), "{error}");
        assert_eq!(
            wrapped_key_get(keys_dir.clone(), "k1".into()).expect("get"),
            None
        );
        assert_eq!(
            wrapped_key_list(keys_dir).expect("list"),
            Vec::<String>::new()
        );
        assert!(!dir.keys_dir().exists());
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "stores keys with renameat2, Linux and Android only"
    )]
    #[test]
    fn the_exports_store_read_list_and_delete() {
        let dir = TempDir::new("exports-write");
        let keys_dir = dir.keys_dir().to_string_lossy().into_owned();
        let put = |name: &str, bytes: &[u8]| {
            wrapped_key_put_if_absent(keys_dir.clone(), name.into(), bytes.to_vec()).expect("put")
        };
        assert!(put("k1", b"first"));
        assert!(!put("k1", b"second"));
        assert!(put("k2", b""));
        assert_eq!(
            wrapped_key_get(keys_dir.clone(), "k1".into()).expect("get"),
            Some(b"first".to_vec())
        );
        assert_eq!(
            wrapped_key_list(keys_dir.clone()).expect("list"),
            vec!["k1", "k2"]
        );
        assert_eq!(
            wrapped_key_replace(keys_dir.clone(), "k1".into(), b"second".to_vec())
                .expect("replace"),
            FileChange::Published
        );
        assert_eq!(
            wrapped_key_get(keys_dir.clone(), "k1".into()).expect("get"),
            Some(b"second".to_vec())
        );
        assert_eq!(
            wrapped_key_delete(keys_dir.clone(), "k1".into()).expect("delete"),
            FileChange::Published
        );
        assert_eq!(
            wrapped_key_delete(keys_dir.clone(), "k1".into()).expect("delete again"),
            FileChange::Unchanged
        );
        assert_eq!(wrapped_key_list(keys_dir).expect("list"), vec!["k2"]);
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "makes links and FIFOs, Linux and Android only"
    )]
    #[test]
    fn get_reads_only_regular_files() {
        #[cfg(any(target_os = "linux", target_os = "android"))]
        {
            use std::ffi::CString;
            use std::os::unix::ffi::OsStrExt;
            use std::os::unix::fs::symlink;

            let dir = TempDir::new("types");
            // A key outside the folder that a link with a key name points at.
            let outside = dir.0.join("outside.wrapped");
            std::fs::write(&outside, b"outside").expect("write");
            let keys = dir.keys_dir();
            std::fs::create_dir_all(&keys).expect("create the keys folder");
            symlink(&outside, keys.join("link.wrapped")).expect("link");
            std::fs::create_dir(keys.join("folder.wrapped")).expect("folder");
            let fifo_path = keys.join("fifo.wrapped");
            let fifo = CString::new(fifo_path.as_os_str().as_bytes()).expect("path");
            // SAFETY: `fifo` is a NUL-terminated path that lives until the call returns.
            assert_eq!(unsafe { libc::mkfifo(fifo.as_ptr(), 0o600) }, 0, "mkfifo");
            let store = dir.store();
            let cases = [
                ("link", "symbolic link"),
                ("folder", "folder"),
                ("fifo", "FIFO"),
            ];
            for (name, kind) in cases {
                let error = store.get(name).expect_err(name);
                assert!(
                    matches!(error, WrappedKeyFileError::Io { .. }),
                    "{name}: {error}"
                );
                assert!(error.to_string().contains(kind), "{name}: {error}");
            }
            assert_eq!(store.list().expect("list"), Vec::<String>::new());
            assert_eq!(std::fs::read(&outside).expect("read"), b"outside");
        }
    }

    #[cfg_attr(
        any(target_os = "linux", target_os = "android"),
        ignore = "the write path"
    )]
    #[test]
    fn writes_are_unsupported_off_linux() {
        let dir = TempDir::new("unsupported");
        let store = dir.store();
        let error = store.put_if_absent("k1", b"x").expect_err("put");
        assert!(
            matches!(error, WrappedKeyFileError::Unsupported { .. }),
            "{error}"
        );
        let error = store.replace("k1", b"x").expect_err("replace");
        assert!(
            matches!(error, WrappedKeyFileError::Unsupported { .. }),
            "{error}"
        );
        let error = store.delete("k1").expect_err("delete");
        assert!(
            matches!(error, WrappedKeyFileError::Unsupported { .. }),
            "{error}"
        );
        assert!(!dir.keys_dir().exists());
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "stores keys with renameat2, Linux and Android only"
    )]
    #[test]
    fn the_first_put_inserts_and_the_next_keeps_it() {
        let dir = TempDir::new("put");
        let store = dir.store();
        assert_eq!(
            store.put_if_absent("k1", b"first").expect("first"),
            PutOutcome::Inserted
        );
        let path = dir.keys_dir().join("k1.wrapped");
        assert_eq!(
            store.put_if_absent("k1", b"second").expect("again"),
            PutOutcome::Exists
        );
        assert_eq!(std::fs::read(&path).expect("read"), b"first");
        assert_eq!(store.get("k1").expect("get"), Some(b"first".to_vec()));
        // Another value on the same folder sees the same key.
        assert_eq!(
            dir.store().get("k1").expect("other"),
            Some(b"first".to_vec())
        );
        // Empty bytes and bytes at the limit are stored as they are.
        assert_eq!(
            store.put_if_absent("k0", b"").expect("empty"),
            PutOutcome::Inserted
        );
        assert_eq!(store.get("k0").expect("get"), Some(Vec::new()));
        let largest: Vec<u8> = (0..MAX_WRAPPED_LEN).map(|i| (i % 251) as u8).collect();
        assert_eq!(
            store.put_if_absent("k2", &largest).expect("largest"),
            PutOutcome::Inserted
        );
        assert_eq!(store.get("k2").expect("get"), Some(largest));
        // The folder and the files are private, and no temporary file is left.
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = |p: &Path| std::fs::metadata(p).expect("metadata").permissions().mode();
            assert_eq!(mode(&dir.keys_dir()) & 0o777, 0o700);
            assert_eq!(mode(&path) & 0o777, 0o600);
        }
        assert_eq!(
            entries(&dir),
            vec!["k0.wrapped", "k1.wrapped", "k2.wrapped"]
        );
        assert_eq!(store.list().expect("list"), vec!["k0", "k1", "k2"]);
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "stores keys with renameat2, Linux and Android only"
    )]
    #[test]
    fn a_replace_stores_over_the_key_and_makes_one_that_is_missing() {
        let dir = TempDir::new("replace");
        let store = dir.store();
        // The first one also makes the folder.
        assert_eq!(
            store.replace("k1", b"first").expect("first"),
            FileChange::Published
        );
        store.put_if_absent("k2", b"other").expect("k2");
        // Shorter bytes leave nothing of the longer ones.
        assert_eq!(
            store.replace("k1", b"2nd").expect("second"),
            FileChange::Published
        );
        assert_eq!(store.get("k1").expect("get"), Some(b"2nd".to_vec()));
        assert_eq!(store.get("k2").expect("get"), Some(b"other".to_vec()));
        assert_eq!(entries(&dir), vec!["k1.wrapped", "k2.wrapped"]);
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let path = dir.keys_dir().join("k1.wrapped");
            let mode = std::fs::metadata(path)
                .expect("metadata")
                .permissions()
                .mode();
            assert_eq!(mode & 0o777, 0o600);
        }
        // A replaced key is still one that a first store does not change.
        assert_eq!(
            store.put_if_absent("k1", b"third").expect("put"),
            PutOutcome::Exists
        );
        assert_eq!(store.get("k1").expect("get"), Some(b"2nd".to_vec()));
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "stores keys with renameat2, Linux and Android only"
    )]
    #[test]
    fn a_replace_whose_sync_fails_reports_the_new_bytes_in_place() {
        let dir = TempDir::new("replace-sync");
        let store = dir.store();
        store.put_if_absent("k1", b"old").expect("k1");
        let replaced = {
            let _failure = crate::secret_file::fault::fail_sync();
            store
                .replace("k1", b"new")
                .expect("the bytes are in place before the sync")
        };
        assert!(
            matches!(&replaced, FileChange::PublishedUnsynced { reason } if reason.contains("sync")),
            "{replaced:?}"
        );
        assert_eq!(store.get("k1").expect("get"), Some(b"new".to_vec()));
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "stores keys with renameat2, Linux and Android only"
    )]
    #[test]
    fn a_replace_that_fails_leaves_the_name_as_it_was() {
        let dir = TempDir::new("replace-fails");
        let store = dir.store();
        store.put_if_absent("k1", b"old").expect("k1");
        let error = store
            .replace("k1", &vec![7; MAX_WRAPPED_LEN + 1])
            .expect_err("too large");
        assert!(
            matches!(error, WrappedKeyFileError::TooLarge { .. }),
            "{error}"
        );
        assert_eq!(store.get("k1").expect("get"), Some(b"old".to_vec()));
        // A folder under the key's file name: the rename onto it fails.
        std::fs::create_dir(dir.keys_dir().join("k2.wrapped")).expect("make the folder");
        let error = store.replace("k2", b"new").expect_err("a folder");
        assert!(matches!(error, WrappedKeyFileError::Io { .. }), "{error}");
        // No temporary file is left.
        assert_eq!(entries(&dir), vec!["k1.wrapped", "k2.wrapped"]);
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "stores keys with renameat2, Linux and Android only"
    )]
    #[test]
    fn a_read_during_replaces_finds_whole_bytes() {
        let dir = TempDir::new("replace-race");
        let store = dir.store();
        store.replace("k1", &[0; 4096]).expect("first");
        let writer = {
            let store = store.clone();
            thread::spawn(move || {
                for i in 1..=50 {
                    store.replace("k1", &[i; 4096]).expect("replace");
                }
            })
        };
        let mut last = 0;
        while last < 50 {
            let bytes = store.get("k1").expect("get").expect("there is a key");
            assert_eq!(bytes, vec![bytes[0]; 4096]);
            assert!(bytes[0] >= last, "{} after {last}", bytes[0]);
            last = bytes[0];
            if writer.is_finished() && last < 50 {
                assert_eq!(store.get("k1").expect("get"), Some(vec![50; 4096]));
                break;
            }
        }
        writer.join().expect("writer");
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "stores keys with renameat2, Linux and Android only"
    )]
    #[test]
    fn delete_removes_only_that_key() {
        let dir = TempDir::new("delete");
        let store = dir.store();
        assert_eq!(
            store.delete("k1").expect("delete in a missing folder"),
            FileChange::Unchanged
        );
        store.put_if_absent("k1", b"one").expect("k1");
        store.put_if_absent("k2", b"two").expect("k2");
        assert_eq!(store.delete("k1").expect("delete"), FileChange::Published);
        assert_eq!(
            store.delete("k1").expect("delete again"),
            FileChange::Unchanged
        );
        assert_eq!(store.get("k1").expect("get"), None);
        assert_eq!(store.get("k2").expect("get"), Some(b"two".to_vec()));
        assert_eq!(store.list().expect("list"), vec!["k2"]);
        // The name can be stored again after the delete.
        assert_eq!(
            store.put_if_absent("k1", b"new").expect("again"),
            PutOutcome::Inserted
        );
        assert_eq!(store.get("k1").expect("get"), Some(b"new".to_vec()));
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "stores keys with renameat2, Linux and Android only"
    )]
    #[test]
    fn a_delete_whose_sync_fails_reports_the_key_gone() {
        let dir = TempDir::new("delete-sync");
        let store = dir.store();
        store.put_if_absent("k1", b"one").expect("k1");
        let deleted = {
            let _failure = crate::secret_file::fault::fail_sync();
            store
                .delete("k1")
                .expect("the key is removed before the sync")
        };
        assert!(
            matches!(&deleted, FileChange::PublishedUnsynced { reason } if reason.contains("sync")),
            "{deleted:?}"
        );
        assert_eq!(store.get("k1").expect("get"), None);
        // Deleting it again changes nothing.
        assert_eq!(store.delete("k1").expect("again"), FileChange::Unchanged);
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "makes a folder where the key file goes, Linux and Android only"
    )]
    #[test]
    fn a_delete_that_fails_before_the_removal_leaves_the_key() {
        let dir = TempDir::new("delete-fails");
        // A folder under the key's file name: unlinking it fails, and nothing is removed.
        std::fs::create_dir_all(dir.keys_dir().join("k1.wrapped")).expect("make the folder");
        let result = dir.store().delete("k1");
        assert!(
            matches!(result, Err(WrappedKeyFileError::Io { .. })),
            "{result:?}"
        );
        assert!(dir.keys_dir().join("k1.wrapped").is_dir());
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "stores keys with renameat2, Linux and Android only"
    )]
    #[test]
    fn a_left_temporary_file_is_ignored() {
        let dir = TempDir::new("leftover");
        let left = write_raw(&dir, ".k1.1.0.0.tmp", b"left");
        let store = dir.store();
        assert_eq!(store.get("k1").expect("get"), None);
        assert_eq!(
            store.put_if_absent("k1", b"mine").expect("put"),
            PutOutcome::Inserted
        );
        assert_eq!(store.get("k1").expect("get"), Some(b"mine".to_vec()));
        assert_eq!(std::fs::read(&left).expect("read"), b"left");
        assert_eq!(store.list().expect("list"), vec!["k1"]);
    }

    #[cfg_attr(
        not(any(target_os = "linux", target_os = "android")),
        ignore = "stores keys with renameat2, Linux and Android only"
    )]
    #[test]
    fn threads_storing_at_once_insert_once() {
        const THREADS: usize = 8;
        let dir = TempDir::new("race");
        let barrier = Arc::new(Barrier::new(THREADS));
        let handles: Vec<_> = (0..THREADS)
            .map(|i| {
                let (barrier, store) = (Arc::clone(&barrier), dir.store());
                thread::spawn(move || {
                    let mine = vec![u8::try_from(i).expect("small"); 32];
                    barrier.wait();
                    let outcome = store.put_if_absent("k1", &mine);
                    (mine, outcome)
                })
            })
            .collect();
        let results: Vec<_> = handles
            .into_iter()
            .map(|h| {
                let (mine, outcome) = h.join().expect("thread");
                (mine, outcome.expect("put"))
            })
            .collect();
        let winners: Vec<_> = results
            .iter()
            .filter(|(_, outcome)| *outcome == PutOutcome::Inserted)
            .map(|(mine, _)| mine.clone())
            .collect();
        assert_eq!(winners.len(), 1, "{results:?}");
        assert_eq!(
            results
                .iter()
                .filter(|(_, outcome)| *outcome == PutOutcome::Exists)
                .count(),
            THREADS - 1,
            "{results:?}"
        );
        assert_eq!(
            dir.store().get("k1").expect("get"),
            Some(winners[0].clone())
        );
        assert_eq!(entries(&dir), vec!["k1.wrapped"]);
    }
}
