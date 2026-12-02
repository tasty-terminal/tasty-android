//! What a write to one of the app's private files did, when it did not fail before the change.

/// What a removal or a replacement of a private file did, for the calls that report it. A call
/// that fails before the change returns its error instead, and then nothing changed.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum FileChange {
    /// Nothing to change: a removal found no file.
    Unchanged,
    /// The change is in place and its folder synced, so it survives a power loss.
    Published,
    /// The change is in place, but its folder could not be synced after it, so a power loss soon
    /// after may undo it. `reason` is a message for logs.
    PublishedUnsynced { reason: String },
}
