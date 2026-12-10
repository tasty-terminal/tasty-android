//! Runs the bundled KaTeX and highlight.js in an embedded JavaScript engine (QuickJS), outside
//! any WebView.
//!
//! The engine has no network, DOM or file access: it only evaluates the bundled scripts and the
//! calls made here, so a remote document's text reaches it only as a string argument. One engine
//! serves one document, with a heap limit and a deadline for all its work; past either, a call
//! fails and the caller keeps the document's text as it was. The deadline is checked before every
//! call, so once it has passed no call enters the engine at all; a call already running is
//! stopped by the engine's interrupt handler, which QuickJS polls as the script runs.

use std::time::{Duration, Instant};

use rquickjs::{Context, Function, Object, Runtime};

/// KaTeX 0.18.4 (`katex.min.js`), the same file as the desktop Markdown viewer bundles.
const KATEX_JS: &str = include_str!("js/katex.min.js");

/// highlight.js 11.10.0, the "common" bundle (`highlight.min.js`), the same file as the desktop
/// Markdown viewer bundles.
const HIGHLIGHT_JS: &str = include_str!("js/highlight.min.js");

/// Heap limit of one engine. The two scripts and one document's work stay far below it.
const MEMORY_LIMIT: usize = 128 * 1024 * 1024;

/// Stack limit of one engine, below the stack of the thread it runs on.
const STACK_LIMIT: usize = 256 * 1024;

/// How long one document's math and code may take in all.
pub(crate) const TIME_LIMIT: Duration = Duration::from_secs(10);

/// Why the engine gave no result: the script threw, or the heap or time ran out.
#[derive(Debug)]
pub(crate) struct EngineError;

impl From<rquickjs::Error> for EngineError {
    fn from(_: rquickjs::Error) -> Self {
        EngineError
    }
}

/// One engine for one document. Each script is loaded the first time it is needed.
pub(crate) struct Engine {
    // Dropped before the runtime it belongs to.
    context: Context,
    _runtime: Runtime,
    katex: Loaded,
    highlight: Loaded,
    deadline: Instant,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Loaded {
    No,
    Yes,
    Failed,
}

impl Engine {
    #[cfg(test)]
    pub(crate) fn new() -> Result<Self, EngineError> {
        Self::with_time_limit(TIME_LIMIT)
    }

    /// An engine whose calls may take `limit` in all, counted from now.
    pub(crate) fn with_time_limit(limit: Duration) -> Result<Self, EngineError> {
        let runtime = Runtime::new()?;
        runtime.set_memory_limit(MEMORY_LIMIT);
        runtime.set_max_stack_size(STACK_LIMIT);
        let deadline = Instant::now() + limit;
        runtime.set_interrupt_handler(Some(Box::new(move || Instant::now() > deadline)));
        let context = Context::full(&runtime)?;
        Ok(Engine {
            context,
            _runtime: runtime,
            katex: Loaded::No,
            highlight: Loaded::No,
            deadline,
        })
    }

    /// Whether the time of this engine has run out: every call fails from then on.
    pub(crate) fn out_of_time(&self) -> bool {
        Instant::now() > self.deadline
    }

    fn load(&self, state: &mut Loaded, script: &str) -> Result<(), EngineError> {
        if self.out_of_time() {
            return Err(EngineError);
        }
        if *state == Loaded::No {
            let loaded = self.context.with(|ctx| ctx.eval::<(), _>(script));
            *state = if loaded.is_ok() {
                Loaded::Yes
            } else {
                Loaded::Failed
            };
        }
        match state {
            Loaded::Yes => Ok(()),
            _ => Err(EngineError),
        }
    }

    /// Renders one formula to KaTeX's HTML. `trust: false` keeps the commands that make links
    /// or raw HTML out; `throwOnError: false` renders a formula KaTeX cannot parse as its source
    /// in an error span instead of failing.
    pub(crate) fn katex(&mut self, tex: &str, display: bool) -> Result<String, EngineError> {
        // `load` checks the deadline before anything runs.
        let mut state = self.katex;
        let loaded = self.load(&mut state, KATEX_JS);
        self.katex = state;
        loaded?;
        Ok(self.context.with(|ctx| {
            let katex: Object = ctx.globals().get("katex")?;
            let render: Function = katex.get("renderToString")?;
            let options = Object::new(ctx.clone())?;
            options.set("throwOnError", false)?;
            options.set("trust", false)?;
            options.set("displayMode", display)?;
            render.call::<_, String>((tex, options))
        })?)
    }

    /// Highlights `code` as `language`, as the desktop viewer does (`ignoreIllegals`), to
    /// highlight.js's HTML: the code's text in `span`s with `hljs-*` classes. None when
    /// highlight.js does not know the language.
    pub(crate) fn highlight(
        &mut self,
        code: &str,
        language: &str,
    ) -> Result<Option<String>, EngineError> {
        // `load` checks the deadline before anything runs.
        let mut state = self.highlight;
        let loaded = self.load(&mut state, HIGHLIGHT_JS);
        self.highlight = state;
        loaded?;
        Ok(self.context.with(|ctx| {
            let hljs: Object = ctx.globals().get("hljs")?;
            let known: Function = hljs.get("getLanguage")?;
            let language_found: rquickjs::Value = known.call((language,))?;
            if language_found.is_undefined() || language_found.is_null() {
                return Ok(None);
            }
            let highlight: Function = hljs.get("highlight")?;
            let options = Object::new(ctx.clone())?;
            options.set("language", language)?;
            options.set("ignoreIllegals", true)?;
            let result: Object = highlight.call((code, options))?;
            result.get::<_, String>("value").map(Some)
        })?)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn katex_renders_a_formula() {
        let mut engine = Engine::new().expect("engine");
        let html = engine.katex("x^2", false).expect("render");
        assert!(html.contains(r#"class="katex""#), "{html}");
        assert!(html.contains("msup"), "{html}");
    }

    #[test]
    fn a_formula_katex_cannot_parse_is_shown_as_an_error() {
        let mut engine = Engine::new().expect("engine");
        let html = engine.katex(r"\frac{1}", true).expect("render");
        assert!(html.contains("katex-error"), "{html}");
    }

    #[test]
    fn untrusted_commands_make_no_link() {
        let mut engine = Engine::new().expect("engine");
        let html = engine
            .katex(
                r"\href{javascript:alert(1)}{x}\url{https://away.example/}",
                false,
            )
            .expect("render");
        // `<annotation` starts with `<a` too, so look for the element itself.
        assert!(!html.contains("<a ") && !html.contains("<a>"), "{html}");
        assert!(!html.contains("href="), "{html}");
    }

    #[test]
    fn highlight_js_highlights_a_known_language_only() {
        let mut engine = Engine::new().expect("engine");
        let html = engine
            .highlight("fn main() { let x = \"<b>\"; }", "rust")
            .expect("highlight")
            .expect("rust is known");
        assert!(
            html.contains(r#"<span class="hljs-keyword">fn</span>"#),
            "{html}"
        );
        assert!(html.contains("&lt;b&gt;"), "{html}");
        assert_eq!(
            engine.highlight("x", "no-such-language").expect("ran"),
            None
        );
        // TOML is an alias of ini in the common bundle.
        assert!(engine.highlight("a = 1", "toml").expect("ran").is_some());
    }

    #[test]
    fn no_call_enters_the_engine_once_its_time_is_out() {
        let mut engine = Engine::with_time_limit(Duration::ZERO).expect("engine");
        std::thread::sleep(Duration::from_millis(1));
        assert!(engine.out_of_time());
        let start = Instant::now();
        for _ in 0..10_000 {
            assert!(engine.katex("x", false).is_err());
            assert!(engine.highlight("x", "rust").is_err());
        }
        // Nothing was loaded or run: twenty thousand refusals take no engine time.
        assert!(
            start.elapsed() < Duration::from_secs(1),
            "{:?}",
            start.elapsed()
        );
    }
}
