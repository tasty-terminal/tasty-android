//! Runs the bundled KaTeX in an embedded JavaScript engine (QuickJS), outside any WebView.
//!
//! The engine has no network, DOM or file access: it only evaluates the bundled script and the
//! calls made here, so a remote document's text reaches it only as a string argument.

use rquickjs::{Context, Function, Object, Runtime};

/// KaTeX 0.18.4 (`katex.min.js`), the same file as the desktop Markdown viewer bundles.
const KATEX_JS: &str = include_str!("js/katex.min.js");

/// Heap limit of one engine. KaTeX and one document's formulas stay far below it.
const MEMORY_LIMIT: usize = 64 * 1024 * 1024;

/// Stack limit of one engine, below the stack of the thread it runs on.
const STACK_LIMIT: usize = 256 * 1024;

/// Why the engine could not render.
#[derive(Debug)]
pub(crate) struct EngineError(pub(crate) String);

impl From<rquickjs::Error> for EngineError {
    fn from(error: rquickjs::Error) -> Self {
        EngineError(error.to_string())
    }
}

/// One engine with KaTeX loaded.
pub(crate) struct MathEngine {
    // Dropped after the context: the context belongs to this runtime.
    context: Context,
    _runtime: Runtime,
}

impl MathEngine {
    pub(crate) fn new() -> Result<Self, EngineError> {
        let runtime = Runtime::new()?;
        runtime.set_memory_limit(MEMORY_LIMIT);
        runtime.set_max_stack_size(STACK_LIMIT);
        let context = Context::full(&runtime)?;
        context.with(|ctx| ctx.eval::<(), _>(KATEX_JS))?;
        Ok(MathEngine {
            context,
            _runtime: runtime,
        })
    }

    /// Renders one formula to KaTeX's HTML. `trust: false` keeps the commands that make links
    /// or raw HTML out; `throwOnError: false` renders a formula KaTeX cannot parse as its source
    /// in an error span instead of failing.
    pub(crate) fn render(&self, tex: &str, display: bool) -> Result<String, EngineError> {
        self.context.with(|ctx| {
            let katex: Object = ctx.globals().get("katex")?;
            let render: Function = katex.get("renderToString")?;
            let options = Object::new(ctx.clone())?;
            options.set("throwOnError", false)?;
            options.set("trust", false)?;
            options.set("displayMode", display)?;
            let html: String = render.call((tex, options))?;
            Ok(html)
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn katex_renders_a_formula() {
        let engine = MathEngine::new().expect("engine");
        let html = engine.render("x^2", false).expect("render");
        assert!(html.contains(r#"class="katex""#), "{html}");
        assert!(html.contains("msup"), "{html}");
    }

    #[test]
    fn a_formula_katex_cannot_parse_is_shown_as_an_error() {
        let engine = MathEngine::new().expect("engine");
        let html = engine.render(r"\frac{1}", true).expect("render");
        assert!(html.contains("katex-error"), "{html}");
    }
}
