//! Rust core of the Tasty Android app.
//!
//! Wraps the desktop `tasty-terminal` crate (PTY + VTE) so Kotlin can run a local shell
//! and draw its screen. Kotlin owns the theme, so colors cross the boundary unresolved.
//! It also holds the trusted device IDs of remote peers (`peer_store`) and the wrapped private
//! keys (`wrapped_keys`), and reads the workspace overview and error objects of a remote Tasty
//! (`overview`, `remote_error`). For SSH it makes user keys (`ssh_key`), keeps the app's SSH
//! folder (`ssh_files`) and the app's own profile values (`profiles`). It decodes the image
//! formats the platform's decoder does not open (`image_decode`), and renders remote Markdown, HTML
//! and SVG documents to the pages the document viewer shows (`doc_render`).
//!
//! The UniFFI bindings of the Tasty network library (`tasty-net-ffi`) are linked into the same
//! library, so one `.so` carries the exports of both crates. The bindings make or read the device
//! key, and use the file store of `peer_store` as their trust store. The bindings of the settings
//! document and of the Tasty Hub client (`tasty-account-ffi`) are linked the same way; `hub_tls`
//! prepares the certificate check of that client.

mod attachment;
#[cfg(test)]
mod device;
mod doc_render;
mod file_change;
#[cfg(target_os = "android")]
mod hub_tls;
mod image_decode;
mod overview;
mod peer_store;
#[cfg(any(target_os = "linux", target_os = "android"))]
mod profiles;
mod remote_error;
#[cfg(any(target_os = "linux", target_os = "android"))]
mod secret_file;
mod snapshot;
#[cfg(any(target_os = "linux", target_os = "android"))]
mod ssh_config_text;
#[cfg(any(target_os = "linux", target_os = "android"))]
mod ssh_files;
mod ssh_key;
mod tree;
mod workspace;
mod wrapped_keys;

use std::path::Path;
use std::sync::{Arc, Mutex, MutexGuard};

// Nothing here calls it: naming the crate is what links its exports into the library.
use tasty_account_ffi as _;
use tasty_terminal::{Pty, Terminal, TerminalConfig, TerminalViewport, spawn_terminal};

pub use doc_render::{
    DocAttribute, DocBlocked, DocRenderError, DocRendered, MarkdownOptions, doc_diagram_svg_clean,
    doc_render_html, doc_render_markdown, doc_render_svg,
};
pub use file_change::FileChange;
#[cfg(target_os = "android")]
pub use hub_tls::hub_tls_ready;
pub use image_decode::{
    AppImageFormat, DecodedImage, ImageDecodeError, ImageExcess, ImageLimits, image_decode,
};
pub use overview::{
    OverviewError, RemoteSurface, RemoteWorkspace, RemoteWorkspaceOverview,
    parse_workspace_overview,
};
pub use peer_store::file_peer_key_store;
#[cfg(any(target_os = "linux", target_os = "android"))]
pub use profiles::{
    AliasDestinationProblem, ProfileShell, ResolvedDiscovery, SshProfile, SshProfileError,
    TastyDiscovery, ssh_alias_destination_problem, ssh_profile_new_id, ssh_profiles_load,
    ssh_profiles_save, tasty_discovery_resolved,
};
pub use remote_error::{RemoteErrorKind, classify_remote_error};
pub use snapshot::{CellColor, ScreenSnapshot, TextSpan};
#[cfg(any(target_os = "linux", target_os = "android"))]
pub use ssh_files::{
    SshConfigRead, SshConfigWritten, SshFileError, SshHostBlock, SshUserBlock, ssh_config_add_host,
    ssh_config_hosts, ssh_config_read, ssh_config_replace, ssh_config_set_user,
    ssh_config_user_block, ssh_config_write, ssh_folder_prepare, ssh_home_prepare,
    ssh_public_key_read, ssh_public_key_remove, ssh_public_key_write,
};
pub use ssh_key::{MadeSshKey, SshKeyError, make_ed25519_key, openssh_public_line};
pub use tree::SplitOrientation;
pub use workspace::{
    PaneNode, StoreSnapshot, SurfaceKind, SurfaceNode, TabInfo, WorkspaceLayout, WorkspaceStore,
    WorkspaceSummary,
};
pub use wrapped_keys::{
    WrappedKeyError, wrapped_key_check_name, wrapped_key_delete, wrapped_key_get, wrapped_key_list,
    wrapped_key_put_if_absent, wrapped_key_replace,
};

uniffi::setup_scaffolding!();

/// Called from the PTY reader thread whenever new output arrived or the child exited.
/// Implementations must be cheap and must not call back into the session synchronously.
#[uniffi::export(with_foreign)]
pub trait OutputListener: Send + Sync {
    fn on_output(&self);
}

/// Nonblocking input sink for an external terminal, including VT query replies.
#[uniffi::export(with_foreign)]
pub trait RemoteInput: Send + Sync {
    fn send(&self, bytes: Vec<u8>) -> bool;
}

/// An environment variable passed to the shell.
#[derive(uniffi::Record)]
pub struct EnvVar {
    pub key: String,
    pub value: String,
}

/// Everything needed to start a shell.
#[derive(uniffi::Record)]
pub struct ShellConfig {
    pub shell: String,
    pub args: Vec<String>,
    pub working_dir: String,
    pub env: Vec<EnvVar>,
    pub cols: u32,
    pub rows: u32,
}

#[derive(Debug, uniffi::Error)]
pub enum TerminalError {
    SpawnFailed { reason: String },
}

impl std::fmt::Display for TerminalError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::SpawnFailed { reason } => write!(f, "failed to start the shell: {reason}"),
        }
    }
}

impl std::error::Error for TerminalError {}

struct Inner {
    terminal: Terminal,
    pty: Option<Pty>,
    /// Reading position. The terminal keeps the history; the view owns where it reads.
    viewport: TerminalViewport,
    exited: bool,
}

/// One shell running in a pseudo terminal.
#[derive(uniffi::Object)]
pub struct TerminalSession {
    inner: Mutex<Inner>,
}

#[uniffi::export]
impl TerminalSession {
    /// Starts the shell. `listener` is called on a background thread when output arrives.
    #[uniffi::constructor]
    pub fn start(
        config: ShellConfig,
        listener: Arc<dyn OutputListener>,
    ) -> Result<Arc<Self>, TerminalError> {
        let args: Vec<&str> = config.args.iter().map(String::as_str).collect();
        let env: Vec<(&str, &str)> = config
            .env
            .iter()
            .map(|v| (v.key.as_str(), v.value.as_str()))
            .collect();
        let terminal_config = TerminalConfig {
            cols: clamp_dimension(config.cols),
            rows: clamp_dimension(config.rows),
            shell: Some(&config.shell),
            args: &args,
            surface_id: 0,
            working_dir: Some(Path::new(&config.working_dir)),
            initial_input: None,
            extra_env: &env,
        };
        let waker = Arc::new(move || listener.on_output());
        let (terminal, pty) =
            spawn_terminal(terminal_config, waker).map_err(|e| TerminalError::SpawnFailed {
                reason: e.to_string(),
            })?;
        Ok(Arc::new(Self {
            inner: Mutex::new(Inner {
                terminal,
                pty: Some(pty),
                viewport: TerminalViewport::LIVE,
                exited: false,
            }),
        }))
    }

    /// A VT grid driven by a remote stream. Never spawns a local shell.
    #[uniffi::constructor]
    pub fn remote(cols: u32, rows: u32, input: Arc<dyn RemoteInput>) -> Arc<Self> {
        let mut terminal = Terminal::new_detached(clamp_dimension(cols), clamp_dimension(rows));
        terminal.bind_external_input(
            Arc::new(move |bytes| {
                if input.send(bytes) {
                    Ok(())
                } else {
                    Err(std::sync::mpsc::SendError(Vec::new()))
                }
            }),
            false,
        );
        Arc::new(Self {
            inner: Mutex::new(Inner {
                terminal,
                pty: None,
                viewport: TerminalViewport::LIVE,
                exited: false,
            }),
        })
    }

    /// Feed only an external grid. A local PTY has its own reader.
    pub fn receive(&self, data: Vec<u8>) {
        let mut inner = self.lock();
        if inner.pty.is_none() {
            inner.terminal.feed_bytes(&data);
        }
    }

    /// Sends raw input bytes (typed text or encoded keys) to the shell and returns the
    /// view to the live screen.
    pub fn write(&self, data: Vec<u8>) {
        let mut inner = self.lock();
        if !inner.exited {
            inner.viewport.scroll_to_bottom();
            inner.terminal.send_bytes(&data);
        }
    }

    /// Scrolls the view: positive `rows` moves back into the history, negative toward the
    /// live screen. The alternate screen (full-screen programs) has no history to scroll.
    pub fn scroll_by(&self, rows: i32) {
        let mut inner = self.lock();
        let cut = inner.terminal.content_cut();
        let amount = rows.unsigned_abs() as usize;
        if rows > 0 {
            inner.viewport.scroll_up(cut, amount);
        } else {
            inner.viewport.scroll_down(cut, amount);
        }
    }

    /// Returns the view to the live screen.
    pub fn scroll_to_bottom(&self) {
        self.lock().viewport.scroll_to_bottom();
    }

    /// Resizes the grid and tells the shell about the new size.
    pub fn resize(&self, cols: u32, rows: u32) {
        let (cols, rows) = (clamp_dimension(cols), clamp_dimension(rows));
        let mut inner = self.lock();
        if inner.terminal.resize(cols, rows) && !inner.exited {
            // A failed OS resize leaves the shell with the old size; the grid stays correct.
            if let Some(pty) = inner.pty.as_mut() {
                let _ignored = pty.apply_os_resize(cols, rows);
            }
        }
    }

    /// Reads the visible screen. Also notices when the shell has exited.
    pub fn snapshot(&self) -> ScreenSnapshot {
        let mut inner = self.lock();
        if !inner.exited && inner.pty.as_mut().is_some_and(|pty| pty.observe_exit()) {
            inner.exited = true;
        }
        let inner = &*inner;
        snapshot::capture(&inner.terminal, &inner.viewport, inner.exited)
    }

    /// Whether arrow keys must be sent in application mode (`ESC O A` instead of `ESC [ A`).
    pub fn application_cursor_keys(&self) -> bool {
        self.lock().terminal.application_cursor_keys()
    }

    /// Whether a full-screen program has the alternate screen, which has no history to scroll.
    pub fn alternate_screen(&self) -> bool {
        self.lock().terminal.is_alternate_screen()
    }

    /// Whether pasted text must be wrapped in bracketed-paste markers.
    pub fn bracketed_paste(&self) -> bool {
        self.lock().terminal.bracketed_paste()
    }

    /// The window title set by the shell (OSC 0/2), if any.
    pub fn title(&self) -> Option<String> {
        self.lock().terminal.current_title()
    }
}

impl TerminalSession {
    fn lock(&self) -> MutexGuard<'_, Inner> {
        // A panic while holding the lock leaves the terminal usable; recover the guard.
        self.inner.lock().unwrap_or_else(|e| e.into_inner())
    }
}

fn clamp_dimension(value: u32) -> usize {
    value.clamp(1, 1000) as usize
}

#[cfg(test)]
mod remote_tests {
    use super::*;

    struct Sink(Mutex<Vec<u8>>);

    impl RemoteInput for Sink {
        fn send(&self, bytes: Vec<u8>) -> bool {
            self.0.lock().unwrap().extend(bytes);
            true
        }
    }

    #[test]
    fn detached_grid_renders_output_and_forwards_input_and_terminal_replies() {
        let sink = Arc::new(Sink(Mutex::new(Vec::new())));
        let session = TerminalSession::remote(80, 24, sink.clone());
        session.receive(b"remote\x1b[6n".to_vec());
        let frame = session.snapshot();
        assert_eq!(frame.lines[0][0].text.trim_end(), "remote");
        assert!(!frame.exited);
        session.write(b"hello\r".to_vec());
        assert_eq!(*sink.0.lock().unwrap(), b"\x1b[1;7Rhello\r");
        session.resize(92, 30);
        let frame = session.snapshot();
        assert_eq!((frame.cols, frame.rows), (92, 30));
    }

    #[test]
    fn a_full_screen_program_is_seen_by_its_alternate_screen() {
        let session = TerminalSession::remote(80, 24, Arc::new(Sink(Mutex::new(Vec::new()))));
        assert!(!session.alternate_screen());
        session.receive(b"\x1b[?1049h".to_vec());
        assert!(session.alternate_screen());
        session.receive(b"\x1b[?1049l".to_vec());
        assert!(!session.alternate_screen());
    }
}
