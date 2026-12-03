use hmac::{Hmac, Mac};
use sha2::Sha256;

type HmacSha256 = Hmac<Sha256>;

/// What a machine token's HMAC covers before the machine's name.
const MACHINE_PREFIX: &[u8] = b"prism-machine:";

pub fn is_valid_machine_name(name: &str) -> bool {
    let bytes = name.as_bytes();
    if bytes.is_empty() || bytes.len() > 63 {
        return false;
    }
    let first = bytes[0];
    if !(first.is_ascii_lowercase() || first.is_ascii_digit()) {
        return false;
    }
    bytes
        .iter()
        .all(|&b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')
}

/// Reads the secret `name` as the Go server's `Secret` does: from the file named
/// by `<name>_FILE` when that is set (trimmed), otherwise from `name` itself.
/// An empty or unreadable secret is `None`.
pub fn secret(name: &str) -> Option<String> {
    secret_from(name, |key| std::env::var(key).ok())
}

pub(crate) fn secret_from(name: &str, env: impl Fn(&str) -> Option<String>) -> Option<String> {
    let value = match env(&format!("{name}_FILE")).filter(|path| !path.is_empty()) {
        Some(path) => std::fs::read_to_string(path).ok()?.trim().to_string(),
        None => env(name)?,
    };
    Some(value).filter(|v| !v.is_empty())
}

/// Resolves configured files on each use so mounted credentials can rotate.
pub fn configured_secrets(cfg: &crate::config::Config, host: bool) -> crate::t3::Secrets {
    let files = cfg.secret_files.clone();
    let missing = std::sync::Mutex::new(std::collections::BTreeSet::new());
    std::sync::Arc::new(move |name| {
        let value = match files.get(name) {
            Some(path) => std::fs::read_to_string(path)
                .ok()
                .map(|value| value.trim().to_owned())
                .filter(|value| !value.is_empty()),
            None => secret(name),
        };
        if host
            && value.is_none()
            && matches!(
                name,
                "PRISM_PUSH_TOKEN"
                    | "PRISM_TEXT_GENERATION_KEY"
                    | "PRISM_METRICS_PASSWORD"
                    | "PRISM_FORK_KIT_TOKEN"
            )
            && missing
                .lock()
                .expect("missing secrets")
                .insert(name.to_string())
        {
            eprintln!("prism-worker: host: missing {name}; skipping work that needs it");
        }
        value
    })
}

/// Derives the event API token of a machine from Prism's event key.
pub fn machine_token(key: &[u8], machine: &str) -> Result<String, String> {
    if key.len() < 32 {
        return Err("the event key must be at least 32 bytes".into());
    }
    if !is_valid_machine_name(machine) {
        return Err(format!("invalid machine name {machine:?}"));
    }
    let mut mac =
        HmacSha256::new_from_slice(key).map_err(|err| format!("invalid HMAC key: {err}"))?;
    mac.update(MACHINE_PREFIX);
    mac.update(machine.as_bytes());
    let sig = hex::encode(mac.finalize().into_bytes());
    Ok(format!("{machine}.{sig}"))
}

/// Verifies a machine bearer token and returns the machine name it belongs to.
pub fn verify_machine_token(key: &[u8], token: &str) -> Option<String> {
    let (machine, sig_hex) = token.split_once('.')?;
    if !is_valid_machine_name(machine) || key.len() < 32 {
        return None;
    }
    let sig_bytes = hex::decode(sig_hex).ok()?;
    let mut mac = HmacSha256::new_from_slice(key).ok()?;
    mac.update(MACHINE_PREFIX);
    mac.update(machine.as_bytes());
    mac.verify_slice(&sig_bytes).ok()?;
    Some(machine.to_string())
}

/// What an automation token's HMAC covers before the automation's id.
const AUTOMATION_HMAC_PREFIX: &[u8] = b"prism-automation:";
/// Wire prefix of a scoped automation token (`automation:<id>.<hex_sig>`).
const AUTOMATION_TOKEN_PREFIX: &str = "automation:";

pub fn is_valid_automation_id(id: &str) -> bool {
    let bytes = id.as_bytes();
    if bytes.is_empty() || bytes.len() > 128 {
        return false;
    }
    bytes
        .iter()
        .all(|&b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
}

/// Derives a scoped bearer token (`automation:<id>.<sig>`) for an automation
/// script from Prism's event key.
pub fn automation_token(key: &[u8], automation_id: &str) -> Result<String, String> {
    if key.len() < 32 {
        return Err("the event key must be at least 32 bytes".into());
    }
    if !is_valid_automation_id(automation_id) {
        return Err(format!("invalid automation id {automation_id:?}"));
    }
    let mut mac =
        HmacSha256::new_from_slice(key).map_err(|err| format!("invalid HMAC key: {err}"))?;
    mac.update(AUTOMATION_HMAC_PREFIX);
    mac.update(automation_id.as_bytes());
    let sig = hex::encode(mac.finalize().into_bytes());
    Ok(format!("{AUTOMATION_TOKEN_PREFIX}{automation_id}.{sig}"))
}

/// Verifies a scoped automation bearer token (`automation:<id>.<sig>`) and
/// returns the automation id it belongs to.
pub fn verify_automation_token(key: &[u8], token: &str) -> Option<String> {
    let rest = token.strip_prefix(AUTOMATION_TOKEN_PREFIX)?;
    let (id, sig_hex) = rest.split_once('.')?;
    if !is_valid_automation_id(id) || key.len() < 32 {
        return None;
    }
    let sig_bytes = hex::decode(sig_hex).ok()?;
    let mut mac = HmacSha256::new_from_slice(key).ok()?;
    mac.update(AUTOMATION_HMAC_PREFIX);
    mac.update(id.as_bytes());
    mac.verify_slice(&sig_bytes).ok()?;
    Some(id.to_string())
}

/// The admin token's prefix. It has no dot, so it is never a machine token.
const ADMIN_PREFIX: &str = "admin:";

/// Derives the admin API token from Prism's event key: `prism pair`,
/// `machines` and `account-limit` mint it where the key is (the worker pod)
/// and the worker checks it. The CLI derives it the same way
/// (`cli/src/token.rs`), and so does the rollout Job (`prism-worker
/// coordinate`).
pub fn admin_token(key: &[u8]) -> Option<String> {
    let mut mac = admin_mac(key)?;
    mac.update(b"prism-admin-v1");
    Some(format!(
        "{ADMIN_PREFIX}{}",
        hex::encode(mac.finalize().into_bytes())
    ))
}

fn admin_mac(key: &[u8]) -> Option<HmacSha256> {
    if key.len() < 32 {
        return None;
    }
    HmacSha256::new_from_slice(key).ok()
}

/// Verifies the admin API token, in constant time.
pub fn verify_admin_token(key: &[u8], token: &str) -> bool {
    let Some(sig) = token
        .strip_prefix(ADMIN_PREFIX)
        .and_then(|hex_sig| hex::decode(hex_sig).ok())
    else {
        return false;
    };
    let Some(mut mac) = admin_mac(key) else {
        return false;
    };
    mac.update(b"prism-admin-v1");
    mac.verify_slice(&sig).is_ok()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::BTreeMap;

    const KEY: &str = "prism-test-event-key-0123456789abcdef";
    /// `PRISM_EVENT_KEY_FILE=<file holding KEY and a newline> prism token david-mb`.
    /// The same vector is in `cli/src/token.rs`: both sides must agree.
    const MACHINE_TOKEN: &str =
        "david-mb.09541051eb3665a385687eb787f165713a2adf8c88e9e75ff6e795e8b8faa4fc";

    fn env(vars: &[(&str, String)]) -> impl Fn(&str) -> Option<String> + use<> {
        let vars: BTreeMap<String, String> = vars
            .iter()
            .map(|(k, v)| ((*k).to_string(), v.clone()))
            .collect();
        move |key| vars.get(key).cloned()
    }

    #[test]
    fn key_file_wins_over_env_and_verifies_minted_tokens() {
        let dir = tempfile::tempdir().expect("tempdir");
        let path = dir.path().join("PRISM_EVENT_KEY");
        std::fs::write(&path, format!("{KEY}\n")).expect("write key");
        let vars = env(&[
            (
                "PRISM_EVENT_KEY",
                "another-key-that-must-not-be-used-xx".into(),
            ),
            ("PRISM_EVENT_KEY_FILE", path.display().to_string()),
        ]);
        let key = secret_from("PRISM_EVENT_KEY", vars).expect("key");
        assert_eq!(key, KEY);
        assert_eq!(
            verify_machine_token(key.as_bytes(), MACHINE_TOKEN).as_deref(),
            Some("david-mb")
        );
        assert_eq!(
            machine_token(key.as_bytes(), "david-mb").as_deref(),
            Ok(MACHINE_TOKEN)
        );
        let forged = MACHINE_TOKEN.replace("david-mb.", "david-tp.");
        assert_eq!(verify_machine_token(key.as_bytes(), &forged), None);
    }

    /// The same vector is in `cli/src/token.rs`: both sides must agree.
    const ADMIN_TOKEN: &str =
        "admin:b93de1ad716b01ee054e7ac7b16b539ef2639a97b86321c60295a8ce8ec373b9";

    #[test]
    fn admin_tokens_verify_and_differ_from_machine_tokens() {
        let token = admin_token(KEY.as_bytes()).expect("token");
        assert_eq!(token, ADMIN_TOKEN);
        assert!(verify_admin_token(KEY.as_bytes(), &token));
        assert!(!verify_admin_token(
            b"another-key-that-must-not-be-used-xx",
            &token
        ));
        assert!(!verify_admin_token(KEY.as_bytes(), MACHINE_TOKEN));
        assert!(!verify_admin_token(KEY.as_bytes(), "admin:00"));
        assert_eq!(verify_machine_token(KEY.as_bytes(), &token), None);
        assert_eq!(admin_token(b"short"), None);
    }

    #[test]
    fn key_falls_back_to_env_and_empty_is_none() {
        let vars = env(&[("PRISM_EVENT_KEY", KEY.into())]);
        assert_eq!(secret_from("PRISM_EVENT_KEY", vars).as_deref(), Some(KEY));
        let vars = env(&[("PRISM_EVENT_KEY_FILE", "/nonexistent/prism-key".into())]);
        assert_eq!(secret_from("PRISM_EVENT_KEY", vars), None);
        assert_eq!(secret_from("PRISM_EVENT_KEY", env(&[])), None);
    }

    #[test]
    fn automation_tokens_verify_and_are_isolated_from_machine_and_admin_tokens() {
        let token = automation_token(KEY.as_bytes(), "auto_daily-sync").expect("automation token");
        assert!(token.starts_with("automation:auto_daily-sync."));
        assert_eq!(
            verify_automation_token(KEY.as_bytes(), &token).as_deref(),
            Some("auto_daily-sync")
        );
        // Wrong key or tampered id is rejected.
        assert_eq!(
            verify_automation_token(b"another-key-that-must-not-be-used-xx", &token),
            None
        );
        let forged = token.replace("auto_daily-sync.", "other.");
        assert_eq!(verify_automation_token(KEY.as_bytes(), &forged), None);
        // Never verifies as machine or admin token.
        assert_eq!(verify_machine_token(KEY.as_bytes(), &token), None);
        assert!(!verify_admin_token(KEY.as_bytes(), &token));
        // Machine and admin tokens never verify as automation tokens.
        assert_eq!(verify_automation_token(KEY.as_bytes(), MACHINE_TOKEN), None);
        assert_eq!(verify_automation_token(KEY.as_bytes(), ADMIN_TOKEN), None);
        // Invalid automation ids are rejected.
        assert!(automation_token(KEY.as_bytes(), "").is_err());
        assert!(automation_token(KEY.as_bytes(), "bad:id").is_err());
        assert!(automation_token(KEY.as_bytes(), "bad.id").is_err());
        assert!(automation_token(b"short", "auto-1").is_err());
    }
}
