//! Automatic restart policy for delegated T3 child threads on placement profiles.
//!
//! When a delegated child thread stops without completing due to a retryable
//! failure (usage limit, transient provider/transport error, or unexpected
//! interruption such as a host restart), Prism decides whether, when, and on
//! which profile entry to restart it. T3 only reports thread state and executes
//! the resulting `kind: "restart"` instruction.

use crate::rank::{
    PLACEMENT_LIMIT_WAIT_SECS, accepts_new_work, parse_placement_time, placement_waits_for_reset,
    same_placement_entry,
};
use crate::types::{
    PlacementMoveRow, PlacementPolicy, PlacementProfileDecision, PlacementSelection,
    PlacementSyncThread,
};
use chrono::{DateTime, Utc};

pub const INSTRUCTION_KIND_MOVE: &str = "move";
pub const INSTRUCTION_KIND_RESTART: &str = "restart";

/// Rolling window over which restart attempts are counted against the cap.
pub const RESTART_WINDOW_SECS: i64 = 60 * 60;
/// Maximum automatic restarts per delegate within [`RESTART_WINDOW_SECS`].
pub const RESTART_MAX_ATTEMPTS_PER_HOUR: usize = 3;
/// Minimum delay before the 1st, 2nd, and 3rd automatic restart (1m, 5m, 15m).
pub const RESTART_BACKOFF_SECS: [i64; RESTART_MAX_ATTEMPTS_PER_HOUR] = [60, 5 * 60, 15 * 60];
/// Do not resurrect delegates whose last run ended longer ago than this.
pub const RESTART_MAX_AGE_SECS: i64 = 6 * 60 * 60;
/// Cooldown before retrying the same account after a `usage_limit` error when
/// the provider did not report a reset timestamp.
pub const USAGE_LIMIT_SAME_ACCOUNT_COOLDOWN_SECS: i64 = 10 * 60;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RestartCause {
    UsageLimit,
    ProviderError,
    TransportError,
    HostRestart,
    Interrupted,
    UnknownError,
}

impl RestartCause {
    pub fn label(self) -> &'static str {
        match self {
            Self::UsageLimit => "usage limit",
            Self::ProviderError => "provider error",
            Self::TransportError => "transport error",
            Self::HostRestart => "host restart",
            Self::Interrupted => "unexpected interruption",
            Self::UnknownError => "unexpected failure",
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum DelegateRestartOutcome {
    /// Not eligible for automatic restart (completed, user-stopped, non-retryable, stale, etc.).
    NotEligible,
    /// This exact failed run was already acknowledged as restarted; waiting for the new run to appear.
    AlreadyContinued,
    /// Prism already gave up on this failed run; do not restart again until the owner acts.
    AlreadyGaveUp { id: String, at: i64, reason: String },
    /// Waiting for the current entry's usage window to reset (within 30 min) to keep prompt cache.
    WaitingForReset,
    /// Waiting for backoff before the next restart attempt.
    Backoff { ready_at: i64 },
    /// No profile entry can currently accept the restart; wait without consuming an attempt.
    WaitingForCapacity,
    /// Exhausted [`RESTART_MAX_ATTEMPTS_PER_HOUR`]; stop retrying and surface the failure.
    GaveUp {
        cause: RestartCause,
        attempts: usize,
        reason: String,
    },
    /// Issue a `kind: "restart"` instruction to T3.
    Restart {
        to: PlacementSelection,
        cause: RestartCause,
        attempt_number: usize,
        instruction_seq: usize,
        reason: String,
        prompt: String,
    },
}

/// Returns `true` when `error` looks like a permanent authentication, permission,
/// billing, user cancellation, configuration, or bad-request error that retrying
/// will not resolve.
pub fn is_non_retryable_error(error: &str) -> bool {
    let lower = error.to_ascii_lowercase();
    if lower.is_empty() {
        return false;
    }
    const PATTERNS: &[&str] = &[
        "permission denied",
        "permission_error",
        "validation_error",
        "authentication_error",
        "invalid_request_error",
        "invalid api key",
        "invalid_api_key",
        "api key is invalid",
        "unauthorized",
        "forbidden",
        "401 ",
        "status 401",
        "http 401",
        "402 ",
        "status 402",
        "status: 402",
        "status=402",
        "http 402",
        "error 402",
        "code 402",
        "payment required",
        "payment_required",
        "billing",
        "insufficient credit",
        "insufficient_credits",
        "insufficient balance",
        "insufficient_balance",
        "insufficient account funds",
        "insufficient funds",
        "insufficient_funds",
        "credit balance",
        "out of credits",
        "purchase credits",
        "spend limit",
        "account suspended",
        "403 ",
        "status 403",
        "http 403",
        "400 bad request",
        "status 400",
        "bad request",
        "model not found",
        "unknown model",
        "not configured",
        "unsupported model",
        "invalid model",
        "context length exceeded",
        "prompt is too long",
        "stopped by user",
        "canceled by user",
        "cancelled by user",
        "user cancelled",
        "user canceled",
    ];
    PATTERNS.iter().any(|p| lower.contains(p))
}

fn is_host_restart_error(lower: &str) -> bool {
    lower.contains("server restart")
        || lower.contains("restarted")
        || lower.contains("shut down")
        || lower.contains("shutdown")
        || lower.contains("recovered")
}

/// Classifies why a stopped delegate is eligible for automatic restart, or
/// returns `None` if it must not be restarted.
pub fn classify_restart_cause(thread: &PlacementSyncThread) -> Option<RestartCause> {
    if !thread.delegate
        || thread.running
        || thread.latest_run_id.is_empty()
        || thread.settled
        || thread.snoozed
        || thread.waiting_for_owner
        || thread.pending_background_work
        || thread.stop_requested
    {
        return None;
    }
    match thread.status.as_str() {
        "failed" => match thread.last_error_class.as_str() {
            "permission_error" | "validation_error" => None,
            "usage_limit" => Some(RestartCause::UsageLimit),
            "transport_error" => Some(RestartCause::TransportError),
            "provider_error" => {
                if is_non_retryable_error(&thread.last_error) {
                    None
                } else {
                    Some(RestartCause::ProviderError)
                }
            }
            "unknown" | "" => {
                if is_non_retryable_error(&thread.last_error) {
                    None
                } else {
                    Some(RestartCause::UnknownError)
                }
            }
            _ => None,
        },
        "cancelled" => {
            if is_non_retryable_error(&thread.last_error) {
                return None;
            }
            let lower = thread.last_error.to_ascii_lowercase();
            // Bare `cancelled` with no host-restart reason is treated as a user or
            // parent cancellation rather than an unexpected crash.
            if is_host_restart_error(&lower) {
                Some(RestartCause::HostRestart)
            } else {
                None
            }
        }
        "interrupted" => {
            if is_non_retryable_error(&thread.last_error) {
                return None;
            }
            let lower = thread.last_error.to_ascii_lowercase();
            if is_host_restart_error(&lower) {
                Some(RestartCause::HostRestart)
            } else {
                Some(RestartCause::Interrupted)
            }
        }
        _ => None,
    }
}

fn run_tag(latest_run_id: &str) -> &str {
    if latest_run_id.is_empty() {
        "none"
    } else {
        latest_run_id
    }
}

/// Deterministic restart instruction ID keyed by `(machine, thread_id, latest_run_id, attempt_seq)`
/// so concurrent workers emit the exact same ID for a given failed run and attempt.
pub fn restart_instruction_id(
    machine: &str,
    thread_id: &str,
    latest_run_id: &str,
    attempt_seq: usize,
) -> String {
    format!(
        "{machine}|restart|{thread_id}|{}|{attempt_seq}",
        run_tag(latest_run_id)
    )
}

/// Deterministic terminal `gave_up` ID keyed by `(machine, thread_id, latest_run_id)`.
pub fn restart_gave_up_id(machine: &str, thread_id: &str, latest_run_id: &str) -> String {
    format!(
        "{machine}|restart-gave-up|{thread_id}|{}",
        run_tag(latest_run_id)
    )
}

/// Extracts the `latest_run_id` encoded in a restart or `restart-gave-up`
/// instruction ID. Returns `Some("")` when the run tag was `"none"`.
pub fn extract_restart_run_id<'a>(
    instruction_id: &'a str,
    machine: &str,
    thread_id: &str,
) -> Option<&'a str> {
    let after_machine = instruction_id.strip_prefix(machine)?.strip_prefix('|')?;
    let (is_gave_up, after_kind) = if let Some(s) = after_machine.strip_prefix("restart|") {
        (false, s)
    } else {
        let s = after_machine.strip_prefix("restart-gave-up|")?;
        (true, s)
    };
    let rest = after_kind.strip_prefix(thread_id)?.strip_prefix('|')?;
    let tag = if is_gave_up {
        rest.split_once('|').map(|(t, _)| t).unwrap_or(rest)
    } else {
        rest.rsplit_once('|')?.0
    };
    Some(if tag == "none" { "" } else { tag })
}

pub fn restart_reason(
    cause: RestartCause,
    from: &PlacementSelection,
    to: &PlacementSelection,
    attempt_number: usize,
) -> String {
    if same_placement_entry(from, to) {
        format!(
            "Restarting delegate after {} (attempt {attempt_number} of {RESTART_MAX_ATTEMPTS_PER_HOUR}).",
            cause.label()
        )
    } else {
        format!(
            "Restarting delegate on {} after {} on {} (attempt {attempt_number} of {RESTART_MAX_ATTEMPTS_PER_HOUR}).",
            to.model,
            cause.label(),
            from.model
        )
    }
}

pub fn restart_prompt(from: &PlacementSelection, to: &PlacementSelection, reason: &str) -> String {
    let summary = reason.trim().trim_end_matches('.');
    if same_placement_entry(from, to) {
        format!(
            "Your previous run stopped before finishing ({summary}). Inspect the current workspace and conversation state, then continue where you left off and finish the delegated task."
        )
    } else {
        format!(
            "Your previous run on {} stopped before finishing ({summary}). You are continuing on {}. Inspect the current workspace and conversation state, then continue where you left off and finish the delegated task.",
            from.model, to.model
        )
    }
}

fn waits_for_reported_reset(
    decision: &PlacementProfileDecision,
    current: &PlacementSelection,
    policy: &PlacementPolicy,
    usage_limit_reset_at: &str,
    failed_at: DateTime<Utc>,
    now: DateTime<Utc>,
) -> bool {
    let Some(reset) = parse_placement_time(usage_limit_reset_at) else {
        return false;
    };
    if reset <= now {
        return false;
    }
    if (reset - failed_at).num_seconds() > PLACEMENT_LIMIT_WAIT_SECS {
        return false;
    }
    let limit = policy.weekly_move_slack();
    !decision.ranked.iter().any(|e| {
        !same_placement_entry(&e.selection, current)
            && e.state == "promoted"
            && accepts_new_work(e)
            && e.weekly_slack_sessions.is_some_and(|s| s <= limit)
    })
}

fn select_restart_target(
    cause: RestartCause,
    thread: &PlacementSyncThread,
    decision: &PlacementProfileDecision,
    failed_at_ts: i64,
    now_time: DateTime<Utc>,
) -> Option<PlacementSelection> {
    if cause != RestartCause::UsageLimit {
        return decision.next.clone();
    }
    if let Some(reset) = parse_placement_time(&thread.usage_limit_reset_at) {
        if reset <= now_time {
            // The reported usage window has reset; same entry is allowed if healthy.
            return decision.next.clone();
        }
        // Still inside the reported limit window; only move to a different runnable entry.
        return decision
            .ranked
            .iter()
            .find(|e| !same_placement_entry(&e.selection, &thread.selection) && accepts_new_work(e))
            .map(|e| e.selection.clone());
    }
    // No reset timestamp reported: avoid bouncing right back onto the same entry
    // during its cooldown, preferring another runnable entry if one exists.
    if let Some(next) = &decision.next
        && (!same_placement_entry(next, &thread.selection)
            || now_time.timestamp() - failed_at_ts >= USAGE_LIMIT_SAME_ACCOUNT_COOLDOWN_SECS)
    {
        return Some(next.clone());
    }
    decision
        .ranked
        .iter()
        .find(|e| !same_placement_entry(&e.selection, &thread.selection) && accepts_new_work(e))
        .map(|e| e.selection.clone())
}

/// Evaluates whether a stopped delegate thread on a placement profile should be
/// restarted now, wait, give up, or be left alone.
///
/// `existing_restarts` should contain `kind == "restart"` rows for `machine`
/// (with any lost-race rows already excluded or marked `"dropped"`), sorted by
/// `(at, id)` ascending.
pub fn evaluate_delegate_restart(
    machine: &str,
    thread: &PlacementSyncThread,
    decision: &PlacementProfileDecision,
    policy: &PlacementPolicy,
    existing_restarts: &[PlacementMoveRow],
    now_unix: i64,
    now_time: DateTime<Utc>,
) -> DelegateRestartOutcome {
    let Some(cause) = classify_restart_cause(thread) else {
        return DelegateRestartOutcome::NotEligible;
    };

    let failed_at = parse_placement_time(&thread.latest_run_completed_at).unwrap_or(now_time);
    let failed_at_ts = failed_at.timestamp().min(now_unix);
    if now_unix - failed_at_ts > RESTART_MAX_AGE_SECS {
        return DelegateRestartOutcome::NotEligible;
    }

    let thread_restarts: Vec<&PlacementMoveRow> = existing_restarts
        .iter()
        .filter(|m| m.kind == INSTRUCTION_KIND_RESTART && m.thread_id == thread.thread_id)
        .collect();

    // Never re-restart a failed run that Prism already gave up on, even after
    // the 1-hour rolling budget window expires.
    if let Some(gave_up) = thread_restarts.iter().rev().find(|m| {
        m.state == "gave_up"
            && if !thread.latest_run_id.is_empty() {
                extract_restart_run_id(&m.id, machine, &thread.thread_id)
                    == Some(thread.latest_run_id.as_str())
            } else {
                m.at >= failed_at_ts
            }
    }) {
        return DelegateRestartOutcome::AlreadyGaveUp {
            id: gave_up.id.clone(),
            at: gave_up.at,
            reason: gave_up.reason.clone(),
        };
    }

    // If T3 already acknowledged restarting this exact failed run, wait for the
    // new run to appear rather than restarting twice or counting it as a new failure.
    if !thread.latest_run_id.is_empty()
        && thread_restarts.iter().any(|m| {
            m.state == "continued"
                && extract_restart_run_id(&m.id, machine, &thread.thread_id)
                    == Some(thread.latest_run_id.as_str())
        })
    {
        return DelegateRestartOutcome::AlreadyContinued;
    }

    let window_start = now_unix - RESTART_WINDOW_SECS;
    let recent_attempts: Vec<&PlacementMoveRow> = thread_restarts
        .iter()
        .copied()
        .filter(|m| m.state != "dropped" && m.state != "gave_up" && m.at >= window_start)
        .collect();

    // Enforce the hourly attempt cap before waiting on a near usage-limit reset so a
    // looping delegate cannot stall in `WaitingForReset` until an older attempt ages out.
    if recent_attempts.len() >= RESTART_MAX_ATTEMPTS_PER_HOUR {
        let reason = format!(
            "Stopped restarting delegate after {} attempts in the last hour (last stop: {}).",
            recent_attempts.len(),
            cause.label()
        );
        return DelegateRestartOutcome::GaveUp {
            cause,
            attempts: recent_attempts.len(),
            reason,
        };
    }

    if cause == RestartCause::UsageLimit
        && (placement_waits_for_reset(decision, &thread.selection, policy, now_time)
            || waits_for_reported_reset(
                decision,
                &thread.selection,
                policy,
                &thread.usage_limit_reset_at,
                failed_at,
                now_time,
            ))
    {
        return DelegateRestartOutcome::WaitingForReset;
    }

    let delay = RESTART_BACKOFF_SECS[recent_attempts.len()];
    let anchor = recent_attempts
        .last()
        .map(|m| m.at.max(failed_at_ts))
        .unwrap_or(failed_at_ts);
    let ready_at = anchor + delay;
    if now_unix < ready_at {
        return DelegateRestartOutcome::Backoff { ready_at };
    }

    let Some(to) = select_restart_target(cause, thread, decision, failed_at_ts, now_time) else {
        return DelegateRestartOutcome::WaitingForCapacity;
    };

    // Include dropped rows when numbering instructions for the same failed run so a
    // recovery restart after a drop gets a fresh instruction ID (existing `move_acks`
    // overlay `"dropped"` by `(machine, instruction_id)` and T3 deduplicates handled IDs).
    // Dropped instructions stay excluded from `recent_attempts` so they do not burn the
    // hourly retry cap or backoff.
    let prior_run_instructions = thread_restarts
        .iter()
        .filter(|m| {
            m.state != "gave_up"
                && if !thread.latest_run_id.is_empty() {
                    extract_restart_run_id(&m.id, machine, &thread.thread_id)
                        == Some(thread.latest_run_id.as_str())
                } else {
                    m.at >= failed_at_ts
                }
        })
        .count();
    let attempt_number = recent_attempts.len() + 1;
    let mut instruction_seq = prior_run_instructions + 1;
    while thread_restarts.iter().any(|m| {
        m.id == restart_instruction_id(
            machine,
            &thread.thread_id,
            &thread.latest_run_id,
            instruction_seq,
        )
    }) {
        instruction_seq += 1;
    }
    let reason = restart_reason(cause, &thread.selection, &to, attempt_number);
    let prompt = restart_prompt(&thread.selection, &to, &reason);
    DelegateRestartOutcome::Restart {
        to,
        cause,
        attempt_number,
        instruction_seq,
        reason,
        prompt,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::types::{PlacementEntryDecision, PlacementWindow};
    use chrono::TimeZone;

    fn sel(model: &str) -> PlacementSelection {
        PlacementSelection {
            instance_id: "claudeAgent".into(),
            model: model.into(),
            options: Vec::new(),
        }
    }

    fn entry(model: &str, state: &str) -> PlacementEntryDecision {
        PlacementEntryDecision {
            selection: sel(model),
            state: state.into(),
            reason: format!("{model} is {state}"),
            session: None,
            weekly: None,
            running_threads: 0,
            predicted_session_percent: None,
            weekly_slack_sessions: None,
            accepts_new_work: None,
            compact_before_limit: None,
        }
    }

    fn decision_with(entries: Vec<PlacementEntryDecision>) -> PlacementProfileDecision {
        let next = entries
            .iter()
            .find(|e| accepts_new_work(e))
            .map(|e| e.selection.clone());
        PlacementProfileDecision {
            id: "coding".into(),
            label: "Coding".into(),
            next,
            ranked: entries,
        }
    }

    fn iso(ts: i64) -> String {
        Utc.timestamp_opt(ts, 0)
            .single()
            .unwrap()
            .to_rfc3339_opts(chrono::SecondsFormat::Secs, true)
    }

    fn delegate(model: &str, status: &str, completed_at: i64) -> PlacementSyncThread {
        PlacementSyncThread {
            thread_id: "thr:delegate-1".into(),
            title: "Review PR".into(),
            profile: "coding".into(),
            selection: sel(model),
            running: false,
            delegate: true,
            status: status.into(),
            latest_run_id: "run:1".into(),
            latest_run_completed_at: iso(completed_at),
            last_error_class: "provider_error".into(),
            last_error: "upstream 502 bad gateway".into(),
            ..PlacementSyncThread::default()
        }
    }

    fn restart_row(id: &str, thread_id: &str, at: i64, state: &str) -> PlacementMoveRow {
        PlacementMoveRow {
            id: id.into(),
            machine: "david-mb".into(),
            thread_id: thread_id.into(),
            kind: INSTRUCTION_KIND_RESTART.into(),
            from: sel("claude-a/opus"),
            to: sel("claude-b/opus"),
            reason: "retry".into(),
            at,
            state: state.into(),
            done_at: (state != "asked").then_some(at),
        }
    }

    #[test]
    fn non_eligible_threads_are_never_restarted() {
        let base = 1_760_000_000;
        let dec = decision_with(vec![entry("claude-a/opus", "ok")]);
        let policy = PlacementPolicy::default();
        let now = base + 120;
        let now_dt = Utc.timestamp_opt(now, 0).unwrap();

        let cases = [
            // Not a delegate
            PlacementSyncThread {
                delegate: false,
                ..delegate("claude-a/opus", "failed", base)
            },
            // Running
            PlacementSyncThread {
                running: true,
                ..delegate("claude-a/opus", "failed", base)
            },
            // Completed cleanly
            delegate("claude-a/opus", "completed", base),
            // Idle
            delegate("claude-a/opus", "idle", base),
            // User/parent requested stop
            PlacementSyncThread {
                stop_requested: true,
                ..delegate("claude-a/opus", "cancelled", base)
            },
            // Waiting for owner approval / question
            PlacementSyncThread {
                waiting_for_owner: true,
                ..delegate("claude-a/opus", "failed", base)
            },
            // Pending background work
            PlacementSyncThread {
                pending_background_work: true,
                ..delegate("claude-a/opus", "failed", base)
            },
            // Settled
            PlacementSyncThread {
                settled: true,
                ..delegate("claude-a/opus", "failed", base)
            },
            // Snoozed
            PlacementSyncThread {
                snoozed: true,
                ..delegate("claude-a/opus", "failed", base)
            },
            // Permission error
            PlacementSyncThread {
                last_error_class: "permission_error".into(),
                ..delegate("claude-a/opus", "failed", base)
            },
            // Validation error
            PlacementSyncThread {
                last_error_class: "validation_error".into(),
                ..delegate("claude-a/opus", "failed", base)
            },
            // Auth error text under provider_error
            PlacementSyncThread {
                last_error: "HTTP 401 Unauthorized: invalid API key".into(),
                ..delegate("claude-a/opus", "failed", base)
            },
            // Bare cancelled with empty error (could be user/parent cancellation)
            PlacementSyncThread {
                last_error_class: String::new(),
                last_error: String::new(),
                ..delegate("claude-a/opus", "cancelled", base)
            },
            // Cancelled without explicit host-restart reason
            PlacementSyncThread {
                last_error_class: String::new(),
                last_error: "task cancelled".into(),
                ..delegate("claude-a/opus", "cancelled", base)
            },
            // Interrupted explicitly by user
            PlacementSyncThread {
                last_error_class: String::new(),
                last_error: "Stopped by user".into(),
                ..delegate("claude-a/opus", "interrupted", base)
            },
            // Billing / payment errors under provider_error
            PlacementSyncThread {
                last_error: "HTTP 402 Payment Required".into(),
                ..delegate("claude-a/opus", "failed", base)
            },
            PlacementSyncThread {
                last_error: "Upstream request failed: Insufficient account funds".into(),
                ..delegate("claude-a/opus", "failed", base)
            },
            PlacementSyncThread {
                last_error: "Your credit balance is too low to access the API.".into(),
                ..delegate("claude-a/opus", "failed", base)
            },
            PlacementSyncThread {
                last_error: "Billing hard limit reached: insufficient_credits".into(),
                ..delegate("claude-a/opus", "failed", base)
            },
            // Missing latest_run_id cannot be safely matched to a failed run
            PlacementSyncThread {
                latest_run_id: String::new(),
                ..delegate("claude-a/opus", "failed", base)
            },
            // Model config error text
            PlacementSyncThread {
                last_error: "model not found: bogus-model".into(),
                ..delegate("claude-a/opus", "failed", base)
            },
            // Too stale (> 6h)
            delegate("claude-a/opus", "failed", now - RESTART_MAX_AGE_SECS - 1),
        ];

        for (i, t) in cases.iter().enumerate() {
            assert_eq!(
                evaluate_delegate_restart("david-mb", t, &dec, &policy, &[], now, now_dt),
                DelegateRestartOutcome::NotEligible,
                "case {i} should not restart"
            );
        }
    }

    #[test]
    fn classifies_retryable_causes_including_host_restart() {
        let base = 1_760_000_000;
        assert_eq!(
            classify_restart_cause(&PlacementSyncThread {
                last_error_class: "usage_limit".into(),
                ..delegate("a/m", "failed", base)
            }),
            Some(RestartCause::UsageLimit)
        );
        assert_eq!(
            classify_restart_cause(&PlacementSyncThread {
                last_error_class: "transport_error".into(),
                ..delegate("a/m", "failed", base)
            }),
            Some(RestartCause::TransportError)
        );
        assert_eq!(
            classify_restart_cause(&delegate("a/m", "failed", base)),
            Some(RestartCause::ProviderError)
        );
        assert_eq!(
            classify_restart_cause(&PlacementSyncThread {
                last_error_class: String::new(),
                last_error: "Interrupted by server restart.".into(),
                ..delegate("a/m", "cancelled", base)
            }),
            Some(RestartCause::HostRestart)
        );
        assert_eq!(
            classify_restart_cause(&PlacementSyncThread {
                last_error_class: String::new(),
                last_error: "process exited unexpectedly".into(),
                ..delegate("a/m", "interrupted", base)
            }),
            Some(RestartCause::Interrupted)
        );
    }

    #[test]
    fn backoff_cap_and_no_zombie_resurrection_after_give_up() {
        let base = 1_760_000_000;
        let dec = decision_with(vec![entry("claude-a/opus", "ok")]);
        let policy = PlacementPolicy::default();

        // Attempt 1 waits 60s
        let t1 = delegate("claude-a/opus", "failed", base);
        assert_eq!(
            evaluate_delegate_restart(
                "david-mb",
                &t1,
                &dec,
                &policy,
                &[],
                base + 59,
                Utc.timestamp_opt(base + 59, 0).unwrap()
            ),
            DelegateRestartOutcome::Backoff {
                ready_at: base + 60
            }
        );
        assert!(matches!(
            evaluate_delegate_restart(
                "david-mb",
                &t1,
                &dec,
                &policy,
                &[],
                base + 60,
                Utc.timestamp_opt(base + 60, 0).unwrap()
            ),
            DelegateRestartOutcome::Restart { .. }
        ));

        // Attempt 1 continued, run-2 failed at base+90 -> attempt 2 waits 300s (until base+390)
        let r1 = restart_row(
            &restart_instruction_id("david-mb", "thr:delegate-1", "run:1", 1),
            "thr:delegate-1",
            base + 60,
            "continued",
        );
        // While still reporting run:1, AlreadyContinued blocks double restart.
        assert_eq!(
            evaluate_delegate_restart(
                "david-mb",
                &t1,
                &dec,
                &policy,
                std::slice::from_ref(&r1),
                base + 500,
                Utc.timestamp_opt(base + 500, 0).unwrap()
            ),
            DelegateRestartOutcome::AlreadyContinued
        );

        let t2 = PlacementSyncThread {
            latest_run_id: "run:2".into(),
            latest_run_completed_at: iso(base + 90),
            ..t1.clone()
        };
        assert_eq!(
            evaluate_delegate_restart(
                "david-mb",
                &t2,
                &dec,
                &policy,
                std::slice::from_ref(&r1),
                base + 389,
                Utc.timestamp_opt(base + 389, 0).unwrap()
            ),
            DelegateRestartOutcome::Backoff {
                ready_at: base + 390
            }
        );
        assert!(matches!(
            evaluate_delegate_restart(
                "david-mb",
                &t2,
                &dec,
                &policy,
                std::slice::from_ref(&r1),
                base + 390,
                Utc.timestamp_opt(base + 390, 0).unwrap()
            ),
            DelegateRestartOutcome::Restart {
                attempt_number: 2,
                instruction_seq: 1,
                ..
            }
        ));

        // Attempt 2 at base+390, run:3 failed at base+420 -> attempt 3 waits 900s (until base+1320)
        let r2 = restart_row(
            &restart_instruction_id("david-mb", "thr:delegate-1", "run:2", 1),
            "thr:delegate-1",
            base + 390,
            "continued",
        );
        let t3 = PlacementSyncThread {
            latest_run_id: "run:3".into(),
            latest_run_completed_at: iso(base + 420),
            ..t1.clone()
        };
        assert_eq!(
            evaluate_delegate_restart(
                "david-mb",
                &t3,
                &dec,
                &policy,
                &[r1.clone(), r2.clone()],
                base + 1319,
                Utc.timestamp_opt(base + 1319, 0).unwrap()
            ),
            DelegateRestartOutcome::Backoff {
                ready_at: base + 1320
            }
        );
        assert!(matches!(
            evaluate_delegate_restart(
                "david-mb",
                &t3,
                &dec,
                &policy,
                &[r1.clone(), r2.clone()],
                base + 1320,
                Utc.timestamp_opt(base + 1320, 0).unwrap()
            ),
            DelegateRestartOutcome::Restart {
                attempt_number: 3,
                instruction_seq: 1,
                ..
            }
        ));

        // Attempt 3 at base+1320, run:4 failed at base+1350 -> cap exhausted -> GaveUp
        let r3 = restart_row(
            &restart_instruction_id("david-mb", "thr:delegate-1", "run:3", 1),
            "thr:delegate-1",
            base + 1320,
            "continued",
        );
        let t4 = PlacementSyncThread {
            latest_run_id: "run:4".into(),
            latest_run_completed_at: iso(base + 1350),
            ..t1
        };
        assert!(matches!(
            evaluate_delegate_restart(
                "david-mb",
                &t4,
                &dec,
                &policy,
                &[r1.clone(), r2.clone(), r3.clone()],
                base + 1360,
                Utc.timestamp_opt(base + 1360, 0).unwrap()
            ),
            DelegateRestartOutcome::GaveUp { attempts: 3, .. }
        ));

        // After gave_up is recorded, even >1h later (window expired) the same run:4 stays gave_up.
        let gave_up_id = restart_gave_up_id("david-mb", "thr:delegate-1", "run:4");
        let gave_up = restart_row(&gave_up_id, "thr:delegate-1", base + 1360, "gave_up");
        let two_hours_later = base + 1350 + 2 * 3600;
        assert_eq!(
            evaluate_delegate_restart(
                "david-mb",
                &t4,
                &dec,
                &policy,
                &[r1, r2, r3, gave_up],
                two_hours_later,
                Utc.timestamp_opt(two_hours_later, 0).unwrap()
            ),
            DelegateRestartOutcome::AlreadyGaveUp {
                id: gave_up_id,
                at: base + 1360,
                reason: "retry".into(),
            }
        );
    }

    #[test]
    fn usage_limit_waits_for_near_reset_and_avoids_unreset_account() {
        let base = 1_760_000_000;
        let policy = PlacementPolicy::default();

        // Near reset (15 min ahead): wait to keep prompt cache instead of moving.
        let mut t = PlacementSyncThread {
            last_error_class: "usage_limit".into(),
            last_error: "5-hour usage limit reached".into(),
            usage_limit_reset_at: iso(base + 15 * 60),
            ..delegate("claude-a/opus", "failed", base)
        };
        let dec = decision_with(vec![
            PlacementEntryDecision {
                session: Some(PlacementWindow {
                    used_percent: 100.0,
                    resets_at: iso(base + 15 * 60),
                }),
                ..entry("claude-a/opus", "exhausted")
            },
            entry("claude-b/opus", "ok"),
        ]);
        assert_eq!(
            evaluate_delegate_restart(
                "david-mb",
                &t,
                &dec,
                &policy,
                &[],
                base + 120,
                Utc.timestamp_opt(base + 120, 0).unwrap()
            ),
            DelegateRestartOutcome::WaitingForReset
        );

        // Far reset (2h ahead) while Prism still thinks claude-a is ok: must pick claude-b.
        t.usage_limit_reset_at = iso(base + 2 * 3600);
        let stale_dec = decision_with(vec![
            entry("claude-a/opus", "ok"),
            entry("claude-b/opus", "ok"),
        ]);
        let outcome = evaluate_delegate_restart(
            "david-mb",
            &t,
            &stale_dec,
            &policy,
            &[],
            base + 120,
            Utc.timestamp_opt(base + 120, 0).unwrap(),
        );
        match outcome {
            DelegateRestartOutcome::Restart { to, cause, .. } => {
                assert_eq!(to.model, "claude-b/opus");
                assert_eq!(cause, RestartCause::UsageLimit);
            }
            other => panic!("expected restart on claude-b, got {other:?}"),
        }

        // Far reset and NO other healthy entry: wait for capacity without burning an attempt.
        let single_dec = decision_with(vec![entry("claude-a/opus", "ok")]);
        assert_eq!(
            evaluate_delegate_restart(
                "david-mb",
                &t,
                &single_dec,
                &policy,
                &[],
                base + 120,
                Utc.timestamp_opt(base + 120, 0).unwrap()
            ),
            DelegateRestartOutcome::WaitingForCapacity
        );

        // Once reset passes, same entry is allowed again.
        let after_reset = base + 2 * 3600 + 60;
        let outcome = evaluate_delegate_restart(
            "david-mb",
            &t,
            &single_dec,
            &policy,
            &[],
            after_reset,
            Utc.timestamp_opt(after_reset, 0).unwrap(),
        );
        match outcome {
            DelegateRestartOutcome::Restart { to, .. } => {
                assert_eq!(to.model, "claude-a/opus");
            }
            other => panic!("expected same-entry restart after reset, got {other:?}"),
        }
    }

    #[test]
    fn attempt_cap_triggers_before_waiting_for_reset() {
        let base = 1_760_000_000;
        let policy = PlacementPolicy::default();
        let dec = decision_with(vec![
            PlacementEntryDecision {
                session: Some(PlacementWindow {
                    used_percent: 100.0,
                    resets_at: iso(base + 10 * 60),
                }),
                ..entry("claude-a/opus", "exhausted")
            },
            entry("claude-b/opus", "ok"),
        ]);
        let prior = [
            restart_row(
                &restart_instruction_id("david-mb", "thr:delegate-1", "run:1", 1),
                "thr:delegate-1",
                base - 1800,
                "continued",
            ),
            restart_row(
                &restart_instruction_id("david-mb", "thr:delegate-1", "run:2", 1),
                "thr:delegate-1",
                base - 1200,
                "continued",
            ),
            restart_row(
                &restart_instruction_id("david-mb", "thr:delegate-1", "run:3", 1),
                "thr:delegate-1",
                base - 600,
                "continued",
            ),
        ];
        let limited = PlacementSyncThread {
            latest_run_id: "run:4".into(),
            last_error_class: "usage_limit".into(),
            last_error: "5-hour usage limit reached".into(),
            usage_limit_reset_at: iso(base + 10 * 60),
            ..delegate("claude-a/opus", "failed", base)
        };
        assert!(matches!(
            evaluate_delegate_restart(
                "david-mb",
                &limited,
                &dec,
                &policy,
                &prior,
                base + 60,
                Utc.timestamp_opt(base + 60, 0).unwrap(),
            ),
            DelegateRestartOutcome::GaveUp {
                cause: RestartCause::UsageLimit,
                attempts: 3,
                ..
            }
        ));
    }

    #[test]
    fn instruction_id_round_trips_ids_with_colons() {
        let id = restart_instruction_id("david-mb", "thr:abc:1", "run:xyz:9", 1);
        assert_eq!(id, "david-mb|restart|thr:abc:1|run:xyz:9|1");
        assert_eq!(
            extract_restart_run_id(&id, "david-mb", "thr:abc:1"),
            Some("run:xyz:9")
        );
        let gave_up = restart_gave_up_id("david-mb", "thr:abc:1", "run:xyz:9");
        assert_eq!(gave_up, "david-mb|restart-gave-up|thr:abc:1|run:xyz:9");
        assert_eq!(
            extract_restart_run_id(&gave_up, "david-mb", "thr:abc:1"),
            Some("run:xyz:9")
        );
        let gave_up_empty = restart_gave_up_id("david-mb", "thr:abc:1", "");
        assert_eq!(
            extract_restart_run_id(&gave_up_empty, "david-mb", "thr:abc:1"),
            Some("")
        );
        // Legacy timestamped gave_up IDs remain parseable.
        assert_eq!(
            extract_restart_run_id(
                "david-mb|restart-gave-up|thr:abc:1|run:xyz:9|1760000000",
                "david-mb",
                "thr:abc:1"
            ),
            Some("run:xyz:9")
        );
    }

    #[test]
    fn dropped_restart_advances_instruction_seq_without_consuming_retry_cap() {
        let base = 1_760_000_000;
        let dec = decision_with(vec![entry("claude-a/opus", "ok")]);
        let policy = PlacementPolicy::default();
        let t = delegate("claude-a/opus", "failed", base);
        let dropped = restart_row(
            &restart_instruction_id("david-mb", "thr:delegate-1", "run:1", 1),
            "thr:delegate-1",
            base + 60,
            "dropped",
        );

        let outcome = evaluate_delegate_restart(
            "david-mb",
            &t,
            &dec,
            &policy,
            std::slice::from_ref(&dropped),
            base + 90,
            Utc.timestamp_opt(base + 90, 0).unwrap(),
        );
        match outcome {
            DelegateRestartOutcome::Restart {
                attempt_number,
                instruction_seq,
                ..
            } => {
                assert_eq!(attempt_number, 1);
                assert_eq!(instruction_seq, 2);
            }
            other => panic!("expected fresh seq=2 restart after drop, got {other:?}"),
        }
    }
}
