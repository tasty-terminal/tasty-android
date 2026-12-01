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
//! The app does not read `config`: pasted text is stored as it is, and the SSH library checks
//! and refuses it. No private key is ever written here; private keys are wrapped in the key
//! vault.
//!
//! Every call takes the folder path as text and first rebuilds it from its components, so a
//! trailing `/` or `.` is dropped: with those, Linux follows a link at the last part of the
//! path, and the check that the folder is not a link would look at the link's target. A path
//! whose last part is not a name (`..`, `/` alone, an empty path) is refused with
//! [`SshFileError::Unsafe`].
//!
//! Linux and Android only, like `secret_file`.

use std::error::Error;
use std::fmt;
use std::io::{self, Read};
use std::path::{Component, Path, PathBuf};

use crate::secret_file::{self, SecretFileError};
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
    /// A public key line is empty or has a line break or another control character, or a read
    /// public key file is not UTF-8 text.
    InvalidContent { reason: String },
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

/// Replaces `config` in the SSH folder `dir` with `text`, byte for byte. The text is not read:
/// the SSH library checks it. The folder is created when missing.
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn ssh_config_write(dir: String, text: Vec<u8>) -> Result<(), SshFileError> {
    let dir = &folder_path(&dir)?;
    if text.len() > MAX_FILE_LEN {
        return Err(SshFileError::TooLarge {
            reason: format!(
                "the config of {} bytes is larger than {MAX_FILE_LEN} bytes",
                text.len()
            ),
        });
    }
    check_dir(dir)?;
    Ok(secret_file::replace(dir, CONFIG, &dir.join(CONFIG), &text)?)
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
