//! The text of an OpenSSH client configuration, read and changed only as far as the app's own
//! changes need: which lines start `Host` and `Match` blocks, the patterns of a `Host` line, the
//! `User` line of a block, and the words of a new block.
//!
//! Lines are split into words like OpenSSH's `ssh_config` reader (and the SSH library's): white
//! space at the end of a line, `\r` included, is dropped; a line that is empty or starts with
//! `#` has no keyword; the keyword ends at white space or `=`, and one `=` with white space
//! around it may stand between the keyword and the arguments. The arguments are split at white
//! space outside quotes; `"` and `'` quote; a backslash before `'`, `"` or a backslash, and
//! outside quotes before a space, stands for that character; a word that starts with `#` ends
//! the line. A line with an open quote has no arguments here, so it never counts as a match.
//!
//! The app writes only words that need none of those rules except double quotes around white
//! space, and refuses the characters that OpenSSH would read in another way in the values it
//! writes (`%` tokens, `${` variables, quotes and backslashes).

use crate::profiles::{MAX_ALIAS_LEN, is_valid_alias, ssh_alias_destination_problem};

/// One line of the text.
struct Line<'a> {
    /// Where the line starts in the text, in bytes.
    start: usize,
    /// Where the next line starts: after the line break, or the end of the text.
    next: usize,
    /// The line without its line break.
    content: &'a str,
    /// The keyword in lowercase, or `None` for a blank or comment line.
    keyword: Option<String>,
    /// The arguments after the keyword, or `None` when a quote is left open.
    args: Option<Vec<String>>,
}

impl Line<'_> {
    fn is(&self, keyword: &str) -> bool {
        self.keyword.as_deref() == Some(keyword)
    }

    fn starts_block(&self) -> bool {
        self.is("host") || self.is("match")
    }

    /// Whether this is a `Host` line whose only pattern is exactly `alias`.
    fn is_host_of(&self, alias: &str) -> bool {
        self.is("host") && matches!(self.args.as_deref(), Some([only]) if only == alias)
    }

    fn is_comment(&self) -> bool {
        self.content.trim_start().starts_with('#')
    }

    /// The white space before the keyword.
    fn indent(&self) -> &str {
        let trimmed = self.content.trim_start();
        &self.content[..self.content.len() - trimmed.len()]
    }
}

fn lines(text: &str) -> Vec<Line<'_>> {
    let mut out = Vec::new();
    let mut start = 0;
    for raw in text.split_inclusive('\n') {
        let next = start + raw.len();
        let content = raw.strip_suffix('\n').unwrap_or(raw);
        let (keyword, args) = split_line(content);
        out.push(Line {
            start,
            next,
            content,
            keyword,
            args,
        });
        start = next;
    }
    out
}

/// The keyword in lowercase and the arguments of one line.
fn split_line(content: &str) -> (Option<String>, Option<Vec<String>>) {
    let line = content.trim();
    if line.is_empty() || line.starts_with('#') {
        return (None, Some(Vec::new()));
    }
    let end = line
        .find(|c: char| c.is_whitespace() || c == '=')
        .unwrap_or(line.len());
    let keyword = line[..end].to_ascii_lowercase();
    let mut rest = line[end..].trim_start();
    if let Some(after) = rest.strip_prefix('=') {
        rest = after.trim_start();
    }
    (Some(keyword), split_args(rest))
}

/// OpenSSH's `argv_split` with comments ending the line. `None` when a quote is left open.
fn split_args(text: &str) -> Option<Vec<String>> {
    let mut args = Vec::new();
    let mut chars = text.chars().peekable();
    loop {
        while chars.next_if(|c| *c == ' ' || *c == '\t').is_some() {}
        match chars.peek() {
            None | Some('#') => return Some(args),
            Some(_) => {}
        }
        let mut word = String::new();
        let mut quote = None;
        while let Some(c) = chars.next() {
            if c == '\\' {
                match chars.peek() {
                    Some(&n)
                        if n == '\'' || n == '"' || n == '\\' || (quote.is_none() && n == ' ') =>
                    {
                        word.push(n);
                        chars.next();
                    }
                    _ => word.push(c),
                }
            } else if quote.is_none() && (c == ' ' || c == '\t') {
                break;
            } else if quote.is_none() && (c == '"' || c == '\'') {
                quote = Some(c);
            } else if quote == Some(c) {
                quote = None;
            } else {
                word.push(c);
            }
        }
        if quote.is_some() {
            return None;
        }
        args.push(word);
    }
}

/// The line break of the text: `\r\n` when its first line ends so, `\n` otherwise.
fn line_break(text: &str) -> &'static str {
    match text.find('\n') {
        Some(i) if text[..i].ends_with('\r') => "\r\n",
        _ => "\n",
    }
}

/// The aliases of the `Host` lines with one pattern that is a plain alias (no wildcard, no
/// negation, no list), in text order, each once. A profile can be made for each.
pub(crate) fn host_aliases(text: &str) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for line in lines(text) {
        if !line.is("host") {
            continue;
        }
        if let Some([alias]) = line.args.as_deref()
            && is_valid_alias(alias)
            && !out.contains(alias)
        {
            out.push(alias.clone());
        }
    }
    out
}

/// Whether the text has a `Host` line whose only pattern is exactly `alias`.
pub(crate) fn has_host_block(text: &str, alias: &str) -> bool {
    lines(text).iter().any(|line| line.is_host_of(alias))
}

/// Why an alias cannot be put on a new `Host` line. The screens check in this order and say the
/// first that applies.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum AliasProblem {
    /// The alias is empty.
    Empty,
    /// It is longer than 255 bytes.
    TooLong,
    /// It has white space, a control character, or one of `*`, `?`, `!`, `,`, `"`, `'` and `\`.
    Characters,
    /// It starts with `#` or `=`, which a `Host` line reads otherwise.
    ReadsOtherwise,
    /// It reads as another destination ([`ssh_alias_destination_problem`]).
    NotDestination,
}

/// The first problem of `alias` for a new `Host` line, or `None` when it can be written. The
/// saved alias rules ([`is_valid_alias`]) come first, then what a `Host` line reads in another way
/// (`'`, `\`, `#` or `=` at the start; a `=` right after the keyword is read as the separator),
/// then the destination rules.
pub(crate) fn alias_problem(alias: &str) -> Option<AliasProblem> {
    if alias.is_empty() {
        return Some(AliasProblem::Empty);
    }
    if alias.len() > MAX_ALIAS_LEN {
        return Some(AliasProblem::TooLong);
    }
    if !is_valid_alias(alias) || alias.contains(['\'', '\\']) {
        return Some(AliasProblem::Characters);
    }
    if alias.starts_with(['#', '=']) {
        return Some(AliasProblem::ReadsOtherwise);
    }
    if ssh_alias_destination_problem(alias.to_owned()).is_some() {
        return Some(AliasProblem::NotDestination);
    }
    None
}

/// Checks an alias for a new `Host` line ([`alias_problem`]).
pub(crate) fn check_alias(alias: &str) -> Result<(), String> {
    let Some(problem) = alias_problem(alias) else {
        return Ok(());
    };
    Err(match problem {
        AliasProblem::Empty | AliasProblem::TooLong | AliasProblem::Characters => format!(
            "the alias {alias:?} is not 1 to 255 bytes without white space, control characters, \
             *, ?, !, ,, \", ' and \\"
        ),
        AliasProblem::ReadsOtherwise => {
            format!("the alias {alias:?} reads otherwise on a Host line (# or = at the start)")
        }
        AliasProblem::NotDestination => format!(
            "the alias {alias:?} reads as another destination ({:?})",
            ssh_alias_destination_problem(alias.to_owned())
        ),
    })
}

/// A `Host` line whose one pattern is a single name, as the screens list it to make a host of:
/// the name, how many such lines name it, and why it cannot be a host's alias, if it cannot.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct HostBlock {
    pub(crate) alias: String,
    pub(crate) count: u32,
    pub(crate) problem: Option<AliasProblem>,
}

/// The `Host` lines with one pattern that is a single name (no wildcard `*` or `?`, no negation
/// `!`, no `,` list), each name once in text order, with the number of lines that name it and
/// its [`alias_problem`]. Unlike [`host_aliases`], a name the alias rules refuse is listed too,
/// so a screen can say why it is not offered.
pub(crate) fn host_blocks(text: &str) -> Vec<HostBlock> {
    let mut out: Vec<HostBlock> = Vec::new();
    for line in lines(text) {
        if !line.is("host") {
            continue;
        }
        let Some([name]) = line.args.as_deref() else {
            continue;
        };
        if name.is_empty() || name.contains(['*', '?', '!', ',']) {
            continue;
        }
        match out.iter_mut().find(|block| &block.alias == name) {
            Some(block) => block.count += 1,
            None => out.push(HostBlock {
                alias: name.clone(),
                count: 1,
                problem: alias_problem(name),
            }),
        }
    }
    out
}

/// `value` as one config word: refused when it is empty or has a control character, a quote,
/// a backslash, a `%` token or a `${` variable; in double quotes when it has white space or
/// starts with `#` or `=`.
pub(crate) fn config_word(field: &str, value: &str) -> Result<String, String> {
    if value.is_empty() {
        return Err(format!("the {field} is empty"));
    }
    if value.chars().any(char::is_control)
        || value.contains(['"', '\'', '\\', '%'])
        || value.contains("${")
    {
        return Err(format!(
            "the {field} {value:?} has a control character, a quote, a backslash, % or ${{"
        ));
    }
    if value.contains(char::is_whitespace) || value.starts_with(['#', '=']) {
        Ok(format!("\"{value}\""))
    } else {
        Ok(value.to_owned())
    }
}

/// The text with `block` (lines without line breaks, the `Host` line first) put before the
/// first `Host` or `Match` line, after the global lines and before the comment lines right
/// above that line, with a blank line after it; at the end when there is no such line.
pub(crate) fn add_block(text: &str, block: &[String]) -> String {
    let eol = line_break(text);
    let mut new_block = String::new();
    for line in block {
        new_block.push_str(line);
        new_block.push_str(eol);
    }
    let all = lines(text);
    if let Some(first) = all.iter().position(Line::starts_block) {
        let mut at = first;
        while at > 0 && all[at - 1].is_comment() {
            at -= 1;
        }
        let offset = all[at].start;
        return format!("{}{new_block}{eol}{}", &text[..offset], &text[offset..]);
    }
    let mut out = text.to_owned();
    if !out.is_empty() {
        if !out.ends_with('\n') {
            out.push_str(eol);
        }
        if all
            .last()
            .is_some_and(|line| !line.content.trim().is_empty())
        {
            out.push_str(eol);
        }
    }
    out.push_str(&new_block);
    out
}

/// The `Host` block of an alias as [`set_user`] sees it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum UserBlock {
    /// No `Host` line whose only pattern is the alias.
    Missing,
    /// More than one such line.
    Several,
    /// One such block, without a `User` line: [`set_user`] can put one in.
    WithoutUser,
    /// One such block with a `User` line.
    WithUser,
}

/// The `Host` block of exactly `alias` in `text`.
pub(crate) fn user_block(text: &str, alias: &str) -> UserBlock {
    let all = lines(text);
    let hosts: Vec<usize> = (0..all.len())
        .filter(|&i| all[i].is_host_of(alias))
        .collect();
    match hosts.as_slice() {
        [] => UserBlock::Missing,
        [host] => {
            let has_user = all[host + 1..]
                .iter()
                .take_while(|line| !line.starts_block())
                .any(|line| line.is("user"));
            if has_user {
                UserBlock::WithUser
            } else {
                UserBlock::WithoutUser
            }
        }
        _ => UserBlock::Several,
    }
}

/// Why [`set_user`] cannot change the text.
#[derive(Debug, PartialEq, Eq)]
pub(crate) enum UserEdit {
    /// The block already gives this user: nothing to change.
    Same,
    /// The text, which is not changed, has no single `Host` block of exactly the alias, or the
    /// block gives another user or a `User` line that does not read.
    Refused(String),
}

/// The text with `User <word>` put right after the only `Host` line of exactly `alias`, with
/// the indent of the block's first line (four spaces when it has none).
pub(crate) fn set_user(
    text: &str,
    alias: &str,
    word: &str,
    user: &str,
) -> Result<String, UserEdit> {
    let all = lines(text);
    let hosts: Vec<usize> = (0..all.len())
        .filter(|&i| all[i].is_host_of(alias))
        .collect();
    let &[host] = hosts.as_slice() else {
        return Err(UserEdit::Refused(format!(
            "the config has {} Host lines of exactly {alias:?}, not one",
            hosts.len()
        )));
    };
    let body = all[host + 1..]
        .iter()
        .take_while(|line| !line.starts_block())
        .filter(|line| line.keyword.is_some());
    let mut indent = None;
    for line in body {
        indent.get_or_insert(line.indent());
        if line.is("user") {
            return match line.args.as_deref() {
                Some([given]) if given == user => Err(UserEdit::Same),
                _ => Err(UserEdit::Refused(format!(
                    "the Host block of {alias:?} already has a User line"
                ))),
            };
        }
    }
    let indent = match indent {
        Some(indent) if !indent.is_empty() => indent,
        _ => "    ",
    };
    let eol = line_break(text);
    let line = &all[host];
    let mut out = String::with_capacity(text.len() + word.len() + 16);
    out.push_str(&text[..line.next]);
    if line.next == text.len() && !text.ends_with('\n') {
        out.push_str(eol);
    }
    out.push_str(&format!("{indent}User {word}{eol}"));
    out.push_str(&text[line.next..]);
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn words_split_like_openssh() {
        let line = |text: &str| split_line(text);
        assert_eq!(
            line("  HostName=example.org  \r"),
            (Some("hostname".into()), Some(vec!["example.org".into()]))
        );
        assert_eq!(
            line("Host = a \"b c\" 'd e' f\\ g h\\\"i # tail"),
            (
                Some("host".into()),
                Some(vec![
                    "a".into(),
                    "b c".into(),
                    "d e".into(),
                    "f g".into(),
                    "h\"i".into()
                ])
            )
        );
        assert_eq!(
            line("Host a#b"),
            (Some("host".into()), Some(vec!["a#b".into()]))
        );
        assert_eq!(line("Host \"a"), (Some("host".into()), None));
        assert_eq!(line("   # Host a"), (None, Some(Vec::new())));
        assert_eq!(line(""), (None, Some(Vec::new())));
    }

    #[test]
    fn host_aliases_are_the_single_plain_patterns() {
        let text = "Host *\nHost a\nHost b c\n  host \"d\"\nHost !e\nHost a\nMatch host f\n\
                    Host g*\nHost h,i\nHost #j\n# Host k\nHost  l  # note\n";
        assert_eq!(host_aliases(text), ["a", "d", "l"]);
    }

    #[test]
    fn alias_checks_refuse_what_a_host_line_reads_otherwise() {
        assert!(check_alias("box").is_ok());
        for bad in [
            "#box",
            "a'b",
            "a\\b",
            "a b",
            "a*",
            "",
            "user@box",
            "-box",
            "ssh://box",
        ] {
            assert!(check_alias(bad).is_err(), "{bad:?}");
        }
    }

    #[test]
    fn the_first_alias_problem_is_told() {
        let long = "a".repeat(256);
        for (alias, problem) in [
            ("box", None),
            ("", Some(AliasProblem::Empty)),
            (long.as_str(), Some(AliasProblem::TooLong)),
            ("a b", Some(AliasProblem::Characters)),
            ("a'b", Some(AliasProblem::Characters)),
            ("a\\b", Some(AliasProblem::Characters)),
            ("a*", Some(AliasProblem::Characters)),
            ("#box", Some(AliasProblem::ReadsOtherwise)),
            ("=office", Some(AliasProblem::ReadsOtherwise)),
            ("#a b", Some(AliasProblem::Characters)),
            ("-box", Some(AliasProblem::NotDestination)),
            ("user@box", Some(AliasProblem::NotDestination)),
            ("ssh://box", Some(AliasProblem::NotDestination)),
            ("a$b", Some(AliasProblem::NotDestination)),
        ] {
            assert_eq!(alias_problem(alias), problem, "{alias:?}");
            assert_eq!(check_alias(alias).is_ok(), problem.is_none(), "{alias:?}");
        }
        assert_eq!(alias_problem(&"a".repeat(255)), None);
    }

    #[test]
    fn host_blocks_list_single_names_with_their_count_and_problem() {
        let text = "Host *\nHost nas\nHost b c\nHost \"staging db\"\nHost lab\nHost !e\n\
                    Host -oProxyCommand\nHost g?\nHost h,i\nhost lab\nMatch host lab\nHost nas2\n";
        let block = |alias: &str, count, problem| HostBlock {
            alias: alias.to_owned(),
            count,
            problem,
        };
        assert_eq!(
            host_blocks(text),
            [
                block("nas", 1, None),
                block("staging db", 1, Some(AliasProblem::Characters)),
                block("lab", 2, None),
                block("-oProxyCommand", 1, Some(AliasProblem::NotDestination)),
                block("nas2", 1, None),
            ]
        );
    }

    #[test]
    fn config_words_are_quoted_or_refused() {
        assert_eq!(config_word("user", "me"), Ok("me".into()));
        assert_eq!(config_word("user", "my name"), Ok("\"my name\"".into()));
        assert_eq!(config_word("user", "#me"), Ok("\"#me\"".into()));
        assert_eq!(config_word("user", "=me"), Ok("\"=me\"".into()));
        for bad in ["", "a%h", "a${HOME}", "a\"b", "a'b", "a\\b", "a\tb\n"] {
            assert!(config_word("user", bad).is_err(), "{bad:?}");
        }
        // Each written word reads back as the value.
        for value in ["me", "my name", "#me", "=me", "a$b"] {
            let word = config_word("user", value).expect("word");
            assert_eq!(
                split_line(&format!("User {word}")).1,
                Some(vec![value.to_owned()]),
                "{value:?}"
            );
        }
    }

    fn block(alias: &str) -> Vec<String> {
        vec![format!("Host {alias}"), "    HostName example.org".into()]
    }

    #[test]
    fn add_host_goes_before_the_first_host_line_and_its_comments() {
        let text = "User global\n\n# about a\n# more\nHost a\n    Port 22\n";
        assert_eq!(
            add_block(text, &block("new")),
            "User global\n\nHost new\n    HostName example.org\n\n# about a\n# more\nHost a\n    \
             Port 22\n"
        );
        let text = "Match all\n    User x\n";
        assert!(add_block(text, &block("new")).starts_with("Host new\n"));
    }

    #[test]
    fn add_host_goes_at_the_end_without_a_block_and_keeps_crlf() {
        assert_eq!(
            add_block("", &block("n")),
            "Host n\n    HostName example.org\n"
        );
        assert_eq!(
            add_block("User me", &block("n")),
            "User me\n\nHost n\n    HostName example.org\n"
        );
        assert_eq!(
            add_block("User me\r\n\r\n", &block("n")),
            "User me\r\n\r\nHost n\r\n    HostName example.org\r\n"
        );
    }

    #[test]
    fn set_user_only_edits_an_exact_host_block() {
        let text = "Host a b\n  Port 1\nHost a\n\tPort 2\nHost c\n";
        assert_eq!(
            set_user(text, "a", "me", "me"),
            Ok("Host a b\n  Port 1\nHost a\n\tUser me\n\tPort 2\nHost c\n".into())
        );
        assert_eq!(
            set_user("Host c", "c", "me", "me"),
            Ok("Host c\n    User me\n".into())
        );
        assert_eq!(
            set_user("Host c\r\n", "c", "me", "me"),
            Ok("Host c\r\n    User me\r\n".into())
        );
        assert!(matches!(
            set_user(text, "b", "me", "me"),
            Err(UserEdit::Refused(_))
        ));
        let twice = "Host a\nHost a\n";
        assert!(matches!(
            set_user(twice, "a", "me", "me"),
            Err(UserEdit::Refused(_))
        ));
        let given = "Host a\n  User me\n";
        assert_eq!(set_user(given, "a", "me", "me"), Err(UserEdit::Same));
        assert!(matches!(
            set_user(given, "a", "you", "you"),
            Err(UserEdit::Refused(_))
        ));
        // A User line of the next block is not this block's.
        assert!(set_user("Host a\nHost b\n  User x\n", "a", "me", "me").is_ok());
    }

    #[test]
    fn the_user_block_of_an_alias_is_told() {
        let text = "Host a\n  User x\nHost b\n  Port 2\nHost c\nHost c\nHost d e\n";
        assert_eq!(user_block(text, "a"), UserBlock::WithUser);
        assert_eq!(user_block(text, "b"), UserBlock::WithoutUser);
        assert_eq!(user_block(text, "c"), UserBlock::Several);
        assert_eq!(user_block(text, "d"), UserBlock::Missing);
        assert_eq!(user_block(text, "z"), UserBlock::Missing);
    }

    #[test]
    fn an_exact_block_is_found() {
        let text = "Host a b\nHost  c  \n";
        assert!(!has_host_block(text, "a"));
        assert!(has_host_block(text, "c"));
        assert!(!has_host_block("# Host c\n", "c"));
    }
}
