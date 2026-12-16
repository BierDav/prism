//! The part of the Prism API (docs/prism-api.md) the e-reader serves: what
//! the KOReader plugin shows and does, nothing more.
//!
//! Every device's replica holds the whole database, so the replica would
//! answer any route; this list keeps the e-reader's loopback API to the
//! owner's inbox. Left out on purpose:
//!
//! - answering approvals: the workers check them against a hardware key
//!   behind the owner's fingerprint or Touch ID (`devices.<name>.key`), and an
//!   e-reader has neither, so it shows them and leaves them to the phone and
//!   the Macs;
//! - the phone's settings (`/v1/android/settings`, which carry its tokens),
//!   the assistant's conversations, calls and presence: the phone's own;
//! - writes to subscriptions and the model settings.

/// Whether the e-reader serves `method` on `path` (with or without its
/// query).
pub fn allowed(method: &str, path: &str) -> bool {
    let path = path.split('?').next().unwrap_or_default();
    let Some(rest) = path.strip_prefix('/') else {
        return false;
    };
    let segments: Vec<&str> = rest.split('/').collect();
    if segments.iter().any(|segment| segment.is_empty()) {
        return false;
    }
    matches!(
        (method, segments.as_slice()),
        ("GET", ["v1", "health"])
            | ("GET", ["v1", "alerts"])
            | ("GET", ["v1", "alerts", _])
            | ("POST", ["v1", "alerts", _, "fix"])
            | ("GET", ["v1", "agents"])
            | ("POST", ["v1", "agents"])
            | ("GET", ["v1", "agents", _])
            | ("GET", ["v1", "agents", _, "activity"])
            | ("POST", ["v1", "agents", _, "messages"])
            | ("POST", ["v1", "agents", _, "stop"])
            | ("GET", ["v1", "agent-options"])
            | ("GET", ["v1", "projects"])
            | ("GET", ["v1", "questions"])
            | ("POST", ["v1", "questions", _, "answer"])
            | ("GET", ["v1", "approvals"])
            | ("GET", ["v1", "subscriptions"])
            | ("GET", ["v1", "machines"])
            | ("GET", ["v1", "machines", "metrics"])
    )
}

#[cfg(test)]
mod tests {
    use super::allowed;

    #[test]
    fn serves_the_inbox() {
        assert!(allowed("GET", "/v1/health"));
        assert!(allowed("GET", "/v1/alerts?state=recent"));
        assert!(allowed("POST", "/v1/alerts/42/fix"));
        assert!(allowed("POST", "/v1/agents"));
        assert!(allowed("GET", "/v1/agents/mcp%3Alaunch%3A9e47/activity"));
        assert!(allowed("POST", "/v1/agents/mcp%3Alaunch%3A9e47/messages"));
        assert!(allowed("POST", "/v1/agents/abc/stop"));
        assert!(allowed("POST", "/v1/questions/c0b6/answer"));
        assert!(allowed("GET", "/v1/approvals"));
        assert!(allowed("GET", "/v1/machines/metrics"));
    }

    #[test]
    fn refuses_the_rest() {
        // Approvals need the owner's hardware key.
        assert!(!allowed("POST", "/v1/approvals/x/answer"));
        // The phone's settings carry its tokens.
        assert!(!allowed("GET", "/v1/android/settings"));
        assert!(!allowed("GET", "/v1/assistant/conversations"));
        assert!(!allowed("POST", "/v1/calls/dial"));
        assert!(!allowed("PUT", "/v1/presence"));
        assert!(!allowed("PUT", "/v1/settings/model"));
        assert!(!allowed("POST", "/v1/subscriptions"));
        assert!(!allowed("DELETE", "/v1/subscriptions/x"));
        // Wrong method, empty or extra segments, no leading slash.
        assert!(!allowed("DELETE", "/v1/alerts/42"));
        assert!(!allowed("GET", "/v1/alerts/"));
        assert!(!allowed("GET", "/v1//alerts"));
        assert!(!allowed("GET", "/v1/alerts/42/fix/more"));
        assert!(!allowed("GET", "v1/alerts"));
        assert!(!allowed("GET", ""));
    }
}
