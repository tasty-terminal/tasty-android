//! Terminal-only client of the desktop workspace attach protocol.
use serde_json::Value;
use tasty_attach_protocol::{AttachedWorkspaceDescriptor, StreamControl};

fn includes(surfaces: &[Value], surface: u32) -> bool {
    surfaces
        .iter()
        .any(|s| s["remote_id"] == surface && s["role"] == "terminal")
}

/// Only enable input after a successful descriptor for this workspace and terminal.
#[uniffi::export]
pub fn accepts_terminal(workspace: u32, surface: u32, payload: Vec<u8>) -> bool {
    serde_json::from_slice::<AttachedWorkspaceDescriptor>(&payload)
        .is_ok_and(|d| d.workspace_id == workspace && includes(&d.surfaces, surface))
}

/// A lost stream needs a fresh snapshot. Ignore unrelated extensions from newer hosts.
#[uniffi::export]
pub fn keeps_terminal(workspace: u32, surface: u32, payload: Vec<u8>) -> bool {
    let Ok(value) = serde_json::from_slice::<Value>(&payload) else {
        return false;
    };
    match value["event"].as_str() {
        Some("structural_delta") => matches!(
            serde_json::from_value::<StreamControl>(value),
            Ok(StreamControl::StructuralDelta { workspace_id, surfaces, .. })
                if workspace_id == workspace && includes(&surfaces, surface)
        ),
        Some("resize_rejected") => value["surface_id"] != surface,
        Some("loss" | "force_detached" | "attach_error") | None => false,
        Some(_) => true,
    }
}

#[uniffi::export]
pub fn terminal_resize(surface: u32, cols: u32, rows: u32) -> Vec<u8> {
    serde_json::to_vec(&StreamControl::ClientResize {
        surface_id: surface,
        cols: cols as usize,
        rows: rows as usize,
    })
    .expect("numeric resize fields")
}

#[uniffi::export]
pub fn terminal_loss_notify() -> Vec<u8> {
    serde_json::to_vec(&StreamControl::ClientLossNotify {})
        .expect("empty loss notification request")
}

#[uniffi::export]
pub fn terminal_input(surface: u32, data: Vec<u8>) -> Vec<u8> {
    tasty_net_frame::encode_mux(surface, &data)
}

#[uniffi::export]
pub fn terminal_output(surface: u32, data: Vec<u8>) -> Option<Vec<u8>> {
    let (id, bytes) = tasty_net_frame::decode_mux(&data)?;
    (id == surface).then(|| bytes.to_vec())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn only_the_selected_live_terminal_accepts_input() {
        let mut d = json!({"workspace_id": 2, "event":"attached_workspace", "name":"remote", "tree":{},
            "surfaces":[{"remote_id":3,"role":"terminal"}, {"remote_id":4,"role":"mesh"}]});
        let encode = |d: &Value| serde_json::to_vec(d).unwrap();
        assert!(accepts_terminal(2, 3, encode(&d)));
        assert!(!accepts_terminal(1, 3, encode(&d)));
        assert!(!accepts_terminal(2, 4, encode(&d)));
        d["event"] = json!("structural_delta");
        assert!(keeps_terminal(2, 3, encode(&d)));
        d["surfaces"] = json!([]);
        assert!(!keeps_terminal(2, 3, encode(&d)));
        assert!(!keeps_terminal(
            2,
            3,
            encode(&json!({"event":"loss","frames":1}))
        ));
        assert!(!keeps_terminal(
            2,
            3,
            encode(&json!({"event":"force_detached"}))
        ));
        assert!(keeps_terminal(
            2,
            3,
            encode(&json!({"event":"future_message"}))
        ));
    }

    #[test]
    fn other_surfaces_never_write_to_the_grid() {
        let bytes = vec![0, 255, 13];
        let frame = terminal_input(u32::MAX, bytes.clone());
        assert_eq!(terminal_output(1, frame.clone()), None);
        assert_eq!(terminal_output(u32::MAX, frame), Some(bytes));
        assert_eq!(terminal_output(1, vec![1, 2]), None);
    }
}
