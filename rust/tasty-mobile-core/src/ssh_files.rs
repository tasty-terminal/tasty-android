//! The app's SSH folder: the files the embedded SSH backend reads as `~/.ssh`.
//!
//! The folder holds `config` and `known_hosts` in the OpenSSH formats and one public key file
//! `<name>.pub` per wrapped key (the name is the wrapped key's name). It is created private to
//! the app (0700) and every file in it private (0600), and every write is published whole
//! (`secret_file`): a reader sees the old or the new content, also after a power loss.
//!
//! The app does not read `config`: pasted text is stored as it is, and the SSH library checks
//! and refuses it. No private key is ever written here; private keys are wrapped in the key
//! vault.
//!
//! Linux and Android only, like `secret_file`.

use std::error::Error;
use std::fmt;
use std::io::{self, Read};
use std::path::{Path, PathBuf};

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
/// `known_hosts` in it where there is none. Existing files are not changed.
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn ssh_folder_prepare(dir: String) -> Result<(), SshFileError> {
    let dir = Path::new(&dir);
    for name in [CONFIG, KNOWN_HOSTS] {
        // Exists is the normal outcome after the first call.
        secret_file::publish_new(dir, name, &dir.join(name), b"")?;
    }
    Ok(())
}

/// Replaces `config` in the SSH folder `dir` with `text`, byte for byte. The text is not read:
/// the SSH library checks it. The folder is created when missing.
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn ssh_config_write(dir: String, text: Vec<u8>) -> Result<(), SshFileError> {
    if text.len() > MAX_FILE_LEN {
        return Err(SshFileError::TooLarge {
            reason: format!(
                "the config of {} bytes is larger than {MAX_FILE_LEN} bytes",
                text.len()
            ),
        });
    }
    let dir = Path::new(&dir);
    Ok(secret_file::replace(dir, CONFIG, &dir.join(CONFIG), &text)?)
}

/// Replaces the public key file of `name` in the SSH folder `dir` with `line` and a line break.
/// The line must be one line: not empty, no control character. Its words are not checked.
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn ssh_public_key_write(dir: String, name: String, line: String) -> Result<(), SshFileError> {
    let dir = Path::new(&dir);
    let path = public_path(dir, &name)?;
    if line.is_empty() || line.chars().any(char::is_control) {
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
/// when the file is missing.
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn ssh_public_key_read(dir: String, name: String) -> Result<Option<String>, SshFileError> {
    let path = public_path(Path::new(&dir), &name)?;
    let Some(bytes) = read_file(&path, MAX_PUBLIC_LEN)? else {
        return Ok(None);
    };
    let text = String::from_utf8(bytes).map_err(|_| SshFileError::InvalidContent {
        reason: format!("{} is not UTF-8 text", path.display()),
    })?;
    let line = text.strip_suffix('\n').unwrap_or(&text);
    Ok(Some(line.strip_suffix('\r').unwrap_or(line).to_owned()))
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
        // A file written elsewhere with CRLF reads as the line.
        std::fs::write(&path, "ssh-ed25519 C\r\n").expect("write CRLF");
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

        std::fs::create_dir_all(dir.ssh()).expect("create");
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
}
