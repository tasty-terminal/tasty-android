//! The app's own values of the SSH profiles, in `profiles.toml`.
//!
//! A profile is one Host of the app's `ssh/config`. The config is OpenSSH's and holds the
//! connection; this file holds what OpenSSH has no place for:
//!
//! - `id`: an ID the app gives the profile once, kept when the Host alias is renamed, so records
//!   keyed by the profile (the trusted device ID of a remote Tasty, for one) stay with it;
//! - `alias`: the Host alias of the profile in `ssh/config`;
//! - `keys`: the names of the wrapped keys to hand the SSH library as the keys of this target;
//! - `shell`: the shell the remote host runs commands in (`posix`, `powershell` or `cmd`), or
//!   `auto` to find it out. `auto` is the default and is not written, so a file whose profiles
//!   all leave the shell to the app reads in an app from before this value. An app from before
//!   it reports a file with a chosen shell as unreadable (unknown key) and leaves it as it is;
//!   the format version stays 1, since no released app reads this file;
//! - `discovery`: how to find the port of the remote Tasty, in the shape of the SSH library's
//!   port discovery settings (`PortDiscoveryConfig` of tasty-network v0.1.0). Each value is
//!   optional; a missing one means the Tasty default. `port_file` (the file name inside
//!   `data_dir`) and `explicit_port_file` (a remote path read instead) are separate values.
//!   The defaults read the connection record of the remote Tasty (`tasty port --record`, the
//!   file `tasty.port.record-v2`), and a given file is read as a record too.
//!
//! The file is not secret. It is published whole (`secret_file`), private to the app like the
//! other files. A file that does not read, has an unknown key, another version or a value that
//! breaks a rule below is reported and left as it is; it is never overwritten from a partial
//! read. The app may then move it aside whole and start an empty file
//! ([`ssh_profiles_set_aside`]); its bytes stay in the moved file.
//!
//! Linux and Android only, like `secret_file`.

use std::error::Error;
use std::fmt;
use std::io::{self, Read};
use std::path::Path;

use serde::{Deserialize, Serialize};

use crate::file_change::FileChange;
use crate::secret_file::{self, SecretFileError};
use crate::wrapped_keys::{is_valid_name, open_regular};

/// The file name of the profile file.
pub(crate) const FILE_NAME: &str = "profiles.toml";
/// The format version this app writes and reads.
const VERSION: u32 = 1;
/// The largest profile file, in bytes.
const MAX_FILE_LEN: usize = 1024 * 1024;
/// The longest Host alias, in bytes.
pub(crate) const MAX_ALIAS_LEN: usize = 255;
/// The first lines of the file.
const HEADER: &str = "# The Tasty values of the app's SSH profiles. Written by the app.\n\n";
/// The most names [`ssh_profiles_set_aside`] tries, the stamped name and its numbered ones.
const SET_ASIDE_NAMES: u32 = 1000;

/// How to find the port of the remote Tasty for a profile. A missing value means the Tasty
/// default. Strings are not empty and have no control character.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
#[serde(deny_unknown_fields)]
pub struct TastyDiscovery {
    /// The program the subcommand mode runs on the remote host (a name on the remote `PATH`
    /// or a full path).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub remote_program: Option<String>,
    /// The arguments after `remote_program`. An argument may be empty.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub remote_args: Option<Vec<String>>,
    /// The folder under the remote home folder that holds the port file.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub data_dir: Option<String>,
    /// The file name of the port file inside `data_dir`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub port_file: Option<String>,
    /// A remote path to read instead of `data_dir` and `port_file`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub explicit_port_file: Option<String>,
}

impl TastyDiscovery {
    fn is_empty(&self) -> bool {
        *self == Self::default()
    }

    /// The values to hand the SSH library's port discovery: each value the profile leaves out
    /// becomes the Tasty default ([`DEFAULT_REMOTE_PROGRAM`], [`DEFAULT_REMOTE_ARGS`],
    /// [`DEFAULT_DATA_DIR`], [`DEFAULT_PORT_FILE`], no explicit file); each value it gives is
    /// kept as it is, an empty argument list and empty arguments included.
    pub fn resolved(&self) -> ResolvedDiscovery {
        ResolvedDiscovery {
            remote_program: self
                .remote_program
                .clone()
                .unwrap_or_else(|| DEFAULT_REMOTE_PROGRAM.to_owned()),
            remote_args: self.remote_args.clone().unwrap_or_else(|| {
                DEFAULT_REMOTE_ARGS
                    .iter()
                    .map(|arg| (*arg).to_owned())
                    .collect()
            }),
            data_dir: self
                .data_dir
                .clone()
                .unwrap_or_else(|| DEFAULT_DATA_DIR.to_owned()),
            port_file: self
                .port_file
                .clone()
                .unwrap_or_else(|| DEFAULT_PORT_FILE.to_owned()),
            explicit_port_file: self.explicit_port_file.clone(),
        }
    }

    /// The second discovery that tells a remote Tasty from before the connection record apart,
    /// or `None` when the profile names its own remote file (`explicit_port_file`): that file is
    /// read as a record and nothing else is looked at, as the desktop Tasty does.
    ///
    /// The app runs it only when the record discovery ran on the remote host and found no
    /// record it could read; it asks for the bare port ([`PORT_ONLY_REMOTE_ARGS`],
    /// [`PORT_ONLY_FILE`]) with the profile's program and data folder. A port found that way is
    /// a Tasty that publishes no token, which the SSH library reports as too old.
    pub fn port_only_fallback(&self) -> Option<ResolvedDiscovery> {
        if self.explicit_port_file.is_some() {
            return None;
        }
        let record = self.resolved();
        Some(ResolvedDiscovery {
            remote_program: record.remote_program,
            remote_args: PORT_ONLY_REMOTE_ARGS
                .iter()
                .map(|arg| (*arg).to_owned())
                .collect(),
            data_dir: record.data_dir,
            port_file: PORT_ONLY_FILE.to_owned(),
            explicit_port_file: None,
        })
    }
}

/// The program the remote Tasty answers its connection record with (`<tasty> port --record`).
pub const DEFAULT_REMOTE_PROGRAM: &str = "tasty";
/// The arguments after [`DEFAULT_REMOTE_PROGRAM`]: the connection record, not the bare port.
pub const DEFAULT_REMOTE_ARGS: &[&str] = &["port", "--record"];
/// The folder under the remote home that holds the port file of a release build of Tasty. A
/// debug build uses another folder, which a profile gives in `data_dir`.
pub const DEFAULT_DATA_DIR: &str = ".tasty";
/// The connection record's file name in the data folder (the desktop Tasty's
/// `RECORD_FILE_NAME`).
pub const DEFAULT_PORT_FILE: &str = "tasty.port.record-v2";
/// The arguments of the bare port, which a Tasty from before the record answers too.
pub const PORT_ONLY_REMOTE_ARGS: &[&str] = &["port"];
/// The bare port's file name in the data folder.
pub const PORT_ONLY_FILE: &str = "tasty.port";

/// The port discovery of a profile with every value filled in, in the fields of the SSH
/// library's `PortDiscoveryInput` (the mode is not part of a profile: the app uses `Auto`).
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ResolvedDiscovery {
    /// The program the subcommand mode runs.
    pub remote_program: String,
    /// The arguments after `remote_program`.
    pub remote_args: Vec<String>,
    /// The folder under the remote home that holds the port file.
    pub data_dir: String,
    /// The port file's name in `data_dir`.
    pub port_file: String,
    /// A remote path to read instead, when the profile gives one.
    pub explicit_port_file: Option<String>,
}

/// [`TastyDiscovery::resolved`] for Kotlin.
#[uniffi::export]
pub fn tasty_discovery_resolved(discovery: TastyDiscovery) -> ResolvedDiscovery {
    discovery.resolved()
}

/// [`TastyDiscovery::port_only_fallback`] for Kotlin.
#[uniffi::export]
pub fn tasty_discovery_port_only_fallback(discovery: TastyDiscovery) -> Option<ResolvedDiscovery> {
    discovery.port_only_fallback()
}

/// The shell the remote host of a profile runs commands in, as the user gave it.
#[derive(
    Debug, Clone, Copy, Default, PartialEq, Eq, Hash, Serialize, Deserialize, uniffi::Enum,
)]
#[serde(rename_all = "lowercase")]
pub enum ProfileShell {
    /// Not given: the app finds the shell out each time it needs it and keeps no result here.
    #[default]
    Auto,
    /// A POSIX shell (`sh`, `bash`, `zsh` and the like).
    Posix,
    /// Windows PowerShell or PowerShell 7.
    PowerShell,
    /// The Windows command prompt.
    Cmd,
}

impl ProfileShell {
    fn is_auto(&self) -> bool {
        *self == Self::Auto
    }
}

/// The app's values of one SSH profile.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
#[serde(deny_unknown_fields)]
pub struct SshProfile {
    /// The lasting ID: 32 lowercase hex digits, from [`ssh_profile_new_id`].
    pub id: String,
    /// The Host alias in `ssh/config`: 1 to 255 bytes without white space, control characters
    /// or the pattern characters `*`, `?`, `!`, `,` and `"`.
    pub alias: String,
    /// The names of the wrapped keys for this target, in order, without repeats.
    #[serde(rename = "keys", default, skip_serializing_if = "Vec::is_empty")]
    pub key_names: Vec<String>,
    /// The shell of the remote host; [`ProfileShell::Auto`], the default, is not written.
    #[serde(default, skip_serializing_if = "ProfileShell::is_auto")]
    pub shell: ProfileShell,
    /// How to find the port of the remote Tasty.
    #[serde(default, skip_serializing_if = "TastyDiscovery::is_empty")]
    pub discovery: TastyDiscovery,
}

/// The whole file.
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct ProfileFile {
    version: u32,
    #[serde(rename = "profile", default)]
    profiles: Vec<SshProfile>,
}

/// Why the profiles could not be loaded, saved or given an ID. Branch on the variant; `reason`
/// is a message for logs.
#[derive(Debug, PartialEq, Eq, uniffi::Error)]
pub enum SshProfileError {
    /// The file does not read as this app's profile file: TOML errors, unknown keys, another
    /// version, or a value that breaks a rule. It was left as it is.
    BadFile { reason: String },
    /// A profile to save breaks a rule (see the fields of [`SshProfile`]), or two profiles
    /// share an ID or an alias. Nothing was written.
    Invalid { reason: String },
    /// The file is larger than 1 MiB.
    TooLarge { reason: String },
    /// The OS random source failed, so no ID was made.
    Random { reason: String },
    /// A file system call failed.
    Io { reason: String },
    /// Files cannot be published safely here.
    Unsupported { reason: String },
}

impl fmt::Display for SshProfileError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::BadFile { reason }
            | Self::Invalid { reason }
            | Self::TooLarge { reason }
            | Self::Random { reason }
            | Self::Io { reason }
            | Self::Unsupported { reason } => f.write_str(reason),
        }
    }
}

impl Error for SshProfileError {}

impl From<SecretFileError> for SshProfileError {
    fn from(error: SecretFileError) -> Self {
        let reason = error.to_string();
        match error {
            SecretFileError::Io { .. } => Self::Io { reason },
            SecretFileError::Unsupported { .. } => Self::Unsupported { reason },
        }
    }
}

/// Whether `id` is 32 lowercase hex digits.
fn is_valid_id(id: &str) -> bool {
    id.len() == 32 && id.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

/// Whether `alias` can name one Host in `ssh/config`.
pub(crate) fn is_valid_alias(alias: &str) -> bool {
    (1..=MAX_ALIAS_LEN).contains(&alias.len())
        && !alias
            .chars()
            .any(|c| c.is_whitespace() || c.is_control() || "*?!,\"".contains(c))
}

/// Checks one discovery string: not empty, no control character.
fn check_value(field: &str, value: &str, allow_empty: bool) -> Result<(), String> {
    if !allow_empty && value.is_empty() {
        return Err(format!(
            "{field} is empty; leave it out for the Tasty default"
        ));
    }
    if value.chars().any(char::is_control) {
        return Err(format!("{field} has a control character"));
    }
    Ok(())
}

/// Checks every rule of a profile list.
fn check_profiles(profiles: &[SshProfile]) -> Result<(), String> {
    let mut ids = std::collections::HashSet::new();
    let mut aliases = std::collections::HashSet::new();
    for profile in profiles {
        let id = &profile.id;
        if !is_valid_id(id) {
            return Err(format!("profile ID {id:?} is not 32 lowercase hex digits"));
        }
        if !ids.insert(id.as_str()) {
            return Err(format!("two profiles have the ID {id}"));
        }
        let alias = &profile.alias;
        if !is_valid_alias(alias) {
            return Err(format!(
                "the alias {alias:?} of profile {id} is not 1 to {MAX_ALIAS_LEN} bytes without \
                 white space, control characters, *, ?, !, , and \""
            ));
        }
        if !aliases.insert(alias.as_str()) {
            return Err(format!("two profiles have the alias {alias:?}"));
        }
        let mut names = std::collections::HashSet::new();
        for name in &profile.key_names {
            if !is_valid_name(name) {
                return Err(format!(
                    "the key name {name:?} of profile {id} is not 1 to 64 of A-Z, a-z, 0-9, _ and -"
                ));
            }
            if !names.insert(name.as_str()) {
                return Err(format!("profile {id} names the key {name} twice"));
            }
        }
        let d = &profile.discovery;
        let in_profile = |e: String| format!("profile {id}: {e}");
        for (field, value) in [
            ("remote_program", &d.remote_program),
            ("data_dir", &d.data_dir),
            ("port_file", &d.port_file),
            ("explicit_port_file", &d.explicit_port_file),
        ] {
            if let Some(value) = value {
                check_value(field, value, false).map_err(in_profile)?;
            }
        }
        for arg in d.remote_args.iter().flatten() {
            check_value("an argument of remote_args", arg, true).map_err(in_profile)?;
        }
    }
    Ok(())
}

/// The profiles in the folder `dir` (the file `profiles.toml`), in file order; none when the
/// file is missing.
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn ssh_profiles_load(dir: String) -> Result<Vec<SshProfile>, SshProfileError> {
    let path = Path::new(&dir).join(FILE_NAME);
    let file = match open_regular(&path) {
        Ok(file) => file,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(Vec::new()),
        Err(e) => {
            return Err(SshProfileError::Io {
                reason: format!("cannot open {}: {e}", path.display()),
            });
        }
    };
    let mut bytes = Vec::new();
    file.take(MAX_FILE_LEN as u64 + 1)
        .read_to_end(&mut bytes)
        .map_err(|e| SshProfileError::Io {
            reason: format!("cannot read {}: {e}", path.display()),
        })?;
    if bytes.len() > MAX_FILE_LEN {
        return Err(SshProfileError::TooLarge {
            reason: format!("{} is larger than {MAX_FILE_LEN} bytes", path.display()),
        });
    }
    let bad = |reason: String| SshProfileError::BadFile {
        reason: format!("{}: {reason}", path.display()),
    };
    let text = String::from_utf8(bytes).map_err(|_| bad("not UTF-8 text".to_owned()))?;
    let file: ProfileFile = toml::from_str(&text).map_err(|e| bad(e.to_string()))?;
    if file.version != VERSION {
        return Err(bad(format!(
            "version {} is not {VERSION}, the version this app reads",
            file.version
        )));
    }
    check_profiles(&file.profiles).map_err(bad)?;
    Ok(file.profiles)
}

/// Replaces the profiles in the folder `dir` with `profiles`, after checking every rule. The
/// folder is created when missing. [`FileChange::PublishedUnsynced`] when the new file is in
/// place but the folder could not be synced after it; an error means the old file is still
/// there.
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn ssh_profiles_save(
    dir: String,
    profiles: Vec<SshProfile>,
) -> Result<FileChange, SshProfileError> {
    check_profiles(&profiles).map_err(|reason| SshProfileError::Invalid { reason })?;
    let file = ProfileFile {
        version: VERSION,
        profiles,
    };
    let body = toml::to_string(&file).map_err(|e| SshProfileError::Invalid {
        reason: format!("cannot write the profiles as TOML: {e}"),
    })?;
    let text = format!("{HEADER}{body}");
    if text.len() > MAX_FILE_LEN {
        return Err(SshProfileError::TooLarge {
            reason: format!("the profiles take more than {MAX_FILE_LEN} bytes"),
        });
    }
    let dir = Path::new(&dir);
    let path = dir.join(FILE_NAME);
    let change = secret_file::replace_reporting(dir, "profiles", &path, text.as_bytes())?;
    Ok(change.into())
}

/// What [`ssh_profiles_set_aside`] did.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ProfilesSetAside {
    /// The name the file has now, in the same folder.
    pub backup_name: String,
    /// How the empty file in its place was written: published, or published with the folder not
    /// synced after it. `None` when it could not be written; no file is at the name then, which
    /// reads as no profiles too.
    pub empty_file: Option<FileChange>,
}

/// Moves the profile file in the folder `dir` aside and writes an empty one in its place, for a
/// file that read to its end but cannot be used ([`SshProfileError::BadFile`] or
/// [`SshProfileError::TooLarge`] from [`ssh_profiles_load`]); the caller decides that.
///
/// The file is renamed in the same folder to `profiles.toml.broken-<stamp>`, or with `-2`, `-3`
/// and on after it when that name is taken. A name that is taken is never replaced, and the file
/// is neither changed nor removed: its bytes stay under the new name. `stamp` is letters, digits
/// and `-` only, such as a UTC time `20261204-103000`.
///
/// When the rename fails, nothing is written and the file stays as it was (`Io`); `Invalid` when
/// `stamp` is not of that form. Once it is renamed the folder is synced with the empty file
/// ([`ProfilesSetAside::empty_file`]).
///
/// This does file I/O and must not be called on the UI thread.
#[uniffi::export]
pub fn ssh_profiles_set_aside(
    dir: String,
    stamp: String,
) -> Result<ProfilesSetAside, SshProfileError> {
    if stamp.is_empty()
        || !stamp
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-')
    {
        return Err(SshProfileError::Invalid {
            reason: format!("the stamp {stamp:?} is not letters, digits and -"),
        });
    }
    let folder = Path::new(&dir);
    let path = folder.join(FILE_NAME);
    let stamped = format!("{FILE_NAME}.broken-{stamp}");
    let mut backup_name = None;
    for n in 1..=SET_ASIDE_NAMES {
        let name = if n == 1 {
            stamped.clone()
        } else {
            format!("{stamped}-{n}")
        };
        match secret_file::rename_noreplace(&path, &folder.join(&name)) {
            Ok(()) => {
                backup_name = Some(name);
                break;
            }
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {}
            Err(e) => {
                return Err(SshProfileError::Io {
                    reason: format!("cannot set {} aside: {e}", path.display()),
                });
            }
        }
    }
    let Some(backup_name) = backup_name else {
        return Err(SshProfileError::Io {
            reason: format!(
                "cannot set {} aside: {SET_ASIDE_NAMES} names after {stamped} are taken",
                path.display()
            ),
        });
    };
    let empty_file = match ssh_profiles_save(dir.clone(), Vec::new()) {
        Ok(change) => Some(change),
        Err(_) => {
            // The rename still has to survive a power loss; the empty file is not there.
            let _ignored = secret_file::sync_dir(folder);
            None
        }
    };
    Ok(ProfilesSetAside {
        backup_name,
        empty_file,
    })
}

/// Why a profile's Host alias cannot be handed to the SSH library as the destination. The app
/// registers each profile with its alias as the destination, so that `ssh/config` decides the
/// user, host and port through the alias's `Host` block. The library reads the destination before
/// it looks at `Host` blocks, as `ssh` does, and these aliases are read as something else or
/// refused there.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum AliasDestinationProblem {
    /// The alias is empty: no host name.
    Empty,
    /// It starts with `ssh://`: read as an SSH URI with its own user, host and port.
    SshUri,
    /// It has an `@`: the part before the last one is read as the user.
    HasAt,
    /// It starts with `-`: refused as a host name.
    LeadingDash,
    /// It has a character the library refuses in a host name.
    ForbiddenCharacter,
}

/// The characters the SSH library refuses in a host name besides white space and control
/// characters (`valid_hostname` of tasty-net-ssh-config, after OpenSSH `valid_hostname`).
const FORBIDDEN_HOST_CHARACTERS: &[u8] = b"'`\"$\\;&<>|(){},";

/// Whether the Host alias `alias` reads as that same host name when the SSH library takes it as
/// the destination; `None` when it does, else why not. The rules are those of the library's
/// destination reading (`ssh://` URI first, then the last `@`, then the host name check).
#[uniffi::export]
pub fn ssh_alias_destination_problem(alias: String) -> Option<AliasDestinationProblem> {
    if alias.is_empty() {
        return Some(AliasDestinationProblem::Empty);
    }
    if alias.starts_with("ssh://") {
        return Some(AliasDestinationProblem::SshUri);
    }
    if alias.contains('@') {
        return Some(AliasDestinationProblem::HasAt);
    }
    if alias.starts_with('-') {
        return Some(AliasDestinationProblem::LeadingDash);
    }
    let refused = |c: u8| {
        FORBIDDEN_HOST_CHARACTERS.contains(&c)
            || matches!(c, b' ' | b'\t' | b'\n' | 0x0b | 0x0c | b'\r')
            || c.is_ascii_control()
    };
    if alias.bytes().any(refused) {
        return Some(AliasDestinationProblem::ForbiddenCharacter);
    }
    None
}

/// A new profile ID: 16 random bytes as 32 lowercase hex digits.
#[uniffi::export]
pub fn ssh_profile_new_id() -> Result<String, SshProfileError> {
    let mut bytes = [0u8; 16];
    getrandom::fill(&mut bytes).map_err(|e| SshProfileError::Random {
        reason: format!("the OS random source failed: {e}"),
    })?;
    Ok(bytes.iter().map(|b| format!("{b:02x}")).collect())
}

#[cfg(test)]
mod tests {
    use std::os::unix::fs::PermissionsExt;
    use std::path::PathBuf;
    use std::time::{SystemTime, UNIX_EPOCH};

    use super::*;

    #[test]
    fn an_alias_that_reads_as_another_destination_is_found() {
        let cases: &[(&str, Option<AliasDestinationProblem>)] = &[
            ("edge", None),
            ("edge.example.com", None),
            ("edge-1_b", None),
            ("dev:box", None),
            ("[edge]", None),
            ("ed%ge", None),
            ("", Some(AliasDestinationProblem::Empty)),
            ("ssh://edge:2222", Some(AliasDestinationProblem::SshUri)),
            ("me@edge", Some(AliasDestinationProblem::HasAt)),
            ("@edge", Some(AliasDestinationProblem::HasAt)),
            ("-edge", Some(AliasDestinationProblem::LeadingDash)),
            ("edge-", None),
        ];
        for (alias, want) in cases {
            assert_eq!(
                ssh_alias_destination_problem((*alias).to_owned()),
                *want,
                "{alias:?}"
            );
        }
        for c in "'`\"$\\;&<>|(){},".chars() {
            let alias = format!("edge{c}prod");
            assert_eq!(
                ssh_alias_destination_problem(alias.clone()),
                Some(AliasDestinationProblem::ForbiddenCharacter),
                "{alias:?}"
            );
        }
        for c in [' ', '\t', '\n', '\u{b}', '\u{c}', '\r', '\u{1}', '\u{7f}'] {
            let alias = format!("edge{c}prod");
            assert_eq!(
                ssh_alias_destination_problem(alias.clone()),
                Some(AliasDestinationProblem::ForbiddenCharacter),
                "{alias:?}"
            );
        }
        // Aliases the profile file takes and the library refuses: the check is not looser.
        for alias in ["edge$prod", "edge;prod", "edge&prod", "edge(1)"] {
            assert!(is_valid_alias(alias), "{alias}");
            assert!(ssh_alias_destination_problem(alias.to_owned()).is_some());
        }
    }

    #[test]
    fn a_discovery_without_values_gets_the_tasty_defaults() {
        assert_eq!(
            TastyDiscovery::default().resolved(),
            ResolvedDiscovery {
                remote_program: "tasty".to_owned(),
                remote_args: vec!["port".to_owned(), "--record".to_owned()],
                data_dir: ".tasty".to_owned(),
                port_file: "tasty.port.record-v2".to_owned(),
                explicit_port_file: None,
            }
        );
    }

    #[test]
    fn given_values_are_kept_and_only_missing_ones_are_filled() {
        let given = TastyDiscovery {
            remote_program: Some("/opt/tasty/bin/tasty".to_owned()),
            remote_args: Some(vec![String::new(), "port".to_owned()]),
            data_dir: Some(".tasty-debug".to_owned()),
            port_file: None,
            explicit_port_file: Some("/run/tasty.port".to_owned()),
        };
        assert_eq!(
            tasty_discovery_resolved(given),
            ResolvedDiscovery {
                remote_program: "/opt/tasty/bin/tasty".to_owned(),
                remote_args: vec![String::new(), "port".to_owned()],
                data_dir: ".tasty-debug".to_owned(),
                port_file: "tasty.port.record-v2".to_owned(),
                explicit_port_file: Some("/run/tasty.port".to_owned()),
            }
        );
        let no_args = TastyDiscovery {
            remote_args: Some(Vec::new()),
            ..TastyDiscovery::default()
        };
        assert_eq!(no_args.resolved().remote_args, Vec::<String>::new());
    }

    #[test]
    fn the_port_only_fallback_asks_for_the_bare_port_with_the_profiles_program_and_folder() {
        assert_eq!(
            TastyDiscovery::default().port_only_fallback(),
            Some(ResolvedDiscovery {
                remote_program: "tasty".to_owned(),
                remote_args: vec!["port".to_owned()],
                data_dir: ".tasty".to_owned(),
                port_file: "tasty.port".to_owned(),
                explicit_port_file: None,
            })
        );
        let given = TastyDiscovery {
            remote_program: Some("/opt/tasty/bin/tasty".to_owned()),
            remote_args: Some(vec!["--record".to_owned()]),
            data_dir: Some(".tasty-debug".to_owned()),
            port_file: Some("other.record".to_owned()),
            explicit_port_file: None,
        };
        assert_eq!(
            tasty_discovery_port_only_fallback(given),
            Some(ResolvedDiscovery {
                remote_program: "/opt/tasty/bin/tasty".to_owned(),
                remote_args: vec!["port".to_owned()],
                data_dir: ".tasty-debug".to_owned(),
                port_file: "tasty.port".to_owned(),
                explicit_port_file: None,
            })
        );
    }

    #[test]
    fn a_profile_that_names_its_remote_file_has_no_port_only_fallback() {
        let explicit = TastyDiscovery {
            explicit_port_file: Some("/run/tasty.port.record-v2".to_owned()),
            ..TastyDiscovery::default()
        };
        assert_eq!(explicit.port_only_fallback(), None);
        assert_eq!(
            explicit.resolved().explicit_port_file.as_deref(),
            Some("/run/tasty.port.record-v2")
        );
    }

    /// A fresh test folder, removed on drop. Its `tasty` folder does not exist yet.
    struct TempDir(PathBuf);

    impl TempDir {
        fn new(name: &str) -> Self {
            let nanos = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|d| d.as_nanos())
                .unwrap_or_default();
            let parent = std::env::temp_dir().join(format!(
                "tasty-mobile-core-profiles-{name}-{}-{nanos}",
                std::process::id()
            ));
            std::fs::create_dir(&parent).expect("create the test folder");
            Self(parent)
        }

        fn dir(&self) -> PathBuf {
            self.0.join("tasty")
        }

        fn dir_string(&self) -> String {
            self.dir().to_string_lossy().into_owned()
        }

        fn file(&self) -> PathBuf {
            self.dir().join(FILE_NAME)
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ignored = std::fs::remove_dir_all(&self.0);
        }
    }

    fn profile(id: &str, alias: &str) -> SshProfile {
        SshProfile {
            id: id.to_owned(),
            alias: alias.to_owned(),
            key_names: Vec::new(),
            shell: ProfileShell::Auto,
            discovery: TastyDiscovery::default(),
        }
    }

    const ID_A: &str = "0123456789abcdef0123456789abcdef";
    const ID_B: &str = "fedcba9876543210fedcba9876543210";

    fn full() -> Vec<SshProfile> {
        vec![
            SshProfile {
                id: ID_A.into(),
                alias: "work".into(),
                key_names: vec!["phone".into(), "old-key".into()],
                shell: ProfileShell::PowerShell,
                discovery: TastyDiscovery {
                    remote_program: Some("/opt/tasty/bin/tasty".into()),
                    remote_args: Some(vec!["port".into(), String::new()]),
                    data_dir: Some(".tasty-dev".into()),
                    port_file: Some("port".into()),
                    explicit_port_file: Some("/run/tasty/port".into()),
                },
            },
            profile(ID_B, "home.example.org"),
        ]
    }

    #[test]
    fn a_missing_file_has_no_profiles() {
        let dir = TempDir::new("missing");
        assert_eq!(ssh_profiles_load(dir.dir_string()), Ok(Vec::new()));
        assert!(!dir.dir().exists());
    }

    #[test]
    fn profiles_round_trip_in_the_file_format() {
        let dir = TempDir::new("round");
        ssh_profiles_save(dir.dir_string(), full()).expect("save");
        assert_eq!(ssh_profiles_load(dir.dir_string()), Ok(full()));
        let text = std::fs::read_to_string(dir.file()).expect("read");
        let expected = format!(
            "{HEADER}version = 1\n\n\
             [[profile]]\n\
             id = \"{ID_A}\"\n\
             alias = \"work\"\n\
             keys = [\"phone\", \"old-key\"]\n\
             shell = \"powershell\"\n\n\
             [profile.discovery]\n\
             remote_program = \"/opt/tasty/bin/tasty\"\n\
             remote_args = [\"port\", \"\"]\n\
             data_dir = \".tasty-dev\"\n\
             port_file = \"port\"\n\
             explicit_port_file = \"/run/tasty/port\"\n\n\
             [[profile]]\n\
             id = \"{ID_B}\"\n\
             alias = \"home.example.org\"\n"
        );
        assert_eq!(text, expected);
        let mode = |p: &Path| std::fs::metadata(p).expect("stat").permissions().mode() & 0o777;
        assert_eq!(mode(&dir.dir()), 0o700);
        assert_eq!(mode(&dir.file()), 0o600);
        // Saving none leaves a file with the version only.
        ssh_profiles_save(dir.dir_string(), Vec::new()).expect("save none");
        assert_eq!(ssh_profiles_load(dir.dir_string()), Ok(Vec::new()));
    }

    #[test]
    fn an_auto_shell_is_not_written() {
        let dir = TempDir::new("auto-shell");
        ssh_profiles_save(dir.dir_string(), vec![profile(ID_A, "a")]).expect("save");
        let text = std::fs::read_to_string(dir.file()).expect("read");
        assert!(!text.contains("shell"), "{text}");
        // A file from before the value reads with the default.
        let old = format!("{HEADER}version = 1\n\n[[profile]]\nid = \"{ID_A}\"\nalias = \"a\"\n");
        std::fs::write(dir.file(), old).expect("write");
        let loaded = ssh_profiles_load(dir.dir_string()).expect("load");
        assert_eq!(loaded[0].shell, ProfileShell::Auto);
    }

    #[test]
    fn each_chosen_shell_round_trips_and_an_unknown_one_is_a_bad_file() {
        let dir = TempDir::new("shells");
        for (shell, word) in [
            (ProfileShell::Posix, "posix"),
            (ProfileShell::PowerShell, "powershell"),
            (ProfileShell::Cmd, "cmd"),
        ] {
            let mut chosen = profile(ID_A, "a");
            chosen.shell = shell;
            ssh_profiles_save(dir.dir_string(), vec![chosen.clone()]).expect("save");
            let text = std::fs::read_to_string(dir.file()).expect("read");
            assert!(text.contains(&format!("shell = \"{word}\"\n")), "{text}");
            assert_eq!(ssh_profiles_load(dir.dir_string()), Ok(vec![chosen]));
        }
        for word in ["auto", "fish", "PowerShell"] {
            let text = format!(
                "{HEADER}version = 1\n\n[[profile]]\nid = \"{ID_A}\"\nalias = \"a\"\n\
                 shell = \"{word}\"\n"
            );
            std::fs::write(dir.file(), &text).expect("write");
            let loaded = ssh_profiles_load(dir.dir_string());
            if word == "auto" {
                // Written by hand, the default still reads.
                assert_eq!(loaded.expect("load")[0].shell, ProfileShell::Auto);
            } else {
                assert!(
                    matches!(loaded, Err(SshProfileError::BadFile { .. })),
                    "{word}"
                );
            }
        }
    }

    #[test]
    fn a_renamed_alias_keeps_the_id() {
        let dir = TempDir::new("rename");
        let mut profiles = full();
        ssh_profiles_save(dir.dir_string(), profiles.clone()).expect("save");
        profiles[0].alias = "work-renamed".into();
        ssh_profiles_save(dir.dir_string(), profiles).expect("save");
        let loaded = ssh_profiles_load(dir.dir_string()).expect("load");
        assert_eq!(loaded[0].id, ID_A);
        assert_eq!(loaded[0].alias, "work-renamed");
    }

    #[test]
    fn port_file_and_explicit_port_file_are_separate_values() {
        let dir = TempDir::new("port");
        let mut only_name = profile(ID_A, "a");
        only_name.discovery.port_file = Some("port".into());
        let mut only_path = profile(ID_B, "b");
        only_path.discovery.explicit_port_file = Some("/tmp/port".into());
        ssh_profiles_save(dir.dir_string(), vec![only_name.clone(), only_path.clone()])
            .expect("save");
        let loaded = ssh_profiles_load(dir.dir_string()).expect("load");
        assert_eq!(loaded, [only_name, only_path]);
        assert_eq!(loaded[0].discovery.explicit_port_file, None);
        assert_eq!(loaded[1].discovery.port_file, None);
    }

    #[test]
    fn profiles_that_break_a_rule_are_not_saved() {
        let dir = TempDir::new("invalid");
        let with = |change: &dyn Fn(&mut SshProfile)| {
            let mut p = profile(ID_A, "a");
            change(&mut p);
            vec![p]
        };
        let cases: Vec<(&str, Vec<SshProfile>)> = vec![
            ("short id", with(&|p| p.id = "abc".into())),
            ("upper id", with(&|p| p.id = ID_A.to_uppercase())),
            ("empty alias", with(&|p| p.alias = String::new())),
            ("space", with(&|p| p.alias = "a b".into())),
            ("pattern", with(&|p| p.alias = "*.example.org".into())),
            ("negation", with(&|p| p.alias = "!a".into())),
            (
                "long alias",
                with(&|p| p.alias = "a".repeat(MAX_ALIAS_LEN + 1)),
            ),
            ("key name", with(&|p| p.key_names = vec!["a/b".into()])),
            (
                "key twice",
                with(&|p| p.key_names = vec!["k".into(), "k".into()]),
            ),
            (
                "empty program",
                with(&|p| p.discovery.remote_program = Some(String::new())),
            ),
            (
                "newline",
                with(&|p| p.discovery.data_dir = Some("a\nb".into())),
            ),
            (
                "arg newline",
                with(&|p| p.discovery.remote_args = Some(vec!["a\nb".into()])),
            ),
            ("same id", vec![profile(ID_A, "a"), profile(ID_A, "b")]),
            ("same alias", vec![profile(ID_A, "a"), profile(ID_B, "a")]),
        ];
        for (case, profiles) in cases {
            let error = ssh_profiles_save(dir.dir_string(), profiles).expect_err(case);
            assert!(
                matches!(error, SshProfileError::Invalid { .. }),
                "{case}: {error:?}"
            );
        }
        assert!(!dir.file().exists());
        // The control: the longest alias and an alias with dots and a user-like @ are kept.
        let longest = with(&|p| p.alias = "a".repeat(MAX_ALIAS_LEN));
        ssh_profiles_save(dir.dir_string(), longest).expect("save");
        ssh_profiles_save(dir.dir_string(), vec![profile(ID_A, "me@host.example-1")])
            .expect("save");
    }

    #[test]
    fn a_save_whose_sync_fails_reports_the_new_file_published() {
        let dir = TempDir::new("save-sync");
        assert_eq!(
            ssh_profiles_save(dir.dir_string(), vec![profile(ID_A, "a")]).expect("save"),
            FileChange::Published
        );
        let saved = {
            let _failure = crate::secret_file::fault::fail_sync();
            ssh_profiles_save(dir.dir_string(), vec![profile(ID_A, "b")])
                .expect("the file is replaced before the sync")
        };
        assert!(
            matches!(&saved, FileChange::PublishedUnsynced { reason } if reason.contains("sync")),
            "{saved:?}"
        );
        assert_eq!(
            ssh_profiles_load(dir.dir_string()).expect("load"),
            vec![profile(ID_A, "b")]
        );
    }

    #[test]
    fn a_save_that_fails_before_publishing_keeps_the_old_file() {
        let dir = TempDir::new("save-fails");
        // A folder with an entry under the file's name: the rename onto it fails.
        std::fs::create_dir_all(dir.file().join("in-the-way")).expect("make the folder");
        let error = ssh_profiles_save(dir.dir_string(), vec![profile(ID_A, "a")])
            .expect_err("the rename fails");
        assert!(matches!(error, SshProfileError::Io { .. }), "{error:?}");
        assert!(dir.file().join("in-the-way").is_dir());
    }

    #[test]
    fn a_file_this_app_cannot_read_is_reported_and_kept() {
        let dir = TempDir::new("bad");
        std::fs::create_dir(dir.dir()).expect("create");
        let header = format!("version = 1\n[[profile]]\nid = \"{ID_A}\"\nalias = \"a\"\n");
        let cases = [
            "not toml [".to_owned(),
            "version = 2\n".to_owned(),
            "profile = []\n".to_owned(),
            format!("{header}colour = \"red\"\n"),
            format!("{header}[profile.discovery]\nport = 1\n"),
            "version = 1\n[[profile]]\nid = \"abc\"\nalias = \"a\"\n".to_owned(),
            format!("{header}[[profile]]\nid = \"{ID_A}\"\nalias = \"b\"\n"),
        ];
        for case in &cases {
            std::fs::write(dir.file(), case).expect("write");
            let error = ssh_profiles_load(dir.dir_string()).expect_err(case);
            assert!(
                matches!(error, SshProfileError::BadFile { .. }),
                "{case}: {error:?}"
            );
            assert_eq!(&std::fs::read_to_string(dir.file()).expect("read"), case);
        }
        std::fs::write(dir.file(), b"\xff\xfe").expect("write");
        assert!(matches!(
            ssh_profiles_load(dir.dir_string()),
            Err(SshProfileError::BadFile { .. })
        ));
        // The control: the header alone reads.
        std::fs::write(dir.file(), &header).expect("write");
        assert_eq!(
            ssh_profiles_load(dir.dir_string()),
            Ok(vec![profile(ID_A, "a")])
        );
    }

    #[test]
    fn an_unusable_file_is_set_aside_and_an_empty_one_starts() {
        let header = format!("version = 1\n[[profile]]\nid = \"{ID_A}\"\nalias = \"a\"\n");
        let cases: Vec<Vec<u8>> = vec![
            b"\xff\xfe".to_vec(),
            b"not toml [".to_vec(),
            b"version = 2\n".to_vec(),
            format!("{header}[[profile]]\nid = \"{ID_A}\"\nalias = \"b\"\n").into_bytes(),
            vec![b'#'; MAX_FILE_LEN + 1],
        ];
        for (i, case) in cases.iter().enumerate() {
            let dir = TempDir::new(&format!("aside-{i}"));
            std::fs::create_dir(dir.dir()).expect("create");
            std::fs::write(dir.file(), case).expect("write");
            let error = ssh_profiles_load(dir.dir_string()).expect_err("an unusable file");
            let unusable = matches!(error, SshProfileError::BadFile { .. })
                || matches!(error, SshProfileError::TooLarge { .. });
            assert!(unusable, "{i}: {error:?}");
            let aside = ssh_profiles_set_aside(dir.dir_string(), "20261204-103000".into())
                .expect("set aside");
            assert_eq!(aside.backup_name, "profiles.toml.broken-20261204-103000");
            assert_eq!(aside.empty_file, Some(FileChange::Published));
            let kept = std::fs::read(dir.dir().join(&aside.backup_name)).expect("read");
            assert_eq!(&kept, case, "{i}");
            assert!(dir.file().is_file(), "{i}");
            assert_eq!(ssh_profiles_load(dir.dir_string()), Ok(Vec::new()), "{i}");
        }
    }

    #[test]
    fn a_name_already_taken_is_never_replaced() {
        let dir = TempDir::new("aside-taken");
        std::fs::create_dir(dir.dir()).expect("create");
        let first = dir.dir().join("profiles.toml.broken-s");
        let second = dir.dir().join("profiles.toml.broken-s-2");
        std::fs::write(&first, b"first").expect("write");
        std::fs::write(&second, b"second").expect("write");
        std::fs::write(dir.file(), b"not toml [").expect("write");
        let aside = ssh_profiles_set_aside(dir.dir_string(), "s".into()).expect("set aside");
        assert_eq!(aside.backup_name, "profiles.toml.broken-s-3");
        assert_eq!(std::fs::read(&first).expect("read"), b"first");
        assert_eq!(std::fs::read(&second).expect("read"), b"second");
        let third = std::fs::read(dir.dir().join(&aside.backup_name)).expect("read");
        assert_eq!(third, b"not toml [");
    }

    #[test]
    fn a_rename_that_fails_writes_no_empty_file() {
        let dir = TempDir::new("aside-missing");
        std::fs::create_dir(dir.dir()).expect("create");
        let error = ssh_profiles_set_aside(dir.dir_string(), "s".into()).expect_err("no file");
        assert!(matches!(error, SshProfileError::Io { .. }), "{error:?}");
        assert!(!dir.file().exists());
        assert!(!dir.dir().join("profiles.toml.broken-s").exists());

        // A folder that takes no new name: the file stays where it was, as it was. Root renames
        // in it anyway, so there is nothing to see as root.
        // SAFETY: geteuid has no arguments and cannot fail.
        if unsafe { libc::geteuid() } == 0 {
            return;
        }
        let shut = TempDir::new("aside-shut");
        std::fs::create_dir(shut.dir()).expect("create");
        std::fs::write(shut.file(), b"not toml [").expect("write");
        let set_mode = |mode| {
            std::fs::set_permissions(shut.dir(), std::fs::Permissions::from_mode(mode))
                .expect("chmod")
        };
        set_mode(0o500);
        let error = ssh_profiles_set_aside(shut.dir_string(), "s".into());
        set_mode(0o700);
        assert!(
            matches!(error, Err(SshProfileError::Io { .. })),
            "{error:?}"
        );
        assert_eq!(std::fs::read(shut.file()).expect("read"), b"not toml [");
        assert!(!shut.dir().join("profiles.toml.broken-s").exists());
    }

    #[test]
    fn a_stamp_that_is_not_a_plain_name_is_refused() {
        let dir = TempDir::new("aside-stamp");
        std::fs::create_dir(dir.dir()).expect("create");
        std::fs::write(dir.file(), b"not toml [").expect("write");
        for stamp in ["", "../x", "a b", "a/b", "a.b"] {
            let error = ssh_profiles_set_aside(dir.dir_string(), stamp.into()).expect_err(stamp);
            assert!(
                matches!(error, SshProfileError::Invalid { .. }),
                "{stamp}: {error:?}"
            );
        }
        assert_eq!(std::fs::read(dir.file()).expect("read"), b"not toml [");
        // The control: a plain stamp moves it.
        ssh_profiles_set_aside(dir.dir_string(), "test-1".into()).expect("set aside");
        assert!(dir.dir().join("profiles.toml.broken-test-1").is_file());
    }

    #[test]
    fn new_ids_are_valid_and_differ() {
        let a = ssh_profile_new_id().expect("id");
        let b = ssh_profile_new_id().expect("id");
        assert!(is_valid_id(&a), "{a}");
        assert!(is_valid_id(&b), "{b}");
        assert_ne!(a, b);
    }
}
