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
/// The ciphers of OpenSSH private keys that put an authentication tag after the private part.
const AEAD_CIPHERS: [&[u8]; 3] = [
    b"chacha20-poly1305@openssh.com",
    b"aes128-gcm@openssh.com",
    b"aes256-gcm@openssh.com",
];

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
/// The returned private key is secret. The caller wraps it and clears its copy. Clearing is best
/// effort: this side clears the buffers it builds the key in, but UniFFI serializes the returned
/// record into buffers of its own (the moved-out `Vec` and the serialization buffer handed to
/// Kotlin) and frees them without clearing them; no code here can reach those.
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
        // Moved out, not copied, so this side leaves no copy of its own. UniFFI then serializes
        // this Vec and frees it without clearing it (see above).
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
        let mut b = [
            chunk[0],
            chunk.get(1).copied().unwrap_or(0),
            chunk.get(2).copied().unwrap_or(0),
        ];
        let mut n = (u32::from(b[0]) << 16) | (u32::from(b[1]) << 8) | u32::from(b[2]);
        let mut quad = [b'='; 4];
        for (i, slot) in quad.iter_mut().enumerate().take(chunk.len() + 1) {
            *slot = BASE64[((n >> (18 - 6 * i)) & 0x3f) as usize];
        }
        out.extend(quad.iter().map(|&c| char::from(c)));
        // The scratch values hold the secret too.
        b.zeroize();
        n.zeroize();
        quad.zeroize();
    }
    out
}

/// The bytes of Base64 text with `=` padding, or `None` when it is not that. Characters
/// outside the alphabet, padding before the end and a length that is not a multiple of 4 are
/// refused. The caller removes line breaks first.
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
            let Some(value) = BASE64.iter().position(|&a| a == c) else {
                // The scratch value holds the secret too, also on this way out.
                n.zeroize();
                return None;
            };
            n = (n << 6) | value as u32;
        }
        n <<= 6 * pad as u32;
        let mut bytes = n.to_be_bytes();
        out.extend_from_slice(&bytes[1..4 - pad]);
        n.zeroize();
        bytes.zeroize();
    }
    Some(out)
}

/// The public key line of an OpenSSH private key file, or `None` when the bytes are not one
/// that this can read.
///
/// The bytes are read as an `openssh-key-v1` private key text: optional white space, the BEGIN
/// line, Base64 lines (a `\r` before each `\n` is allowed), the END line, optional white space.
/// The file must hold exactly one key. The line is the key type and the Base64 public key blob,
/// both from the part of the file that is never encrypted, so a key locked with a passphrase
/// gives its line too. After the private part, the three AEAD ciphers of OpenSSH
/// (`chacha20-poly1305@openssh.com`, `aes128-gcm@openssh.com`, `aes256-gcm@openssh.com`) put a
/// 16-byte tag, which must be there; every other cipher puts nothing, and any byte after the
/// private part gives `None`. The comment is in the private part: it is added only when that
/// part is not encrypted (cipher `none`), the key is `ssh-ed25519` (the one layout read here),
/// the two check numbers match and the comment is not empty and has no control character.
///
/// Every other format (PEM `BEGIN RSA PRIVATE KEY`, PKCS#8 `BEGIN PRIVATE KEY` or `BEGIN
/// ENCRYPTED PRIVATE KEY`, PuTTY files) gives `None`: this does not read their public key.
/// Whether a key can be used is not decided here; the SSH library decides that when it is
/// handed the key.
///
/// The bytes are secret. Clearing is best effort: this side clears the `Vec` it is given and the
/// buffers it decodes into, but UniFFI first copies the bytes out of the buffer Kotlin handed
/// over and frees that buffer without clearing it.
#[uniffi::export]
pub fn openssh_public_line(private_key: Vec<u8>) -> Option<String> {
    let private_key = Zeroizing::new(private_key);
    public_line_of(&private_key)
}

fn public_line_of(private_key: &[u8]) -> Option<String> {
    let text = std::str::from_utf8(private_key).ok()?.trim();
    let mut lines = text
        .split('\n')
        .map(|line| line.strip_suffix('\r').unwrap_or(line));
    if lines.next()? != BEGIN {
        return None;
    }
    let mut joined = Zeroizing::new(Vec::with_capacity(text.len()));
    let mut ended = false;
    for line in lines.by_ref() {
        if line == END {
            ended = true;
            break;
        }
        joined.extend_from_slice(line.as_bytes());
    }
    if !ended || lines.next().is_some() {
        return None;
    }
    let body = base64_decode(&joined)?;
    let mut reader = Reader::new(body.strip_prefix(MAGIC)?);
    let cipher = reader.string()?;
    let _kdf = reader.string()?;
    let _kdf_options = reader.string()?;
    if reader.u32()? != 1 {
        return None;
    }
    let blob = reader.string()?;
    let private = reader.string()?;
    // The authenticated ciphers put their 16-byte tag after the private part.
    let tag_len = if AEAD_CIPHERS.contains(&cipher) {
        16
    } else {
        0
    };
    if reader.remaining() != tag_len {
        return None;
    }
    let key_type = Reader::new(blob).string()?;
    let key_type = std::str::from_utf8(key_type).ok()?;
    if key_type.is_empty() || !key_type.bytes().all(|b| b.is_ascii_graphic()) {
        return None;
    }
    let mut line = format!("{key_type} {}", base64_encode(blob));
    if cipher == b"none"
        && key_type == ED25519
        && let Some(comment) = ed25519_comment(private, blob)
    {
        line.push(' ');
        line.push_str(comment);
    }
    Some(line)
}

/// The comment of the unencrypted private part of an `ssh-ed25519` key whose public key is the
/// one in `blob`, when it is not empty and can end a line.
fn ed25519_comment<'a>(private: &'a [u8], blob: &[u8]) -> Option<&'a str> {
    let mut reader = Reader::new(private);
    if reader.u32()? != reader.u32()? {
        return None;
    }
    if reader.string()? != ED25519.as_bytes() {
        return None;
    }
    let public = reader.string()?;
    let mut blob = Reader::new(blob);
    blob.string()?;
    if blob.string()? != public {
        return None;
    }
    let _secret = reader.string()?;
    let comment = std::str::from_utf8(reader.string()?).ok()?;
    (!comment.is_empty() && check_comment(comment).is_ok()).then_some(comment)
}

/// Reads SSH wire values, refusing anything that runs past the end.
struct Reader<'a> {
    bytes: &'a [u8],
}

impl<'a> Reader<'a> {
    fn new(bytes: &'a [u8]) -> Self {
        Self { bytes }
    }

    fn u32(&mut self) -> Option<u32> {
        let (head, rest) = self.bytes.split_first_chunk::<4>()?;
        self.bytes = rest;
        Some(u32::from_be_bytes(*head))
    }

    fn string(&mut self) -> Option<&'a [u8]> {
        let len = usize::try_from(self.u32()?).ok()?;
        if len > self.bytes.len() {
            return None;
        }
        let (value, rest) = self.bytes.split_at(len);
        self.bytes = rest;
        Some(value)
    }

    fn remaining(&self) -> usize {
        self.bytes.len()
    }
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

    #[test]
    fn the_public_line_of_a_made_key_is_its_own() {
        for comment in ["me@phone", "", "공백 있는 설명"] {
            let made = make_ed25519_key(comment.into()).expect("make");
            assert_eq!(
                openssh_public_line(made.private_openssh.clone()).as_deref(),
                Some(made.public_line.as_str())
            );
            // CRLF line ends and white space around the text are allowed.
            let text = String::from_utf8(made.private_openssh).expect("utf-8");
            let crlf = format!("\n  {}  \n", text.replace('\n', "\r\n"));
            assert_eq!(
                openssh_public_line(crlf.into_bytes()).as_deref(),
                Some(made.public_line.as_str())
            );
        }
    }

    #[test]
    fn bytes_that_are_not_an_openssh_key_give_no_line() {
        let made = make_ed25519_key("c".into()).expect("make");
        let text = String::from_utf8(made.private_openssh).expect("utf-8");
        let no_end = text.replace(END, "");
        let after_end = format!("{text}more\n");
        let other_magic = {
            let body = body_of(&text);
            let mut changed = body.to_vec();
            changed[0] = b'x';
            format!("{BEGIN}\n{}\n{END}\n", base64_encode(&changed))
        };
        let two_keys = {
            let body = body_of(&text);
            let mut changed = body.to_vec();
            // The key count follows the magic, two names of 4 bytes and empty options.
            let count = MAGIC.len() + (4 + 4) + (4 + 4) + 4 + 4;
            changed[count - 1] = 2;
            format!("{BEGIN}\n{}\n{END}\n", base64_encode(&changed))
        };
        let cut = {
            let body = body_of(&text);
            format!(
                "{BEGIN}\n{}\n{END}\n",
                base64_encode(&body[..body.len() - 9])
            )
        };
        let inputs: Vec<Vec<u8>> = vec![
            Vec::new(),
            b"not a key".to_vec(),
            vec![0xff, 0xfe, 0x00],
            // A PEM block, put together here so the source holds no complete private key block.
            format!(
                "-----BEGIN RSA {0}-----\nMIIBOgIBAAJBAK\n-----END RSA {0}-----\n",
                "PRIVATE KEY"
            )
            .into_bytes(),
            b"PuTTY-User-Key-File-3: ssh-ed25519\nEncryption: none\n".to_vec(),
            no_end.into_bytes(),
            after_end.into_bytes(),
            other_magic.into_bytes(),
            two_keys.into_bytes(),
            cut.into_bytes(),
        ];
        for (i, input) in inputs.into_iter().enumerate() {
            assert_eq!(openssh_public_line(input), None, "input {i}");
        }
        // The control: the unchanged text gives its line.
        assert!(openssh_public_line(text.into_bytes()).is_some());
    }

    /// A key text with `cipher` whose private part (any bytes: it is not read when encrypted) is
    /// followed by `tail` bytes, built by hand.
    fn key_text_with_tail(cipher: &str, tail: usize) -> Vec<u8> {
        let made = make_ed25519_key(String::new()).expect("make");
        let text = String::from_utf8(made.private_openssh).expect("utf-8");
        let body = body_of(&text);
        let mut at = MAGIC.len();
        for _ in 0..3 {
            take_string(&body, &mut at);
        }
        take_u32(&body, &mut at);
        let blob = take_string(&body, &mut at).to_vec();
        let mut changed = MAGIC.to_vec();
        put_string(&mut changed, cipher.as_bytes());
        put_string(
            &mut changed,
            if cipher == "none" { b"none" } else { b"bcrypt" },
        );
        put_string(&mut changed, b"");
        changed.extend_from_slice(&1u32.to_be_bytes());
        put_string(&mut changed, &blob);
        put_string(&mut changed, &[0x5a; 32]);
        changed.extend(std::iter::repeat_n(0xa5, tail));
        format!("{BEGIN}\n{}\n{END}\n", base64_encode(&changed)).into_bytes()
    }

    #[test]
    fn only_the_aead_ciphers_take_a_16_byte_tag() {
        // (cipher, bytes after the private part, whether a line is read)
        let cases = [
            ("none", 0, true),
            ("none", 16, false),
            ("aes256-ctr", 0, true),
            ("aes256-ctr", 16, false),
            ("chacha20-poly1305@openssh.com", 16, true),
            ("aes128-gcm@openssh.com", 16, true),
            ("aes128-gcm@openssh.com", 0, false),
            ("aes256-gcm@openssh.com", 16, true),
            ("aes256-gcm@openssh.com", 0, false),
            ("aes256-gcm@openssh.com", 15, false),
            ("aes256-gcm@openssh.com", 17, false),
            ("chacha20-poly1305@openssh.com", 0, false),
            // Names close to an AEAD cipher are other ciphers, without a tag.
            ("aes256-gcm", 16, false),
            ("aes256-gcm", 0, true),
            ("aes256-gcm@openssh.com.x", 16, false),
            ("AES256-GCM@OPENSSH.COM", 0, true),
        ];
        for (cipher, tail, expected) in cases {
            let read = openssh_public_line(key_text_with_tail(cipher, tail));
            assert_eq!(
                read.is_some(),
                expected,
                "{cipher} with {tail} bytes after: {read:?}"
            );
            if let Some(line) = read {
                assert!(line.starts_with("ssh-ed25519 "), "{line}");
                assert_eq!(
                    line.split(' ').count(),
                    2,
                    "no comment from an encrypted part"
                );
            }
        }
    }

    /// ssh-keygen makes keys (Ed25519 without a passphrase, Ed25519 locked with the default
    /// cipher and with each of the three AEAD ciphers, RSA) and writes their `.pub`; the line
    /// read from each private key file matches it. The comment is expected only for the
    /// unencrypted Ed25519 key. Skipped, with a line on stderr, when ssh-keygen is not
    /// installed.
    #[cfg(unix)]
    #[test]
    fn the_public_line_matches_what_ssh_keygen_wrote() {
        use std::process::Command;

        let dir = std::env::temp_dir().join(format!(
            "tasty-mobile-core-publine-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_nanos())
                .unwrap_or_default()
        ));
        std::fs::create_dir(&dir).expect("create the test folder");
        // (file, key type, passphrase, cipher, whether the comment can be read)
        let cases = [
            ("ed25519", "ed25519", "", None, true),
            ("ed25519-locked", "ed25519", "a passphrase", None, false),
            (
                "ed25519-chacha",
                "ed25519",
                "a passphrase",
                Some("chacha20-poly1305@openssh.com"),
                false,
            ),
            (
                "ed25519-gcm128",
                "ed25519",
                "a passphrase",
                Some("aes128-gcm@openssh.com"),
                false,
            ),
            (
                "ed25519-gcm",
                "ed25519",
                "a passphrase",
                Some("aes256-gcm@openssh.com"),
                false,
            ),
            ("rsa", "rsa", "", None, false),
        ];
        let mut results = Vec::new();
        for (file, kind, passphrase, cipher, with_comment) in cases {
            let path = dir.join(file);
            let mut command = Command::new("ssh-keygen");
            command.args(["-q", "-t", kind, "-N", passphrase, "-C", "keygen comment"]);
            if let Some(cipher) = cipher {
                command.args(["-Z", cipher]);
            }
            let made = command.arg("-f").arg(&path).output();
            match made {
                Ok(output) if output.status.success() => {}
                Ok(output) => {
                    results.push(Err(format!(
                        "ssh-keygen {kind}: {}",
                        String::from_utf8_lossy(&output.stderr)
                    )));
                    continue;
                }
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                    let _ignored = std::fs::remove_dir_all(&dir);
                    eprintln!(
                        "SKIPPED the_public_line_matches_what_ssh_keygen_wrote: ssh-keygen is not installed"
                    );
                    return;
                }
                Err(e) => panic!("run ssh-keygen: {e}"),
            }
            let private = std::fs::read(&path).expect("read the private key");
            let public = std::fs::read_to_string(path.with_extension("pub")).expect("read .pub");
            results.push(Ok((
                file,
                openssh_public_line(private),
                public.trim_end().to_owned(),
                with_comment,
            )));
        }
        let _ignored = std::fs::remove_dir_all(&dir);
        for result in results {
            let (file, read, written, with_comment) = result.expect("ssh-keygen made the key");
            let read = read.unwrap_or_else(|| panic!("{file}: no line"));
            if with_comment {
                assert_eq!(read, written, "{file}");
            } else {
                let words: Vec<&str> = written.splitn(3, ' ').collect();
                assert_eq!(read, words[..2].join(" "), "{file}");
            }
            eprintln!("CHECKED the_public_line_matches_what_ssh_keygen_wrote: {file}");
        }
    }
}
