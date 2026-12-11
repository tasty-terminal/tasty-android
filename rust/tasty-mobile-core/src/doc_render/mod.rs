//! Renders a remote Markdown, HTML or SVG document to the page the document viewer shows.
//!
//! A page goes through three steps. First its tree is read as written: every link gets the app's
//! link address ([`links`]) and, in Markdown, an image the frame would refuse becomes a failed
//! image box. Then the HTML goes through the allow list of its kind ([`sanitize`]). Last, the
//! cleaned tree is checked again and read for what the app needs: the ids a link can go to, and
//! the diagrams of a Markdown page, whose math and code are drawn ahead ([`math`]).
//!
//! What comes out of Markdown and HTML is the body of the page. The app puts it in its page, with
//! the app's style for Markdown (and for HTML the attributes of the document's own `html` and
//! `body`), and keeps the link table to answer a tap on `/l/<n>`. An SVG document is read as XML
//! ([`svg`]) and comes out whole, as it is or through the SVG allow list, with its links going to
//! the app either way.

mod dom;
mod engine;
mod links;
mod markdown;
mod math;
// A copy of ammonia's private tree, kept as published so that it can be compared.
#[rustfmt::skip]
#[allow(clippy::all, dead_code)]
mod rcdom;
mod sanitize;
mod svg;

use std::collections::HashSet;

use rcdom::{Handle, NodeData};

/// Why the frame refuses an image of a page, known before it asks.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum DocBlocked {
    /// An `http`, `https` or `//host` address.
    Web,
    /// Any other scheme: `data:`, `file:`, `javascript:` and the rest.
    Scheme,
    /// A path out of the document's folder: up past it, or from the root.
    Outside,
    /// A path that does not name an image the frame answers.
    Type,
}

/// What the app gives a Markdown page that it does not have itself.
#[derive(Clone, Debug, Default, PartialEq, Eq, uniffi::Record)]
pub struct MarkdownOptions {
    /// The words of the failed image box, in the app's language.
    pub image_failed_words: String,
    /// For the diagram `n` of the page (as [`DocRendered::diagrams`] lists them), the address of
    /// the image that shows it: a path of the page's origin such as `/a/diagram-0.svg`. An empty
    /// or missing address, or one that is not such a path, keeps the diagram's source in a code
    /// block.
    pub diagram_images: Vec<String>,
}

/// An attribute of an HTML document's `html` or `body` element.
#[derive(Clone, Debug, Default, PartialEq, Eq, uniffi::Record)]
pub struct DocAttribute {
    /// The attribute's name, lower case.
    pub name: String,
    /// Its value, as the allow list leaves it.
    pub value: String,
}

/// A rendered page.
#[derive(Clone, Debug, Default, PartialEq, Eq, uniffi::Record)]
pub struct DocRendered {
    /// The body of the page, sanitized.
    pub html: String,
    /// The style sheet made for a Markdown page: the sizes and offsets of its math, as classes
    /// (`tasty-k<n>`) the body uses. The app answers it from the page's origin and links it after
    /// KaTeX's own sheet. Empty when the page has no math.
    pub style: String,
    /// The links of the page as the document gives them: link `n` has the address `/l/<n>`.
    pub links: Vec<String>,
    /// The ids of the page's elements, each once, in document order: the places `#name` can go.
    pub targets: Vec<String>,
    /// The kinds of image the page asked for that the frame refuses, each once.
    pub blocked: Vec<DocBlocked>,
    /// The images a Markdown page keeps for the frame to ask for, each by its address as the
    /// document gives it (the `src` the page holds), each once, in document order: when one does
    /// not load, its failed image box shows this address. Empty for HTML and SVG.
    pub images: Vec<String>,
    /// The source of every mermaid diagram of a Markdown page, in order.
    pub diagrams: Vec<String>,
    /// For an HTML document, the attributes of its `html` element that the allow list keeps
    /// ([`ROOT_ATTRIBUTES`]): the body above holds only what is inside `body`, so the app puts
    /// these on its own page's `html`. Empty for Markdown and SVG.
    pub html_attributes: Vec<DocAttribute>,
    /// The same for the HTML document's `body` element, which the app puts on its page's `body`.
    pub body_attributes: Vec<DocAttribute>,
    /// True when some math or code of a Markdown page keeps its source, not drawn, because the
    /// page's time for them ran out or the engine did not start. The rest of the page is whole.
    pub incomplete: bool,
}

/// The attributes of an HTML document's `html` and `body` that the page keeps, once they are
/// through the HTML allow list.
const ROOT_ATTRIBUTES: &[&str] = &["id", "class", "style", "lang", "dir"];

/// Why a document cannot be rendered.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Error)]
pub enum DocRenderError {
    /// The bytes are not UTF-8 text.
    NotText,
    /// The text is not an SVG: not XML, or its root is not the SVG element.
    NotSvg,
}

impl std::fmt::Display for DocRenderError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            Self::NotText => "the document is not UTF-8 text",
            Self::NotSvg => "the document is not an SVG",
        })
    }
}

impl std::error::Error for DocRenderError {}

/// Renders a remote Markdown document (its bytes as received) to the body of its page.
#[uniffi::export]
pub fn doc_render_markdown(
    text: Vec<u8>,
    options: MarkdownOptions,
) -> Result<DocRendered, DocRenderError> {
    render_markdown(&text, &options)
}

/// Renders a remote HTML document (its bytes as received) to the body of its page.
#[uniffi::export]
pub fn doc_render_html(text: Vec<u8>) -> Result<DocRendered, DocRenderError> {
    render_html(&text)
}

/// Checks a remote SVG document (its bytes as received) and reads its ids, with its links as
/// `/l/<n>`; with `clean`, writes it again through the SVG allow list as well.
#[uniffi::export]
pub fn doc_render_svg(text: Vec<u8>, clean: bool) -> Result<DocRendered, DocRenderError> {
    render_svg(&text, clean)
}

/// A diagram the app drew (the SVG text the diagram library wrote), through the SVG allow list
/// for diagrams.
#[uniffi::export]
pub fn doc_diagram_svg_clean(svg: String) -> Result<String, DocRenderError> {
    clean_diagram_svg(&svg)
}

/// The text of a document: UTF-8, its first byte order mark taken off.
fn text_of(bytes: &[u8]) -> Result<&str, DocRenderError> {
    let text = std::str::from_utf8(bytes).map_err(|_| DocRenderError::NotText)?;
    Ok(text.strip_prefix('\u{FEFF}').unwrap_or(text))
}

/// Renders a Markdown document.
pub fn render_markdown(
    bytes: &[u8],
    options: &MarkdownOptions,
) -> Result<DocRendered, DocRenderError> {
    render_markdown_within(bytes, options, math::Scripts::default())
}

/// Renders a Markdown document with `scripts` for its math and code.
fn render_markdown_within(
    bytes: &[u8],
    options: &MarkdownOptions,
    mut scripts: math::Scripts,
) -> Result<DocRendered, DocRenderError> {
    let source = text_of(bytes)?;
    let root = dom::parse_fragment(&markdown::to_html(source));
    keep_table_alignment(&root);
    let links = links::rewrite_links(&root);
    let blocked = links::box_blocked_images(&root, &options.image_failed_words);
    let root = dom::parse_fragment(&sanitize::clean_markdown(&dom::serialize_children(&root)));
    sanitize::guard(&root);
    let images = links::image_addresses(&root);
    let diagrams = place_diagrams(&root, &options.diagram_images);
    let mut sheet = math::PageStyle::default();
    math::draw_math(&root, &mut scripts, &mut sheet);
    math::highlight_code(&root, &mut scripts);
    Ok(DocRendered {
        targets: links::targets(&root),
        html: dom::serialize_children(&root),
        style: sheet.into_css(),
        links,
        blocked,
        images,
        diagrams,
        incomplete: scripts.incomplete(),
        ..DocRendered::default()
    })
}

/// Renders an HTML document.
pub fn render_html(bytes: &[u8]) -> Result<DocRendered, DocRenderError> {
    let source = text_of(bytes)?;
    let root = dom::parse_fragment(source);
    let links = links::rewrite_links(&root);
    let root = dom::parse_fragment(&sanitize::clean_html(&dom::serialize_children(&root)));
    sanitize::guard(&root);
    let (html_attributes, body_attributes) = root_attributes(source);
    // The ids of `html` and `body` come first, as they do in the document.
    let mut targets = Vec::new();
    let mut seen = HashSet::new();
    let root_ids = [&html_attributes, &body_attributes]
        .into_iter()
        .flatten()
        .filter(|a| a.name == "id")
        .map(|a| a.value.clone());
    for id in root_ids.chain(links::targets(&root)) {
        if !id.is_empty() && seen.insert(id.clone()) {
            targets.push(id);
        }
    }
    Ok(DocRendered {
        targets,
        html: dom::serialize_children(&root),
        links,
        html_attributes,
        body_attributes,
        ..DocRendered::default()
    })
}

/// The attributes of the `html` and `body` elements of an HTML document, as the HTML allow list
/// and its checks leave them: those of [`ROOT_ATTRIBUTES`] only.
fn root_attributes(source: &str) -> (Vec<DocAttribute>, Vec<DocAttribute>) {
    let document = dom::parse_document(source);
    let html = dom::children(&document)
        .into_iter()
        .find(|n| dom::is_html(n, "html"));
    let body = html.as_ref().and_then(|h| {
        dom::children(h)
            .into_iter()
            .find(|n| dom::is_html(n, "body"))
    });
    let kept = |element: Option<Handle>| -> Vec<DocAttribute> {
        let Some(element) = element else {
            return Vec::new();
        };
        let NodeData::Element { attrs, .. } = &element.data else {
            return Vec::new();
        };
        let given: Vec<(String, String)> = attrs
            .borrow()
            .iter()
            .filter(|a| a.name.ns == html5ever::ns!() && ROOT_ATTRIBUTES.contains(&&*a.name.local))
            .map(|a| (a.name.local.to_string(), a.value.to_string()))
            .collect();
        if given.is_empty() {
            return Vec::new();
        }
        // The same allow list and checks as the body's elements, on a stand-in element.
        let pairs: Vec<(&str, &str)> = given
            .iter()
            .map(|(n, v)| (n.as_str(), v.as_str()))
            .collect();
        let holder = dom::html_element("div", &[], None);
        dom::set_children(&holder, vec![dom::html_element("div", &pairs, None)]);
        let cleaned = dom::parse_fragment(&sanitize::clean_html(&dom::serialize_children(&holder)));
        sanitize::guard(&cleaned);
        let Some(stand_in) = dom::elements(&cleaned).into_iter().next() else {
            return Vec::new();
        };
        ROOT_ATTRIBUTES
            .iter()
            .filter_map(|name| {
                dom::attr(&stand_in, name).map(|value| DocAttribute {
                    name: name.to_string(),
                    value,
                })
            })
            .collect()
    };
    (kept(html), kept(body))
}

/// Renders an SVG document. Its links go to the app as `/l/<n>`, and the text comes out as it is
/// otherwise or, with `clean`, through the SVG allow list. The targets are the ids of the
/// elements that come out.
pub fn render_svg(bytes: &[u8], clean: bool) -> Result<DocRendered, DocRenderError> {
    let source = svg::SvgSource::new(text_of(bytes)?);
    let document = svg::parse(&source).map_err(|_| DocRenderError::NotSvg)?;
    if clean {
        let cleaned = svg::clean(&document, svg::SvgUse::Document);
        return Ok(DocRendered {
            html: cleaned.svg,
            links: cleaned.links,
            targets: cleaned.targets,
            ..DocRendered::default()
        });
    }
    let (html, links) =
        svg::with_app_links(&source, &document).map_err(|_| DocRenderError::NotSvg)?;
    Ok(DocRendered {
        html,
        links,
        targets: svg::targets(&document),
        ..DocRendered::default()
    })
}

/// A diagram the app drew, through the SVG allow list for diagrams: its drawing, style and
/// labels, no link and nothing that loads.
pub fn clean_diagram_svg(svg_text: &str) -> Result<String, DocRenderError> {
    let source = svg::SvgSource::new(svg_text);
    let document = svg::parse(&source).map_err(|_| DocRenderError::NotSvg)?;
    Ok(svg::clean(&document, svg::SvgUse::Diagram).svg)
}

/// Markdown writes a table column's alignment as a `style`, which a Markdown page does not keep:
/// the same alignment as the `align` attribute.
fn keep_table_alignment(root: &Handle) {
    for node in dom::elements(root) {
        if !(dom::is_html(&node, "th") || dom::is_html(&node, "td")) {
            continue;
        }
        let align = match dom::attr(&node, "style").as_deref() {
            Some("text-align: left") => "left",
            Some("text-align: center") => "center",
            Some("text-align: right") => "right",
            _ => continue,
        };
        dom::set_attr(&node, "align", align);
    }
}

/// Whether `code` is the code element of a mermaid block: `<pre><code class="language-mermaid">`.
fn is_diagram(code: &Handle) -> bool {
    dom::is_html(code, "code")
        && dom::attr(code, "class").is_some_and(|class| {
            class
                .split_ascii_whitespace()
                .any(|c| c.eq_ignore_ascii_case("language-mermaid"))
        })
        && parent_is_pre(code)
}

fn parent_is_pre(node: &Handle) -> bool {
    dom::parent(node).is_some_and(|p| dom::is_html(&p, "pre"))
}

/// Lists the mermaid blocks of a page and puts the image of each one that has an address in its
/// place.
fn place_diagrams(root: &Handle, images: &[String]) -> Vec<String> {
    let mut sources = Vec::new();
    for code in dom::elements(root) {
        if !is_diagram(&code) {
            continue;
        }
        let n = sources.len();
        sources.push(dom::text_content(&code));
        let Some(address) = images.get(n).filter(|a| is_page_path(a)) else {
            continue;
        };
        let Some(pre) = dom::parent(&code) else {
            continue;
        };
        let image = dom::html_element("img", &[("src", address), ("alt", "")], None);
        let figure = dom::html_element("p", &[("class", "tasty-diagram")], None);
        dom::set_children(&figure, vec![image]);
        dom::replace(&pre, vec![figure]);
    }
    sources
}

/// Whether `address` is a plain path of the page's origin: `/` and then letters, digits, `-`,
/// `_`, `.` and `/`, with no `.` or `..` part.
fn is_page_path(address: &str) -> bool {
    let Some(rest) = address.strip_prefix('/') else {
        return false;
    };
    !rest.is_empty()
        && rest
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | '.' | '/'))
        && rest
            .split('/')
            .all(|part| !part.is_empty() && part != "." && part != "..")
}

#[cfg(test)]
mod tests;
