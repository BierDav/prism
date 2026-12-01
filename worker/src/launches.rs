//! What a runner does with a request that launches a thread (a new agent,
//! an alert fix) before it launches: its launch record decides
//! (`rocky_prism::launches`). The leader, the hosts and the devices run the
//! same code.

use crate::t3::{Launch, T3Hub};
use rocky_prism::{LaunchRecord, LaunchState, PrismClient, RequestTable};
use std::collections::BTreeMap;
use std::sync::Mutex;

/// What running a request came to.
#[derive(Debug, PartialEq, Eq)]
pub enum Ran {
    /// It finished (or was handed on).
    Done,
    /// It stays pending and is tried again later ([`Retries`]).
    Waiting(String),
}

/// What the record of a request says to do now.
#[derive(Debug)]
pub enum Prior {
    /// No launch started: launch, recording it first.
    Fresh,
    /// The owner said to launch again: on this record's assignment.
    Again(LaunchRecord),
    /// Its thread is known: finish the request with it.
    Launched(Launch, LaunchRecord),
    /// Leave it pending: the owner hasn't answered, or T3 didn't answer the
    /// lookup. Tried again later ([`Retries`]).
    Wait(String),
    /// The owner said not to launch it again.
    Declined(LaunchRecord),
}

/// The error a request the owner declined to launch again ends with.
pub fn declined_error(record: &LaunchRecord) -> String {
    format!(
        "Not launched again, as you answered: it may be running on {}. Look for it in T3.",
        record.place()
    )
}

/// Reads `request_id`'s launch record and settles what it can: a launch
/// whose outcome is unknown ([`LaunchState::Started`]) is looked for on
/// the recorded T3 by `marker`. Found: [`Prior::Launched`] (recorded).
/// Not found: the owner is asked ([`PrismClient::ask_relaunch`]) and the
/// request waits. T3 not answering: it waits and nothing is written.
pub async fn prior(
    client: &PrismClient,
    t3: &T3Hub,
    table: RequestTable,
    request_id: &str,
    marker: &str,
    now: i64,
) -> Result<Prior, String> {
    let Some(record) = client
        .launch_record(table, request_id)
        .await
        .map_err(|e| e.to_string())?
    else {
        return Ok(Prior::Fresh);
    };
    Ok(match record.state {
        LaunchState::Launched => Prior::Launched(
            Launch {
                thread_id: record.thread_id.clone(),
                link: record.link.clone(),
            },
            record,
        ),
        LaunchState::Relaunch => Prior::Again(record),
        LaunchState::Declined => Prior::Declined(record),
        LaunchState::Uncertain => Prior::Wait(format!(
            "waiting for the owner: launch {request_id} again on {}?",
            record.place()
        )),
        LaunchState::Started => match t3.find_launch(&record, marker).await {
            Ok(Some(launch)) => {
                let mut launched = record.clone();
                launched.state = LaunchState::Launched;
                launched.thread_id = launch.thread_id.clone();
                launched.link = launch.link.clone();
                client
                    .save_launch(&launched, now)
                    .await
                    .map_err(|e| e.to_string())?;
                Prior::Launched(launch, launched)
            }
            Ok(None) => {
                eprintln!(
                    "prism-worker: launch {request_id} on {} never reported back and its thread isn't there; asking the owner",
                    record.place()
                );
                client
                    .ask_relaunch(&record, now)
                    .await
                    .map_err(|e| e.to_string())?;
                Prior::Wait(format!(
                    "asked the owner whether to launch {request_id} again"
                ))
            }
            Err(err) => Prior::Wait(format!(
                "looking for launch {request_id} on {} failed: {err}",
                record.place()
            )),
        },
    })
}

/// The first retry of a pending request after this long, doubling up to
/// [`RETRY_MAX_SECS`].
pub const RETRY_FIRST_SECS: i64 = 10;
pub const RETRY_MAX_SECS: i64 = 5 * 60;

/// When each pending request ([`Prior::Wait`], a launch whose outcome is
/// unknown) is tried again, in this process's memory: a bounded backoff
/// that writes nothing to the replica.
#[derive(Default)]
pub struct Retries(Mutex<BTreeMap<String, (i64, i64)>>);

impl Retries {
    fn map(&self) -> std::sync::MutexGuard<'_, BTreeMap<String, (i64, i64)>> {
        self.0.lock().unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    /// Whether `key` may run at `now`.
    pub fn due(&self, key: &str, now: i64) -> bool {
        self.map().get(key).is_none_or(|(at, _)| *at <= now)
    }

    /// `key` waits: its next try after the backoff.
    pub fn wait(&self, key: &str, now: i64) {
        let mut map = self.map();
        let delay = map
            .get(key)
            .map_or(RETRY_FIRST_SECS, |(_, d)| (d * 2).min(RETRY_MAX_SECS));
        map.insert(key.to_string(), (now + delay, delay));
    }

    /// `key` ran or ended.
    pub fn done(&self, key: &str) {
        self.map().remove(key);
    }
}

/// The key [`Retries`] keeps a request under.
pub fn retry_key(table: RequestTable, request_id: &str) -> String {
    format!("{table:?}:{request_id}")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn retries_back_off_and_forget() {
        let r = Retries::default();
        assert!(r.due("a", 0));
        r.wait("a", 0);
        assert!(!r.due("a", 9) && r.due("a", 10));
        r.wait("a", 10);
        assert!(!r.due("a", 29) && r.due("a", 30));
        for _ in 0..10 {
            r.wait("a", 1000);
        }
        assert!(r.due("a", 1000 + RETRY_MAX_SECS));
        r.done("a");
        assert!(r.due("a", 0));
    }
}
