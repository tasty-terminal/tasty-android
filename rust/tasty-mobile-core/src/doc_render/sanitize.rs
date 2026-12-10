//! The allow lists a page goes through, and the checks after them.
//!
//! A Markdown page keeps the elements Markdown makes (the desktop viewer's list) and no style of
//! its own: no `style` attribute, no `<style>`, no `<link>`. An HTML page keeps its own inline
//! styles and the style sheets it links (`<link rel=stylesheet>`), and nothing else that loads or
//! leaves: no script, frame, object, embed, form, `<meta>`, `<base>` or other `<link>`, so no
//! hint (preconnect, dns-prefetch, prefetch, prerender, preload, modulepreload) and no
//! `x-dns-prefetch-control` is left. Every link was already given the app's link address
//! ([`super::links`]); a URL attribute with a scheme that runs or loads (`javascript:`, `data:`,
//! and any other) does not survive.

use std::collections::{HashMap, HashSet};

use ammonia::Builder;
use html5ever::{local_name, ns};

use super::dom;
use super::rcdom::Handle;

/// Elements removed with everything in them, on every page.
const DROPPED_WITH_CONTENT: &[&str] = &[
    "script",
    "noscript",
    "template",
    "title",
    "iframe",
    "frame",
    "frameset",
    "object",
    "embed",
    "noembed",
    "noframes",
    "applet",
    "xmp",
    "plaintext",
    "textarea",
    "select",
    "head",
    "math",
];

/// The elements of a Markdown page: those Markdown makes, as the desktop viewer allows them, and
/// the failed image box.
const MARKDOWN_TAGS: &[&str] = &[
    "p",
    "br",
    "hr",
    "h1",
    "h2",
    "h3",
    "h4",
    "h5",
    "h6",
    "strong",
    "em",
    "del",
    "s",
    "code",
    "pre",
    "blockquote",
    "ul",
    "ol",
    "li",
    "table",
    "thead",
    "tbody",
    "tr",
    "th",
    "td",
    "a",
    "img",
    "input",
    "sup",
    "sub",
    "dl",
    "dt",
    "dd",
    "div",
    "figure",
    "figcaption",
    "details",
    "summary",
    "span",
];

/// The elements of an HTML page: its structure and text, images, tables, lists, media without
/// sources of their own, the style elements, and inline SVG.
const HTML_TAGS: &[&str] = &[
    // Structure and text.
    "address",
    "article",
    "aside",
    "footer",
    "header",
    "hgroup",
    "main",
    "nav",
    "section",
    "div",
    "p",
    "br",
    "hr",
    "h1",
    "h2",
    "h3",
    "h4",
    "h5",
    "h6",
    "blockquote",
    "pre",
    "figure",
    "figcaption",
    "details",
    "summary",
    "dialog",
    "center",
    "abbr",
    "b",
    "bdi",
    "bdo",
    "big",
    "cite",
    "code",
    "data",
    "del",
    "dfn",
    "em",
    "font",
    "i",
    "ins",
    "kbd",
    "mark",
    "q",
    "rp",
    "rt",
    "ruby",
    "s",
    "samp",
    "small",
    "span",
    "strike",
    "strong",
    "sub",
    "sup",
    "time",
    "tt",
    "u",
    "var",
    "wbr",
    "a",
    "label",
    "fieldset",
    "legend",
    "button",
    "input",
    "meter",
    "progress",
    "output",
    // Lists and tables.
    "ul",
    "ol",
    "li",
    "dl",
    "dt",
    "dd",
    "menu",
    "table",
    "caption",
    "colgroup",
    "col",
    "thead",
    "tbody",
    "tfoot",
    "tr",
    "th",
    "td",
    // Images.
    "img",
    "picture",
    "source",
    "map",
    "area",
    // Style.
    "style",
    "link",
    // Inline SVG.
    "svg",
    "g",
    "defs",
    "symbol",
    "use",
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
    "linearGradient",
    "radialGradient",
    "stop",
    "pattern",
    "clipPath",
    "mask",
    "marker",
    "desc",
    "filter",
    "feGaussianBlur",
    "feOffset",
    "feBlend",
    "feColorMatrix",
    "feFlood",
    "feComposite",
    "feMerge",
    "feMergeNode",
    "feDropShadow",
];

/// Attributes every element of an HTML page may carry.
const HTML_GENERIC_ATTRIBUTES: &[&str] = &[
    "id",
    "class",
    "style",
    "title",
    "lang",
    "dir",
    "hidden",
    "role",
    "tabindex",
    "align",
    "valign",
    "width",
    "height",
    "bgcolor",
    "color",
    "border",
    "colspan",
    "rowspan",
    "headers",
    "scope",
    "span",
    "start",
    "reversed",
    "type",
    "value",
    "name",
    "alt",
    "src",
    "srcset",
    "sizes",
    "media",
    "rel",
    "href",
    "usemap",
    "shape",
    "coords",
    "open",
    "datetime",
    "cite",
    "label",
    "checked",
    "disabled",
    "readonly",
    "placeholder",
    "min",
    "max",
    "low",
    "high",
    "optimum",
    "for",
    "face",
    "size",
    "cellpadding",
    "cellspacing",
    "frame",
    "rules",
    "nowrap",
    "loading",
    "decoding",
    // SVG presentation and geometry.
    "viewBox",
    "preserveAspectRatio",
    "xmlns",
    "transform",
    "d",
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
    "points",
    "pathLength",
    "fill",
    "fill-opacity",
    "fill-rule",
    "clip-rule",
    "stroke",
    "stroke-width",
    "stroke-opacity",
    "stroke-linecap",
    "stroke-linejoin",
    "stroke-dasharray",
    "stroke-dashoffset",
    "stroke-miterlimit",
    "opacity",
    "font-family",
    "font-size",
    "font-weight",
    "font-style",
    "text-anchor",
    "dominant-baseline",
    "alignment-baseline",
    "letter-spacing",
    "dx",
    "dy",
    "rotate",
    "textLength",
    "lengthAdjust",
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
    "clip-path",
    "mask",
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
    "operator",
    "k1",
    "k2",
    "k3",
    "k4",
    "flood-color",
    "flood-opacity",
    "visibility",
    "display",
    "vector-effect",
    "xlink:href",
];

/// URL schemes left as they are; links already have the app's address, so this only keeps a
/// resource address that is relative. Any scheme in a URL attribute is removed.
const NO_SCHEMES: &[&str] = &[];

/// A Markdown page through its allow list.
pub(crate) fn clean_markdown(html: &str) -> String {
    let mut attributes: HashMap<&str, HashSet<&str>> = HashMap::new();
    attributes.insert("a", ["href", "title"].into());
    attributes.insert("img", ["src", "alt", "title"].into());
    attributes.insert("input", ["type", "checked", "disabled"].into());
    attributes.insert("th", ["align"].into());
    attributes.insert("td", ["align"].into());
    attributes.insert("code", ["class"].into());
    attributes.insert("sup", ["class"].into());
    attributes.insert("div", ["class"].into());
    attributes.insert("blockquote", ["class"].into());
    attributes.insert("details", ["class", "open"].into());
    attributes.insert("span", ["class"].into());
    let mut builder = Builder::default();
    builder
        .tags(MARKDOWN_TAGS.iter().copied().collect())
        .clean_content_tags(
            dropped_with_content()
                .into_iter()
                .chain(["style"])
                .collect(),
        )
        .tag_attributes(attributes)
        .generic_attributes(["id"].into())
        .url_schemes(NO_SCHEMES.iter().copied().collect())
        .link_rel(None)
        .strip_comments(true);
    builder.clean(html).to_string()
}

/// An HTML page through its allow list.
pub(crate) fn clean_html(html: &str) -> String {
    let mut builder = Builder::empty();
    builder
        .tags(HTML_TAGS.iter().copied().collect())
        .clean_content_tags(dropped_with_content())
        .tag_attributes(HashMap::new())
        .generic_attributes(HTML_GENERIC_ATTRIBUTES.iter().copied().collect())
        .url_schemes(NO_SCHEMES.iter().copied().collect())
        .link_rel(None)
        .strip_comments(true);
    builder.clean(html).to_string()
}

fn dropped_with_content() -> HashSet<&'static str> {
    DROPPED_WITH_CONTENT.iter().copied().collect()
}

/// After the allow list: takes out every `<link>` but a style sheet (`rel` is exactly
/// `stylesheet`, case aside), and every element and attribute that loads, leaves or runs, should
/// one have come through in another namespace or spelling.
pub(crate) fn guard(root: &Handle) {
    for node in dom::elements(root) {
        let Some(name) = dom::element_name(&node).cloned() else {
            continue;
        };
        let local = name.local.to_ascii_lowercase();
        if name.ns == ns!(html) && name.local == local_name!("link") {
            let sheet = dom::attr(&node, "rel")
                .is_some_and(|rel| rel.trim().eq_ignore_ascii_case("stylesheet"));
            if !sheet {
                dom::remove(&node);
                continue;
            }
        }
        if DROPPED_WITH_CONTENT.contains(&local.as_str())
            || matches!(
                local.as_str(),
                "meta" | "base" | "form" | "portal" | "fencedframe" | "foreignobject"
            )
            || (name.ns != ns!(html) && local.as_str() == "style")
            || (name.ns == ns!(svg) && is_svg_animation(&local))
        {
            dom::remove(&node);
            continue;
        }
        dom::retain_attrs(&node, |a| {
            let attr = a.name.local.to_ascii_lowercase();
            if attr.starts_with("on")
                || matches!(
                    attr.as_str(),
                    "formaction" | "action" | "ping" | "srcdoc" | "data" | "poster" | "manifest"
                )
            {
                return false;
            }
            if is_url_attribute(&attr) {
                return !loads_elsewhere(&a.value);
            }
            true
        });
    }
}

fn is_svg_animation(local: &str) -> bool {
    matches!(
        local,
        "animate" | "animatemotion" | "animatetransform" | "set" | "animatecolor" | "discard"
    )
}

fn is_url_attribute(attr: &str) -> bool {
    matches!(
        attr,
        "href" | "src" | "srcset" | "xlink:href" | "background"
    )
}

/// Whether a URL attribute's value names something that is not a relative address of the page's
/// origin: any scheme, or `//host`, read as the URL parser reads it
/// ([`url_normalized`](super::links::url_normalized)). A `srcset` is read as a list of
/// candidates.
fn loads_elsewhere(value: &str) -> bool {
    value.split(',').any(|candidate| {
        let url = super::links::url_normalized(candidate);
        url.starts_with("//") || super::links::scheme_of(&url).is_some()
    })
}
