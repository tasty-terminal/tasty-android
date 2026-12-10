//! A small layer over the HTML tree of [`rcdom`](super::rcdom): parse a fragment, walk it, change
//! it, and write it out again.
//!
//! Every fragment is parsed the way ammonia parses one (in a `div`, scripting on), so a tree read
//! here is the tree ammonia cleaned.

use html5ever::serialize::{SerializeOpts, serialize};
use html5ever::tendril::TendrilSink;
use html5ever::{Attribute, LocalName, QualName, local_name, ns};

use super::rcdom::{self, Handle, Node, NodeData, RcDom, SerializableHandle};

/// Parses an HTML fragment. The returned node holds the fragment's nodes as its children.
pub(crate) fn parse_fragment(html: &str) -> Handle {
    let parser = html5ever::driver::parse_fragment(
        RcDom::default(),
        html5ever::driver::ParseOpts::default(),
        QualName::new(None, ns!(html), local_name!("div")),
        vec![],
        false,
    );
    let dom = parser.one(html);
    // Taken out of the document: a dropped node empties the nodes under it.
    let root = dom
        .document
        .walk_children()
        .next()
        .expect("a fragment has its root element");
    rcdom::remove_from_parent(&root);
    root
}

/// Parses a whole HTML document. The returned node is the document, with its `html` element.
pub(crate) fn parse_document(html: &str) -> Handle {
    html5ever::parse_document(RcDom::default(), html5ever::ParseOpts::default())
        .one(html)
        .document
        .clone()
}

/// Writes the children of `root` as HTML.
pub(crate) fn serialize_children(root: &Handle) -> String {
    let mut out = Vec::new();
    let handle: SerializableHandle = root.clone().into();
    serialize(&mut out, &handle, SerializeOpts::default())
        .expect("writing to a vector does not fail");
    String::from_utf8(out).expect("the serializer writes UTF-8")
}

/// The element's name, when `node` is an element.
pub(crate) fn element_name(node: &Handle) -> Option<&QualName> {
    match &node.data {
        NodeData::Element { name, .. } => Some(name),
        _ => None,
    }
}

/// Whether `node` is the HTML element `local`.
pub(crate) fn is_html(node: &Handle, local: &str) -> bool {
    element_name(node).is_some_and(|name| name.ns == ns!(html) && &*name.local == local)
}

/// The value of the attribute `local` (no namespace) of `node`.
pub(crate) fn attr(node: &Handle, local: &str) -> Option<String> {
    let NodeData::Element { attrs, .. } = &node.data else {
        return None;
    };
    attrs
        .borrow()
        .iter()
        .find(|a| a.name.ns == ns!() && &*a.name.local == local)
        .map(|a| a.value.to_string())
}

/// Sets the attribute `local` (no namespace) of `node`, adding it when missing.
pub(crate) fn set_attr(node: &Handle, local: &str, value: &str) {
    let NodeData::Element { attrs, .. } = &node.data else {
        return;
    };
    let mut attrs = attrs.borrow_mut();
    if let Some(a) = attrs
        .iter_mut()
        .find(|a| a.name.ns == ns!() && &*a.name.local == local)
    {
        a.value = value.into();
    } else {
        attrs.push(Attribute {
            name: QualName::new(None, ns!(), LocalName::from(local)),
            value: value.into(),
        });
    }
}

/// Keeps the attributes of `node` for which `keep` says yes.
pub(crate) fn retain_attrs(node: &Handle, mut keep: impl FnMut(&Attribute) -> bool) {
    if let NodeData::Element { attrs, .. } = &node.data {
        attrs.borrow_mut().retain(|a| keep(a));
    }
}

/// The text of `node` and every node under it.
pub(crate) fn text_content(node: &Handle) -> String {
    let mut out = String::new();
    let mut stack = vec![node.clone()];
    while let Some(n) = stack.pop() {
        if let NodeData::Text { contents } = &n.data {
            out.push_str(&contents.borrow());
        }
        stack.extend(n.walk_children_rev());
    }
    out
}

/// Every element under `root` (not `root` itself), in document order.
pub(crate) fn elements(root: &Handle) -> Vec<Handle> {
    let mut out = Vec::new();
    let mut stack: Vec<Handle> = root.walk_children_rev().collect();
    while let Some(n) = stack.pop() {
        if matches!(n.data, NodeData::Element { .. }) {
            out.push(n.clone());
        }
        stack.extend(n.walk_children_rev());
    }
    out
}

/// The children of `node`, in order.
pub(crate) fn children(node: &Handle) -> Vec<Handle> {
    node.walk_children().collect()
}

/// Replaces the children of `parent` with `children`, taking each out of where it was.
pub(crate) fn set_children(parent: &Handle, children: Vec<Handle>) {
    let mut old = Vec::new();
    parent.drain_children(&mut old);
    for child in children {
        rcdom::remove_from_parent(&child);
        rcdom::append(parent, child);
    }
}

/// Puts `replacement` in the place of `node` in its parent. A node without a parent stays. The
/// work is that of the nodes moved, not of the parent's other children.
pub(crate) fn replace(node: &Handle, replacement: Vec<Handle>) {
    if parent(node).is_none() {
        return;
    }
    for new in replacement {
        insert_before(node, new);
    }
    rcdom::remove_from_parent(node);
}

/// Puts `child`, taken out of where it was, just before `sibling`, which has a parent.
fn insert_before(sibling: &Handle, child: Handle) {
    rcdom::remove_from_parent(&child);
    let link = sibling.parent.take();
    sibling.parent.set(link.clone());
    match sibling.prev_sibling.take() {
        Some(previous) => {
            previous.next_sibling.set(Some(child.clone()));
            child.prev_sibling.set(Some(previous));
        }
        None => {
            let parent = link
                .as_ref()
                .and_then(|weak| weak.upgrade())
                .expect("the sibling has a parent");
            parent.first_child.set(Some(child.clone()));
        }
    }
    child.parent.set(link);
    child.next_sibling.set(Some(sibling.clone()));
    sibling.prev_sibling.set(Some(child));
}

/// Takes `node` out of its parent.
pub(crate) fn remove(node: &Handle) {
    replace(node, Vec::new());
}

/// The parent of `node`, leaving the link to it in place.
pub(crate) fn parent(node: &Handle) -> Option<Handle> {
    let weak = node.parent.take()?;
    let parent = weak.upgrade();
    node.parent.set(Some(weak));
    parent
}

/// The nodes of a fragment, taken out of the node [`parse_fragment`] returned.
pub(crate) fn fragment_nodes(html: &str) -> Vec<Handle> {
    let root = parse_fragment(html);
    let mut nodes = Vec::new();
    root.drain_children(&mut nodes);
    nodes
}

/// A new HTML element with attributes and a text child.
pub(crate) fn html_element(local: &str, attrs: &[(&str, &str)], text: Option<&str>) -> Handle {
    let node = Node::new(NodeData::Element {
        name: QualName::new(None, ns!(html), LocalName::from(local)),
        attrs: std::cell::RefCell::new(
            attrs
                .iter()
                .map(|(name, value)| Attribute {
                    name: QualName::new(None, ns!(), LocalName::from(*name)),
                    value: (*value).into(),
                })
                .collect(),
        ),
        template_contents: std::cell::RefCell::new(None),
        mathml_annotation_xml_integration_point: false,
    });
    if let Some(text) = text {
        let text = Node::new(NodeData::Text {
            contents: std::cell::RefCell::new(text.into()),
        });
        set_children(&node, vec![text]);
    }
    node
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_fragment_comes_back_as_it_was_written() {
        let html = r#"<p id="a">one <em>two</em></p><ul><li>three</li></ul>"#;
        assert_eq!(serialize_children(&parse_fragment(html)), html);
    }

    #[test]
    fn a_node_is_replaced_by_others_in_its_place() {
        let root = parse_fragment("<p>a</p><p>b</p><p>c</p>");
        let b = children(&root)[1].clone();
        replace(&b, fragment_nodes("<em>x</em><em>y</em>"));
        assert_eq!(
            serialize_children(&root),
            "<p>a</p><em>x</em><em>y</em><p>c</p>"
        );
        let c = elements(&root).into_iter().last().unwrap();
        remove(&c);
        assert_eq!(serialize_children(&root), "<p>a</p><em>x</em><em>y</em>");
        let a = children(&root)[0].clone();
        replace(&a, fragment_nodes("<i>w</i>"));
        let last = children(&root)[2].clone();
        replace(&last, fragment_nodes("<b>z</b>"));
        assert_eq!(serialize_children(&root), "<i>w</i><em>x</em><b>z</b>");
        // The tree is whole again: every child knows its place.
        let kids = children(&root);
        assert_eq!(kids.len(), 3);
        set_children(&root, Vec::new());
        assert_eq!(serialize_children(&root), "");
    }
}
