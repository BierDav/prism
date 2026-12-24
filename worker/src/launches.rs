//! What a runner does with a request that launches a thread (a new agent,
//! an alert fix) before it launches: its launch record decides
//! (`rocky_prism::launches`). The leader and the hosts run the same code;
//! the apps never launch.

use crate::t3::{Launch, LaunchError, T3Hub};
use rocky_prism::{Advance, LaunchRecord, LaunchState, PrismClient, RequestTable};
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
    /// No launch started: resolve it and send the first attempt.
    Fresh,
    /// Send the next attempt of this record (the owner said to launch
    /// again, or the last attempt never reached T3): on its recorded route
    /// with its recorded arguments ([`LaunchRecord::next_attempt`]).
    Again(LaunchRecord),
    /// Its thread is known: finish the request with it.
    Launched(Launch, LaunchRecord),
    /// Leave it pending: the owner hasn't answered, T3 didn't answer the
    /// lookup, or the record moved meanwhile. Tried again later ([`Retries`]).
    Wait(String),
    /// The owner said not to launch it again.
    Abandoned(LaunchRecord),
}

/// The error a request the owner declined to launch again ends with.
pub fn declined_error(record: &LaunchRecord) -> String {
    format!(
        "Not launched again, as you answered: it may be running on {}. Look for it in T3.",
        record.place()
    )
}

/// Reads `request_id`'s launch record and settles what it can: an attempt
/// whose outcome is unknown ([`LaunchState::Started`]) is looked for on the
/// recorded T3 by its marker. Found: [`Prior::Launched`] (recorded). Not
/// found: the owner is asked ([`PrismClient::ask_relaunch`]) and the
/// request waits. T3 not answering: it waits and nothing is written. Each
/// change is a compare-and-set against what was read; when another runner
/// or the owner moved the record meanwhile, it is read again.
pub async fn prior(
    client: &PrismClient,
    t3: &T3Hub,
    table: RequestTable,
    request_id: &str,
    now: i64,
) -> Result<Prior, String> {
    let mut current = client
        .launch_record(table, request_id)
        .await
        .map_err(|e| e.to_string())?;
    for _ in 0..3 {
        let Some(record) = current.take() else {
            return Ok(Prior::Fresh);
        };
        let lost = match record.state {
            LaunchState::Launched => {
                return Ok(Prior::Launched(
                    Launch {
                        thread_id: record.thread_id.clone(),
                        link: record.link.clone(),
                    },
                    record,
                ));
            }
            LaunchState::Relaunch | LaunchState::Unsent => return Ok(Prior::Again(record)),
            LaunchState::Abandoned => return Ok(Prior::Abandoned(record)),
            LaunchState::Uncertain => {
                return Ok(Prior::Wait(format!(
                    "waiting for the owner: launch {request_id} again on {}?",
                    record.place()
                )));
            }
            LaunchState::Started => match t3.find_launch(&record).await {
                Ok(Some(launch)) => {
                    let mut launched = record.clone();
                    launched.state = LaunchState::Launched;
                    launched.thread_id = launch.thread_id.clone();
                    launched.link = launch.link.clone();
                    match client
                        .advance_launch(Some(&record), &launched, now)
                        .await
                        .map_err(|e| e.to_string())?
                    {
                        Advance::Done(r) => return Ok(Prior::Launched(launch, r)),
                        Advance::Lost(now_is) => now_is,
                    }
                }
                Ok(None) => {
                    eprintln!(
                        "prism-worker: launch {request_id} (attempt {}) on {} never reported back and its thread isn't there; asking the owner",
                        record.attempt,
                        record.place()
                    );
                    match client
                        .ask_relaunch(&record, now)
                        .await
                        .map_err(|e| e.to_string())?
                    {
                        Advance::Done(_) => {
                            return Ok(Prior::Wait(format!(
                                "asked the owner whether to launch {request_id} again"
                            )));
                        }
                        Advance::Lost(now_is) => now_is,
                    }
                }
                Err(err) => {
                    return Ok(Prior::Wait(format!(
                        "looking for launch {request_id} on {} failed: {err}",
                        record.place()
                    )));
                }
            },
        };
        current = lost;
    }
    Ok(Prior::Wait(format!(
        "launch {request_id} keeps changing; reading it again later"
    )))
}

/// Sends the next attempt of `record` ([`Prior::Again`]) for `runner`.
pub async fn launch_again(
    client: &PrismClient,
    t3: &T3Hub,
    record: &LaunchRecord,
    runner: &str,
    now: i64,
) -> Result<(Launch, LaunchRecord), LaunchError> {
    eprintln!(
        "prism-worker: launching {} again (attempt {}) on {}, as recorded",
        record.request_id,
        record.attempt + 1,
        record.place()
    );
    launch_again_from(client, t3, record, record, runner, now).await
}

/// [`launch_again`] of `from`, the record as read (`read`) with what it
/// lacked filled in ([`again_with`]): the compare-and-set is against the
/// record as read.
pub async fn launch_again_from(
    client: &PrismClient,
    t3: &T3Hub,
    read: &LaunchRecord,
    from: &LaunchRecord,
    runner: &str,
    now: i64,
) -> Result<(Launch, LaunchRecord), LaunchError> {
    t3.launch_recorded(client, Some(read), from.next_attempt(runner, now), now)
        .await
}

/// Gives the request of `first` (planned, not sent) to the host it is planned
/// for. The record goes first, as an attempt that was never sent: that host
/// sends its next one, with these arguments on this route, and so does
/// whoever finds the request before the claim moved.
pub async fn hand_over(
    client: &PrismClient,
    first: LaunchRecord,
    holder: &str,
    now: i64,
) -> Result<(), String> {
    let table = if first.table == "alert_actions" {
        RequestTable::AlertActions
    } else {
        RequestTable::AgentRequests
    };
    let planned = LaunchRecord {
        state: LaunchState::Unsent,
        attempt: 0,
        runner: rocky_prism::host_claim(&first.host),
        ..first
    };
    // Lost: another runner planned it, and its record says where it goes.
    let recorded = client
        .advance_launch(None, &planned, now)
        .await
        .map_err(|e| e.to_string())?;
    if matches!(recorded, Advance::Lost(_)) {
        return Ok(());
    }
    eprintln!(
        "prism-worker: {} {} goes to {}, where T3's Auto starts it",
        planned.table, planned.request_id, planned.host
    );
    client
        .hand_over(table, &planned.request_id, holder, &planned.host)
        .await
        .map_err(|e| e.to_string())
}

/// The device whose older app held a request (`device:<name>`), when
/// `claimed_by` is such a claim. This version's apps never launch; older
/// ones launched without the marker a launch is looked for by
/// ([`T3Hub::find_earlier`]), so not finding their thread proves nothing.
pub fn device_claim(claimed_by: Option<&str>) -> Option<&str> {
    claimed_by?.strip_prefix(rocky_prism::DEVICE_CLAIM_PREFIX)
}

/// The first attempt `first` (planned, not sent) of a request an older
/// app on `device` held: recorded and left to the owner
/// ([`PrismClient::ask_before_launch`]), never launched unasked. Always a
/// [`LaunchError::Pending`]: the request waits for the answer.
pub async fn ask_before_launch(
    client: &PrismClient,
    first: &LaunchRecord,
    device: &str,
    now: i64,
) -> LaunchError {
    match client.ask_before_launch(first, device, now).await {
        Ok(Advance::Done(_)) => {
            eprintln!(
                "prism-worker: {} {} was held by an older app on {device}, which may have launched it unmarked; asking the owner",
                first.table, first.request_id
            );
            LaunchError::Pending(format!(
                "asked the owner whether to launch {}: {device}'s older app may have",
                first.request_id
            ))
        }
        Ok(Advance::Lost(_)) => LaunchError::Pending(format!(
            "launch {} changed since it was read; reading it again",
            first.request_id
        )),
        Err(err) => LaunchError::Pending(format!("recording the launch failed: {err}")),
    }
}

/// A request an older app on `device` held (a stale `device:<name>`
/// claim) with no launch record: `held` (no route, no launch arguments) is
/// recorded [`LaunchState::Uncertain`] and the owner asked
/// ([`ask_before_launch`]) *before* the request is claimed, since the
/// claim overwrites who held it. Nothing here calls T3, so no T3 failure
/// or restart comes between the claim and the record. On the owner's yes
/// the attempt is planned ([`again_with`]) and sent as attempt 2. Returns
/// why the request waits, for the log.
pub async fn hold_for_owner(
    client: &PrismClient,
    held: &LaunchRecord,
    device: &str,
    now: i64,
) -> String {
    ask_before_launch(client, held, device, now)
        .await
        .to_string()
}

/// The next attempt of `record` ([`Prior::Again`]), with `planned`'s
/// launch arguments when `record` keeps none: a record round 2 of P10
/// step 6 wrote, or one held for the owner ([`hold_for_owner`]). Its
/// route, when it names one, stays; one that names none takes the planned
/// route and title.
pub fn again_with(record: &LaunchRecord, planned: LaunchRecord) -> LaunchRecord {
    let mut out = record.clone();
    out.args = planned.args;
    if out.client.is_empty() {
        out.machine = planned.machine;
        out.client = planned.client;
        out.environment_id = planned.environment_id;
        out.host = planned.host;
        out.project_id = planned.project_id;
        out.title = planned.title;
    } else if out.title.is_empty() {
        out.title = planned.title;
    }
    if out.key.is_empty() {
        out.key = planned.key;
    }
    out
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
        self.0
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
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

    /// Whether `key` waits in this process: its runner holds it and tries
    /// it again after the backoff, with no new claim.
    pub fn waiting(&self, key: &str) -> bool {
        self.map().contains_key(key)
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
