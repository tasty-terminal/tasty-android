//! SSH user keys made by the app, in the OpenSSH formats.
//!
//! [`make_ed25519_key`] makes an Ed25519 key and returns its private key as the text of an
//! OpenSSH private key file (`-----BEGIN OPENSSH PRIVATE KEY-----`, not encrypted) and its
//! public key as one `authorized_keys` line (`ssh-ed25519 <base64> <comment>`). The app wraps
//! the private key text at once; no plaintext private key file is ever written.
//!
//! The private key text is the `openssh-key-v1` format of OpenSSH's `PROTOCOL.key`, as
//! `ssh-keygen` writes it for a key without a passphrase:
//!
//! - the magic `openssh-key-v1` and a NUL byte,
//! - the cipher name `none`, the KDF name `none` and empty KDF options,
//! - the number of keys (1) and the public key blob (`string "ssh-ed25519"`, `string` of the
//!   32-byte public key),
//! - the private section as one `string`: two equal random 32-bit check numbers, the key type,
//!   the 32-byte public key, the 64-byte secret (seed then public key), the comment, and the
//!   padding bytes 1, 2, 3, … up to a multiple of 8 bytes (the block size of `none`).
//!
//! A `string` is a big-endian 32-bit length followed by the bytes. The whole is Base64 with
//! lines of 70 characters between the BEGIN and END lines, each line ending with `\n`.
//!
//! The key is made here, not in Kotlin, because the Android platform offers Ed25519 only from
//! API level 33 and the app supports API level 29. The Ed25519 implementation is the one the
//! device key of the Tasty network already uses.

use std::error::Error;
use std::fmt;

use ed25519_dalek::SigningKey;
use zeroize::{Zeroize, Zeroizing};

/// The key type name of an Ed25519 key.
const ED25519: &str = "ssh-ed25519";
/// The magic at the start of an `openssh-key-v1` key.
const MAGIC: &[u8] = b"openssh-key-v1\0";
/// The first line of an OpenSSH private key file.
pub(crate) const BEGIN: &str = "-----BEGIN OPENSSH PRIVATE KEY-----";
/// The last line of an OpenSSH private key file.
pub(crate) const END: &str = "-----END OPENSSH PRIVATE KEY-----";
/// The Base64 line length `ssh-keygen` writes.
const LINE_LEN: usize = 70;
/// The block size of the cipher `none`, which the private section is padded to.
const BLOCK_LEN: usize = 8;
/// The longest comment, in bytes.
const MAX_COMMENT_LEN: usize = 1024;

/// A key made by [`make_ed25519_key`].
#[derive(uniffi::Record)]
pub struct MadeSshKey {
    /// The private key as the UTF-8 text of an OpenSSH private key file, not encrypted. It is
    /// secret: wrap it and clear it.
    pub private_openssh: Vec<u8>,
    /// The public key as one line without a line break: `ssh-ed25519 <base64>`, then a space
    /// and the comment when the comment is not empty.
    pub public_line: String,
}

impl fmt::Debug for MadeSshKey {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("MadeSshKey")
            .field("private_openssh", &"<secret>")
            .field("public_line", &self.public_line)
            .finish()
    }
}

/// Why a key could not be made. Branch on the variant; `reason` is a message for logs.
#[derive(Debug, PartialEq, Eq, uniffi::Error)]
pub enum SshKeyError {
    /// The comment has a control character (a line break, for one) or is longer than 1024
    /// bytes, so it cannot end a public key line.
    InvalidComment { reason: String },
    /// The OS random source failed, so no key was made.
    Random { reason: String },
}

impl fmt::Display for SshKeyError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidComment { reason } | Self::Random { reason } => f.write_str(reason),
        }
    }
}

impl Error for SshKeyError {}

/// Makes an Ed25519 key with `comment` and returns its OpenSSH private key text and public key
/// line. The comment goes into both; it may be empty.
///
/// The returned private key is secret. The caller wraps it and clears it; this side clears its
/// own buffers, but the copy handed across the language boundary is the caller's to clear.
#[uniffi::export]
pub fn make_ed25519_key(comment: String) -> Result<MadeSshKey, SshKeyError> {
    check_comment(&comment)?;
    let mut seed = Zeroizing::new([0u8; 32]);
    getrandom::fill(seed.as_mut()).map_err(|e| SshKeyError::Random {
        reason: format!("the OS random source failed: {e}"),
    })?;
    let mut check = [0u8; 4];
    getrandom::fill(&mut check).map_err(|e| SshKeyError::Random {
        reason: format!("the OS random source failed: {e}"),
    })?;
    let key = SigningKey::from_bytes(&seed);
    let mut private = encode_private(&key, u32::from_be_bytes(check), &comment);
    Ok(MadeSshKey {
        // Moved out, not copied: the emptied buffer is all that is left to clear.
        private_openssh: std::mem::take(&mut *private),
        public_line: public_line(&key.verifying_key().to_bytes(), &comment),
    })
}

/// Refuses a comment that cannot end one public key line.
fn check_comment(comment: &str) -> Result<(), SshKeyError> {
    if comment.len() > MAX_COMMENT_LEN {
        return Err(SshKeyError::InvalidComment {
            reason: format!(
                "the comment of {} bytes is longer than {MAX_COMMENT_LEN} bytes",
                comment.len()
            ),
        });
    }
    if comment.chars().any(char::is_control) {
        return Err(SshKeyError::InvalidComment {
            reason: "the comment has a control character".to_owned(),
        });
    }
    Ok(())
}

/// The public key blob of an Ed25519 public key: the key type and the 32 bytes.
fn public_blob(public: &[u8; 32]) -> Vec<u8> {
    let mut blob = Vec::with_capacity(4 + ED25519.len() + 4 + public.len());
    put_string(&mut blob, ED25519.as_bytes());
    put_string(&mut blob, public);
    blob
}

/// The `authorized_keys` line of an Ed25519 public key.
fn public_line(public: &[u8; 32], comment: &str) -> String {
    let mut line = format!("{ED25519} {}", base64_encode(&public_blob(public)));
    if !comment.is_empty() {
        line.push(' ');
        line.push_str(comment);
    }
    line
}

/// The OpenSSH private key text of `key` (see the module documentation).
fn encode_private(key: &SigningKey, check: u32, comment: &str) -> Zeroizing<Vec<u8>> {
    let public = key.verifying_key().to_bytes();
    let keypair = Zeroizing::new(key.to_keypair_bytes());

    // Every buffer gets its full size up front: a buffer that grows leaves the old copy behind.
    let private_len = 8 + (4 + ED25519.len()) + (4 + 32) + (4 + 64) + (4 + comment.len());
    let mut private = Zeroizing::new(Vec::with_capacity(private_len + BLOCK_LEN));
    private.extend_from_slice(&check.to_be_bytes());
    private.extend_from_slice(&check.to_be_bytes());
    put_string(&mut private, ED25519.as_bytes());
    put_string(&mut private, &public);
    put_string(&mut private, keypair.as_ref());
    put_string(&mut private, comment.as_bytes());
    let mut pad = 1u8;
    while !private.len().is_multiple_of(BLOCK_LEN) {
        private.push(pad);
        pad += 1;
    }

    let blob = public_blob(&public);
    let mut body = Zeroizing::new(Vec::with_capacity(
        MAGIC.len() + (4 + 4) * 2 + 4 + 4 + (4 + blob.len()) + (4 + private.len()),
    ));
    body.extend_from_slice(MAGIC);
    put_string(&mut body, b"none");
    put_string(&mut body, b"none");
    put_string(&mut body, b"");
    body.extend_from_slice(&1u32.to_be_bytes());
    put_string(&mut body, &blob);
    put_string(&mut body, &private);

    let encoded = Zeroizing::new(base64_encode(&body));
    let mut text = Zeroizing::new(Vec::with_capacity(
        BEGIN.len() + 1 + encoded.len() + encoded.len().div_ceil(LINE_LEN) + END.len() + 1,
    ));
    text.extend_from_slice(BEGIN.as_bytes());
    text.push(b'\n');
    for line in encoded.as_bytes().chunks(LINE_LEN) {
        text.extend_from_slice(line);
        text.push(b'\n');
    }
    text.extend_from_slice(END.as_bytes());
    text.push(b'\n');
    text
}

/// Appends an SSH `string`: a big-endian 32-bit length and the bytes.
fn put_string(out: &mut Vec<u8>, bytes: &[u8]) {
    let len = u32::try_from(bytes.len()).expect("an SSH string is shorter than 4 GiB");
    out.extend_from_slice(&len.to_be_bytes());
    out.extend_from_slice(bytes);
}

/// The Base64 alphabet of RFC 4648, with `=` padding.
const BASE64: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

/// Base64 of `bytes` with `=` padding.
pub(crate) fn base64_encode(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len().div_ceil(3) * 4);
    for chunk in bytes.chunks(3) {
        let b = [
            chunk[0],
            chunk.get(1).copied().unwrap_or(0),
            chunk.get(2).copied().unwrap_or(0),
        ];
        let mut n = (u32::from(b[0]) << 16) | (u32::from(b[1]) << 8) | u32::from(b[2]);
        let mut quad = [b'='; 4];
        for (i, slot) in quad.iter_mut().enumerate().take(chunk.len() + 1) {
            *slot = BASE64[((n >> (18 - 6 * i)) & 0x3f) as usize];
        }
        n.zeroize();
        out.extend(quad.iter().map(|&c| char::from(c)));
    }
    out
}

/// The bytes of Base64 text with `=` padding, or `None` when it is not that. Characters
/// outside the alphabet, padding before the end and a length that is not a multiple of 4 are
/// refused. The caller removes line breaks first.
#[cfg(test)]
pub(crate) fn base64_decode(text: &[u8]) -> Option<Zeroizing<Vec<u8>>> {
    if !text.len().is_multiple_of(4) {
        return None;
    }
    let mut out = Zeroizing::new(Vec::with_capacity(text.len() / 4 * 3));
    let quads = text.len() / 4;
    for (index, quad) in text.chunks(4).enumerate() {
        let last = index + 1 == quads;
        let pad = quad.iter().rev().take_while(|&&c| c == b'=').count();
        if pad > 2 || (pad > 0 && !last) {
            return None;
        }
        let mut n = 0u32;
        for &c in &quad[..4 - pad] {
            let value = BASE64.iter().position(|&a| a == c)?;
            n = (n << 6) | value as u32;
        }
        n <<= 6 * pad as u32;
        let bytes = n.to_be_bytes();
        out.extend_from_slice(&bytes[1..4 - pad]);
        n.zeroize();
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Reads an SSH `string` at `at` and moves past it.
    fn take_string<'a>(bytes: &'a [u8], at: &mut usize) -> &'a [u8] {
        let len = u32::from_be_bytes(bytes[*at..*at + 4].try_into().expect("length")) as usize;
        let value = &bytes[*at + 4..*at + 4 + len];
        *at += 4 + len;
        value
    }

    fn take_u32(bytes: &[u8], at: &mut usize) -> u32 {
        let value = u32::from_be_bytes(bytes[*at..*at + 4].try_into().expect("u32"));
        *at += 4;
        value
    }

    /// The decoded body of a private key text, after checking the armour lines.
    fn body_of(text: &str) -> Zeroizing<Vec<u8>> {
        let lines: Vec<&str> = text.split_terminator('\n').collect();
        assert_eq!(lines.first(), Some(&BEGIN));
        assert_eq!(lines.last(), Some(&END));
        assert!(text.ends_with(&format!("{END}\n")));
        let inner = &lines[1..lines.len() - 1];
        for (i, line) in inner.iter().enumerate() {
            if i + 1 < inner.len() {
                assert_eq!(line.len(), LINE_LEN, "line {i}");
            } else {
                assert!((1..=LINE_LEN).contains(&line.len()), "last line");
            }
        }
        base64_decode(inner.concat().as_bytes()).expect("base64")
    }

    #[test]
    fn base64_round_trips_and_matches_rfc_4648() {
        for (plain, encoded) in [
            ("", ""),
            ("f", "Zg=="),
            ("fo", "Zm8="),
            ("foo", "Zm9v"),
            ("foob", "Zm9vYg=="),
            ("fooba", "Zm9vYmE="),
            ("foobar", "Zm9vYmFy"),
        ] {
            assert_eq!(base64_encode(plain.as_bytes()), encoded);
            assert_eq!(
                base64_decode(encoded.as_bytes())
                    .expect("decode")
                    .as_slice(),
                plain.as_bytes()
            );
        }
        let all: Vec<u8> = (0..=255).collect();
        assert_eq!(
            base64_decode(base64_encode(&all).as_bytes())
                .expect("decode")
                .as_slice(),
            all
        );
        for bad in ["Zg=", "Z===", "Zg==Zg==", "Zm9v!A==", "Zm=v"] {
            assert!(base64_decode(bad.as_bytes()).is_none(), "{bad}");
        }
    }

    #[test]
    fn a_made_key_has_the_openssh_key_v1_structure() {
        let made = make_ed25519_key("me@phone".into()).expect("make");
        let text = String::from_utf8(made.private_openssh.clone()).expect("utf-8");
        let body = body_of(&text);
        assert!(body.starts_with(MAGIC));
        let mut at = MAGIC.len();
        assert_eq!(take_string(&body, &mut at), b"none");
        assert_eq!(take_string(&body, &mut at), b"none");
        assert_eq!(take_string(&body, &mut at), b"");
        assert_eq!(take_u32(&body, &mut at), 1);
        let blob = take_string(&body, &mut at).to_vec();
        let private = take_string(&body, &mut at).to_vec();
        assert_eq!(at, body.len(), "nothing after the private section");

        let mut b = 0;
        assert_eq!(take_string(&blob, &mut b), ED25519.as_bytes());
        let public = take_string(&blob, &mut b).to_vec();
        assert_eq!(public.len(), 32);
        assert_eq!(b, blob.len());

        assert!(private.len().is_multiple_of(BLOCK_LEN));
        let mut p = 0;
        let (first, second) = (take_u32(&private, &mut p), take_u32(&private, &mut p));
        assert_eq!(first, second, "the two check numbers are equal");
        assert_eq!(take_string(&private, &mut p), ED25519.as_bytes());
        assert_eq!(take_string(&private, &mut p), public.as_slice());
        let secret = take_string(&private, &mut p).to_vec();
        assert_eq!(secret.len(), 64);
        assert_eq!(
            &secret[32..],
            public.as_slice(),
            "the secret ends with the public key"
        );
        let seed: [u8; 32] = secret[..32].try_into().expect("seed");
        assert_eq!(
            SigningKey::from_bytes(&seed).verifying_key().to_bytes(),
            public.as_slice()
        );
        assert_eq!(take_string(&private, &mut p), b"me@phone");
        let padding = &private[p..];
        assert!(padding.len() < BLOCK_LEN);
        let expected: Vec<u8> = (1..=padding.len() as u8).collect();
        assert_eq!(padding, expected.as_slice());

        assert_eq!(
            made.public_line,
            format!("{ED25519} {} me@phone", base64_encode(&blob))
        );
    }

    #[test]
    fn every_comment_length_pads_to_the_block_size() {
        for len in 0..=2 * BLOCK_LEN {
            let comment = "c".repeat(len);
            let made = make_ed25519_key(comment.clone()).expect("make");
            let text = String::from_utf8(made.private_openssh).expect("utf-8");
            let body = body_of(&text);
            let mut at = MAGIC.len();
            for _ in 0..3 {
                take_string(&body, &mut at);
            }
            take_u32(&body, &mut at);
            take_string(&body, &mut at);
            let private = take_string(&body, &mut at);
            assert!(private.len().is_multiple_of(BLOCK_LEN), "comment of {len}");
            // check numbers, type, public key, secret and comment come before the padding.
            let fixed = 8 + (4 + ED25519.len()) + (4 + 32) + (4 + 64) + (4 + len);
            let padding = &private[fixed..];
            let expected: Vec<u8> = (1..=padding.len() as u8).collect();
            assert_eq!(padding, expected.as_slice(), "comment of {len}");
        }
    }

    #[test]
    fn an_empty_comment_leaves_the_public_line_with_two_words() {
        let made = make_ed25519_key(String::new()).expect("make");
        assert_eq!(
            made.public_line.split(' ').count(),
            2,
            "{}",
            made.public_line
        );
        assert!(
            made.public_line
                .starts_with("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAI")
        );
    }

    #[test]
    fn two_keys_differ() {
        let a = make_ed25519_key("same".into()).expect("make");
        let b = make_ed25519_key("same".into()).expect("make");
        assert_ne!(a.public_line, b.public_line);
        assert_ne!(a.private_openssh, b.private_openssh);
    }

    #[test]
    fn a_comment_that_cannot_end_a_line_is_refused() {
        for comment in ["two\nlines", "cr\r", "tab\there", "nul\0"] {
            let error = make_ed25519_key(comment.into()).expect_err(comment);
            assert!(
                matches!(error, SshKeyError::InvalidComment { .. }),
                "{error:?}"
            );
        }
        let long = "x".repeat(MAX_COMMENT_LEN + 1);
        assert!(matches!(
            make_ed25519_key(long),
            Err(SshKeyError::InvalidComment { .. })
        ));
        assert!(make_ed25519_key("x".repeat(MAX_COMMENT_LEN)).is_ok());
        assert!(make_ed25519_key("공백 있는 설명 ü".into()).is_ok());
    }

    #[test]
    fn the_debug_text_hides_the_private_key() {
        let made = make_ed25519_key("c".into()).expect("make");
        let shown = format!("{made:?}");
        assert!(!shown.contains("OPENSSH"), "{shown}");
        assert!(shown.contains("<secret>"));
    }

    /// ssh-keygen reads a made key and prints the same public key line. Skipped, with a line
    /// on stderr, when ssh-keygen is not installed.
    #[cfg(unix)]
    #[test]
    fn ssh_keygen_reads_a_made_key() {
        use std::io::Write;
        use std::os::unix::fs::OpenOptionsExt;
        use std::process::Command;

        let made = make_ed25519_key("made by the test".into()).expect("make");
        let dir = std::env::temp_dir().join(format!(
            "tasty-mobile-core-keygen-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_nanos())
                .unwrap_or_default()
        ));
        std::fs::create_dir(&dir).expect("create the test folder");
        let path = dir.join("id_ed25519");
        let mut file = std::fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .open(&path)
            .expect("create the key file");
        file.write_all(&made.private_openssh).expect("write");
        drop(file);
        let output = Command::new("ssh-keygen")
            .arg("-y")
            .arg("-f")
            .arg(&path)
            .output();
        let _ignored = std::fs::remove_dir_all(&dir);
        let output = match output {
            Ok(output) => output,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                eprintln!("SKIPPED ssh_keygen_reads_a_made_key: ssh-keygen is not installed");
                return;
            }
            Err(e) => panic!("run ssh-keygen: {e}"),
        };
        assert!(
            output.status.success(),
            "ssh-keygen: {}",
            String::from_utf8_lossy(&output.stderr)
        );
        let printed = String::from_utf8(output.stdout).expect("utf-8");
        // Older ssh-keygen prints the type and the key only; newer ones add the comment.
        let printed = printed.trim_end();
        let words: Vec<&str> = printed.splitn(3, ' ').collect();
        let made_words: Vec<&str> = made.public_line.splitn(3, ' ').collect();
        assert_eq!(words[..2], made_words[..2], "{printed}");
        if let Some(comment) = words.get(2) {
            assert_eq!(*comment, made_words[2], "{printed}");
        }
        eprintln!("CHECKED ssh_keygen_reads_a_made_key: {printed}");
    }
}
