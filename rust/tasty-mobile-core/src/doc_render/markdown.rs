//! Markdown to HTML, before the sanitizer: the desktop viewer's parser and options, heading ids
//! by its rule, and code fences named by their first word only.

use std::collections::HashMap;

use pulldown_cmark::{CodeBlockKind, Event, Options, Parser, Tag, TagEnd};

/// The desktop viewer's parser options: tables, task lists, strikethrough, footnotes, definition
/// lists, both metadata blocks (not shown), smart punctuation, GFM blockquote kinds and math.
fn parser_options() -> Options {
    Options::ENABLE_TABLES
        | Options::ENABLE_TASKLISTS
        | Options::ENABLE_STRIKETHROUGH
        | Options::ENABLE_FOOTNOTES
        | Options::ENABLE_DEFINITION_LIST
        | Options::ENABLE_YAML_STYLE_METADATA_BLOCKS
        | Options::ENABLE_PLUSES_DELIMITED_METADATA_BLOCKS
        | Options::ENABLE_SMART_PUNCTUATION
        | Options::ENABLE_GFM
        | Options::ENABLE_MATH
}

/// The HTML of a Markdown text, not yet sanitized.
pub(crate) fn to_html(source: &str) -> String {
    let events: Vec<Event> = Parser::new_ext(source, parser_options())
        .map(name_code_fence)
        .collect();
    let events = give_heading_ids(events);
    let mut html = String::with_capacity(source.len() * 3 / 2);
    pulldown_cmark::html::push_html(&mut html, events.into_iter());
    html
}

/// Keeps only the first word of a code fence's info string, in `[A-Za-z0-9_+-]`, at most 32
/// characters, as the desktop viewer does: it names the language and nothing else.
fn name_code_fence(event: Event<'_>) -> Event<'_> {
    match event {
        Event::Start(Tag::CodeBlock(CodeBlockKind::Fenced(info))) => {
            let lang: String = info
                .split(' ')
                .next()
                .unwrap_or("")
                .chars()
                .filter(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '+' | '_'))
                .take(32)
                .collect();
            Event::Start(Tag::CodeBlock(CodeBlockKind::Fenced(lang.into())))
        }
        other => other,
    }
}

/// Gives every heading the id the desktop viewer gives it ([`Slugger`]), from the text and code
/// inside it.
fn give_heading_ids(mut events: Vec<Event<'_>>) -> Vec<Event<'_>> {
    let mut slugger = Slugger::default();
    let mut open: Option<(usize, String)> = None;
    let mut ids = Vec::new();
    for (i, event) in events.iter().enumerate() {
        match event {
            Event::Start(Tag::Heading { .. }) => open = Some((i, String::new())),
            Event::End(TagEnd::Heading(_)) => {
                if let Some((start, text)) = open.take() {
                    ids.push((start, slugger.slug(&text)));
                }
            }
            Event::Text(t) | Event::Code(t) => {
                if let Some((_, text)) = open.as_mut() {
                    text.push_str(t);
                }
            }
            _ => {}
        }
    }
    for (start, slug) in ids {
        if let Event::Start(Tag::Heading {
            level,
            classes,
            attrs,
            ..
        }) = std::mem::replace(&mut events[start], Event::SoftBreak)
        {
            events[start] = Event::Start(Tag::Heading {
                level,
                id: Some(slug.into()),
                classes,
                attrs,
            });
        }
    }
    events
}

/// The desktop viewer's heading ids: lower case, spaces to one hyphen, letters, digits, `-` and
/// `_` kept, `heading` when nothing is left, and `-1`, `-2`… for a name seen before.
#[derive(Default)]
struct Slugger {
    seen: HashMap<String, u32>,
}

impl Slugger {
    fn slug(&mut self, text: &str) -> String {
        let mut base = String::with_capacity(text.len());
        for c in text.chars() {
            if c.is_whitespace() {
                if !base.ends_with('-') && !base.is_empty() {
                    base.push('-');
                }
            } else if c.is_alphanumeric() || c == '-' || c == '_' {
                base.extend(c.to_lowercase());
            }
        }
        let base = base.trim_matches('-');
        let base = if base.is_empty() { "heading" } else { base }.to_string();
        let count = self.seen.entry(base.clone()).or_insert(0);
        let slug = if *count == 0 {
            base
        } else {
            format!("{base}-{count}")
        };
        *count += 1;
        slug
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn headings_get_the_desktop_ids() {
        let html = to_html("# Hello, World!\n\n## Hello World\n\n## `code` *x*\n\n## !!!\n");
        assert!(html.contains(r#"<h1 id="hello-world">"#), "{html}");
        assert!(html.contains(r#"<h2 id="hello-world-1">"#), "{html}");
        assert!(html.contains(r#"<h2 id="code-x">"#), "{html}");
        assert!(html.contains(r#"<h2 id="heading">"#), "{html}");
    }

    #[test]
    fn a_fence_keeps_only_its_language() {
        let html = to_html("```rust\" onclick=x extra\nfn main() {}\n```\n");
        assert!(
            html.contains(r#"<pre><code class="language-rust">"#),
            "{html}"
        );
        assert!(!html.contains("onclick="), "{html}");
    }
}
