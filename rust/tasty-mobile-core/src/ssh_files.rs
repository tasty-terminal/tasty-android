//! The app's SSH folder: the files the embedded SSH backend reads as `~/.ssh`.
//!
//! The folder holds `config` and `known_hosts` in the OpenSSH formats and one public key file
//! `<name>.pub` per wrapped key (the name is the wrapped key's name). The folder is created
//! private to the app (0700). Preparing the folder creates `config` and `known_hosts` where
//! they are missing and does not change existing files; it checks that each of the two is a
//! regular file, not a link, with the permissions 0600. Every write replaces the whole file
//! with a new private file (0600), published with `secret_file`, so a reader sees the old or
//! the new content, also after a power loss. The permissions of a `.pub` file are not checked
//! when it is read.
//!
//! The app does not check `config`: pasted text is stored as it is, and the SSH library checks
//! and refuses it. The app reads it only to list its plain `Host` aliases and for its own two
//! edits, a new `Host` block and a `User` line in one (`ssh_config_text`). No private key is
//! ever written here; private keys are wrapped in the key vault.
//!
//! Every change of `config` goes through one lock for the process. The changes the app's screens
//! make ([`ssh_config_replace`], [`ssh_config_add_host`], [`ssh_config_set_user`]) take the
//! bytes the screen read and publish only when the file still holds them, so a change made
//! meanwhile is not lost. Each publish raises the config generation of the folder, which
//! [`ssh_config_read`] gives with the bytes: a result found with one generation (a diagnosis,
//! say) is not taken for another. The generation counts within the process only and starts at 0.
//!
//! Every call takes the folder path as text and first rebuilds it from its components, so a
//! trailing `/` or `.` is dropped: with those, Linux follows a link at the last part of the
//! path, and the check that the folder is not a link would look at the link's target. A path
//! whose last part is not a name (`..`, `/` alone, an empty path) is refused with
//! [`SshFileError::Unsafe`].
//!
//! Linux and Android only, like `secret_file`.

use std::collections::HashMap;
use std::error::Error;
use std::fmt;
use std::io::{self, Read};
use std::path::{Component, Path, PathBuf};
use std::sync::{Mutex, PoisonError};

use crate::file_change::FileChange;
use crate::secret_file::{self, Change, SecretFileError};
use crate::ssh_config_text::{self, UserEdit};
use crate::wrapped_keys::{is_valid_name, open_regular};

/// The OpenSSH client configuration.
pub(crate) const CONFIG: &str = "config";
/// The known host keys.
pub(crate) const KNOWN_HOSTS: &str = "known_hosts";
/// The file name extension of a public key.
const PUB_EXT: &str = "pub";
/// The largest `config` or `known_hosts`, in bytes.
const MAX_FILE_LEN: usize = 1024 * 1024;
/// The largest public key line, in bytes. An RSA key of 16384 bits is about 2.8 KiB of Base64.
const MAX_PUBLIC_LEN: usize = 16 * 1024;

/// Why an SSH folder file could not be written or read. Branch on the variant; `reason` is a
/// message for logs.
#[derive(Debug, PartialEq, Eq, uniffi::Error)]
pub enum SshFileError {
    /// The key name is not 1 to 64 of `A-Z`, `a-z`, `0-9`, `_` and `-`.
    InvalidName { reason: String },
    /// A public key line is empty or has a line break or another control character, a read
    /// public key file is not UTF-8 text, a value of a new `Host` block or `User` line is
    /// refused, or the config to edit is not UTF-8 text.
    InvalidContent { reason: String },
    /// The config no longer holds the bytes the change was made from. Nothing was written.
    Changed { reason: String },
    /// The config has no single `Host` block of exactly the alias, or the block already gives
    /// another user. Nothing was written.
    NotEditable { reason: String },
    /// The content to write, or the file read, is larger than the limit.
    TooLarge { reason: String },
    /// The SSH folder or one of its fixed files is a link, not the right kind of entry, or not
    /// private to the app (folder 0700, file 0600). It is left as it is.
    Unsafe { reason: String },
    /// A file system call failed.
    Io { reason: String },
    /// Files cannot be published safely here: the rename that refuses to replace is not
    /// offered.
    Unsupported { reason: String },
}

impl fmt::Display for SshFileError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidName { reason }
            | Self::InvalidContent { reason }
            | Self::Changed { reason }
            | Self::NotEditable { reason }
            | Self::TooLarge { reason }
            | Self::Unsafe { reason }
            | Self::Io { reason }
            | Self::Unsupported { reason } => f.write_str(reason),
        }
    }
}

impl Error for SshFileError {}

impl From<SecretFileError> for SshFileError {
    fn from(error: SecretFileError) -> Self {
        let reason = error.to_string();
        match error {
            SecretFileError::Io { .. } => Self::Io { reason },
            SecretFileError::Unsupported { .. } => Self::Unsupported { reason },
        }
    }
}

fn io_error(op: &str, path: &Path, error: &io::Error) -> SshFileError {
    SshFileError::Io {
        reason: format!("cannot {op} {}: {error}", path.display()),
    }
}

/// Checks that `path`, when there is something at it, is not a link, is a folder (`dir`) or a
/// regular file, and has exactly the permission bits `mode`. Nothing is changed: like the
/// private file layer, which makes folders 0700 and files 0600 but leaves existing ones as they
/// are, an entry that fails is reported, not repaired.
fn check_entry(path: &Path, dir: bool, mode: u32) -> Result<(), SshFileError> {
    use std::os::unix::fs::PermissionsExt;

    let meta = match std::fs::symlink_metadata(path) {
        Ok(meta) => meta,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
        Err(e) => return Err(io_error("inspect", path, &e)),
    };
    let unsafe_entry = |what: String| SshFileError::Unsafe {
        reason: format!("{} {what}", path.display()),
    };
    let file_type = meta.file_type();
    if file_type.is_symlink() {
        return Err(unsafe_entry("is a symbolic link".to_owned()));
    }
    if dir && !file_type.is_dir() {
        return Err(unsafe_entry("is not a folder".to_owned()));
    }
    if !dir && !file_type.is_file() {
        return Err(unsafe_entry("is not a regular file".to_owned()));
    }
    let actual = meta.permissions().mode() & 0o777;
    if actual != mode {
        return Err(unsafe_entry(format!(
            "has the permissions {actual:o}, not {mode:o}"
        )));
    }
    Ok(())
}

/// Checks the SSH folder `dir` before a read or write in it: when it exists it must be a real
/// folder, not a link, with the permissions 0700.
fn check_dir(dir: &Path) -> Result<(), SshFileError> {
    check_entry(dir, true, 0o700)
}

/// The SSH folder path `dir` rebuilt from its components, which drops a trailing `/` or `.`,
/// so a link at its last part is seen as a link. The last part must be a name.
fn folder_path(dir: &str) -> Result<PathBuf, SshFileError> {
    let path: PathBuf = Path::new(dir).components().collect();
    match path.components().next_back() {
        Some(Component::Normal(_)) => Ok(path),
        _ => Err(SshFileError::Unsafe {
            reason: format!("the SSH folder path {dir:?} does not end with a folder name"),
        }),
    }
}

/// The path of the public key file of `name`, after checking the name.
fn public_path(dir: &Path, name: &str) -> Result<PathBuf, SshFileError> {
    if !is_valid_name(name) {
        return Err(SshFileError::InvalidName {
            reason: format!("key name {name:?} is not 1 to 64 of A-Z, a-z, 0-9, _ and -"),
        });
    }
    Ok(dir.join(format!("{name}.{PUB_EXT}")))
}

/// Reads the regular file at `path`, or `None` when there is none. A link, a folder or a FIFO
/// is an error and is not read.
fn read_file(path: &Path, limit: usize) -> Result<Option<Vec<u8>>, SshFileError> {
    let file = match open_regular(path) {
        Ok(file) => file,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(io_error("open", path, &e)),
    };
    let mut bytes = Vec::new();
    file.take(limit as u64 + 1)
        .read_to_end(&mut bytes)
        .map_err(|e| io_error("read", path, &e))?;
    if bytes.len() > limit {
        return Err(SshFileError::TooLarge {
            reason: format!("{} is larger than {limit} bytes", path.display()),
        });
    }
    Ok(Some(bytes))
}

/// Creates the SSH folder `dir` private to the app when missing, and an empty `config` and
/// `known_hosts` in it where there is none. Existing files are not changed, but they are
/// checked: the folder must not be a link and must have the permissions 0700, and each of the
/// two files must be a regular file, not a link, with the permissions 0600. An entry that fails
/// is reported with [`SshFileError::Unsafe`] and left as it is.
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn ssh_folder_prepare(dir: String) -> Result<(), SshFileError> {
    let dir = &folder_path(&dir)?;
    check_dir(dir)?;
    for name in [CONFIG, KNOWN_HOSTS] {
        let path = dir.join(name);
        // Exists is the normal outcome after the first call.
        secret_file::publish_new(dir, name, &path, b"")?;
        check_entry(&path, false, 0o600)?;
    }
    Ok(())
}

/// Creates the SSH home folder `dir` private to the app (0700) when missing, with its missing
/// parents, and checks it like the SSH folder: not a link, a folder, the permissions 0700. An
/// existing entry that fails is reported with [`SshFileError::Unsafe`] and left as it is. This
/// step puts no file in it and does not look at what is inside: the SSH library expands `~/` and
/// `%d` against it, so a file the configuration names there (a user known-hosts file, for one)
/// can be written by the library.
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn ssh_home_prepare(dir: String) -> Result<(), SshFileError> {
    let dir = &folder_path(&dir)?;
    check_dir(dir)?;
    secret_file::create_dirs(dir, &[])?;
    check_dir(dir)
}

/// The config generation of each SSH folder, under the lock every change of a `config` takes.
static CONFIG_GENERATIONS: Mutex<Option<HashMap<PathBuf, u64>>> = Mutex::new(None);

/// Runs `change` with the config generation of `dir`, holding the config lock.
fn with_config_lock<T>(dir: &Path, change: impl FnOnce(&mut u64) -> T) -> T {
    let mut map = CONFIG_GENERATIONS
        .lock()
        .unwrap_or_else(PoisonError::into_inner);
    let generation = map
        .get_or_insert_with(HashMap::new)
        .entry(dir.to_path_buf())
        .or_insert(0);
    change(generation)
}

fn check_config_len(len: usize) -> Result<(), SshFileError> {
    if len > MAX_FILE_LEN {
        return Err(SshFileError::TooLarge {
            reason: format!("the config of {len} bytes is larger than {MAX_FILE_LEN} bytes"),
        });
    }
    Ok(())
}

/// The bytes of `config` in `dir`, empty when it is missing.
fn config_bytes(dir: &Path) -> Result<Vec<u8>, SshFileError> {
    Ok(read_file(&dir.join(CONFIG), MAX_FILE_LEN)?.unwrap_or_default())
}

/// Publishes `text` as `config` in `dir` and raises the generation when it changed the file.
fn publish_config(dir: &Path, generation: &mut u64, text: &[u8]) -> Result<Change, SshFileError> {
    let change = secret_file::replace_reporting(dir, CONFIG, &dir.join(CONFIG), text)?;
    if !matches!(change, Change::Unchanged) {
        *generation += 1;
    }
    Ok(change)
}

/// Fails with [`SshFileError::Changed`] unless `current` is `expected`.
fn check_expected(current: &[u8], expected: &[u8]) -> Result<(), SshFileError> {
    if current != expected {
        return Err(SshFileError::Changed {
            reason: "the config changed after it was read".to_owned(),
        });
    }
    Ok(())
}

/// The bytes of `config` and the config generation they belong to.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SshConfigRead {
    /// The bytes of the file; empty when it is missing.
    pub text: Vec<u8>,
    /// The config generation of the folder when the bytes were read.
    pub generation: u64,
}

/// What a change of `config` did, and the config generation after it.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SshConfigWritten {
    /// Nothing to change, published, or published with the folder not synced after it.
    pub change: FileChange,
    /// The config generation after the change; raised by every publish.
    pub generation: u64,
}

/// A new `Host` block: its alias and the values to give it. A missing value is not written.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SshHostBlock {
    /// The alias of the `Host` line: the saved alias rules, a destination that reads as itself
    /// (`ssh_alias_destination_problem`), and no `#` or `=` at the start, `'` or `\`.
    pub alias: String,
    /// `HostName`.
    pub host_name: Option<String>,
    /// `User`.
    pub user: Option<String>,
    /// `Port`, 1 to 65535.
    pub port: Option<u16>,
}

/// Reads `config` in the SSH folder `dir` with its config generation. A missing file reads as
/// empty.
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn ssh_config_read(dir: String) -> Result<SshConfigRead, SshFileError> {
    let dir = &folder_path(&dir)?;
    check_dir(dir)?;
    with_config_lock(dir, |generation| {
        Ok(SshConfigRead {
            text: config_bytes(dir)?,
            generation: *generation,
        })
    })
}

/// Replaces `config` in the SSH folder `dir` with `text`, byte for byte, when it still holds
/// `expected`; [`SshFileError::Changed`] when it does not. The text is not checked: the SSH
/// library checks it. Replacing with the same bytes is [`FileChange::Unchanged`].
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn ssh_config_replace(
    dir: String,
    expected: Vec<u8>,
    text: Vec<u8>,
) -> Result<SshConfigWritten, SshFileError> {
    let dir = &folder_path(&dir)?;
    check_config_len(text.len())?;
    check_dir(dir)?;
    with_config_lock(dir, |generation| {
        let current = config_bytes(dir)?;
        check_expected(&current, &expected)?;
        let change = if current == text {
            Change::Unchanged
        } else {
            publish_config(dir, generation, &text)?
        };
        Ok(SshConfigWritten {
            change: change.into(),
            generation: *generation,
        })
    })
}

/// Puts a `Host` block for `block` into `config` in the SSH folder `dir`, before the first
/// `Host` or `Match` line (after the global lines), or at the end when there is none.
///
/// When the config already has a `Host` line of exactly that alias this is
/// [`FileChange::Unchanged`], whatever `expected` is: a retry after a publish does not add the
/// block twice. Otherwise the config must still hold `expected` ([`SshFileError::Changed`]).
/// A refused alias or value is [`SshFileError::InvalidContent`], and so is a config that is not
/// UTF-8 text.
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn ssh_config_add_host(
    dir: String,
    expected: Vec<u8>,
    block: SshHostBlock,
) -> Result<SshConfigWritten, SshFileError> {
    let dir = &folder_path(&dir)?;
    let lines = host_block_lines(&block)?;
    check_dir(dir)?;
    with_config_lock(dir, |generation| {
        let current = config_bytes(dir)?;
        let text = config_text(&current)?;
        let change = if ssh_config_text::has_host_block(text, &block.alias) {
            Change::Unchanged
        } else {
            check_expected(&current, &expected)?;
            let new = ssh_config_text::add_block(text, &lines);
            check_config_len(new.len())?;
            publish_config(dir, generation, new.as_bytes())?
        };
        Ok(SshConfigWritten {
            change: change.into(),
            generation: *generation,
        })
    })
}

/// Puts `User <user>` into the only `Host` block of exactly `alias` in `config` in the SSH
/// folder `dir`, right after its `Host` line, when the config still holds `expected`
/// ([`SshFileError::Changed`]). [`FileChange::Unchanged`] when the block already gives that
/// user; [`SshFileError::NotEditable`] when there is no such single block or it gives another
/// user. A refused user is [`SshFileError::InvalidContent`].
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn ssh_config_set_user(
    dir: String,
    expected: Vec<u8>,
    alias: String,
    user: String,
) -> Result<SshConfigWritten, SshFileError> {
    let dir = &folder_path(&dir)?;
    let word = ssh_config_text::config_word("user", &user)
        .map_err(|reason| SshFileError::InvalidContent { reason })?;
    check_dir(dir)?;
    with_config_lock(dir, |generation| {
        let current = config_bytes(dir)?;
        check_expected(&current, &expected)?;
        let text = config_text(&current)?;
        let change = match ssh_config_text::set_user(text, &alias, &word, &user) {
            Ok(new) => {
                check_config_len(new.len())?;
                publish_config(dir, generation, new.as_bytes())?
            }
            Err(UserEdit::Same) => Change::Unchanged,
            Err(UserEdit::Refused(reason)) => return Err(SshFileError::NotEditable { reason }),
        };
        Ok(SshConfigWritten {
            change: change.into(),
            generation: *generation,
        })
    })
}

/// The aliases of the `Host` lines of `text` whose only pattern is a plain alias (no wildcard,
/// negation or list), in text order, each once: the hosts a profile can be made for. Bytes
/// that are not UTF-8 are read as U+FFFD.
#[uniffi::export]
pub fn ssh_config_hosts(text: Vec<u8>) -> Vec<String> {
    ssh_config_text::host_aliases(&String::from_utf8_lossy(&text))
}

/// Why an alias cannot be the alias of a new `Host` block, as [`ssh_alias_problem`] tells the
/// first that applies.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum SshAliasProblem {
    /// The alias is empty.
    Empty,
    /// It is longer than 255 bytes.
    TooLong,
    /// It has white space, a control character, or one of `*`, `?`, `!`, `,`, `"`, `'` and `\`.
    Characters,
    /// It starts with `#` or `=`, which a `Host` line reads otherwise.
    ReadsOtherwise,
    /// The SSH library would read it as another destination.
    NotDestination,
}

impl From<ssh_config_text::AliasProblem> for SshAliasProblem {
    fn from(problem: ssh_config_text::AliasProblem) -> Self {
        match problem {
            ssh_config_text::AliasProblem::Empty => Self::Empty,
            ssh_config_text::AliasProblem::TooLong => Self::TooLong,
            ssh_config_text::AliasProblem::Characters => Self::Characters,
            ssh_config_text::AliasProblem::ReadsOtherwise => Self::ReadsOtherwise,
            ssh_config_text::AliasProblem::NotDestination => Self::NotDestination,
        }
    }
}

/// The first reason [`ssh_config_add_host`] would refuse `alias`, or `None` when it takes it: the
/// same rule, so a screen can say why before it saves.
#[uniffi::export]
pub fn ssh_alias_problem(alias: String) -> Option<SshAliasProblem> {
    ssh_config_text::alias_problem(&alias).map(SshAliasProblem::from)
}

/// A `Host` line of a config whose one pattern is a single name.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SshConfigHostBlock {
    /// The name.
    pub alias: String,
    /// How many such lines name it; more than one means the name has more than one block.
    pub count: u32,
    /// Why the name cannot be a host's alias, or `None` when it can.
    pub problem: Option<SshAliasProblem>,
}

/// The `Host` lines of `text` whose one pattern is a single name (no wildcard, negation or list),
/// each name once in text order, with how many lines name it and why it cannot be an alias, if it
/// cannot. Bytes that are not UTF-8 are read as U+FFFD.
#[uniffi::export]
pub fn ssh_config_host_blocks(text: Vec<u8>) -> Vec<SshConfigHostBlock> {
    ssh_config_text::host_blocks(&String::from_utf8_lossy(&text))
        .into_iter()
        .map(|block| SshConfigHostBlock {
            alias: block.alias,
            count: block.count,
            problem: block.problem.map(SshAliasProblem::from),
        })
        .collect()
}

/// The `Host` block of an alias in a config, as [`ssh_config_set_user`] sees it.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum SshUserBlock {
    /// No `Host` line whose only pattern is the alias.
    Missing,
    /// More than one such line: [`ssh_config_set_user`] refuses.
    Several,
    /// One such block without a `User` line: [`ssh_config_set_user`] can put one in.
    WithoutUser,
    /// One such block with a `User` line.
    WithUser,
}

/// The `Host` block of exactly `alias` in `text`. Bytes that are not UTF-8 are read as U+FFFD.
#[uniffi::export]
pub fn ssh_config_user_block(text: Vec<u8>, alias: String) -> SshUserBlock {
    match ssh_config_text::user_block(&String::from_utf8_lossy(&text), &alias) {
        ssh_config_text::UserBlock::Missing => SshUserBlock::Missing,
        ssh_config_text::UserBlock::Several => SshUserBlock::Several,
        ssh_config_text::UserBlock::WithoutUser => SshUserBlock::WithoutUser,
        ssh_config_text::UserBlock::WithUser => SshUserBlock::WithUser,
    }
}

fn config_text(bytes: &[u8]) -> Result<&str, SshFileError> {
    std::str::from_utf8(bytes).map_err(|_| SshFileError::InvalidContent {
        reason: "the config is not UTF-8 text".to_owned(),
    })
}

/// The lines of the `Host` block for `block`, after checking its values.
fn host_block_lines(block: &SshHostBlock) -> Result<Vec<String>, SshFileError> {
    let invalid = |reason| SshFileError::InvalidContent { reason };
    ssh_config_text::check_alias(&block.alias).map_err(invalid)?;
    let mut lines = vec![format!("Host {}", block.alias)];
    if let Some(host_name) = &block.host_name {
        let word = ssh_config_text::config_word("host name", host_name).map_err(invalid)?;
        lines.push(format!("    HostName {word}"));
    }
    if let Some(user) = &block.user {
        let word = ssh_config_text::config_word("user", user).map_err(invalid)?;
        lines.push(format!("    User {word}"));
    }
    match block.port {
        Some(0) => return Err(invalid("the port 0 is not 1 to 65535".to_owned())),
        Some(port) => lines.push(format!("    Port {port}")),
        None => {}
    }
    Ok(lines)
}

/// Replaces `config` in the SSH folder `dir` with `text`, byte for byte, whatever it holds. The
/// text is not read: the SSH library checks it. The folder is created when missing. The app's
/// screens change the config with [`ssh_config_replace`], which does not lose a change made
/// meanwhile; this call is for setting the folder up.
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn ssh_config_write(dir: String, text: Vec<u8>) -> Result<(), SshFileError> {
    let dir = &folder_path(&dir)?;
    check_config_len(text.len())?;
    check_dir(dir)?;
    with_config_lock(dir, |generation| {
        match publish_config(dir, generation, &text)? {
            Change::PublishedUnsynced(e) => Err(e.into()),
            Change::Unchanged | Change::Published => Ok(()),
        }
    })
}

/// Replaces the public key file of `name` in the SSH folder `dir` with `line` and a line break.
/// The line must be one line: not empty, no control character. Its words are not checked.
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn ssh_public_key_write(dir: String, name: String, line: String) -> Result<(), SshFileError> {
    let dir = &folder_path(&dir)?;
    let path = public_path(dir, &name)?;
    check_dir(dir)?;
    if !is_public_line(&line) {
        return Err(SshFileError::InvalidContent {
            reason: "a public key is one line without control characters".to_owned(),
        });
    }
    if line.len() >= MAX_PUBLIC_LEN {
        return Err(SshFileError::TooLarge {
            reason: format!("the public key line is not shorter than {MAX_PUBLIC_LEN} bytes"),
        });
    }
    let content = format!("{line}\n");
    Ok(secret_file::replace(dir, &name, &path, content.as_bytes())?)
}

/// Removes the public key file of `name` from the SSH folder `dir`. [`FileChange::Unchanged`]
/// when there is none; an error means the file is still there.
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn ssh_public_key_remove(dir: String, name: String) -> Result<FileChange, SshFileError> {
    let dir = &folder_path(&dir)?;
    let path = public_path(dir, &name)?;
    check_dir(dir)?;
    Ok(secret_file::remove_reporting(dir, &path)?.into())
}

/// The public key line of `name` in the SSH folder `dir`, without its line break, or `None`
/// when the file is missing. A file larger than the limit (16 KiB) is
/// [`SshFileError::TooLarge`] and its content is not checked. Within the limit, the file must
/// hold exactly what [`ssh_public_key_write`] writes: one line (not empty, no control
/// character) and one `\n`. Anything else, such as no line break, `\r\n`, `\r`, a second line
/// or bytes that are not UTF-8, is [`SshFileError::InvalidContent`].
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn ssh_public_key_read(dir: String, name: String) -> Result<Option<String>, SshFileError> {
    let dir = &folder_path(&dir)?;
    let path = public_path(dir, &name)?;
    check_dir(dir)?;
    let Some(bytes) = read_file(&path, MAX_PUBLIC_LEN)? else {
        return Ok(None);
    };
    let text = String::from_utf8(bytes).map_err(|_| SshFileError::InvalidContent {
        reason: format!("{} is not UTF-8 text", path.display()),
    })?;
    match text.strip_suffix('\n') {
        Some(line) if is_public_line(line) => Ok(Some(line.to_owned())),
        _ => Err(SshFileError::InvalidContent {
            reason: format!("{} is not one line and a line break", path.display()),
        }),
    }
}

/// Whether `line` can be the line of a public key file: not empty, no control character.
fn is_public_line(line: &str) -> bool {
    !line.is_empty() && !line.chars().any(char::is_control)
}

#[cfg(test)]
mod tests {
    use std::os::unix::fs::PermissionsExt;
    use std::time::{SystemTime, UNIX_EPOCH};

    use super::*;

    /// A fresh test folder, removed on drop. Its `ssh` folder does not exist yet.
    struct TempDir(PathBuf);

    impl TempDir {
        fn new(name: &str) -> Self {
            let nanos = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|d| d.as_nanos())
                .unwrap_or_default();
            let parent = std::env::temp_dir().join(format!(
                "tasty-mobile-core-ssh-{name}-{}-{nanos}",
                std::process::id()
            ));
            std::fs::create_dir(&parent).expect("create the test folder");
            Self(parent)
        }

        fn ssh(&self) -> PathBuf {
            self.0.join("ssh")
        }

        fn ssh_string(&self) -> String {
            self.ssh().to_string_lossy().into_owned()
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ignored = std::fs::remove_dir_all(&self.0);
        }
    }

    fn mode(path: &Path) -> u32 {
        std::fs::metadata(path)
            .expect("metadata")
            .permissions()
            .mode()
            & 0o777
    }

    #[test]
    fn prepare_makes_a_private_folder_with_empty_files_and_keeps_them() {
        let dir = TempDir::new("prepare");
        ssh_folder_prepare(dir.ssh_string()).expect("prepare");
        assert_eq!(mode(&dir.ssh()), 0o700);
        for name in [CONFIG, KNOWN_HOSTS] {
            let path = dir.ssh().join(name);
            assert_eq!(std::fs::read(&path).expect("read"), b"", "{name}");
            assert_eq!(mode(&path), 0o600, "{name}");
        }
        ssh_config_write(dir.ssh_string(), b"Host a\n".to_vec()).expect("write");
        ssh_folder_prepare(dir.ssh_string()).expect("prepare again");
        assert_eq!(
            std::fs::read(dir.ssh().join(CONFIG)).expect("read"),
            b"Host a\n"
        );
        let mut names: Vec<_> = std::fs::read_dir(dir.ssh())
            .expect("list")
            .map(|e| e.expect("entry").file_name().into_string().expect("name"))
            .collect();
        names.sort();
        assert_eq!(names, [CONFIG, KNOWN_HOSTS], "no temporary file is left");
    }

    #[test]
    fn config_text_is_stored_byte_for_byte() {
        let dir = TempDir::new("config");
        // Not valid config, CRLF, a NUL and bytes that are not UTF-8: stored as they are.
        let text = b"Host *\r\n  UnknownDirective yes\n\0\xff\xfe".to_vec();
        ssh_config_write(dir.ssh_string(), text.clone()).expect("write");
        assert_eq!(std::fs::read(dir.ssh().join(CONFIG)).expect("read"), text);
        assert_eq!(mode(&dir.ssh()), 0o700);
        assert_eq!(mode(&dir.ssh().join(CONFIG)), 0o600);
        ssh_config_write(dir.ssh_string(), Vec::new()).expect("write empty");
        assert_eq!(std::fs::read(dir.ssh().join(CONFIG)).expect("read"), b"");
        let error = ssh_config_write(dir.ssh_string(), vec![b'#'; MAX_FILE_LEN + 1])
            .expect_err("too large");
        assert!(matches!(error, SshFileError::TooLarge { .. }), "{error:?}");
        assert!(ssh_config_write(dir.ssh_string(), vec![b'#'; MAX_FILE_LEN]).is_ok());
    }

    fn read(dir: &TempDir) -> SshConfigRead {
        ssh_config_read(dir.ssh_string()).expect("read")
    }

    fn block(alias: &str) -> SshHostBlock {
        SshHostBlock {
            alias: alias.to_owned(),
            host_name: Some("example.org".to_owned()),
            user: Some("my name".to_owned()),
            port: Some(2222),
        }
    }

    #[test]
    fn every_publish_raises_the_config_generation() {
        let dir = TempDir::new("generation");
        ssh_folder_prepare(dir.ssh_string()).expect("prepare");
        let first = read(&dir);
        assert_eq!(first.text, b"");
        let written = ssh_config_replace(dir.ssh_string(), first.text, b"Host a\n".to_vec())
            .expect("replace");
        assert_eq!(written.change, FileChange::Published);
        assert_eq!(written.generation, first.generation + 1);
        // The same bytes again change nothing and keep the generation.
        let same = ssh_config_replace(dir.ssh_string(), b"Host a\n".to_vec(), b"Host a\n".to_vec())
            .expect("same");
        assert_eq!(same.change, FileChange::Unchanged);
        assert_eq!(same.generation, written.generation);
        let added =
            ssh_config_add_host(dir.ssh_string(), b"Host a\n".to_vec(), block("b")).expect("add");
        assert_eq!(added.generation, written.generation + 1);
        let now = read(&dir);
        assert_eq!(now.generation, added.generation);
        let user =
            ssh_config_set_user(dir.ssh_string(), now.text, "a".into(), "me".into()).expect("user");
        assert_eq!(user.change, FileChange::Published);
        assert_eq!(user.generation, added.generation + 1);
        ssh_config_write(dir.ssh_string(), b"".to_vec()).expect("write");
        assert_eq!(read(&dir).generation, user.generation + 1);
    }

    #[test]
    fn a_changed_config_is_not_overwritten() {
        let dir = TempDir::new("changed");
        ssh_config_write(dir.ssh_string(), b"Host a\n".to_vec()).expect("write");
        let before = read(&dir);
        let stale = b"Host old\n".to_vec();
        let replace = ssh_config_replace(dir.ssh_string(), stale.clone(), b"x".to_vec());
        assert!(
            matches!(replace, Err(SshFileError::Changed { .. })),
            "{replace:?}"
        );
        let add = ssh_config_add_host(dir.ssh_string(), stale.clone(), block("b"));
        assert!(matches!(add, Err(SshFileError::Changed { .. })), "{add:?}");
        let user = ssh_config_set_user(dir.ssh_string(), stale, "a".into(), "me".into());
        assert!(
            matches!(user, Err(SshFileError::Changed { .. })),
            "{user:?}"
        );
        assert_eq!(read(&dir), before);
    }

    #[test]
    fn a_published_add_is_not_repeated() {
        let dir = TempDir::new("add-again");
        ssh_config_write(dir.ssh_string(), b"User g\n\nHost a\n".to_vec()).expect("write");
        let before = read(&dir);
        let added =
            ssh_config_add_host(dir.ssh_string(), before.text.clone(), block("b")).expect("add");
        assert_eq!(added.change, FileChange::Published);
        let after = read(&dir);
        assert_eq!(
            String::from_utf8(after.text.clone()).expect("text"),
            "User g\n\nHost b\n    HostName example.org\n    User \"my name\"\n    Port 2222\n\n\
             Host a\n"
        );
        // A retry with the old bytes finds the block and changes nothing.
        let again = ssh_config_add_host(dir.ssh_string(), before.text, block("b")).expect("again");
        assert_eq!(again.change, FileChange::Unchanged);
        assert_eq!(again.generation, added.generation);
        assert_eq!(read(&dir), after);
    }

    #[test]
    fn add_host_rejects_a_hash_alias_and_bad_values() {
        let dir = TempDir::new("add-bad");
        ssh_folder_prepare(dir.ssh_string()).expect("prepare");
        let mut bad = vec![block("#b"), block("=b"), block("me@b"), block("a b")];
        let mut port = block("b");
        port.port = Some(0);
        let mut user = block("b");
        user.user = Some("%u".into());
        bad.extend([port, user]);
        for block in bad {
            let error = ssh_config_add_host(dir.ssh_string(), Vec::new(), block.clone())
                .expect_err("refused");
            assert!(
                matches!(error, SshFileError::InvalidContent { .. }),
                "{block:?}"
            );
        }
        assert_eq!(read(&dir).text, b"");
        let not_text = b"Host \xff\n".to_vec();
        ssh_config_write(dir.ssh_string(), not_text.clone()).expect("write");
        let error = ssh_config_add_host(dir.ssh_string(), not_text, block("b")).expect_err("bytes");
        assert!(
            matches!(error, SshFileError::InvalidContent { .. }),
            "{error:?}"
        );
    }

    #[test]
    fn set_user_needs_one_exact_block() {
        let dir = TempDir::new("set-user");
        let text = b"Host a b\nHost c\n  User x\n".to_vec();
        ssh_config_write(dir.ssh_string(), text.clone()).expect("write");
        for alias in ["a", "d"] {
            let error =
                ssh_config_set_user(dir.ssh_string(), text.clone(), alias.into(), "me".into())
                    .expect_err("no block");
            assert!(matches!(error, SshFileError::NotEditable { .. }), "{alias}");
        }
        let other = ssh_config_set_user(dir.ssh_string(), text.clone(), "c".into(), "me".into());
        assert!(
            matches!(other, Err(SshFileError::NotEditable { .. })),
            "{other:?}"
        );
        let same = ssh_config_set_user(dir.ssh_string(), text.clone(), "c".into(), "x".into())
            .expect("same");
        assert_eq!(same.change, FileChange::Unchanged);
        let bad = ssh_config_set_user(dir.ssh_string(), text.clone(), "c".into(), "a b\"".into());
        assert!(
            matches!(bad, Err(SshFileError::InvalidContent { .. })),
            "{bad:?}"
        );
        assert_eq!(read(&dir).text, text);
    }

    #[test]
    fn a_config_publish_whose_sync_fails_is_reported_and_counted() {
        let dir = TempDir::new("config-sync");
        ssh_folder_prepare(dir.ssh_string()).expect("prepare");
        let before = read(&dir);
        let written = {
            let _fail = secret_file::fault::fail_sync();
            ssh_config_replace(dir.ssh_string(), Vec::new(), b"Host a\n".to_vec()).expect("replace")
        };
        assert!(
            matches!(written.change, FileChange::PublishedUnsynced { .. }),
            "{written:?}"
        );
        assert_eq!(written.generation, before.generation + 1);
        assert_eq!(read(&dir).text, b"Host a\n");
        let error = {
            let _fail = secret_file::fault::fail_sync();
            ssh_config_write(dir.ssh_string(), b"Host b\n".to_vec()).expect_err("unsynced")
        };
        assert!(matches!(error, SshFileError::Io { .. }), "{error:?}");
        assert_eq!(read(&dir).generation, written.generation + 1);
    }

    #[test]
    fn host_blocks_tell_the_count_and_the_problem() {
        let text = b"Host a\nHost #x\nHost -b\nHost a\nHost c\xff\n".to_vec();
        let block = |alias: &str, count, problem| SshConfigHostBlock {
            alias: alias.to_owned(),
            count,
            problem,
        };
        assert_eq!(
            ssh_config_host_blocks(text),
            [
                block("a", 2, None),
                block("-b", 1, Some(SshAliasProblem::NotDestination)),
                block("c\u{fffd}", 1, None),
            ]
        );
    }

    #[test]
    fn an_alias_the_add_refuses_has_a_problem() {
        let dir = TempDir::new("alias-problem");
        ssh_folder_prepare(dir.ssh_string()).expect("prepare");
        for alias in ["=office", "a b", "-o", "a'b", ""] {
            assert!(ssh_alias_problem(alias.to_owned()).is_some(), "{alias:?}");
            let block = SshHostBlock {
                alias: alias.to_owned(),
                host_name: None,
                user: None,
                port: None,
            };
            let error = ssh_config_add_host(dir.ssh_string(), Vec::new(), block).expect_err(alias);
            assert!(
                matches!(error, SshFileError::InvalidContent { .. }),
                "{error:?}"
            );
        }
        assert_eq!(ssh_alias_problem("build-box".to_owned()), None);
    }

    #[test]
    fn hosts_are_the_plain_aliases() {
        let text = b"Host *\nHost a\nHost b c\nHost d\n".to_vec();
        assert_eq!(ssh_config_hosts(text), ["a", "d"]);
    }

    #[test]
    fn a_public_key_is_removed_once() {
        let dir = TempDir::new("pub-remove");
        ssh_folder_prepare(dir.ssh_string()).expect("prepare");
        ssh_public_key_write(dir.ssh_string(), "k".into(), "ssh-ed25519 A".into()).expect("write");
        assert_eq!(
            ssh_public_key_remove(dir.ssh_string(), "k".into()),
            Ok(FileChange::Published)
        );
        assert_eq!(ssh_public_key_read(dir.ssh_string(), "k".into()), Ok(None));
        assert_eq!(
            ssh_public_key_remove(dir.ssh_string(), "k".into()),
            Ok(FileChange::Unchanged)
        );
        let bad = ssh_public_key_remove(dir.ssh_string(), "../k".into());
        assert!(
            matches!(bad, Err(SshFileError::InvalidName { .. })),
            "{bad:?}"
        );
    }

    #[test]
    fn the_home_is_made_private_and_kept() {
        let dir = TempDir::new("home");
        let home = dir.0.join("deeper").join("ssh-home");
        let home_string = home.to_string_lossy().into_owned();
        ssh_home_prepare(home_string.clone()).expect("prepare");
        assert_eq!(mode(&home), 0o700);
        assert_eq!(mode(&dir.0.join("deeper")), 0o700);
        ssh_home_prepare(home_string).expect("prepare again");
        assert_eq!(std::fs::read_dir(&home).expect("list").count(), 0);
    }

    #[test]
    fn a_home_that_is_a_link_a_file_or_not_private_is_refused_and_kept() {
        let dir = TempDir::new("home-unsafe");
        let target = dir.0.join("target");
        std::fs::create_dir(&target).expect("create");
        std::fs::set_permissions(&target, std::fs::Permissions::from_mode(0o700)).expect("mode");
        let link = dir.0.join("link");
        std::os::unix::fs::symlink(&target, &link).expect("link");
        let file = dir.0.join("file");
        std::fs::write(&file, b"").expect("write");
        let open = dir.0.join("open");
        std::fs::create_dir(&open).expect("create");
        std::fs::set_permissions(&open, std::fs::Permissions::from_mode(0o755)).expect("mode");
        for path in [&link, &file, &open] {
            let text = path.to_string_lossy().into_owned();
            let error = ssh_home_prepare(text.clone()).expect_err("refused");
            assert!(
                matches!(error, SshFileError::Unsafe { .. }),
                "{text}: {error:?}"
            );
            let with_slash = format!("{text}/");
            let error = ssh_home_prepare(with_slash).expect_err("refused with a slash");
            assert!(
                matches!(error, SshFileError::Unsafe { .. }),
                "{text}/: {error:?}"
            );
        }
        assert_eq!(mode(&open), 0o755, "left as it is");
        assert!(
            std::fs::symlink_metadata(&link)
                .expect("link")
                .file_type()
                .is_symlink()
        );
    }

    #[test]
    fn a_public_key_line_round_trips_and_is_replaced() {
        let dir = TempDir::new("public");
        assert_eq!(
            ssh_public_key_read(dir.ssh_string(), "k".into()).expect("read"),
            None
        );
        let line = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIA phone key".to_owned();
        ssh_public_key_write(dir.ssh_string(), "k".into(), line.clone()).expect("write");
        let path = dir.ssh().join("k.pub");
        assert_eq!(
            std::fs::read_to_string(&path).expect("read"),
            format!("{line}\n")
        );
        assert_eq!(mode(&path), 0o600);
        assert_eq!(
            ssh_public_key_read(dir.ssh_string(), "k".into()).expect("read"),
            Some(line)
        );
        ssh_public_key_write(dir.ssh_string(), "k".into(), "ssh-ed25519 B".into())
            .expect("replace");
        assert_eq!(
            ssh_public_key_read(dir.ssh_string(), "k".into()).expect("read"),
            Some("ssh-ed25519 B".into())
        );
        // Anything else than one line and one LF is refused, so the caller writes it again.
        for text in [
            "ssh-ed25519 C",
            "ssh-ed25519 C\r\n",
            "ssh-ed25519 C\r",
            "ssh-ed25519 C\n\n",
            "ssh-ed25519 C\nssh-ed25519 D\n",
            "\n",
            "",
        ] {
            std::fs::write(&path, text).expect("write");
            let result = ssh_public_key_read(dir.ssh_string(), "k".into());
            assert!(
                matches!(result, Err(SshFileError::InvalidContent { .. })),
                "{text:?}: {result:?}"
            );
        }
        // The control: the same line with one LF reads.
        std::fs::write(&path, "ssh-ed25519 C\n").expect("write");
        assert_eq!(
            ssh_public_key_read(dir.ssh_string(), "k".into()).expect("read"),
            Some("ssh-ed25519 C".into())
        );
    }

    #[test]
    fn bad_names_lines_and_files_are_refused() {
        let dir = TempDir::new("refuse");
        for name in ["", "a/b", "../x", "a.b", &"n".repeat(65)] {
            let error = ssh_public_key_write(dir.ssh_string(), name.into(), "ssh-ed25519 A".into())
                .expect_err(name);
            assert!(
                matches!(error, SshFileError::InvalidName { .. }),
                "{error:?}"
            );
            let error = ssh_public_key_read(dir.ssh_string(), name.into()).expect_err(name);
            assert!(
                matches!(error, SshFileError::InvalidName { .. }),
                "{error:?}"
            );
        }
        for line in ["", "two\nlines", "tab\tin"] {
            let error =
                ssh_public_key_write(dir.ssh_string(), "k".into(), line.into()).expect_err(line);
            assert!(
                matches!(error, SshFileError::InvalidContent { .. }),
                "{error:?}"
            );
        }
        assert!(!dir.ssh().join("k.pub").exists());

        ssh_folder_prepare(dir.ssh_string()).expect("prepare");
        std::fs::write(dir.ssh().join("bin.pub"), b"\xff\xfe").expect("write");
        let error = ssh_public_key_read(dir.ssh_string(), "bin".into()).expect_err("binary");
        assert!(
            matches!(error, SshFileError::InvalidContent { .. }),
            "{error:?}"
        );
        std::os::unix::fs::symlink(dir.ssh().join(CONFIG), dir.ssh().join("link.pub"))
            .expect("link");
        let error = ssh_public_key_read(dir.ssh_string(), "link".into()).expect_err("link");
        assert!(matches!(error, SshFileError::Io { .. }), "{error:?}");
    }

    #[test]
    fn a_linked_folder_is_refused_also_with_a_trailing_slash_or_dot() {
        let dir = TempDir::new("trailing");
        let elsewhere = dir.0.join("elsewhere");
        std::fs::create_dir(&elsewhere).expect("create");
        std::fs::set_permissions(&elsewhere, std::fs::Permissions::from_mode(0o700))
            .expect("chmod");
        std::os::unix::fs::symlink(&elsewhere, dir.ssh()).expect("link");
        for suffix in ["", "/", "/.", "//", "/./"] {
            let path = format!("{}{suffix}", dir.ssh_string());
            let results = [
                ssh_folder_prepare(path.clone()),
                ssh_config_write(path.clone(), b"Host a\n".to_vec()),
                ssh_public_key_write(path.clone(), "k".into(), "ssh-ed25519 A".into()),
                ssh_public_key_read(path.clone(), "k".into()).map(|_| ()),
            ];
            for result in results {
                assert!(
                    matches!(result, Err(SshFileError::Unsafe { .. })),
                    "{path}: {result:?}"
                );
            }
        }
        assert_eq!(std::fs::read_dir(&elsewhere).expect("list").count(), 0);

        // A path that does not end with a name is refused by every call, before anything else
        // is checked: also a config over the size limit is refused for the path.
        for path in [
            String::new(),
            "/".to_owned(),
            format!("{}/..", dir.ssh_string()),
        ] {
            let results = [
                ssh_folder_prepare(path.clone()),
                ssh_config_write(path.clone(), b"Host a\n".to_vec()),
                ssh_config_write(path.clone(), vec![b'#'; MAX_FILE_LEN + 1]),
                ssh_public_key_write(path.clone(), "k".into(), "ssh-ed25519 A".into()),
                ssh_public_key_read(path.clone(), "k".into()).map(|_| ()),
            ];
            for result in results {
                assert!(
                    matches!(result, Err(SshFileError::Unsafe { .. })),
                    "{path:?}: {result:?}"
                );
            }
        }

        // The control: a real folder with a trailing slash or dot is used.
        std::fs::remove_file(dir.ssh()).expect("remove the link");
        ssh_folder_prepare(format!("{}/", dir.ssh_string())).expect("prepare");
        ssh_public_key_write(
            format!("{}/.", dir.ssh_string()),
            "k".into(),
            "ssh-ed25519 A".into(),
        )
        .expect("write");
        assert_eq!(
            ssh_public_key_read(dir.ssh_string(), "k".into()).expect("read"),
            Some("ssh-ed25519 A".into())
        );
        assert_eq!(mode(&dir.ssh()), 0o700);
    }

    #[test]
    fn prepare_refuses_entries_that_are_links_other_kinds_or_not_private() {
        use std::os::unix::fs::{DirBuilderExt, symlink};

        let set_mode = |p: &Path, mode: u32| {
            std::fs::set_permissions(p, std::fs::Permissions::from_mode(mode)).expect("chmod")
        };
        // Each case breaks one entry of a prepared folder; prepare must refuse and change nothing.
        type Break = fn(&Path);
        let cases: [(&str, Break); 7] = [
            ("folder mode", |ssh| {
                std::fs::set_permissions(ssh, std::fs::Permissions::from_mode(0o755))
                    .expect("chmod")
            }),
            ("folder is a file", |ssh| {
                std::fs::remove_dir_all(ssh).expect("remove");
                std::fs::write(ssh, b"").expect("write");
            }),
            ("folder is a link", |ssh| {
                let elsewhere = ssh.with_file_name("elsewhere");
                std::fs::DirBuilder::new()
                    .mode(0o700)
                    .create(&elsewhere)
                    .expect("create");
                std::fs::remove_dir_all(ssh).expect("remove");
                symlink(&elsewhere, ssh).expect("link");
            }),
            ("config mode", |ssh| {
                std::fs::set_permissions(ssh.join(CONFIG), std::fs::Permissions::from_mode(0o644))
                    .expect("chmod")
            }),
            ("config is a link", |ssh| {
                std::fs::remove_file(ssh.join(CONFIG)).expect("remove");
                symlink(ssh.join(KNOWN_HOSTS), ssh.join(CONFIG)).expect("link");
            }),
            ("config is a folder", |ssh| {
                std::fs::remove_file(ssh.join(CONFIG)).expect("remove");
                std::fs::create_dir(ssh.join(CONFIG)).expect("create");
            }),
            ("known_hosts is a dangling link", |ssh| {
                std::fs::remove_file(ssh.join(KNOWN_HOSTS)).expect("remove");
                symlink(ssh.join("missing"), ssh.join(KNOWN_HOSTS)).expect("link");
            }),
        ];
        for (case, break_it) in cases {
            let dir = TempDir::new("unsafe");
            ssh_folder_prepare(dir.ssh_string()).expect("prepare");
            break_it(&dir.ssh());
            let error = ssh_folder_prepare(dir.ssh_string()).expect_err(case);
            assert!(
                matches!(error, SshFileError::Unsafe { .. }),
                "{case}: {error:?}"
            );
            // The writes and reads check the folder too.
            if case.starts_with("folder") {
                let write = ssh_config_write(dir.ssh_string(), b"Host a\n".to_vec());
                assert!(
                    matches!(write, Err(SshFileError::Unsafe { .. })),
                    "{case}: {write:?}"
                );
                let read = ssh_public_key_read(dir.ssh_string(), "k".into());
                assert!(
                    matches!(read, Err(SshFileError::Unsafe { .. })),
                    "{case}: {read:?}"
                );
            }
            // The link target was not written to.
            let elsewhere = dir.ssh().with_file_name("elsewhere");
            if elsewhere.exists() {
                assert_eq!(
                    std::fs::read_dir(&elsewhere).expect("list").count(),
                    0,
                    "{case}"
                );
            }
            // Nothing was repaired: the entry is still as the case left it.
            let error = ssh_folder_prepare(dir.ssh_string()).expect_err(case);
            assert!(
                matches!(error, SshFileError::Unsafe { .. }),
                "{case}: {error:?}"
            );
        }
        // The control: a folder that only had its mode put back is accepted again.
        let dir = TempDir::new("unsafe-control");
        ssh_folder_prepare(dir.ssh_string()).expect("prepare");
        set_mode(&dir.ssh(), 0o755);
        assert!(ssh_folder_prepare(dir.ssh_string()).is_err());
        set_mode(&dir.ssh(), 0o700);
        ssh_folder_prepare(dir.ssh_string()).expect("prepare again");
    }
}
