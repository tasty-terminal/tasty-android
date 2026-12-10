//! Math and code of a Markdown page, drawn ahead by the bundled scripts ([`super::engine`]), so
//! the page shows them with no script of its own.
//!
//! KaTeX writes sizes and offsets as `style` attributes, which a Markdown page's policy does not
//! apply (`style-src 'self'`). Every such style becomes a class of a style sheet made for the page
//! ([`PageStyle`]), which the app answers from the page's origin. Each rule is `!important`, so it
//! still wins over KaTeX's own sheet as the attribute did.

use std::collections::{HashMap, HashSet};
use std::time::Duration;

use ammonia::Builder;

use super::dom;
use super::engine::{Engine, TIME_LIMIT};
use super::rcdom::Handle;

/// The engine of one page, made the first time the page needs it, and whether some math or code
/// of the page was left as its source because the engine had no time left or did not start.
pub(crate) struct Scripts {
    engine: Option<Option<Engine>>,
    time_limit: Duration,
    incomplete: bool,
}

impl Default for Scripts {
    fn default() -> Self {
        Self::with_time_limit(TIME_LIMIT)
    }
}

impl Scripts {
    /// The scripts of a page whose math and code may take `limit` in all.
    pub(crate) fn with_time_limit(limit: Duration) -> Self {
        Scripts {
            engine: None,
            time_limit: limit,
            incomplete: false,
        }
    }

    /// The engine, or None when it did not start or its time is out: what is left of the page
    /// then keeps its source.
    fn engine(&mut self) -> Option<&mut Engine> {
        let limit = self.time_limit;
        match self
            .engine
            .get_or_insert_with(|| Engine::with_time_limit(limit).ok())
        {
            Some(engine) if !engine.out_of_time() => Some(engine),
            _ => {
                self.incomplete = true;
                None
            }
        }
    }

    /// Whether some math or code of the page was left undrawn.
    pub(crate) fn incomplete(&self) -> bool {
        self.incomplete
    }
}

/// The style sheet made for one page: one class per distinct style KaTeX wrote.
#[derive(Default)]
pub(crate) struct PageStyle {
    classes: HashMap<String, usize>,
    css: String,
}

impl PageStyle {
    /// The class for `style`, or None when the style is not one the sheet takes.
    fn class_of(&mut self, style: &str) -> Option<String> {
        let declarations = declarations(style)?;
        if declarations.is_empty() {
            return Some(String::new());
        }
        let key = declarations.join(";");
        let next = self.classes.len();
        let n = *self.classes.entry(key.clone()).or_insert(next);
        if n == next {
            self.css.push_str(&format!(".{CLASS_PREFIX}{n}{{"));
            for declaration in &declarations {
                self.css.push_str(declaration);
                self.css.push_str(" !important;");
            }
            self.css.push_str("}\n");
        }
        Some(format!("{CLASS_PREFIX}{n}"))
    }

    pub(crate) fn into_css(self) -> String {
        self.css
    }
}

/// The start of every class [`PageStyle`] makes.
const CLASS_PREFIX: &str = "tasty-k";

/// The CSS functions a style may use; any other (`url`, `image-set`, `attr`, `var`…) refuses it.
const FUNCTIONS: &[&str] = &["calc", "rgb", "rgba", "hsl", "hsla", "min", "max"];

/// The declarations of a `style` attribute, each `name:value` with no space around, when every
/// one is a plain property and a value of numbers, words, colours and the functions above. None
/// when any is not: such a style is dropped, not passed on.
fn declarations(style: &str) -> Option<Vec<String>> {
    let mut out = Vec::new();
    for declaration in style.split(';') {
        let declaration = declaration.trim();
        if declaration.is_empty() {
            continue;
        }
        let (name, value) = declaration.split_once(':')?;
        let (name, value) = (name.trim(), value.trim());
        if name.is_empty()
            || !name.chars().all(|c| c.is_ascii_lowercase() || c == '-')
            || value.is_empty()
            || !value
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || " .,%#()+-*/".contains(c))
        {
            return None;
        }
        let mut word = String::new();
        for c in value.chars() {
            if c == '(' {
                if !FUNCTIONS.contains(&word.to_ascii_lowercase().as_str()) {
                    return None;
                }
                word.clear();
            } else if c.is_ascii_alphanumeric() || c == '-' {
                word.push(c);
            } else {
                word.clear();
            }
        }
        out.push(format!("{name}:{value}"));
    }
    Some(out)
}

/// KaTeX's output through its own allow list: its HTML spans, its MathML, the SVG of its
/// stretchy marks; class, style and the MathML and SVG attributes; no link, no URL.
fn clean_katex(html: &str) -> String {
    const TAGS: &[&str] = &[
        "span",
        "svg",
        "path",
        "line",
        "rect",
        "g",
        "math",
        "semantics",
        "annotation",
        "mrow",
        "mi",
        "mo",
        "mn",
        "ms",
        "mtext",
        "mspace",
        "msup",
        "msub",
        "msubsup",
        "mfrac",
        "msqrt",
        "mroot",
        "mover",
        "munder",
        "munderover",
        "mtable",
        "mtr",
        "mtd",
        "mlabeledtr",
        "mpadded",
        "mphantom",
        "menclose",
        "mstyle",
        "merror",
    ];
    const ATTRIBUTES: &[&str] = &[
        "class",
        "style",
        "aria-hidden",
        "xmlns",
        "display",
        "encoding",
        "mathvariant",
        "mathcolor",
        "mathbackground",
        "stretchy",
        "fence",
        "separator",
        "lspace",
        "rspace",
        "accent",
        "accentunder",
        "linethickness",
        "columnalign",
        "rowalign",
        "rowspacing",
        "columnspacing",
        "columnlines",
        "rowlines",
        "frame",
        "framespacing",
        "equalrows",
        "equalcolumns",
        "width",
        "height",
        "depth",
        "voffset",
        "notation",
        "scriptlevel",
        "displaystyle",
        "minsize",
        "maxsize",
        "movablelimits",
        "symmetric",
        "largeop",
        "viewBox",
        "preserveAspectRatio",
        "d",
        "x",
        "y",
        "x1",
        "y1",
        "x2",
        "y2",
        "stroke-width",
        "fill",
        "stroke",
    ];
    let mut builder = Builder::empty();
    builder
        .tags(TAGS.iter().copied().collect())
        .tag_attributes(HashMap::new())
        .generic_attributes(ATTRIBUTES.iter().copied().collect::<HashSet<_>>())
        .url_schemes(HashSet::new())
        .link_rel(None)
        .strip_comments(true);
    builder.clean(html).to_string()
}

/// Turns every `style` attribute under `nodes` into a class of `sheet`.
fn styles_to_classes(nodes: &[Handle], sheet: &mut PageStyle) {
    let holder = dom::html_element("span", &[], None);
    dom::set_children(&holder, nodes.to_vec());
    for node in dom::elements(&holder) {
        let Some(style) = dom::attr(&node, "style") else {
            continue;
        };
        dom::retain_attrs(&node, |a| &*a.name.local != "style");
        match sheet.class_of(&style) {
            Some(class) if !class.is_empty() => {
                let classes = match dom::attr(&node, "class") {
                    Some(old) if !old.is_empty() => format!("{old} {class}"),
                    _ => class,
                };
                dom::set_attr(&node, "class", &classes);
            }
            _ => {}
        }
    }
    dom::set_children(&holder, Vec::new());
}

/// Draws every math span of the page (`math-inline`, `math-display`, as Markdown writes them)
/// with KaTeX. A formula the engine cannot draw keeps its source; once the engine's time is out,
/// so does every formula after it.
pub(crate) fn draw_math(root: &Handle, scripts: &mut Scripts, sheet: &mut PageStyle) {
    for node in dom::elements(root) {
        if !dom::is_html(&node, "span") {
            continue;
        }
        let class = dom::attr(&node, "class").unwrap_or_default();
        let classes: Vec<&str> = class.split_ascii_whitespace().collect();
        let display = classes.contains(&"math-display");
        if !display && !classes.contains(&"math-inline") {
            continue;
        }
        let tex = dom::text_content(&node);
        let Some(engine) = scripts.engine() else {
            return;
        };
        let drawn = engine.katex(&tex, display);
        let late = engine.out_of_time();
        let html = match drawn {
            Ok(html) => html,
            Err(_) if late => {
                scripts.incomplete = true;
                return;
            }
            Err(_) => continue,
        };
        let nodes = dom::fragment_nodes(&clean_katex(&html));
        styles_to_classes(&nodes, sheet);
        dom::set_children(&node, nodes);
    }
}

/// highlight.js's output through its own allow list: `span`s with a class, and text.
fn clean_highlight(html: &str) -> String {
    let mut attributes = HashMap::new();
    attributes.insert("span", HashSet::from(["class"]));
    let mut builder = Builder::empty();
    builder
        .tags(HashSet::from(["span"]))
        .tag_attributes(attributes)
        .generic_attributes(HashSet::new())
        .url_schemes(HashSet::new())
        .link_rel(None)
        .strip_comments(true);
    builder.clean(html).to_string()
}

/// The language of a code block's class, as the desktop viewer's script reads it: the first
/// `language-<name>` with a name in `[A-Za-z0-9_+-]`.
fn language_of(class: &str) -> Option<&str> {
    const PREFIX: &str = "language-";
    let mut rest = class;
    while let Some(pos) = rest.find(PREFIX) {
        rest = &rest[pos + PREFIX.len()..];
        let len = rest
            .bytes()
            .take_while(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'+' | b'-'))
            .count();
        if len > 0 {
            return Some(&rest[..len]);
        }
    }
    None
}

/// Highlights every code block of the page whose language highlight.js knows, but diagrams,
/// as the desktop viewer does. Once the engine's time is out, the blocks left keep their text. The code element gets the class `hljs`, as highlight.js gives it.
pub(crate) fn highlight_code(root: &Handle, scripts: &mut Scripts) {
    for node in dom::elements(root) {
        if !dom::is_html(&node, "code") {
            continue;
        }
        let Some(class) = dom::attr(&node, "class") else {
            continue;
        };
        let Some(language) = language_of(&class) else {
            continue;
        };
        if language.eq_ignore_ascii_case("mermaid") || !super::parent_is_pre(&node) {
            continue;
        }
        let code = dom::text_content(&node);
        let Some(engine) = scripts.engine() else {
            return;
        };
        let highlighted = engine.highlight(&code, language);
        let late = engine.out_of_time();
        let html = match highlighted {
            Ok(Some(html)) => html,
            Err(_) if late => {
                scripts.incomplete = true;
                return;
            }
            _ => continue,
        };
        dom::set_children(&node, dom::fragment_nodes(&clean_highlight(&html)));
        dom::set_attr(&node, "class", &format!("{class} hljs"));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_plain_styles_become_classes() {
        let mut sheet = PageStyle::default();
        assert_eq!(
            sheet.class_of("height:0.8141em;").as_deref(),
            Some("tasty-k0")
        );
        assert_eq!(
            sheet.class_of("height: 0.8141em").as_deref(),
            Some("tasty-k0")
        );
        assert_eq!(
            sheet
                .class_of("top:-3.063em;margin-right:0.05em;")
                .as_deref(),
            Some("tasty-k1")
        );
        assert_eq!(
            sheet.class_of("color:#ff0000;").as_deref(),
            Some("tasty-k2")
        );
        assert_eq!(
            sheet.class_of("width:calc(100% - 2px)").as_deref(),
            Some("tasty-k3")
        );
        for refused in [
            "background:url(https://away.example/)",
            "background:image-set(x)",
            "content:attr(x)",
            "color:var(--x)",
            "x:y}body{color:red",
            "a:\\75rl(x)",
            "a:'x'",
            "a",
            "a:b;c",
        ] {
            assert_eq!(sheet.class_of(refused), None, "{refused}");
        }
        assert_eq!(
            sheet.into_css(),
            ".tasty-k0{height:0.8141em !important;}\n\
             .tasty-k1{top:-3.063em !important;margin-right:0.05em !important;}\n\
             .tasty-k2{color:#ff0000 !important;}\n\
             .tasty-k3{width:calc(100% - 2px) !important;}\n"
        );
    }

    #[test]
    fn languages_are_read_as_the_desktop_reads_them() {
        assert_eq!(language_of("language-rust"), Some("rust"));
        assert_eq!(language_of("x language- language-c++ y"), Some("c++"));
        assert_eq!(language_of("lang-rust"), None);
    }
}
