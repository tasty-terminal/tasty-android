//! Publishing small private files (peer records, wrapped keys) so that a reader sees either no
//! file or the complete content, also after a power loss.
//!
//! A file is published without a hard link: the complete content is written and synced in a
//! temporary file in the same folder, which is then renamed onto the final name, either with
//! `renameat2(RENAME_NOREPLACE)` for a first publish or with a plain rename to replace. The
//! folder is created private to the app (0700) and the file is created private (0600).
//!
//! A process that dies before the rename leaves only its temporary file
//! (`.<stem>.<pid>.<n>.<nanos>.tmp`). Callers name their files without a leading dot and with
//! their own extension, so a temporary file never matches a published name and readers ignore
//! it.
//!
//! Linux and Android only: other targets do not compile this module.

use std::error::Error;
use std::ffi::CString;
use std::fmt;
use std::fs::{DirBuilder, File, OpenOptions};
use std::io::{self, Write};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use crate::file_change::FileChange;

/// The outcome of [`publish_new`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Published {
    /// This call published its content.
    Inserted,
    /// Something was already at the final name; it was not changed.
    Exists,
}

/// Why a file could not be published.
#[derive(Debug)]
pub(crate) enum SecretFileError {
    /// A file system call failed.
    Io {
        op: &'static str,
        path: PathBuf,
        source: io::Error,
    },
    /// The OS or the file system does not offer the rename that refuses to replace.
    Unsupported { reason: String },
}

impl SecretFileError {
    fn io(op: &'static str, path: &Path, source: io::Error) -> Self {
        Self::Io {
            op,
            path: path.to_owned(),
            source,
        }
    }
}

impl fmt::Display for SecretFileError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Io { op, path, source } => {
                write!(f, "cannot {op} {}: {source}", path.display())
            }
            Self::Unsupported { reason } => f.write_str(reason),
        }
    }
}

impl Error for SecretFileError {
    fn source(&self) -> Option<&(dyn Error + 'static)> {
        match self {
            Self::Io { source, .. } => Some(source),
            Self::Unsupported { .. } => None,
        }
    }
}

/// Publishes `content` at `path` in `dir` unless something is there. Of several first calls
/// for one path exactly one gets [`Published::Inserted`]; once a file has its final name its
/// content is complete. `stem` starts the temporary file name.
///
/// Before the rename the folders above `dir` are synced (see [`prepare_dir`]): whether another
/// call or an earlier process that made one of them finished syncing its parent cannot be
/// known, so every publish syncs the two levels above `dir`.
pub(crate) fn publish_new(
    dir: &Path,
    stem: &str,
    path: &Path,
    content: &[u8],
) -> Result<Published, SecretFileError> {
    prepare_dir(dir)?;
    let temp = write_temp(dir, stem, content)?;
    match rename_noreplace(&temp, path) {
        Ok(()) => {
            sync_dir(dir)?;
            Ok(Published::Inserted)
        }
        Err(e) => {
            remove_temp(&temp);
            if e.raw_os_error() == Some(libc::EEXIST) {
                Ok(Published::Exists)
            } else if matches!(e.raw_os_error(), Some(libc::ENOSYS | libc::EINVAL)) {
                // No hard link fallback: the app data folder refuses links on Android.
                Err(SecretFileError::Unsupported {
                    reason: format!("renameat2 with RENAME_NOREPLACE is not offered: {e}"),
                })
            } else {
                Err(SecretFileError::io("publish", path, e))
            }
        }
    }
}

/// What [`replace_reporting`] and [`remove_reporting`] did, when they did not fail before the
/// change. An error of theirs means nothing changed.
#[derive(Debug)]
pub(crate) enum Change {
    /// Nothing to change: a removal found no file.
    Unchanged,
    /// The change is in place and the folder synced.
    Published,
    /// The change is in place, but the folder could not be synced after it.
    PublishedUnsynced(SecretFileError),
}

impl From<Change> for FileChange {
    fn from(change: Change) -> Self {
        match change {
            Change::Unchanged => Self::Unchanged,
            Change::Published => Self::Published,
            Change::PublishedUnsynced(e) => Self::PublishedUnsynced {
                reason: e.to_string(),
            },
        }
    }
}

/// [`Change::Published`] when `synced` is fine, [`Change::PublishedUnsynced`] when it failed.
fn published(synced: Result<(), SecretFileError>) -> Change {
    match synced {
        Ok(()) => Change::Published,
        Err(e) => Change::PublishedUnsynced(e),
    }
}

/// Replaces whatever is at `path` in `dir` with `content`. A failed sync after the rename is an
/// error here; [`replace_reporting`] tells it apart.
pub(crate) fn replace(
    dir: &Path,
    stem: &str,
    path: &Path,
    content: &[u8],
) -> Result<(), SecretFileError> {
    match replace_reporting(dir, stem, path, content)? {
        Change::PublishedUnsynced(e) => Err(e),
        Change::Unchanged | Change::Published => Ok(()),
    }
}

/// Replaces whatever is at `path` in `dir` with `content`, and tells whether the folder synced
/// after the rename. An error means the old content is still there.
///
/// Like [`publish_new`], it syncs the two levels above `dir` before the rename, because whether
/// another call or an earlier process that made one of them finished syncing its parent cannot
/// be known.
pub(crate) fn replace_reporting(
    dir: &Path,
    stem: &str,
    path: &Path,
    content: &[u8],
) -> Result<Change, SecretFileError> {
    prepare_dir(dir)?;
    let temp = write_temp(dir, stem, content)?;
    if let Err(e) = std::fs::rename(&temp, path) {
        remove_temp(&temp);
        return Err(SecretFileError::io("replace", path, e));
    }
    Ok(published(sync_dir(dir)))
}

/// Removes the file at `path` in `dir` and syncs `dir` so the removal survives a power loss.
/// [`Change::Unchanged`] when there was no file; an error means the file is still there.
pub(crate) fn remove_reporting(dir: &Path, path: &Path) -> Result<Change, SecretFileError> {
    match std::fs::remove_file(path) {
        Ok(()) => {}
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(Change::Unchanged),
        Err(e) => return Err(SecretFileError::io("remove", path, e)),
    }
    Ok(published(sync_dir(dir)))
}

/// Creates `dir` when missing and syncs the folders that hold it, so its entry and the entries
/// of the folders above it survive a power loss: the two levels above `dir` always
/// ([`parents_to_sync`]), and the parent of any further folder this call tried to create.
fn prepare_dir(dir: &Path) -> Result<(), SecretFileError> {
    let fixed = parents_to_sync(dir);
    create_dirs(dir, &fixed)?;
    for parent in &fixed {
        sync_parent(parent)?;
    }
    Ok(())
}

/// The folders synced before every publish in `dir`: its parent and the folder above that (in
/// the app, for example `net` and `noBackupFilesDir`), as many as there are. An empty parent of
/// a relative path is the current folder, and nothing is above it.
pub(crate) fn parents_to_sync(dir: &Path) -> Vec<PathBuf> {
    let mut parents = Vec::new();
    let mut folder = dir;
    while parents.len() < 2 {
        match folder.parent() {
            Some(parent) if parent.as_os_str().is_empty() => {
                parents.push(PathBuf::from("."));
                break;
            }
            Some(parent) => {
                parents.push(parent.to_owned());
                folder = parent;
            }
            None => break,
        }
    }
    parents
}

/// Writes and syncs `content` in a new temporary file in `dir`, which must exist, and returns
/// its path. A failure removes the file.
fn write_temp(dir: &Path, stem: &str, content: &[u8]) -> Result<PathBuf, SecretFileError> {
    let temp = dir.join(temp_name(stem));
    let mut file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(&temp)
        .map_err(|e| SecretFileError::io("create", &temp, e))?;
    let written = file.write_all(content).and_then(|()| file.sync_all());
    drop(file);
    if let Err(e) = written {
        remove_temp(&temp);
        return Err(SecretFileError::io("write", &temp, e));
    }
    Ok(temp)
}

/// Creates `dir` and its missing ancestors one level at a time, private to the app, and returns
/// the folders this call created, outermost first. For every folder it tried to create, even
/// one another call created at the same time, the folder above is synced, unless it is in
/// `synced_later`, which the caller syncs itself.
///
/// A folder that is already there may have been made by another call or an earlier process
/// that has not synced, or failed to sync, its parent; this call cannot tell. So the callers
/// that publish a file always sync the two levels above `dir` ([`parents_to_sync`]), whatever
/// this function created.
pub(crate) fn create_dirs(
    dir: &Path,
    synced_later: &[PathBuf],
) -> Result<Vec<PathBuf>, SecretFileError> {
    let mut missing = Vec::new();
    for folder in dir.ancestors() {
        if folder.as_os_str().is_empty() {
            break;
        }
        match folder.try_exists() {
            Ok(true) => break,
            Ok(false) => missing.push(folder),
            Err(e) => return Err(SecretFileError::io("create the folder", folder, e)),
        }
    }
    let mut created = Vec::new();
    for folder in missing.into_iter().rev() {
        match DirBuilder::new().mode(0o700).create(folder) {
            Ok(()) => created.push(folder.to_owned()),
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {}
            Err(e) => return Err(SecretFileError::io("create the folder", folder, e)),
        }
        let parent = match folder.parent() {
            Some(parent) if !parent.as_os_str().is_empty() => parent,
            _ => Path::new("."),
        };
        if !synced_later.iter().any(|later| later == parent) {
            sync_parent(parent)?;
        }
    }
    Ok(created)
}

/// Syncs `parent` so the folder entries in it survive a power loss.
fn sync_parent(parent: &Path) -> Result<(), SecretFileError> {
    File::open(parent)
        .and_then(|d| d.sync_all())
        .map_err(|e| SecretFileError::io("sync the parent folder", parent, e))
}

/// A temporary file name no other call uses: dot first and `.tmp` last, so it never matches a
/// published name (callers' names have no leading dot).
fn temp_name(stem: &str) -> String {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let n = COUNTER.fetch_add(1, Ordering::Relaxed);
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.subsec_nanos())
        .unwrap_or_default();
    format!(".{stem}.{}.{n}.{nanos}.tmp", std::process::id())
}

/// Removes a temporary file this call made. A file that cannot be removed stays; it is never
/// read as a published file.
fn remove_temp(temp: &Path) {
    let _ignored = std::fs::remove_file(temp);
}

/// Syncs `dir` so a rename in it survives a power loss.
pub(crate) fn sync_dir(dir: &Path) -> Result<(), SecretFileError> {
    #[cfg(test)]
    if fault::sync_fails() {
        return Err(SecretFileError::io(
            "sync the folder",
            dir,
            io::Error::other("a sync failure the test asked for"),
        ));
    }
    File::open(dir)
        .and_then(|d| d.sync_all())
        .map_err(|e| SecretFileError::io("sync the folder", dir, e))
}

/// Renames `from` to `to` unless something is at `to` (`EEXIST`). The `renameat2` syscall with
/// `RENAME_NOREPLACE`, called directly because bionic has its wrapper only from API level 30
/// and the app supports API level 29.
pub(crate) fn rename_noreplace(from: &Path, to: &Path) -> io::Result<()> {
    let (from, to) = (c_path(from)?, c_path(to)?);
    // SAFETY: both pointers are NUL-terminated strings owned by `from` and `to`, which live
    // until the call returns; the kernel only reads them. The arguments match the kernel
    // signature renameat2(int, const char *, int, const char *, unsigned int).
    let result = unsafe {
        libc::syscall(
            libc::SYS_renameat2,
            libc::AT_FDCWD,
            from.as_ptr(),
            libc::AT_FDCWD,
            to.as_ptr(),
            libc::RENAME_NOREPLACE,
        )
    };
    if result.is_negative() {
        Err(io::Error::last_os_error())
    } else {
        Ok(())
    }
}

fn c_path(path: &Path) -> io::Result<CString> {
    CString::new(path.as_os_str().as_bytes())
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "path contains a NUL byte"))
}

/// Failures a test asks for, on its own thread only, so tests running at the same time do not
/// see them.
#[cfg(test)]
pub(crate) mod fault {
    use std::cell::Cell;

    thread_local! {
        static SYNC_FAILS: Cell<bool> = const { Cell::new(false) };
    }

    /// Makes every sync of a folder after a change fail on this thread until it is dropped.
    pub(crate) struct SyncFailure(());

    /// Starts a [`SyncFailure`].
    pub(crate) fn fail_sync() -> SyncFailure {
        SYNC_FAILS.with(|f| f.set(true));
        SyncFailure(())
    }

    impl Drop for SyncFailure {
        fn drop(&mut self) {
            SYNC_FAILS.with(|f| f.set(false));
        }
    }

    pub(super) fn sync_fails() -> bool {
        SYNC_FAILS.with(Cell::get)
    }
}
