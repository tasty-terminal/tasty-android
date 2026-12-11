//! What a rendered page keeps and what it loses. The attacks are those the frame was measured
//! against: link hints that open connections, a page turning DNS prefetching back on, forms,
//! scripts and their URLs, styles of a Markdown page, and the desktop viewer's allow list tests.

use std::time::{Duration, Instant};

use super::*;

fn md(source: &str) -> DocRendered {
    render_markdown(
        source.as_bytes(),
        &MarkdownOptions {
            image_failed_words: "Image did not load".into(),
            diagram_images: Vec::new(),
        },
    )
    .expect("markdown renders")
}

fn html(source: &str) -> DocRendered {
    render_html(source.as_bytes()).expect("html renders")
}

/// Every element name and attribute value of a rendered page, lower case: what can load or run,
/// as opposed to text it shows.
fn markup_of(html: &str) -> String {
    let root = dom::parse_fragment(html);
    let mut out = String::new();
    for node in dom::elements(&root) {
        if let super::rcdom::NodeData::Element { name, attrs, .. } = &node.data {
            out.push_str(&format!("<{} ", name.local));
            for a in attrs.borrow().iter() {
                out.push_str(&format!("{}={} ", a.name.local, a.value));
            }
        }
    }
    out.to_ascii_lowercase()
}

/// A page of each kind with `fragment` in its body.
fn both(fragment: &str) -> [(String, DocRendered); 2] {
    [
        ("markdown".into(), md(fragment)),
        ("html".into(), html(fragment)),
    ]
}

const HINTS: &[&str] = &[
    "preconnect",
    "dns-prefetch",
    "prefetch",
    "prerender",
    "modulepreload",
    "preload",
    "icon",
    "manifest",
    "alternate stylesheet",
    "stylesheet preload",
];

#[test]
fn no_link_hint_is_left() {
    for rel in HINTS {
        let page = format!(
            r#"<link rel="{rel}" href="https://hint.example/x.css"><link rel="{rel}" href="local.css"><p>kept</p>"#
        );
        for (kind, out) in both(&page) {
            assert!(
                out.html.contains("<p>kept</p>"),
                "{kind} {rel}: {}",
                out.html
            );
            assert!(!out.html.contains("<link"), "{kind} {rel}: {}", out.html);
            assert!(
                !out.html.contains("hint.example"),
                "{kind} {rel}: {}",
                out.html
            );
        }
    }
}

#[test]
fn an_html_page_keeps_its_style_sheets_and_a_markdown_page_does_not() {
    let page = r#"<link rel="stylesheet" href="sheet.css"><link rel=" StyleSheet " href="b.css" media="print"><link rel="stylesheet" href="https://hint.example/x.css"><link rel="stylesheet" href="//hint.example/y.css"><p>kept</p>"#;
    let out = html(page);
    assert!(
        out.html
            .contains(r#"<link rel="stylesheet" href="sheet.css">"#),
        "{}",
        out.html
    );
    assert!(
        out.html
            .contains(r#"<link rel=" StyleSheet " href="b.css" media="print">"#),
        "{}",
        out.html
    );
    // A sheet of another origin keeps no address (the policy would refuse it anyway).
    assert!(!out.html.contains("hint.example"), "{}", out.html);
    let out = md(page);
    assert!(!out.html.contains("<link"), "{}", out.html);
}

#[test]
fn a_page_cannot_turn_dns_prefetching_back_on_or_move_itself() {
    let page = r#"<meta http-equiv="x-dns-prefetch-control" content="on"><meta http-equiv="refresh" content="0; url=https://away.example/"><meta http-equiv="Content-Security-Policy" content="default-src *"><base href="https://away.example/"><p>kept</p>"#;
    for (kind, out) in both(page) {
        assert!(out.html.contains("<p>kept</p>"), "{kind}: {}", out.html);
        for gone in ["<meta", "<base", "away.example", "prefetch"] {
            assert!(!out.html.contains(gone), "{kind} {gone}: {}", out.html);
        }
    }
}

#[test]
fn forms_are_gone_and_their_fields_send_nothing() {
    let page = r#"<form action="https://away.example/get-form" method="get"><input name="a" value="1"><button formaction="https://away.example/b">go</button><input type="image" src="https://away.example/i.png"></form><p>kept</p>"#;
    for (kind, out) in both(page) {
        assert!(out.html.contains("<p>kept</p>"), "{kind}: {}", out.html);
        for gone in ["<form", "action", "away.example"] {
            assert!(!out.html.contains(gone), "{kind} {gone}: {}", out.html);
        }
    }
}

#[test]
fn scripts_and_their_urls_do_not_survive() {
    let page = r##"<script>alert(1)</script><p onclick="alert(1)">kept</p><a href="javascript:alert(1)">j</a><a href="data:text/html,<script>alert(1)</script>">d</a><a href="vbscript:x">v</a><img src="javascript:alert(1)"><img src="data:image/png;base64,AAAA"><iframe src="https://away.example/"></iframe><object data="x.swf"></object><embed src="x.swf"><noscript><img src="https://away.example/n.png"></noscript><svg><a xlink:href="javascript:alert(1)"><text>s</text></a><script>alert(1)</script><animate attributeName="href" to="javascript:alert(1)"/></svg>"##;
    for (kind, out) in both(page) {
        assert!(out.html.contains("kept"), "{kind}: {}", out.html);
        let markup = markup_of(&out.html);
        for gone in [
            "<script",
            "alert",
            "onclick",
            "javascript",
            "vbscript",
            "data:",
            "<iframe",
            "<object",
            "<embed",
            "<noscript",
            "away.example",
            "<animate",
        ] {
            assert!(!markup.contains(gone), "{kind} {gone}: {}", out.html);
        }
        assert!(!out.html.contains("<script"), "{kind}: {}", out.html);
        // The links are still links, and the app knows what they were.
        assert!(
            out.links.iter().any(|l| l == "javascript:alert(1)"),
            "{kind}: {:?}",
            out.links
        );
        assert!(
            out.links.iter().any(|l| l.starts_with("data:text/html")),
            "{kind}: {:?}",
            out.links
        );
    }
}

#[test]
fn every_link_goes_to_the_app() {
    let out = md(
        "[home](https://tasty.example/) [here](#usage) [other](../other.md#part) <https://auto.example/> [mail](mailto:a@b.example)\n\n## Usage\n",
    );
    assert_eq!(
        out.links,
        [
            "https://tasty.example/",
            "#usage",
            "../other.md#part",
            "https://auto.example/",
            "mailto:a@b.example"
        ]
    );
    for n in 0..out.links.len() {
        assert!(
            out.html.contains(&format!(r#"href="/l/{n}""#)),
            "{n}: {}",
            out.html
        );
    }
    assert!(!out.html.contains("tasty.example"), "{}", out.html);
    assert_eq!(out.targets, ["usage"]);
}

#[test]
fn a_markdown_page_keeps_no_style_of_its_own_and_an_html_page_keeps_its_own() {
    let page = r#"<style>p { color: red }</style><p style="color: red; background: url('bg.png')">kept</p><div style='background:url("https://evil.example/ping");'>also</div>"#;
    let out = md(page);
    assert!(out.html.contains("<p>kept</p>"), "{}", out.html);
    assert!(out.html.contains("<div>also</div>"), "{}", out.html);
    for gone in ["style", "color", "url("] {
        assert!(!out.html.contains(gone), "{gone}: {}", out.html);
    }
    let out = html(page);
    assert!(
        out.html.contains("<style>p { color: red }</style>"),
        "{}",
        out.html
    );
    assert!(
        out.html
            .contains(r#"<p style="color: red; background: url('bg.png')">kept</p>"#),
        "{}",
        out.html
    );
}

#[test]
fn the_desktop_allow_list_tests_hold_for_markdown() {
    // As tasty-plugin-markdown's sanitize_allowlist_tests: RUSTSEC-2021-0157, RUSTSEC-2021-0158
    // and RUSTSEC-2026-0373 shapes.
    for dirty in [
        r#"<div style='background:url("https://evil.example/ping");'>kept</div>"#,
        r#"<div style='background:URL("https://evil.example/ping");'>kept</div>"#,
    ] {
        assert_eq!(md(dirty).html.trim(), "<div>kept</div>");
    }
    let out = md(
        r#"<p>kept</p><svg xmlns="http://www.w3.org/2000/svg"><a><animateMotion attributeName="href" to="javascript:alert(1)"></animateMotion><text y="30">label</text></a></svg>"#,
    );
    assert!(out.html.contains("kept"), "{}", out.html);
    for removed in ["svg", "animateMotion", "attributeName", "javascript"] {
        assert!(
            !out.html.contains(removed),
            "{removed} survived: {}",
            out.html
        );
    }
}

#[test]
fn an_svg_in_a_page_takes_no_html_element_with_it() {
    // An XHTML element inside SVG: the parser leaves SVG for it, and the hint goes with the rest.
    let page = r#"<svg><foreignObject><link xmlns="http://www.w3.org/1999/xhtml" rel="preconnect" href="https://hint.example/"/><div>x</div></foreignObject><style>@import url(https://hint.example/s.css);</style><circle r="4"/></svg><p>kept</p>"#;
    for (kind, out) in both(page) {
        assert!(out.html.contains("<p>kept</p>"), "{kind}: {}", out.html);
        assert!(!out.html.contains("<link"), "{kind}: {}", out.html);
        assert!(!out.html.contains("hint.example"), "{kind}: {}", out.html);
        assert!(!out.html.contains("foreignObject"), "{kind}: {}", out.html);
    }
    assert!(html(page).html.contains("<circle"), "{}", html(page).html);
}

#[test]
fn images_the_frame_refuses_become_failed_boxes_in_markdown() {
    let out = md(
        "![build](https://img.example.com/badge/build-passing.svg) ![logo](../../shared/logo.png) ![shot](shots/split-view.png) <img src=\"data:image/png;base64,AAAA\"> ![doc](notes.md)",
    );
    assert_eq!(
        out.blocked,
        [
            DocBlocked::Web,
            DocBlocked::Outside,
            DocBlocked::Scheme,
            DocBlocked::Type
        ]
    );
    assert!(
        out.html
            .contains(r#"<img src="shots/split-view.png" alt="shot">"#),
        "{}",
        out.html
    );
    assert_eq!(out.html.matches(r#"class="tasty-image-failed""#).count(), 4);
    assert!(
        out.html.contains(
            r#"<span class="tasty-image-failed"><span class="tasty-image-failed-icon"></span><span class="tasty-image-failed-words">Image did not load</span><span class="tasty-image-failed-src">https://img.example.com/badge/build-passing.svg</span></span>"#
        ),
        "{}",
        out.html
    );
    assert!(!out.html.contains("<img src=\"data"), "{}", out.html);
}

#[test]
fn the_images_a_markdown_page_keeps_are_listed_by_their_address() {
    let out = md(
        "![a](./shots/a%20b.png) ![web](https://img.example.com/a.png) ![b](shots/b.png?x=1) ![again](./shots/a%20b.png)\n\n```mermaid\ngraph TD\n```\n",
    );
    assert_eq!(out.images, ["./shots/a%20b.png", "shots/b.png?x=1"]);
    assert!(html("<img src=\"a.png\">").images.is_empty());
    let with_diagram = render_markdown(
        "```mermaid\ngraph TD\n```\n".as_bytes(),
        &MarkdownOptions {
            image_failed_words: String::new(),
            diagram_images: vec!["/p/diagram-0.svg".into()],
        },
    )
    .expect("markdown renders");
    assert!(
        with_diagram.html.contains("/p/diagram-0.svg"),
        "{}",
        with_diagram.html
    );
    assert!(with_diagram.images.is_empty());
}

#[test]
fn the_box_shows_the_address_as_text() {
    let out = md(r#"![x](<"><script>alert(1)</script>.png>)"#);
    assert!(!out.html.contains("<script"), "{}", out.html);
}

#[test]
fn tabs_and_newlines_inside_an_address_do_not_hide_where_it_goes() {
    // The URL parser drops ASCII tabs and newlines anywhere in an address, as the page writes
    // them or as `&#9;`, `&#10;` and `&#13;`.
    let page = concat!(
        r#"<p>kept</p><img src="/&#9;/away.example/a.png"><img src="h&#10;ttps://away.example/b.png">"#,
        r#"<link rel="stylesheet" href="/&#10;/away.example/s.css"><link rel="stylesheet" href="ht&#13;tps://away.example/t.css">"#,
        r#"<svg><image href="/&#9;/away.example/i.png"/><image href="da&#9;ta:image/png;base64,AAAA"/></svg>"#,
        r#"<img srcset="ok.png 1x, /&#9;/away.example/c.png 2x">"#,
        "<img src=\"/\t/away.example/d.png\">",
    );
    for (kind, out) in both(page) {
        assert!(out.html.contains("<p>kept</p>"), "{kind}: {}", out.html);
        let markup = markup_of(&out.html);
        for gone in ["away.example", "data:"] {
            assert!(!markup.contains(gone), "{kind} {gone}: {}", out.html);
        }
    }
    let out = md(
        r#"<img src="h&#9;ttps://away.example/a.png"> <img src=".&#9;./x.png"> <img src="sh&#10;ots/a.png">"#,
    );
    assert_eq!(out.blocked, [DocBlocked::Web, DocBlocked::Outside]);
    assert_eq!(
        out.html.matches(r#"class="tasty-image-failed""#).count(),
        2,
        "{}",
        out.html
    );
    assert_eq!(out.html.matches("<img").count(), 1, "{}", out.html);
    let svg = render_svg(
        br#"<svg xmlns="http://www.w3.org/2000/svg"><image href="h&#9;ttps://away.example/a.png"/><image href="/&#10;/away.example/b.png"/></svg>"#,
        true,
    )
    .unwrap();
    assert!(!svg.html.contains("away.example"), "{}", svg.html);
}

#[test]
fn what_the_allow_list_takes_out_is_no_target() {
    let page = r#"<form id="f"><p id="inside">a</p></form><script id="s">x()</script><iframe id="i"></iframe><svg><foreignObject id="fo"><p id="deep">b</p></foreignObject></svg><p id="kept">c</p>"#;
    for (kind, out) in both(page) {
        for gone in ["f", "s", "i", "fo"] {
            assert!(
                !out.targets.iter().any(|t| t == gone),
                "{kind} {gone}: {:?}",
                out.targets
            );
        }
        assert!(out.targets.iter().any(|t| t == "kept"), "{kind}");
        // Every target is an element of the page.
        for target in &out.targets {
            assert!(
                out.html.contains(&format!(r#"id="{target}""#)),
                "{kind} {target}: {}",
                out.html
            );
        }
    }
}

#[test]
fn many_failed_images_and_ids_under_one_parent_take_linear_time() {
    let page = |n: usize| {
        let mut page = String::from("<div>");
        for i in 0..n {
            page.push_str(&format!(
                r#"<img src="https://away.example/{i}.png"><span id="i{i}">{i}</span>"#
            ));
        }
        page.push_str("</div>");
        page
    };
    let timed = |n: usize| {
        let page = page(n);
        let start = Instant::now();
        let markdown = md(&page);
        let markdown_took = start.elapsed();
        let start = Instant::now();
        let html_page = html(&page);
        let html_took = start.elapsed();
        assert_eq!(markdown.targets.len(), n);
        assert_eq!(
            markdown
                .html
                .matches(r#"class="tasty-image-failed""#)
                .count(),
            n
        );
        assert_eq!(html_page.targets.len(), n);
        (markdown_took, html_took)
    };
    let (small, large) = (2_000, 20_000);
    let (small_markdown, small_html) = timed(small);
    let (large_markdown, large_html) = timed(large);
    eprintln!(
        "linear: markdown {small} {small_markdown:?}, {large} {large_markdown:?}; html {small} {small_html:?}, {large} {large_html:?}"
    );
    // Ten times the nodes: a cost that grew with their square would take a hundred times.
    for (s, l) in [(small_markdown, large_markdown), (small_html, large_html)] {
        assert!(l < s * 30 + Duration::from_secs(2), "{s:?} then {l:?}");
    }
}

#[test]
fn table_alignment_stays_without_a_style() {
    let out = md("| a | b | c |\n|:--|:-:|--:|\n| 1 | 2 | 3 |\n");
    assert!(
        out.html.contains(r#"<th align="left">a</th>"#),
        "{}",
        out.html
    );
    assert!(
        out.html.contains(r#"<td align="center">2</td>"#),
        "{}",
        out.html
    );
    assert!(
        out.html.contains(r#"<td align="right">3</td>"#),
        "{}",
        out.html
    );
    assert!(!out.html.contains("style"), "{}", out.html);
}

#[test]
fn markdown_renders_as_the_desktop_viewer_parses_it() {
    let out = md(concat!(
        "---\ntitle: hidden\n---\n",
        "# Title\n\n",
        "A *b* **c** ~~d~~ `e` \"f\" -- g...\n\n",
        "- [x] done\n- [ ] open\n\n",
        "| h |\n|---|\n| v |\n\n",
        "Note[^1].\n\n[^1]: The note.\n\n",
        "term\n: definition\n\n",
        "> [!NOTE]\n> careful\n\n",
        "```rust\nfn main() {}\n```\n",
    ));
    let h = &out.html;
    assert!(!h.contains("hidden"), "{h}");
    assert!(h.contains(r#"<h1 id="title">Title</h1>"#), "{h}");
    assert!(
        h.contains("<em>b</em> <strong>c</strong> <del>d</del> <code>e</code> \u{201c}f\u{201d} \u{2013} g\u{2026}"),
        "{h}"
    );
    assert!(
        h.contains(r#"<input disabled="" type="checkbox" checked="">"#),
        "{h}"
    );
    assert!(h.contains(r#"<input disabled="" type="checkbox">"#), "{h}");
    assert!(
        h.contains("<table><thead><tr><th>h</th></tr></thead><tbody>"),
        "{h}"
    );
    assert!(
        h.contains(r#"<sup class="footnote-reference"><a href="/l/0">1</a></sup>"#),
        "{h}"
    );
    assert!(
        h.contains(r#"<div class="footnote-definition" id="1">"#),
        "{h}"
    );
    assert!(h.contains("<dt>term</dt>"), "{h}");
    assert!(h.contains("<dd>definition</dd>"), "{h}");
    assert!(
        h.contains(r#"<blockquote class="markdown-alert-note">"#),
        "{h}"
    );
    assert!(
        h.contains(r#"<pre><code class="language-rust hljs"><span class="hljs-keyword">fn</span>"#),
        "{h}"
    );
    assert_eq!(out.links, ["#1"]);
    assert_eq!(out.targets, ["title", "1"]);
}

#[test]
fn diagrams_are_listed_and_drawn_where_the_app_has_an_image() {
    let source = "```mermaid\ngraph TD; A-->B\n```\n\ntext\n\n```Mermaid\nsequenceDiagram\n```\n\n<pre><code class=\"language-mermaid\">pie</code></pre>\n";
    let out = md(source);
    assert_eq!(
        out.diagrams,
        ["graph TD; A-->B\n", "sequenceDiagram\n", "pie"]
    );
    assert!(!out.html.contains("tasty-diagram"), "{}", out.html);
    let out = render_markdown(
        source.as_bytes(),
        &MarkdownOptions {
            image_failed_words: String::new(),
            diagram_images: vec![
                "/a/diagram-0.svg".into(),
                String::new(),
                "https://away.example/x.svg".into(),
            ],
        },
    )
    .unwrap();
    assert_eq!(out.diagrams.len(), 3);
    assert!(
        out.html
            .contains(r#"<p class="tasty-diagram"><img src="/a/diagram-0.svg" alt=""></p>"#),
        "{}",
        out.html
    );
    assert_eq!(
        out.html
            .to_ascii_lowercase()
            .matches("language-mermaid")
            .count(),
        2,
        "{}",
        out.html
    );
    assert!(!out.html.contains("away.example"), "{}", out.html);
}

#[test]
fn ids_of_an_html_page_are_its_targets() {
    let out =
        html(r#"<h1 id="top">a</h1><p id="x">b</p><span id="top">c</span><div id="">d</div>"#);
    assert_eq!(out.targets, ["top", "x"]);
}

#[test]
fn an_html_document_keeps_the_attributes_of_its_html_and_body() {
    let out = html(concat!(
        r#"<!doctype html><html lang="en" id="doc" onload="x()" data-x="1" style="background:#111">"#,
        r#"<head><title>T</title></head><body class="dark wide" id="top" dir="rtl" style="color:#eee;margin:0" onclick="x()">"#,
        r##"<p id="p"><a href="#top">up</a></p></body></html>"##,
    ));
    let pairs = |attrs: &[DocAttribute]| {
        attrs
            .iter()
            .map(|a| (a.name.clone(), a.value.clone()))
            .collect::<Vec<_>>()
    };
    let want = |list: &[(&str, &str)]| {
        list.iter()
            .map(|(n, v)| (n.to_string(), v.to_string()))
            .collect::<Vec<_>>()
    };
    assert_eq!(
        pairs(&out.html_attributes),
        want(&[("id", "doc"), ("style", "background:#111"), ("lang", "en")])
    );
    assert_eq!(
        pairs(&out.body_attributes),
        want(&[
            ("id", "top"),
            ("class", "dark wide"),
            ("style", "color:#eee;margin:0"),
            ("dir", "rtl")
        ])
    );
    assert_eq!(out.targets, ["doc", "top", "p"]);
    assert_eq!(out.html, r#"<p id="p"><a href="/l/0">up</a></p>"#);
    let out = html("<p>x</p>");
    assert!(out.html_attributes.is_empty() && out.body_attributes.is_empty());
    assert!(md("x").body_attributes.is_empty());
}

#[test]
fn a_whole_html_document_keeps_its_body() {
    let out = html(
        "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\"><title>T</title><style>b{}</style><script>x()</script></head><body><p>kept</p></body></html>",
    );
    assert_eq!(out.html, "<style>b{}</style><p>kept</p>");
}

#[test]
fn bytes_that_are_not_utf8_are_not_a_document() {
    assert_eq!(
        render_markdown(b"\xff\xfe", &MarkdownOptions::default()),
        Err(DocRenderError::NotText)
    );
    assert_eq!(render_html(b"a\xc3"), Err(DocRenderError::NotText));
    assert_eq!(md("\u{FEFF}# A").targets, ["a"]);
}

#[test]
fn an_svg_document_is_checked_and_kept_or_cleaned() {
    let source = r##"<svg xmlns="http://www.w3.org/2000/svg" id="top"><script>x()</script><a href="#top"><rect/></a></svg>"##;
    let out = render_svg(source.as_bytes(), false).unwrap();
    // As it is, but for its links, which go to the app.
    assert_eq!(
        out.html,
        source.replace(r##"href="#top""##, r#"href="/l/0""#)
    );
    assert_eq!(out.targets, ["top"]);
    assert_eq!(out.links, ["#top"]);
    let out = render_svg(source.as_bytes(), true).unwrap();
    assert_eq!(
        out.html,
        r#"<svg xmlns="http://www.w3.org/2000/svg" id="top"><a href="/l/0"><rect></rect></a></svg>"#
    );
    assert_eq!(out.links, ["#top"]);
    assert_eq!(out.targets, ["top"]);
    assert_eq!(
        render_svg(b"# not an svg", false),
        Err(DocRenderError::NotSvg)
    );
    assert_eq!(render_svg(b"\xff", false), Err(DocRenderError::NotText));
}

#[test]
fn a_diagram_comes_out_without_links_or_loads() {
    let svg = clean_diagram_svg(
        r#"<svg xmlns="http://www.w3.org/2000/svg"><style>.a{fill:red}</style><a href="https://away.example/"><text>t</text></a></svg>"#,
    )
    .unwrap();
    assert_eq!(
        svg,
        r#"<svg xmlns="http://www.w3.org/2000/svg"><style>.a{fill:red}</style><text>t</text></svg>"#
    );
    assert_eq!(clean_diagram_svg("<p>x</p>"), Err(DocRenderError::NotSvg));
}

#[test]
fn math_is_drawn_ahead_with_no_style_attribute_left() {
    let out = md("Inline $x^2 + \\frac{1}{2}$ and\n\n$$\\sqrt{a} \\color{red}{b}$$\n");
    let h = &out.html;
    assert!(
        h.contains(r#"<span class="math math-inline"><span class="katex">"#),
        "{h}"
    );
    assert!(
        h.contains(r#"<span class="math math-display"><span class="katex-display">"#),
        "{h}"
    );
    assert!(h.contains("<math"), "{h}");
    assert_eq!(h.matches("style=").count(), 0, "{h}");
    assert!(h.contains("tasty-k"), "{h}");
    assert!(out.style.contains("!important"), "{}", out.style);
    // The control: KaTeX writes styles, so the count above is the conversion's.
    let mut engine = engine::Engine::new().unwrap();
    let raw = engine.katex(r"\sqrt{a} \color{red}{b}", true).unwrap();
    assert!(raw.matches("style=").count() > 0, "{raw}");
    // Every class the body uses is in the sheet.
    for n in 0.. {
        let class = format!("tasty-k{n}");
        if !h.contains(&format!("{class} ")) && !h.contains(&format!("{class}\"")) {
            assert!(n > 0);
            break;
        }
        assert!(
            out.style.contains(&format!(".{class}{{")),
            "{class}: {}",
            out.style
        );
    }
}

#[test]
fn code_is_highlighted_ahead_but_diagrams_and_unknown_languages_are_not() {
    let out = md(
        "```rust\nfn main() {}\n```\n\n```mermaid\ngraph TD\n```\n\n```nosuch\nx\n```\n\n    indented\n",
    );
    let h = &out.html;
    assert!(
        h.contains(r#"<code class="language-rust hljs"><span class="hljs-keyword">fn</span>"#),
        "{h}"
    );
    assert!(
        h.contains(r#"<code class="language-mermaid">graph TD"#),
        "{h}"
    );
    assert!(h.contains(r#"<code class="language-nosuch">x"#), "{h}");
    assert!(out.style.is_empty());
}

#[test]
fn a_formula_cannot_bring_markup_or_links() {
    let out = md(
        "$\\href{javascript:alert(1)}{x} \\htmlStyle{color:red}{y} </span><img src=x onerror=alert(1)>$",
    );
    let markup = markup_of(&out.html);
    for gone in ["javascript", "onerror", "<img", "<a "] {
        assert!(!markup.contains(gone), "{gone}: {}", out.html);
    }
}

#[test]
fn math_and_code_past_the_time_of_a_page_keep_their_source() {
    let options = MarkdownOptions::default();
    let page = |n: usize| {
        let mut page = String::new();
        for i in 0..n {
            page.push_str(&format!("$x_{{{i}}}$ "));
        }
        page.push_str("\n\n```rust\nfn last() {}\n```\n");
        page
    };
    let drawn = |out: &DocRendered| out.html.matches(r#"<span class="katex">"#).count();
    let left = |out: &DocRendered| {
        out.html
            .matches(r#"<span class="math math-inline">x_{"#)
            .count()
    };
    // The control: a few formulas and the code block are all drawn.
    let out = render_markdown_within(
        page(10).as_bytes(),
        &options,
        math::Scripts::with_time_limit(Duration::from_secs(10)),
    )
    .unwrap();
    assert!(!out.incomplete);
    assert_eq!((drawn(&out), left(&out)), (10, 0), "{}", out.html);
    assert!(out.html.contains("hljs"), "{}", out.html);

    let n = 50_000;
    let limit = Duration::from_secs(1);
    let start = Instant::now();
    let out = render_markdown_within(
        page(n).as_bytes(),
        &options,
        math::Scripts::with_time_limit(limit),
    )
    .unwrap();
    let took = start.elapsed();
    eprintln!(
        "time limit {limit:?}: {} of {n} formulas drawn, page took {took:?}",
        drawn(&out)
    );
    assert!(out.incomplete);
    assert!(drawn(&out) < n);
    assert_eq!(drawn(&out) + left(&out), n);
    // The code block after the last formula keeps its text, and the page is whole.
    assert!(
        out.html
            .contains(r#"<code class="language-rust">fn last() {}"#),
        "{}",
        &out.html[out.html.len().saturating_sub(300)..]
    );
    assert!(took < limit + Duration::from_secs(20), "{took:?}");
}
