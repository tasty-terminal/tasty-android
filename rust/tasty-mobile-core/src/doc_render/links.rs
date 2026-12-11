//! Links and images of a document, read before the sanitizer.
//!
//! Every link of a page gets the same-origin address `/l/<n>`, so a tap on any of them, a `#name`
//! in the page or a scheme the WebView would not hand on, comes to the app the same way; the link
//! as the document gives it is `links[n]`. A Markdown image the frame would refuse anyway (the
//! web, another scheme, a path out of the document's folder, a file that is not an image) is drawn
//! as a failed image box at once, so the page needs no script to show it.

use std::collections::HashSet;

use html5ever::{local_name, ns};

use super::DocBlocked;
use super::dom;
use super::rcdom::Handle;

/// Where the app answers a tap on link `n`.
pub(crate) fn link_address(n: usize) -> String {
    format!("{LINK_PREFIX}{n}")
}

/// The start of every link address.
pub(crate) const LINK_PREFIX: &str = "/l/";

/// Gives every link under `root` its link address and returns the links as the document gave
/// them. Links are `a` and `area` with `href`, and SVG `a` with `href` or `xlink:href`.
pub(crate) fn rewrite_links(root: &Handle) -> Vec<String> {
    let mut links = Vec::new();
    for node in dom::elements(root) {
        let Some(name) = dom::element_name(&node) else {
            continue;
        };
        let is_link = match &name.ns {
            n if *n == ns!(html) => matches!(name.local, local_name!("a") | local_name!("area")),
            n if *n == ns!(svg) => name.local == local_name!("a"),
            _ => false,
        };
        if !is_link {
            continue;
        }
        let Some(found) = link_target(&node) else {
            continue;
        };
        let address = link_address(links.len());
        links.push(found);
        dom::retain_attrs(&node, |a| !is_href(a));
        dom::set_attr(&node, "href", &address);
    }
    links
}

/// The link of an element: `href`, or for SVG `xlink:href` when there is no `href`.
fn link_target(node: &Handle) -> Option<String> {
    let super::rcdom::NodeData::Element { attrs, .. } = &node.data else {
        return None;
    };
    let attrs = attrs.borrow();
    let plain = attrs
        .iter()
        .find(|a| a.name.ns == ns!() && a.name.local == local_name!("href"));
    let xlink = attrs
        .iter()
        .find(|a| a.name.ns == ns!(xlink) && a.name.local == local_name!("href"));
    plain.or(xlink).map(|a| a.value.to_string())
}

fn is_href(a: &html5ever::Attribute) -> bool {
    a.name.local == local_name!("href") && (a.name.ns == ns!() || a.name.ns == ns!(xlink))
}

/// The extensions of the images the frame answers (the image types of the viewer's policy).
const IMAGE_EXTENSIONS: &[&str] = &[
    "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "svg", "tif", "tiff",
];

/// A URL attribute's value as the URL parser of the WebView reads it: without the C0 controls
/// and spaces at either end, without any ASCII tab or newline inside (the parser drops them
/// wherever they are, also when the page writes them as `&#9;` or `&#10;`), and with `\` read as
/// `/`, as in an `http` or `https` address.
pub(crate) fn url_normalized(value: &str) -> String {
    value
        .trim_matches(|c: char| c <= ' ')
        .chars()
        .filter(|c| !matches!(c, '\t' | '\n' | '\r'))
        .map(|c| if c == '\\' { '/' } else { c })
        .collect()
}

/// Why the frame would refuse an image at `src` of a page, or None when it would ask the app for
/// it: a relative path that stays in the page's folder or under it and names an image. The path
/// is read as the URL parser reads it (`.` and `..` parts, also written with `%2e`), and every
/// part that is left must read as a name the way the app reads a request's path: a part with a
/// bad percent escape, one that is not UTF-8, or one that decodes to a separator (`/`, `\`) or
/// NUL is refused as out of the folder.
pub(crate) fn image_blocked(src: &str) -> Option<DocBlocked> {
    let src = url_normalized(src);
    if src.starts_with("//") {
        return Some(DocBlocked::Web);
    }
    if let Some(scheme) = scheme_of(&src) {
        return Some(
            if scheme.eq_ignore_ascii_case("http") || scheme.eq_ignore_ascii_case("https") {
                DocBlocked::Web
            } else {
                DocBlocked::Scheme
            },
        );
    }
    let path = src.split(['?', '#']).next().unwrap_or("");
    if path.is_empty() {
        // The page's own address: a document, not an image.
        return Some(DocBlocked::Type);
    }
    if path.starts_with('/') {
        // From the root of the origin, never in the document's folder.
        return Some(DocBlocked::Outside);
    }
    let mut parts: Vec<&str> = path.split('/').collect();
    let last = parts.pop().unwrap_or("");
    // The folders the path goes down into, as the URL parser leaves them.
    let mut folders: Vec<&str> = Vec::new();
    for part in parts {
        match dots(part) {
            Dots::Parent => {
                if folders.pop().is_none() {
                    return Some(DocBlocked::Outside);
                }
            }
            Dots::Current => {}
            Dots::Name => folders.push(part),
        }
    }
    let name = match dots(last) {
        Dots::Parent if folders.is_empty() => return Some(DocBlocked::Outside),
        // A folder.
        Dots::Parent | Dots::Current => return Some(DocBlocked::Type),
        Dots::Name => last,
    };
    // Empty parts (doubled separators) are dropped, as the app drops them.
    if folders
        .iter()
        .filter(|f| !f.is_empty())
        .any(|f| part_name(f).is_none())
    {
        return Some(DocBlocked::Outside);
    }
    let Some(name) = part_name(name) else {
        return Some(DocBlocked::Outside);
    };
    match name.rsplit_once('.') {
        Some((_, e)) if IMAGE_EXTENSIONS.contains(&e.to_ascii_lowercase().as_str()) => None,
        _ => Some(DocBlocked::Type),
    }
}

enum Dots {
    Parent,
    Current,
    Name,
}

/// A path segment as the URL parser reads it: `..` and `.`, also written with `%2e`.
fn dots(raw: &str) -> Dots {
    let lower = raw.to_ascii_lowercase().replace("%2e", ".");
    match lower.as_str() {
        ".." => Dots::Parent,
        "." => Dots::Current,
        _ => Dots::Name,
    }
}

/// A path part decoded as the app decodes a request's path: None for a bad percent escape, bytes
/// that are not UTF-8, a separator (`/`, `\`) or NUL in the name, or a `.` or `..` part.
fn part_name(raw: &str) -> Option<String> {
    let bytes = raw.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' {
            let hex = |b: Option<&u8>| b.and_then(|&b| (b as char).to_digit(16));
            let (Some(h), Some(l)) = (hex(bytes.get(i + 1)), hex(bytes.get(i + 2))) else {
                return None;
            };
            out.push((h * 16 + l) as u8);
            i += 3;
        } else {
            out.push(bytes[i]);
            i += 1;
        }
    }
    let name = String::from_utf8(out).ok()?;
    let bad = name.contains(['/', '\\', '\0']) || name == "." || name == "..";
    (!bad).then_some(name)
}

/// The scheme of an absolute URL: letters, digits, `+`, `-`, `.`, starting with a letter.
pub(crate) fn scheme_of(url: &str) -> Option<&str> {
    let (scheme, _) = url.split_once(':')?;
    let mut chars = scheme.chars();
    let first = chars.next()?;
    (first.is_ascii_alphabetic()
        && chars.all(|c| c.is_ascii_alphanumeric() || matches!(c, '+' | '-' | '.')))
    .then_some(scheme)
}

/// The failed image box of a Markdown page in the place of an image at `src`: the image glyph
/// (drawn by the app's style), the words the app gives, and the address as the document gives it.
pub(crate) fn failed_image_box(src: &str, words: &str) -> Handle {
    let node = dom::html_element("span", &[("class", "tasty-image-failed")], None);
    dom::set_children(
        &node,
        vec![
            dom::html_element("span", &[("class", "tasty-image-failed-icon")], None),
            dom::html_element(
                "span",
                &[("class", "tasty-image-failed-words")],
                Some(words),
            ),
            dom::html_element("span", &[("class", "tasty-image-failed-src")], Some(src)),
        ],
    );
    node
}

/// Puts a failed image box in the place of every HTML `img` under `root` the frame would refuse,
/// and returns the kinds refused.
pub(crate) fn box_blocked_images(root: &Handle, words: &str) -> Vec<DocBlocked> {
    let mut kinds = Vec::new();
    for node in dom::elements(root) {
        if !dom::is_html(&node, "img") {
            continue;
        }
        let src = dom::attr(&node, "src").unwrap_or_default();
        if let Some(kind) = image_blocked(&src) {
            if !kinds.contains(&kind) {
                kinds.push(kind);
            }
            dom::replace(&node, vec![failed_image_box(&src, words)]);
        }
    }
    kinds
}

/// The `src` of every HTML `img` under `root`, each once, in document order: the addresses of the
/// images a page asks the frame for.
pub(crate) fn image_addresses(root: &Handle) -> Vec<String> {
    let mut addresses = Vec::new();
    let mut seen = HashSet::new();
    for node in dom::elements(root) {
        if !dom::is_html(&node, "img") {
            continue;
        }
        if let Some(src) = dom::attr(&node, "src")
            && !src.is_empty()
            && seen.insert(src.clone())
        {
            addresses.push(src);
        }
    }
    addresses
}

/// The ids of the elements under `root`, in document order, each once.
pub(crate) fn targets(root: &Handle) -> Vec<String> {
    let mut ids = Vec::new();
    let mut seen = HashSet::new();
    for node in dom::elements(root) {
        if let Some(id) = dom::attr(&node, "id")
            && !id.is_empty()
            && seen.insert(id.clone())
        {
            ids.push(id);
        }
    }
    ids
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn images_the_frame_refuses_are_known_before_it_asks() {
        let cases = [
            ("https://img.example.com/badge.svg", Some(DocBlocked::Web)),
            ("HTTP://img.example.com/a.png", Some(DocBlocked::Web)),
            ("//img.example.com/a.png", Some(DocBlocked::Web)),
            (r"\\img.example.com\a.png", Some(DocBlocked::Web)),
            ("data:image/png;base64,AAAA", Some(DocBlocked::Scheme)),
            ("file:///etc/a.png", Some(DocBlocked::Scheme)),
            ("javascript:alert(1)", Some(DocBlocked::Scheme)),
            ("../../shared/logo.png", Some(DocBlocked::Outside)),
            ("shots/../../logo.png", Some(DocBlocked::Outside)),
            ("%2e%2E/logo.png", Some(DocBlocked::Outside)),
            (r"..\logo.png", Some(DocBlocked::Outside)),
            ("/logo.png", Some(DocBlocked::Outside)),
            ("notes.md", Some(DocBlocked::Type)),
            ("style.css", Some(DocBlocked::Type)),
            ("shots", Some(DocBlocked::Type)),
            ("", Some(DocBlocked::Type)),
            ("shots/split-view.png", None),
            ("./shots/../a.PNG", None),
            ("a.png?x=1#y", None),
            ("scan.tiff", None),
            ("a%2Epng", None),
            ("shots/", Some(DocBlocked::Type)),
            ("shots/..", Some(DocBlocked::Type)),
            ("..", Some(DocBlocked::Outside)),
            ("pic.svg", None),
            // Tabs and newlines inside an address are dropped by the URL parser.
            ("h\tttps://img.example.com/a.png", Some(DocBlocked::Web)),
            ("/\t/img.example.com/a.png", Some(DocBlocked::Web)),
            ("da\nta:image/png;base64,AAAA", Some(DocBlocked::Scheme)),
            (".\t./x.png", Some(DocBlocked::Outside)),
            (".\r\n./x.png", Some(DocBlocked::Outside)),
            ("./\r./x.png", None),
            ("shots/a\n.png", None),
            // Parts the app does not read as names (the cases of its path decoding).
            ("..%2Fsecret.png", Some(DocBlocked::Outside)),
            ("x%2Fy.png", Some(DocBlocked::Outside)),
            ("x%5Cy.png", Some(DocBlocked::Outside)),
            ("x%00.png", Some(DocBlocked::Outside)),
            ("%2E%2E/p.png", Some(DocBlocked::Outside)),
            ("%zz.png", Some(DocBlocked::Outside)),
            ("%4.png", Some(DocBlocked::Outside)),
            ("%C3.png", Some(DocBlocked::Outside)),
            ("%FF.png", Some(DocBlocked::Outside)),
            ("bad%zz/a.png", Some(DocBlocked::Outside)),
            ("a%20b/%ED%95%9C.png", None),
            // The URL parser takes a dot part away before the app sees the path.
            ("%2e/p.png", None),
            ("bad%zz/../a.png", None),
            ("a//b.png", None),
        ];
        for (src, want) in cases {
            assert_eq!(image_blocked(src), want, "{src}");
        }
    }

    #[test]
    fn every_link_comes_to_the_app_and_keeps_what_the_document_wrote() {
        let root = dom::parse_fragment(
            r##"<a href="#top">a</a><a href="javascript:alert(1)">b</a><a>c</a><map><area href="data:text/html,x"></map><svg><a xlink:href="other.svg"><text>d</text></a></svg>"##,
        );
        let links = rewrite_links(&root);
        assert_eq!(
            links,
            [
                "#top",
                "javascript:alert(1)",
                "data:text/html,x",
                "other.svg"
            ]
        );
        let html = dom::serialize_children(&root);
        assert!(html.contains(r#"<a href="/l/0">a</a>"#), "{html}");
        assert!(html.contains(r#"<a href="/l/1">b</a>"#), "{html}");
        assert!(html.contains("<a>c</a>"), "{html}");
        assert!(html.contains(r#"<area href="/l/2">"#), "{html}");
        assert!(html.contains(r#"<a href="/l/3">"#), "{html}");
        assert!(!html.contains("javascript"), "{html}");
        assert!(!html.contains("xlink"), "{html}");
    }
}
