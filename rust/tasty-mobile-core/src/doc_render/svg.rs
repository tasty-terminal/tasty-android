//! SVG: whether a document is one, its links, and an allow list that writes an SVG again with
//! only the drawing in it.
//!
//! A document is read as XML without its entities: their declarations and references are taken
//! out before the XML is read, so none is expanded, and what comes out has no document type.
//! Every link of a document goes to the app as `/l/<n>`, whether or not the document goes through
//! the allow list.
//!
//! The allow list keeps SVG elements that draw and their presentation attributes. It drops
//! scripts, event attributes, animations (they can change an address after the check), and any
//! address that is not inside the page: a reference to an element of the same SVG (`#id`, and
//! `url(#id)` in CSS) stays, and for a document a relative image path stays too. In CSS (a
//! `<style>`, a `style` attribute, a paint or reference attribute) every other `url()`, every
//! function that loads an image of its own, and `@import` go. A diagram keeps its `<style>` and
//! the HTML labels of its `foreignObject`, which the diagram library writes; a document keeps
//! neither.

use std::collections::HashSet;
use std::ops::Range;

use roxmltree::{Document, Node, ParsingOptions};

use super::links;

const SVG_NS: &str = "http://www.w3.org/2000/svg";
const XLINK_NS: &str = "http://www.w3.org/1999/xlink";
const XHTML_NS: &str = "http://www.w3.org/1999/xhtml";
const XML_NS: &str = "http://www.w3.org/XML/1998/namespace";

/// The most nodes an SVG may have: a guard on memory, far above a drawing's.
const NODES_LIMIT: u32 = 1_000_000;

/// The most elements deep an SVG may go before the rest is left out.
const DEPTH_LIMIT: usize = 512;

/// Whose SVG the allow list writes.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum SvgUse {
    /// An SVG document of the remote: its links go to the app, its relative images stay.
    Document,
    /// A diagram the app drew, shown as an image in a Markdown page.
    Diagram,
}

/// Why a text is not an SVG.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct NotSvg;

/// The text of an SVG without entity syntax, the only text [`parse`] reads.
///
/// The XML reader has no option to leave entities unexpanded (`roxmltree` 0.21 offers
/// `allow_dtd`, `nodes_limit` and `entity_resolver`), so the syntax is taken out before it reads:
/// every `<!ENTITY …>` declaration, and every entity reference but XML's own five (`&lt;`,
/// `&gt;`, `&amp;`, `&quot;`, `&apos;`) and the character references (`&#…;`). Those stay: they
/// are how XML writes `<` and `&`. An `&` that starts no reference is written `&amp;`. What is
/// left has no reference to a declared entity, so the reader expands nothing.
pub(crate) struct SvgSource(String);

impl SvgSource {
    pub(crate) fn new(text: &str) -> Self {
        SvgSource(without_references(&without_declarations(text)))
    }

    pub(crate) fn as_str(&self) -> &str {
        &self.0
    }
}

/// `text` without its `<!ENTITY …>` declarations, wherever they stand: each runs to the first
/// `>` outside its quoted strings, or to the end of the text.
fn without_declarations(text: &str) -> String {
    const DECLARATION: &str = "<!ENTITY";
    let mut out = String::with_capacity(text.len());
    let mut at = 0;
    while let Some(found) = text[at..].find(DECLARATION) {
        let start = at + found;
        out.push_str(&text[at..start]);
        let mut quote = None;
        let mut end = text.len();
        for (i, byte) in text.as_bytes()[start + DECLARATION.len()..]
            .iter()
            .enumerate()
        {
            match (quote, byte) {
                (Some(q), b) if q == *b => quote = None,
                (Some(_), _) => {}
                (None, b'"' | b'\'') => quote = Some(*byte),
                (None, b'>') => {
                    end = start + DECLARATION.len() + i + 1;
                    break;
                }
                (None, _) => {}
            }
        }
        at = end;
    }
    out.push_str(&text[at..]);
    out
}

/// `text` without its entity references, XML's own and the character references aside. Every
/// `&` left starts one of those, followed by the text it had, so taking a reference out never
/// makes a new one.
fn without_references(text: &str) -> String {
    const OWN: [&str; 5] = ["lt;", "gt;", "amp;", "quot;", "apos;"];
    let mut out = String::with_capacity(text.len());
    let mut rest = text;
    while let Some(found) = rest.find('&') {
        out.push_str(&rest[..found]);
        let after = &rest[found + 1..];
        if let Some(number) = after.strip_prefix('#') {
            out.push_str("&#");
            rest = number;
        } else if let Some(own) = OWN.iter().find(|own| after.starts_with(*own)) {
            out.push('&');
            out.push_str(own);
            rest = &after[own.len()..];
        } else {
            let name = after.find(ends_name).unwrap_or(after.len());
            if name > 0 && after[name..].starts_with(';') {
                rest = &after[name + 1..];
            } else {
                out.push_str("&amp;");
                rest = after;
            }
        }
    }
    out.push_str(rest);
    out
}

/// Whether `c` ends an entity name: white space, a quote, or a mark no XML name holds.
fn ends_name(c: char) -> bool {
    matches!(
        c,
        ' ' | '\t' | '\r' | '\n' | '"' | '\'' | '<' | '>' | '&' | ';' | '[' | ']' | '!' | '/' | '='
    )
}

/// Reads `source` as XML whose root is the SVG element.
pub(crate) fn parse(source: &SvgSource) -> Result<Document<'_>, NotSvg> {
    let options = ParsingOptions {
        allow_dtd: true,
        nodes_limit: NODES_LIMIT,
        ..ParsingOptions::default()
    };
    let document = Document::parse_with_options(source.as_str(), options).map_err(|_| NotSvg)?;
    let root = document.root_element();
    if root.tag_name().namespace() == Some(SVG_NS) && root.tag_name().name() == "svg" {
        Ok(document)
    } else {
        Err(NotSvg)
    }
}

/// The ids of an SVG's elements, each once, in document order.
pub(crate) fn targets(document: &Document) -> Vec<String> {
    let mut ids = Vec::new();
    let mut seen = HashSet::new();
    for node in document.descendants().filter(Node::is_element) {
        if let Some(id) = node.attribute("id")
            && !id.is_empty()
            && seen.insert(id)
        {
            ids.push(id.to_string());
        }
    }
    ids
}

/// The link of an element, as the document gives it: its `href`, or its `xlink:href` when it has
/// no `href`.
fn link_of<'a>(node: Node<'a, '_>) -> Option<&'a str> {
    node.attribute("href")
        .or_else(|| node.attribute((XLINK_NS, "href")))
}

/// The root element of `source`, the text `document` was read from, with every link given the
/// app's link address, and the links as the document gives them. What stands before the root
/// (the XML declaration, the document type, comments and instructions) is left out. A link is an
/// SVG or XHTML `a` or an XHTML `area` with `href` or `xlink:href`; an element with both is one
/// link, written in both.
pub(crate) fn with_app_links(
    source: &SvgSource,
    document: &Document,
) -> Result<(String, Vec<String>), NotSvg> {
    let text = source.as_str();
    let mut links = Vec::new();
    // The text of each link attribute, and the link it gets.
    let mut edits: Vec<(Range<usize>, usize)> = Vec::new();
    for node in document.descendants().filter(Node::is_element) {
        let tag = node.tag_name();
        let is_link = matches!(
            (tag.namespace(), tag.name()),
            (Some(SVG_NS), "a") | (Some(XHTML_NS), "a" | "area")
        );
        let Some(link) = link_of(node).filter(|_| is_link) else {
            continue;
        };
        let hrefs: Vec<Range<usize>> = node
            .attributes()
            .filter(|a| a.name() == "href" && matches!(a.namespace(), None | Some(XLINK_NS)))
            .map(|a| a.range_value())
            .collect();
        links.push(link.to_string());
        let n = links.len() - 1;
        edits.extend(hrefs.into_iter().map(|range| (range, n)));
    }
    edits.sort_by_key(|(range, _)| range.start);
    let bytes = text.as_bytes();
    let mut out = String::with_capacity(text.len());
    let mut at = document.root_element().range().start;
    for (range, n) in edits {
        let quoted = range.start > at
            && range.end < bytes.len()
            && matches!(bytes[range.start - 1], b'"' | b'\'')
            && bytes[range.end] == bytes[range.start - 1];
        if !quoted {
            return Err(NotSvg);
        }
        out.push_str(&text[at..range.start]);
        out.push_str(&links::link_address(n));
        at = range.end;
    }
    out.push_str(&text[at..]);
    Ok((out, links))
}

/// Elements that draw, group, define or describe.
const SVG_ELEMENTS: &[&str] = &[
    "svg",
    "g",
    "defs",
    "symbol",
    "use",
    "switch",
    "path",
    "rect",
    "circle",
    "ellipse",
    "line",
    "polyline",
    "polygon",
    "text",
    "tspan",
    "textPath",
    "image",
    "a",
    "title",
    "desc",
    "linearGradient",
    "radialGradient",
    "stop",
    "pattern",
    "clipPath",
    "mask",
    "marker",
    "filter",
    "feBlend",
    "feColorMatrix",
    "feComponentTransfer",
    "feComposite",
    "feConvolveMatrix",
    "feDiffuseLighting",
    "feDisplacementMap",
    "feDistantLight",
    "feDropShadow",
    "feFlood",
    "feFuncA",
    "feFuncB",
    "feFuncG",
    "feFuncR",
    "feGaussianBlur",
    "feMerge",
    "feMergeNode",
    "feMorphology",
    "feOffset",
    "fePointLight",
    "feSpecularLighting",
    "feSpotLight",
    "feTile",
    "feTurbulence",
];

/// The HTML a diagram's `foreignObject` labels may hold.
const LABEL_ELEMENTS: &[&str] = &[
    "div", "span", "p", "br", "b", "i", "em", "strong", "code", "sub", "sup", "small",
];

/// Attributes of geometry, paint, text and filters.
const SVG_ATTRIBUTES: &[&str] = &[
    "id",
    "class",
    "style",
    "lang",
    "viewBox",
    "preserveAspectRatio",
    "width",
    "height",
    "x",
    "y",
    "x1",
    "y1",
    "x2",
    "y2",
    "cx",
    "cy",
    "r",
    "rx",
    "ry",
    "fx",
    "fy",
    "fr",
    "d",
    "points",
    "pathLength",
    "transform",
    "transform-origin",
    "version",
    "baseProfile",
    "fill",
    "fill-opacity",
    "fill-rule",
    "clip-rule",
    "clip-path",
    "clip",
    "mask",
    "opacity",
    "stroke",
    "stroke-width",
    "stroke-opacity",
    "stroke-linecap",
    "stroke-linejoin",
    "stroke-dasharray",
    "stroke-dashoffset",
    "stroke-miterlimit",
    "color",
    "display",
    "visibility",
    "overflow",
    "vector-effect",
    "paint-order",
    "shape-rendering",
    "text-rendering",
    "image-rendering",
    "color-interpolation",
    "color-interpolation-filters",
    "font",
    "font-family",
    "font-size",
    "font-size-adjust",
    "font-stretch",
    "font-style",
    "font-variant",
    "font-weight",
    "text-anchor",
    "text-decoration",
    "dominant-baseline",
    "alignment-baseline",
    "baseline-shift",
    "letter-spacing",
    "word-spacing",
    "writing-mode",
    "direction",
    "unicode-bidi",
    "dx",
    "dy",
    "rotate",
    "textLength",
    "lengthAdjust",
    "startOffset",
    "method",
    "spacing",
    "side",
    "offset",
    "stop-color",
    "stop-opacity",
    "gradientUnits",
    "gradientTransform",
    "spreadMethod",
    "patternUnits",
    "patternContentUnits",
    "patternTransform",
    "clipPathUnits",
    "maskUnits",
    "maskContentUnits",
    "marker-start",
    "marker-mid",
    "marker-end",
    "markerWidth",
    "markerHeight",
    "refX",
    "refY",
    "orient",
    "markerUnits",
    "filter",
    "filterUnits",
    "primitiveUnits",
    "in",
    "in2",
    "result",
    "stdDeviation",
    "mode",
    "values",
    "type",
    "operator",
    "k1",
    "k2",
    "k3",
    "k4",
    "tableValues",
    "slope",
    "intercept",
    "amplitude",
    "exponent",
    "flood-color",
    "flood-opacity",
    "lighting-color",
    "kernelMatrix",
    "order",
    "divisor",
    "bias",
    "targetX",
    "targetY",
    "edgeMode",
    "preserveAlpha",
    "surfaceScale",
    "diffuseConstant",
    "specularConstant",
    "specularExponent",
    "kernelUnitLength",
    "azimuth",
    "elevation",
    "z",
    "pointsAtX",
    "pointsAtY",
    "pointsAtZ",
    "limitingConeAngle",
    "scale",
    "xChannelSelector",
    "yChannelSelector",
    "radius",
    "baseFrequency",
    "numOctaves",
    "seed",
    "stitchTiles",
    "requiredFeatures",
    "systemLanguage",
    "role",
    "aria-label",
    "aria-hidden",
];

/// Attributes whose value is CSS that may hold a `url()`: `style`, and the paint and reference
/// properties.
const CSS_ATTRIBUTES: &[&str] = &[
    "style",
    "fill",
    "stroke",
    "filter",
    "mask",
    "clip-path",
    "marker-start",
    "marker-mid",
    "marker-end",
];

/// CSS functions that load an image from an address of their own, `url()` aside.
const LOADING_FUNCTIONS: &[&str] = &[
    "image-set",
    "-webkit-image-set",
    "image",
    "cross-fade",
    "-webkit-cross-fade",
    "element",
    "-moz-element",
    "src",
];

/// An SVG written again by the allow list.
pub(crate) struct Cleaned {
    pub(crate) svg: String,
    /// The links as the document gives them: link `n` has the address `/l/<n>`.
    pub(crate) links: Vec<String>,
    /// The ids of the elements written, each once, in document order.
    pub(crate) targets: Vec<String>,
}

/// Writes `document` again with only what the allow list keeps for `purpose`. For a document,
/// every link gets the app's link address.
pub(crate) fn clean(document: &Document, purpose: SvgUse) -> Cleaned {
    let mut out = String::new();
    let mut links = Vec::new();
    let mut targets = Vec::new();
    let mut ids = HashSet::new();
    let mut uses_xlink = false;
    // Elements to write, with their depth; None closes the element opened at that depth.
    enum Step<'a, 'input> {
        Open(Node<'a, 'input>, usize),
        Close(String),
    }
    let mut stack = vec![Step::Open(document.root_element(), 0)];
    while let Some(step) = stack.pop() {
        let (node, depth) = match step {
            Step::Close(name) => {
                out.push_str("</");
                out.push_str(&name);
                out.push('>');
                continue;
            }
            Step::Open(node, depth) => (node, depth),
        };
        if node.is_text() {
            push_text(&mut out, node.text().unwrap_or(""));
            continue;
        }
        if !node.is_element() || depth > DEPTH_LIMIT {
            continue;
        }
        let tag = node.tag_name();
        let namespace = tag.namespace().unwrap_or("");
        let local = tag.name();
        let in_label = purpose == SvgUse::Diagram && within_foreign_object(node);
        let kept_as = if namespace == SVG_NS && SVG_ELEMENTS.contains(&local) {
            Some(Kept::Svg)
        } else if namespace == SVG_NS && local == "style" && purpose == SvgUse::Diagram {
            Some(Kept::Style)
        } else if namespace == SVG_NS && local == "foreignObject" && purpose == SvgUse::Diagram {
            Some(Kept::Svg)
        } else if namespace == XHTML_NS && in_label && LABEL_ELEMENTS.contains(&local) {
            Some(Kept::Label)
        } else {
            None
        };
        let Some(kept_as) = kept_as else {
            continue;
        };
        // A diagram's links lead nowhere: their content stays, the link does not.
        if local == "a" && purpose == SvgUse::Diagram {
            for child in node.children().collect::<Vec<_>>().into_iter().rev() {
                stack.push(Step::Open(child, depth + 1));
            }
            continue;
        }
        let name = match kept_as {
            Kept::Svg | Kept::Style => local.to_string(),
            Kept::Label => local.to_ascii_lowercase(),
        };
        out.push('<');
        out.push_str(&name);
        if depth == 0 {
            out.push_str(&format!(r#" xmlns="{SVG_NS}""#));
        }
        if kept_as == Kept::Label && !within_label(node) {
            out.push_str(&format!(r#" xmlns="{XHTML_NS}""#));
        }
        // A link (only a document's are left here) is one, `href` before `xlink:href`.
        if local == "a"
            && let Some(link) = link_of(node)
        {
            out.push_str(&format!(r#" href="{}""#, links::link_address(links.len())));
            links.push(link.to_string());
        }
        for attribute in node.attributes() {
            let attr_ns = attribute.namespace();
            let attr_name = attribute.name();
            let value = attribute.value();
            let written = match (attr_ns, attr_name) {
                (None, "href") | (Some(XLINK_NS), "href") if local == "a" => None,
                (None, "href") | (Some(XLINK_NS), "href") => match address(local, value, purpose) {
                    Some(kept) => {
                        uses_xlink |= attr_ns.is_some();
                        Some((
                            if attr_ns.is_some() {
                                "xlink:href"
                            } else {
                                "href"
                            },
                            kept,
                        ))
                    }
                    None => None,
                },
                (Some(XML_NS), "space" | "lang") => Some((attr_name, value.to_string())),
                (None, "class") if kept_as == Kept::Label => Some(("class", value.to_string())),
                (None, n) if kept_as != Kept::Label && SVG_ATTRIBUTES.contains(&n) => {
                    Some((n, value.to_string()))
                }
                (None, "style") => Some(("style", value.to_string())),
                _ => None,
            };
            let written = written.map(|(name, value)| {
                if attr_ns.is_none() && CSS_ATTRIBUTES.contains(&name) {
                    (name, clean_css(&value))
                } else {
                    (name, value)
                }
            });
            if let Some((name, id)) = &written
                && *name == "id"
                && attr_ns.is_none()
                && !id.is_empty()
                && ids.insert(id.clone())
            {
                targets.push(id.clone());
            }
            if let Some((written_name, written_value)) = written {
                let written_name = match (attr_ns, written_name) {
                    (Some(XML_NS), n) => format!("xml:{n}"),
                    (_, n) => n.to_string(),
                };
                out.push(' ');
                out.push_str(&written_name);
                out.push_str("=\"");
                push_attribute(&mut out, &written_value);
                out.push('"');
            }
        }
        if depth == 0 {
            // Filled in below once the whole SVG is written.
            out.push_str(XLINK_MARK);
        }
        out.push('>');
        if kept_as == Kept::Style {
            push_text(
                &mut out,
                &clean_css(node.text().unwrap_or_default()).replace('<', ""),
            );
            out.push_str("</style>");
            continue;
        }
        stack.push(Step::Close(name));
        for child in node.children().collect::<Vec<_>>().into_iter().rev() {
            stack.push(Step::Open(child, depth + 1));
        }
    }
    let xlink = if uses_xlink {
        format!(r#" xmlns:xlink="{XLINK_NS}""#)
    } else {
        String::new()
    };
    Cleaned {
        svg: out.replacen(XLINK_MARK, &xlink, 1),
        links,
        targets,
    }
}

/// A mark no attribute value can hold (values are escaped), where the root's xlink namespace goes.
const XLINK_MARK: &str = "\u{0}xlink\u{0}";

#[derive(Clone, Copy, PartialEq, Eq)]
enum Kept {
    Svg,
    Style,
    Label,
}

fn within_foreign_object(node: Node) -> bool {
    node.ancestors()
        .skip(1)
        .any(|a| a.tag_name().namespace() == Some(SVG_NS) && a.tag_name().name() == "foreignObject")
}

fn within_label(node: Node) -> bool {
    node.parent_element()
        .is_some_and(|p| p.tag_name().namespace() == Some(XHTML_NS))
}

/// What an `href` of element `local` (not a link) becomes, read as the URL parser reads it
/// ([`links::url_normalized`]): an image or `use` keeps a reference inside the SVG, and for a
/// document an image keeps a relative path; anything else goes.
fn address(local: &str, value: &str, purpose: SvgUse) -> Option<String> {
    let url = links::url_normalized(value);
    if url.starts_with('#') {
        return Some(url);
    }
    let relative = !url.is_empty() && !url.starts_with('/') && links::scheme_of(&url).is_none();
    (purpose == SvgUse::Document && relative && local == "image").then_some(url)
}

/// CSS with nothing left in it that loads: every `url()` but one to an element of the same SVG
/// (`url(#id)`) and every function that loads an image of its own become `none`, and `@import`
/// rules go. Escapes, which could spell any of these (`\75 rl(`), are taken out first.
fn clean_css(css: &str) -> String {
    let chars: Vec<char> = css.chars().filter(|&c| c != '\\').collect();
    let mut out = String::with_capacity(css.len());
    let mut i = 0;
    while i < chars.len() {
        let c = chars[i];
        if c == '"' || c == '\'' {
            let end = quoted_end(&chars, i);
            out.extend(&chars[i..end]);
            i = end;
        } else if c == '@' && word_at(&chars, i + 1).eq_ignore_ascii_case("import") {
            i = statement_end(&chars, i);
        } else if is_word_char(c) {
            let word = word_at(&chars, i);
            let after = i + word.chars().count();
            let lower = word.to_ascii_lowercase();
            if chars.get(after) == Some(&'(')
                && (lower == "url" || LOADING_FUNCTIONS.contains(&lower.as_str()))
            {
                let close = call_end(&chars, after);
                let inner: String = chars[after + 1..close.min(chars.len())].iter().collect();
                match unquoted(inner.trim()).filter(|t| lower == "url" && is_fragment(t)) {
                    Some(target) => {
                        out.push_str("url(");
                        out.push_str(target);
                        out.push(')');
                    }
                    None => out.push_str("none"),
                }
                i = close + 1;
            } else {
                out.push_str(&word);
                i = after;
            }
        } else {
            out.push(c);
            i += 1;
        }
    }
    out
}

fn is_word_char(c: char) -> bool {
    c.is_ascii_alphanumeric() || matches!(c, '-' | '_') || !c.is_ascii()
}

/// The name that starts at `i`: letters, digits, `-`, `_` and any character beyond ASCII.
fn word_at(chars: &[char], i: usize) -> String {
    chars
        .iter()
        .skip(i)
        .take_while(|&&c| is_word_char(c))
        .collect()
}

/// The index after the string that starts with the quote at `i`, or the end.
fn quoted_end(chars: &[char], i: usize) -> usize {
    chars[i + 1..]
        .iter()
        .position(|&c| c == chars[i])
        .map_or(chars.len(), |p| i + 1 + p + 1)
}

/// The index after the `;` that ends the rule starting at `i`, or the end.
fn statement_end(chars: &[char], mut i: usize) -> usize {
    while i < chars.len() {
        match chars[i] {
            '"' | '\'' => i = quoted_end(chars, i),
            ';' => return i + 1,
            _ => i += 1,
        }
    }
    chars.len()
}

/// The index of the `)` that closes the call whose `(` is at `open`, or the end.
fn call_end(chars: &[char], open: usize) -> usize {
    let mut depth = 0usize;
    let mut i = open;
    while i < chars.len() {
        match chars[i] {
            '"' | '\'' => {
                i = quoted_end(chars, i);
                continue;
            }
            '(' => depth += 1,
            ')' => {
                depth -= 1;
                if depth == 0 {
                    return i;
                }
            }
            _ => {}
        }
        i += 1;
    }
    chars.len()
}

/// The address of a `url()`: as it stands, or inside the quotes that wrap it. None for a quote
/// that does not end where the address does.
fn unquoted(inner: &str) -> Option<&str> {
    match inner.chars().next() {
        Some(q @ ('"' | '\'')) => inner.strip_prefix(q)?.strip_suffix(q).map(str::trim),
        _ => Some(inner),
    }
}

/// Whether `target` names an element of the same SVG: `#` and an id of any characters but
/// spaces, quotes, parentheses, backslashes and controls.
fn is_fragment(target: &str) -> bool {
    target.strip_prefix('#').is_some_and(|id| {
        !id.is_empty()
            && !id.chars().any(|c| {
                c.is_whitespace() || c.is_control() || matches!(c, '"' | '\'' | '(' | ')' | '\\')
            })
    })
}

fn push_text(out: &mut String, text: &str) {
    for c in text.chars() {
        match c {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '\u{0}' => {}
            c => out.push(c),
        }
    }
}

fn push_attribute(out: &mut String, value: &str) {
    for c in value.chars() {
        match c {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '"' => out.push_str("&quot;"),
            '\u{0}' => {}
            c => out.push(c),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Whether `text` is read as an SVG.
    fn reads(text: &str) -> Result<(), NotSvg> {
        parse(&SvgSource::new(text)).map(|_| ())
    }

    fn clean_text(text: &str, purpose: SvgUse) -> (String, Vec<String>) {
        let source = SvgSource::new(text);
        let document = parse(&source).expect("an svg");
        let cleaned = clean(&document, purpose);
        (cleaned.svg, cleaned.links)
    }

    #[test]
    fn only_an_svg_root_is_an_svg() {
        assert!(reads(r#"<svg xmlns="http://www.w3.org/2000/svg"/>"#).is_ok());
        assert!(
            reads(concat!(
                r#"<?xml version="1.0"?><!DOCTYPE svg PUBLIC "-//W3C//DTD SVG 1.1//EN" "#,
                r#""http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd">"#,
                r#"<svg xmlns="http://www.w3.org/2000/svg"><rect/></svg>"#
            ))
            .is_ok()
        );
        for not in [
            "",
            "# Title",
            "<svg>no namespace</svg>",
            r#"<html xmlns="http://www.w3.org/1999/xhtml"/>"#,
            r#"<svg xmlns="http://www.w3.org/2000/svg"><rect></svg>"#,
            "\u{0}\u{1}binary",
        ] {
            assert_eq!(reads(not).err(), Some(NotSvg), "{not}");
        }
    }

    #[test]
    fn a_document_keeps_its_drawing_and_loses_what_loads_or_runs() {
        let (svg, links) = clean_text(
            concat!(
                r#"<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" viewBox="0 0 10 10" onload="alert(1)">"#,
                r#"<script>alert(1)</script><style>@import url(https://hint.example/a.css);</style>"#,
                r#"<link xmlns="http://www.w3.org/1999/xhtml" rel="preconnect" href="https://hint.example/"/>"#,
                r##"<rect id="r" width="4" height="4" fill="red" onclick="alert(1)"/><use xlink:href="#r"/>"##,
                r#"<image href="https://hint.example/i.png"/><image xlink:href="pic.png"/><image href="../up.png"/>"#,
                r#"<a href="javascript:alert(1)"><text>t</text></a><a xlink:href="other.svg"><circle r="1"/></a>"#,
                r#"<animate attributeName="href" to="javascript:alert(1)"/><set attributeName="fill" to="red"/>"#,
                r#"<foreignObject><iframe xmlns="http://www.w3.org/1999/xhtml" src="https://hint.example/"/></foreignObject>"#,
                "</svg>"
            ),
            SvgUse::Document,
        );
        for gone in [
            "alert",
            "script",
            "hint.example",
            "<style",
            "<link",
            "onload",
            "onclick",
            "animate",
            "<set",
            "foreignObject",
            "iframe",
        ] {
            assert!(!svg.contains(gone), "{gone}: {svg}");
        }
        assert!(svg.starts_with(r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 10 10" xmlns:xlink="http://www.w3.org/1999/xlink">"#), "{svg}");
        assert!(svg.contains(r##"<use xlink:href="#r">"##), "{svg}");
        assert!(svg.contains(r#"<image xlink:href="pic.png">"#), "{svg}");
        assert!(svg.contains(r#"<image href="../up.png">"#), "{svg}");
        assert!(
            svg.contains(r#"<a href="/l/0"><text>t</text></a>"#),
            "{svg}"
        );
        assert!(svg.contains(r#"<a href="/l/1">"#), "{svg}");
        assert_eq!(links, ["javascript:alert(1)", "other.svg"]);
        // What comes out is an SVG again.
        assert!(reads(&svg).is_ok(), "{svg}");
    }

    #[test]
    fn a_diagram_keeps_its_style_and_labels_and_no_link() {
        let (svg, links) = clean_text(
            concat!(
                r#"<svg xmlns="http://www.w3.org/2000/svg" width="100%" style="max-width: 200px;">"#,
                r#"<style>#m .node rect{fill:#1e1e2e;}</style>"#,
                r#"<g class="node"><rect/><foreignObject width="40" height="20"><div xmlns="http://www.w3.org/1999/xhtml" style="display: inline-block;" onclick="x"><span class="nodeLabel">A &lt;b&gt;</span><img src="https://hint.example/"/></div></foreignObject></g>"#,
                r#"<a href="https://away.example/"><text>t</text></a><image href="pic.png"/>"#,
                "</svg>"
            ),
            SvgUse::Diagram,
        );
        assert!(
            svg.contains("<style>#m .node rect{fill:#1e1e2e;}</style>"),
            "{svg}"
        );
        assert!(svg.contains(r#"<foreignObject width="40" height="20"><div xmlns="http://www.w3.org/1999/xhtml" style="display: inline-block;"><span class="nodeLabel">A &lt;b&gt;</span></div></foreignObject>"#), "{svg}");
        assert!(svg.contains("<text>t</text>"), "{svg}");
        for gone in [
            "away.example",
            "hint.example",
            "<a",
            "onclick",
            "<img",
            "pic.png",
        ] {
            assert!(!svg.contains(gone), "{gone}: {svg}");
        }
        assert!(links.is_empty());
        assert!(reads(&svg).is_ok(), "{svg}");
    }

    #[test]
    fn css_keeps_no_address_but_one_inside_the_svg() {
        let style = concat!(
            "@import url(https://away.example/a.css); @IMPORT 'https://away.example/b.css';",
            ".n{fill:url(#g);stroke:URL( 'https://away.example/s.svg#x' )}",
            ".m{background-image:image-set(\"https://away.example/c.png\" 1x)}",
            ".k{background:\\75 rl(https://away.example/e.png)}",
            ".l{content:\"url(https://away.example/in-a-string)\"}",
        );
        let source = format!(
            concat!(
                r#"<svg xmlns="http://www.w3.org/2000/svg"><style>{}</style>"#,
                r#"<rect fill="url(https://away.example/p.svg#x)" filter="url(#f)" mask="url('#m')" marker-end="url(https://away.example/m.svg)" style="fill:url(https://away.example/q.png);stroke:red"/>"#,
                r#"<foreignObject><div xmlns="http://www.w3.org/1999/xhtml" style="background:url(x.png)">l</div></foreignObject>"#,
                "</svg>"
            ),
            style
        );
        let (diagram, _) = clean_text(&source, SvgUse::Diagram);
        let (document, _) = clean_text(&source, SvgUse::Document);
        for svg in [&diagram, &document] {
            for gone in [
                "/away.example/a",
                "/away.example/b",
                "/away.example/s",
                "/away.example/c",
                "/away.example/p",
                "/away.example/m",
                "/away.example/q",
                "x.png",
                "@import",
                "@IMPORT",
                // With its escape taken out, `\75 rl(` is no function name.
                "\\",
            ] {
                assert!(!svg.contains(gone), "{gone}: {svg}");
            }
            assert!(svg.contains(r##"filter="url(#f)""##), "{svg}");
            assert!(svg.contains(r##"mask="url(#m)""##), "{svg}");
            assert!(svg.contains(r#"style="fill:none;stroke:red""#), "{svg}");
            assert!(reads(svg).is_ok(), "{svg}");
        }
        assert!(
            diagram.contains(".n{fill:url(#g);stroke:none}"),
            "{diagram}"
        );
        // A string is text, not an address.
        assert!(diagram.contains("in-a-string"), "{diagram}");
        assert!(
            diagram
                .contains(r#"<div xmlns="http://www.w3.org/1999/xhtml" style="background:none">"#),
            "{diagram}"
        );
    }

    #[test]
    fn a_reference_inside_the_svg_may_name_any_id() {
        let source = concat!(
            r##"<svg xmlns="http://www.w3.org/2000/svg"><style>.g{fill:url(#그라데이션)}.q{fill:url("#그라데이션")}</style>"##,
            r#"<linearGradient id="그라데이션"><stop offset="0"/></linearGradient>"#,
            r#"<rect fill="url(#그라데이션)" stroke="url('#그라데이션')" style="fill:url(#그라데이션)"/>"#,
            r##"<rect fill="url('#a b')" stroke="url(&quot;#a')" filter="url(#)" mask="url(#a&#9;b)"/>"##,
            r#"<rect fill="url(https://away.example/그라데이션.svg#x)"/>"#,
            "</svg>"
        );
        let (diagram, _) = clean_text(source, SvgUse::Diagram);
        let (document, _) = clean_text(source, SvgUse::Document);
        for svg in [&diagram, &document] {
            assert!(svg.contains(r#"id="그라데이션""#), "{svg}");
            for kept in [
                r#"fill="url(#그라데이션)""#,
                r#"stroke="url(#그라데이션)""#,
                r#"style="fill:url(#그라데이션)""#,
            ] {
                assert!(svg.contains(kept), "{kept}: {svg}");
            }
            // An empty id, or one with a space, a quote that does not end, or a control, is none,
            // as is the address away.
            assert_eq!(svg.matches(r#"="none""#).count(), 5, "{svg}");
            assert!(!svg.contains("away.example"), "{svg}");
        }
        assert!(
            diagram.contains(".g{fill:url(#그라데이션)}.q{fill:url(#그라데이션)}"),
            "{diagram}"
        );
    }

    /// An SVG that declares `a` as a MiB of text before the given `body` and uses it 2,000
    /// times, with `name` for `a`: two gigabytes, were it expanded.
    fn expanding(before: &str, subset: &str, name: &str) -> String {
        format!(
            r#"{before}<!DOCTYPE svg [{subset}<!ENTITY {name} "{}">]><svg xmlns="http://www.w3.org/2000/svg"><text>{}</text></svg>"#,
            "A".repeat(1024 * 1024),
            format!("&{name};").repeat(2_000)
        )
    }

    /// The text of the first element in the root of `text`.
    fn first_text(text: &str) -> Option<String> {
        let source = SvgSource::new(text);
        let document = parse(&source).expect("an svg");
        let first = document.root_element().first_element_child()?;
        first.text().map(str::to_string)
    }

    #[test]
    fn entities_are_never_expanded() {
        let svg = r#"]><svg xmlns="http://www.w3.org/2000/svg"><text>&a;&b;</text></svg>"#;
        let mut lol = String::from(r#"<!DOCTYPE svg [<!ENTITY a "lol">"#);
        for n in 1..=8 {
            lol.push_str(&format!(
                r#"<!ENTITY l{n} "{}">"#,
                format!("&l{};", n - 1).repeat(10)
            ));
        }
        let cases = [
            // A document type in a comment before the real one.
            expanding("<!-- <!DOCTYPE x> -->", "", "a"),
            // A long name.
            expanding("", "", &"n".repeat(300)),
            // A small declaration in a comment, then the real one.
            expanding("", r#"<!-- <!ENTITY a "x"> -->"#, "a"),
            // A `]` in a processing instruction of the subset.
            expanding("", "<?x ]?>", "a"),
            // Declarations run together without a space: about 116,000 in 1 MiB.
            format!(
                r#"<!DOCTYPE svg [{} "v">{svg}"#,
                "<!ENTITYa".repeat(1024 * 1024 / 9)
            ),
            // A long value of `b` in a comment, and the real `b` made of a large `a`.
            format!(
                r#"<!-- <!ENTITY b "{}"> --><!DOCTYPE svg [<!ENTITY a "{}"><!ENTITY b "&a;&a;">{svg}"#,
                "L".repeat(1024),
                "A".repeat(1024 * 1024)
            ),
            // Entities of entities, ten times ten, eight deep, and a loop.
            format!(r#"{lol}<!ENTITY a "&l8;">{svg}"#),
            format!(r#"<!DOCTYPE svg [<!ENTITY a "&b;"><!ENTITY b "&a;">{svg}"#),
            // External and parameter entities.
            format!(r#"<!DOCTYPE svg [<!ENTITY a SYSTEM "/etc/passwd"><!ENTITY % b "x">{svg}"#),
        ];
        for source in &cases {
            let start = std::time::Instant::now();
            assert_eq!(first_text(source), None, "{}", &source[..80]);
            assert!(
                start.elapsed() < std::time::Duration::from_secs(2),
                "{:?}",
                start.elapsed()
            );
        }
        // Ten times the text takes at most thirty times as long; below 10 ms the clock is too
        // coarse to compare.
        let time = |size: usize| {
            let source = format!(
                r#"<!DOCTYPE svg [{} "v">{svg}"#,
                "<!ENTITYa".repeat(size / 9)
            );
            let start = std::time::Instant::now();
            let _ = first_text(&source);
            start.elapsed()
        };
        let small = time(100 * 1024);
        let big = time(1024 * 1024);
        let floor = small.max(std::time::Duration::from_millis(10));
        assert!(big <= floor * 30, "{small:?} then {big:?}");
    }

    #[test]
    fn references_but_xml_own_and_characters_are_taken_out() {
        let text = |body: &str| {
            first_text(&format!(
                r#"<!DOCTYPE svg [<!ENTITY a "x">]><svg xmlns="http://www.w3.org/2000/svg"><text id="t">{body}</text></svg>"#
            ))
        };
        // XML's own five and the character references read as before.
        assert_eq!(
            text("&lt;&gt;&amp;&quot;&apos;&#65;&#x42;").as_deref(),
            Some(r#"<>&"'AB"#)
        );
        // A reference to a declared entity, one not declared, and one of HTML's are taken out.
        assert_eq!(text("1&a;2&nbsp;3&undeclared;4").as_deref(), Some("1234"));
        // Taking a reference or a declaration out makes no new reference.
        assert_eq!(text("&&a;b;").as_deref(), Some("&b;"));
        // The comment stays between `&a` and `b;`, so the first piece of text is `&a`.
        assert_eq!(
            text("&a<!-- <!ENTITY x \"y\"> -->b;").as_deref(),
            Some("&a")
        );
        assert_eq!(text(r#"&a<!ENTITY x "y">b;"#), None);
        // An `&` that starts no reference is a letter.
        assert_eq!(text("AT&T").as_deref(), Some("AT&T"));
        // In an attribute too.
        let source = SvgSource::new(
            r#"<!DOCTYPE svg [<!ENTITY a "x">]><svg xmlns="http://www.w3.org/2000/svg" id="1&a;2&&a;b;&#65;"/>"#,
        );
        let document = parse(&source).expect("an svg");
        assert_eq!(document.root_element().attribute("id"), Some("12&b;A"));
    }

    #[test]
    fn a_drawing_program_svg_is_read_without_its_entities() {
        // How drawing programs write it now: the SVG namespace in the text, their own through
        // entities.
        let exported = concat!(
            r#"<?xml version="1.0" encoding="utf-8"?>"#,
            r#"<!DOCTYPE svg PUBLIC "-//W3C//DTD SVG 1.1//EN" "http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd" ["#,
            r#"<!ENTITY ns_extend "http://ns.adobe.com/Extensibility/1.0/">"#,
            r#"<!ENTITY ns_ai "http://ns.adobe.com/AdobeIllustrator/10.0/">"#,
            "<!-- a comment ] with a bracket -->",
            r#"]><svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" xmlns:x="&ns_extend;" xmlns:i="&ns_ai;" id="drawing">"#,
            r#"<i:pgf id="adobe">&ns_ai;</i:pgf><rect id="r" width="1" height="1"/></svg>"#
        );
        let source = SvgSource::new(exported);
        let document = parse(&source).expect("an exported svg");
        assert_eq!(targets(&document), ["drawing", "adobe", "r"]);
        let cleaned = clean(&document, SvgUse::Document);
        assert!(cleaned.svg.contains(r#"<rect id="r""#), "{}", cleaned.svg);
        // How Illustrator 10 and CS wrote it, the SVG namespace through an entity too: without
        // it, the root is in no namespace.
        let older = concat!(
            r#"<!DOCTYPE svg [<!ENTITY ns_svg "http://www.w3.org/2000/svg">]>"#,
            r#"<svg xmlns="&ns_svg;"><rect/></svg>"#
        );
        assert_eq!(parse(&SvgSource::new(older)).err(), Some(NotSvg));
    }

    #[test]
    fn no_document_type_comes_out() {
        let text = concat!(
            r#"<?xml version="1.0"?><!-- before --><?xml-stylesheet href="a.css"?>"#,
            r#"<!DOCTYPE svg [<!ENTITY a "x"><!ENTITY b SYSTEM "b.txt">]>"#,
            r##"<svg xmlns="http://www.w3.org/2000/svg" id="top"><a href="#top"><text>&a;</text></a></svg>"##
        );
        let source = SvgSource::new(text);
        let document = parse(&source).expect("an svg");
        let (as_it_is, _) = with_app_links(&source, &document).unwrap();
        assert!(as_it_is.starts_with("<svg "), "{as_it_is}");
        let outputs = [
            as_it_is,
            clean(&document, SvgUse::Document).svg,
            clean(&document, SvgUse::Diagram).svg,
        ];
        for out in &outputs {
            for left_out in ["<!DOCTYPE", "<!ENTITY", "<?", "<!--", "&a;", "b.txt"] {
                assert!(!out.contains(left_out), "{left_out}: {out}");
            }
        }
    }

    #[test]
    fn links_of_a_document_go_to_the_app_as_it_is_or_cleaned() {
        let source = concat!(
            r#"<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" id="top">"#,
            r##"<a href="#top" xlink:href="https://away.example/"><rect id="r"/></a>"##,
            r#"<a xlink:href='other.svg'><text>t</text></a>"#,
            r#"<script id="s">x()</script>"#,
            r#"<foreignObject id="f"><a xmlns="http://www.w3.org/1999/xhtml" href="https://away.example/h">h</a></foreignObject>"#,
            "</svg>"
        );
        let source = SvgSource::new(source);
        let document = parse(&source).unwrap();
        let (text, links) = with_app_links(&source, &document).unwrap();
        assert_eq!(links, ["#top", "other.svg", "https://away.example/h"]);
        assert!(
            text.contains(r#"<a href="/l/0" xlink:href="/l/0">"#),
            "{text}"
        );
        assert!(text.contains(r#"<a xlink:href='/l/1'>"#), "{text}");
        assert!(text.contains(r#"href="/l/2">h</a>"#), "{text}");
        assert!(!text.contains("away.example"), "{text}");
        assert!(reads(&text).is_ok(), "{text}");
        assert_eq!(targets(&document), ["top", "r", "s", "f"]);
        let cleaned = clean(&document, SvgUse::Document);
        assert_eq!(cleaned.links, ["#top", "other.svg"]);
        assert!(
            cleaned
                .svg
                .contains(r#"<a href="/l/0"><rect id="r"></rect></a>"#),
            "{}",
            cleaned.svg
        );
        assert!(!cleaned.svg.contains("xlink:href=\"/l"), "{}", cleaned.svg);
        // What the allow list left out is no target.
        assert_eq!(cleaned.targets, ["top", "r"]);
    }

    #[test]
    fn an_address_is_read_as_the_url_parser_reads_it() {
        let (svg, _) = clean_text(
            concat!(
                r#"<svg xmlns="http://www.w3.org/2000/svg">"#,
                r#"<image href="h&#9;ttps://away.example/a.png"/><image href="da&#10;ta:image/svg+xml,x"/>"#,
                r#"<image href="/&#9;/away.example/b.png"/><image href="&#13;pic.png"/>"#,
                "</svg>"
            ),
            SvgUse::Document,
        );
        assert!(!svg.contains("away.example"), "{svg}");
        assert!(!svg.contains("data"), "{svg}");
        assert!(svg.contains(r#"<image href="pic.png">"#), "{svg}");
    }

    #[test]
    fn ids_are_the_targets() {
        let source = SvgSource::new(
            r#"<svg xmlns="http://www.w3.org/2000/svg" id="a"><g id="b"/><g id="a"/></svg>"#,
        );
        let document = parse(&source).unwrap();
        assert_eq!(targets(&document), ["a", "b"]);
    }
}
