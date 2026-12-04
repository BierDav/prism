//! Enrollment helpers: device names, peer contact inspection, and local
//! persistence of the device's Rocky person key (`IdentityKey`) and optional
//! root key (`RootKey`).
//!
//! Rocky never stores a person key on disk: `create` returns the owner's
//! once, a joining device mints its own (`IdentityKey::generate`) before
//! `join`, and every `open` and `join` passes it via
//! `Configuration::identity`. Prism persists it inside the database directory
//! (`prism-identity.key`, mode 0600) so restarts retain admin/invite authority.

use crate::types::PrismError;
use data_encoding::BASE64URL_NOPAD;
use rocky_sdk::{IdentityKey, RootKey};
use std::io::Write;
use std::path::Path;
use std::sync::Arc;

const CONTACT_PREFIX: &str = "rocky://peer/";
const IDENTITY_KEY_FILE: &str = "prism-identity.key";
const ROOT_KEY_FILE: &str = "prism-root.key";
const INVITATION_HASH_FILE: &str = "prism-invitation.sha256";
const JOIN_INTENT_FILE: &str = "prism-joining";

/// A device name: a DNS label, as the workers' pod names and fleet's hosts are.
pub fn is_valid_device_name(name: &str) -> bool {
    (1..=63).contains(&name.len())
        && !name.starts_with('-')
        && !name.ends_with('-')
        && name
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')
}

/// The node a peer contact names, in Rocky's JSON form.
pub(crate) fn contact_node(contact: &str) -> Result<serde_json::Value, PrismError> {
    let encoded = contact
        .trim()
        .strip_prefix(CONTACT_PREFIX)
        .ok_or_else(|| invalid("not a peer contact (rocky://peer/...)"))?;
    let bytes = BASE64URL_NOPAD
        .decode(encoded.as_bytes())
        .map_err(|err| invalid(format!("invalid peer contact: {err}")))?;
    let record: serde_json::Value = serde_json::from_slice(&bytes)
        .map_err(|err| invalid(format!("invalid peer contact: {err}")))?;
    match record.get("node") {
        Some(node) if !node.is_null() => Ok(node.clone()),
        _ => Err(invalid("invalid peer contact: no node")),
    }
}

/// The route the apps advertised before they only dialed
/// (`Options::dialer()`): nobody can dial it.
pub const LEGACY_APP_ROUTE: &str = "tcp://127.0.0.1:9";

/// Whether `contact` is an old app contact (a phone's or a Mac's) whose only
/// route is [`LEGACY_APP_ROUTE`]: adding it only makes Rocky dial nowhere,
/// and share that route with other devices. An unreadable contact is not.
pub fn is_legacy_app_contact(contact: &str) -> bool {
    let Some(encoded) = contact.trim().strip_prefix(CONTACT_PREFIX) else {
        return false;
    };
    let Ok(bytes) = BASE64URL_NOPAD.decode(encoded.as_bytes()) else {
        return false;
    };
    let Ok(record) = serde_json::from_slice::<serde_json::Value>(&bytes) else {
        return false;
    };
    record["routes"].as_array().is_some_and(|routes| {
        !routes.is_empty() && routes.iter().all(|r| r.as_str() == Some(LEGACY_APP_ROUTE))
    })
}

/// Persists `key`'s 24-word phrase inside `directory` so future opens can
/// supply it to `Configuration::identity`.
pub(crate) fn save_identity(directory: &Path, key: &IdentityKey) -> Result<(), PrismError> {
    write_secret_file(&directory.join(IDENTITY_KEY_FILE), &key.phrase())
}

/// Loads the persisted person key from `directory`, if present.
pub(crate) fn load_identity(directory: &Path) -> Result<Option<Arc<IdentityKey>>, PrismError> {
    let path = directory.join(IDENTITY_KEY_FILE);
    let Some(phrase) = read_secret_file(&path)? else {
        return Ok(None);
    };
    let key = IdentityKey::from_phrase(phrase.trim()).map_err(|err| {
        PrismError::Storage(format!("invalid identity key in {}: {err}", path.display()))
    })?;
    Ok(Some(Arc::new(key)))
}

/// Persists `key`'s 24-word phrase inside `directory` (for the database creator).
pub(crate) fn save_root(directory: &Path, key: &RootKey) -> Result<(), PrismError> {
    write_secret_file(&directory.join(ROOT_KEY_FILE), &key.phrase())
}

/// Persists the SHA-256 hex digest of the invitation used to join `directory`,
/// so providing a new invitation cleanly replaces an old replica.
pub(crate) fn save_invitation_hash(directory: &Path, hash: &str) -> Result<(), PrismError> {
    write_secret_file(&directory.join(INVITATION_HASH_FILE), hash)
}

/// Whether a join by invitation finished in `directory`: the invitation
/// digest is written only once Rocky's join succeeds.
pub fn joined_by_invitation(directory: &Path) -> bool {
    directory.join(INVITATION_HASH_FILE).is_file()
}

/// Whether `directory` already holds a replica joined with `invitation`.
pub fn matches_invitation(directory: &Path, invitation: &str) -> Result<bool, PrismError> {
    let hash = crate::sha256_hex(invitation.trim());
    Ok(load_invitation_hash(directory)?.as_deref() == Some(hash.as_str()))
}

/// Records that Prism is about to start an initial join in `directory`
/// with the invitation whose digest is `digest`, before Rocky creates any
/// bootstrap files. A join Rocky finished but Prism never recorded
/// ([`promote_join_intent`]) is recognised from it.
pub(crate) fn save_join_intent(directory: &Path, digest: &str) -> Result<(), PrismError> {
    write_secret_file(&directory.join(JOIN_INTENT_FILE), digest)?;
    sync_directory(directory)
}

/// The invitation digest the join intent in `directory` records, if any.
fn join_intent_digest(directory: &Path) -> Option<String> {
    read_marker(&directory.join(JOIN_INTENT_FILE))
}

/// A join intent in `directory` once Rocky opened the replica: the join
/// finished, so the digest it records becomes the invitation digest (when
/// that was never written, as after a stop right after Rocky's join), then
/// the intent goes. Without this, a later open would take the replica for
/// another invitation's and try to join again with a spent one.
pub(crate) fn promote_join_intent(directory: &Path) -> Result<(), PrismError> {
    if !has_join_intent(directory) {
        return Ok(());
    }
    if !joined_by_invitation(directory)
        && let Some(digest) = join_intent_digest(directory)
    {
        save_invitation_hash(directory, &digest)?;
    }
    clear_join_intent(directory)?;
    sync_directory(directory)
}

/// Whether `directory` holds a join with `invitation` that Prism started in
/// place and that never finished: its join intent records this invitation,
/// or (from before Rocky was called) only the person key is there.
pub fn unfinished_join_with(directory: &Path, invitation: &str) -> bool {
    !joined_by_invitation(directory)
        && (join_intent_digest(directory).as_deref()
            == Some(crate::sha256_hex(invitation.trim()).as_str())
            || has_only_join_identity(directory))
}

/// Clears the initial-join intent marker once a join or open succeeds.
pub(crate) fn clear_join_intent(directory: &Path) -> Result<(), PrismError> {
    match std::fs::remove_file(directory.join(JOIN_INTENT_FILE)) {
        Ok(()) => Ok(()),
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(err) => Err(storage_err(err)),
    }
}

/// Whether Prism recorded an initial-join intent in `directory` that has not
/// yet completed.
pub(crate) fn has_join_intent(directory: &Path) -> bool {
    directory.join(JOIN_INTENT_FILE).is_file()
}

/// Whether Rocky's own join intent (`identity.join.json`) is still in
/// `directory`: Rocky removes it once a join completes, and a join with any
/// invitation, another one included, resumes or replaces it in place.
pub fn rocky_join_unfinished(directory: &Path) -> bool {
    !joined_by_invitation(directory) && directory.join("identity.join.json").is_file()
}

/// A join stopped after persisting its person key but before Rocky wrote its
/// enrollment intent. Any additional entry requires Rocky's own diagnosis.
pub(crate) fn has_only_join_identity(directory: &Path) -> bool {
    let Ok(mut entries) = std::fs::read_dir(directory) else {
        return false;
    };
    matches!(entries.next(), Some(Ok(entry))
        if entry.file_name() == IDENTITY_KEY_FILE && entry.file_type().is_ok_and(|t| t.is_file()))
        && entries.next().is_none()
}

/// Writes and syncs a marker holding an invitation's digest, as a staged
/// re-enrollment records which invitation it joins with and that it is
/// ready (`client::StagedJoin`).
pub(crate) fn write_marker(path: &Path, digest: &str) -> Result<(), PrismError> {
    write_secret_file(path, digest)?;
    match path.parent() {
        Some(parent) => sync_directory(parent),
        None => Ok(()),
    }
}

/// The digest a marker [`write_marker`] wrote holds, if it is there.
pub(crate) fn read_marker(path: &Path) -> Option<String> {
    read_secret_file(path)
        .ok()
        .flatten()
        .map(|digest| digest.trim().to_owned())
        .filter(|digest| !digest.is_empty())
}

pub(crate) fn sync_directory(directory: &Path) -> Result<(), PrismError> {
    std::fs::File::open(directory)
        .and_then(|dir| dir.sync_all())
        .map_err(storage_err)
}

/// Loads the persisted invitation digest from `directory`, if present.
pub(crate) fn load_invitation_hash(directory: &Path) -> Result<Option<String>, PrismError> {
    Ok(read_secret_file(&directory.join(INVITATION_HASH_FILE))?.map(|s| s.trim().to_string()))
}

fn write_secret_file(path: &Path, content: &str) -> Result<(), PrismError> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent).map_err(storage_err)?;
    }
    let mut options = std::fs::OpenOptions::new();
    options.write(true).create(true).truncate(true);
    #[cfg(unix)]
    std::os::unix::fs::OpenOptionsExt::mode(&mut options, 0o600);
    let mut file = options.open(path).map_err(storage_err)?;
    writeln!(file, "{content}").map_err(storage_err)?;
    file.sync_all().map_err(storage_err)?;
    Ok(())
}

fn read_secret_file(path: &Path) -> Result<Option<String>, PrismError> {
    match std::fs::read_to_string(path) {
        Ok(content) => Ok(Some(content)),
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(None),
        Err(err) => Err(storage_err(err)),
    }
}

fn invalid(message: impl Into<String>) -> PrismError {
    PrismError::InvalidInput(message.into())
}

fn storage_err(err: impl std::fmt::Display) -> PrismError {
    PrismError::Storage(err.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn device_names_are_dns_labels() {
        for good in ["prism-worker-0", "david-pixel", "a", "david-mb"] {
            assert!(is_valid_device_name(good), "{good}");
        }
        for bad in ["", "-a", "a-", "David", "a_b", "a.b", &"a".repeat(64)] {
            assert!(!is_valid_device_name(bad), "{bad}");
        }
    }

    #[test]
    fn a_contact_names_its_node() {
        let record = serde_json::json!({"v": 3, "node": "ab", "routes": []});
        let contact = format!(
            "{CONTACT_PREFIX}{}",
            BASE64URL_NOPAD.encode(&serde_json::to_vec(&record).unwrap())
        );
        assert_eq!(contact_node(&contact).unwrap(), serde_json::json!("ab"));
        assert!(contact_node("rocky://provision/x").is_err());
    }
}
