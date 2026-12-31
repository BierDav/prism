//! Logs Rocky's own status for this worker's replica: its alerts (a due seal
//! it skipped, an unreachable coordinator, a stalled finality pass), what
//! blocks its reads, how it coordinates, and the size of its files.
//!
//! Rocky reports these only through `status()`, so without this a replica
//! that never sealed went unnoticed while its history grew to a gigabyte and
//! every transaction started timing out. A line is logged when the status
//! changes, and at least every [`SUMMARY_EVERY`] with the file size.

use rocky_prism::PrismClient;
use rocky_sdk::DatabaseStatus;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

pub const CHECK_EVERY: Duration = Duration::from_secs(60);
/// Seconds between checks, overriding [`CHECK_EVERY`]; `0` turns them off.
/// On a replica waiting for a seal rebootstrap each status read costs Rocky's
/// one thread tens of seconds, and every other call queues behind it.
pub const EVERY_ENV: &str = "PRISM_ROCKY_STATUS_EVERY";
const SUMMARY_EVERY: Duration = Duration::from_secs(60 * 60);
/// Report a slow status read while continuing to wait for Rocky to finish it.
const SLOW_READ: Duration = Duration::from_secs(30);

/// The status in one line: alerts and blockers.
pub fn summary(status: &DatabaseStatus) -> String {
    format!(
        "alerts {:?}, blockers {:?}",
        status.alerts(),
        status.blockers(),
    )
}

/// What in the status loses or holds back Prism's writes, one line each:
/// [`own_drops`] (this replica's writes only: an admin also sees every other
/// node's) and [`replica_blockers`]. Empty when there is none. The lines
/// name Rocky's transaction tokens and nodes, never row contents.
pub fn replica_trouble(status: &DatabaseStatus, own: &rocky_sdk::DeviceId) -> Vec<String> {
    let mut out: Vec<String> = own_drops(status.alerts(), own)
        .into_iter()
        .map(|(_, line)| line)
        .collect();
    if let Some(near) = history_near_limit(status.alerts()) {
        out.push(near);
    }
    out.extend(replica_blockers(status));
    out
}

/// Rocky's `HistoryNearLimit` alert (raised on member devices once retained
/// history reaches three quarters of `hard_bytes`, cleared below half).
pub fn history_near_limit(alerts: &[rocky_sdk::Alert]) -> Option<String> {
    alerts.iter().find_map(|alert| match alert.kind {
        rocky_sdk::AlertKind::HistoryNearLimit { hard_bytes } => Some(format!(
            "the replica's retained history is near Rocky's {} MiB limit; it shrinks once an admin seals and compacts",
            hard_bytes / (1024 * 1024)
        )),
        _ => None,
    })
}

/// The committed transactions of this replica (`own`) that Rocky dropped
/// on replay (`WriteDropped`, as when writes made apart during a partition
/// merge into a constraint violation: the whole transaction is gone
/// everywhere), with a line for each. Other nodes' drops are theirs to
/// report.
pub fn own_drops(
    alerts: &[rocky_sdk::Alert],
    own: &rocky_sdk::DeviceId,
) -> Vec<(rocky_sdk::TransactionToken, String)> {
    alerts
        .iter()
        .filter_map(|alert| match &alert.kind {
            rocky_sdk::AlertKind::WriteDropped {
                token,
                node,
                reason,
            } if node == own => Some((
                *token,
                format!(
                    "Rocky dropped a committed write of this replica ({reason:?}, transaction {token:?})"
                ),
            )),
            _ => None,
        })
        .collect()
}

/// A replica that lost a compaction race or must start again from a seal
/// (`LostCompaction`, `SealRebootstrap`: reads are refused until it syncs
/// with an admin), or that may never write again (`StoreSuperseded`: it
/// still reads and syncs, so nothing else shows it), one line each.
pub fn replica_blockers(status: &DatabaseStatus) -> Vec<String> {
    let mut out = Vec::new();
    for blocker in status.blockers() {
        match blocker.kind {
            rocky_sdk::BlockerKind::SealRebootstrap { listed, .. } => out.push(format!(
                "the replica waits to start again from a seal ({listed} listed); reads are refused until it syncs with an admin"
            )),
            rocky_sdk::BlockerKind::LostCompaction => out.push(
                "the replica lost a compaction race and must start again from a seal".into(),
            ),
            rocky_sdk::BlockerKind::StoreSuperseded { held, reported } => out.push(format!(
                "Rocky refuses every write of this replica: it held {held} of the {reported} positions its peers have from it; re-enroll it with a new invitation"
            )),
            _ => {}
        }
    }
    // One line per kind of trouble, not one per scope it holds back.
    out.dedup();
    out.sort();
    out.dedup();
    out
}

/// The bytes of the replica's SQLite files (`rocky.sqlite` and its WAL).
pub fn replica_bytes(data_dir: &Path) -> u64 {
    ["rocky.sqlite", "rocky.sqlite-wal"]
        .iter()
        .filter_map(|name| std::fs::metadata(data_dir.join(name)).ok())
        .map(|m| m.len())
        .sum()
}

/// The bytes of replicated history Rocky retains (`secure_retained`),
/// what Rocky counts against its 64 MiB budget. Opened read-only so it
/// does not interfere with Rocky's own connection. Returns `None` if the
/// database or table cannot be read.
pub fn retained_bytes(data_dir: &Path) -> Option<u64> {
    let path = data_dir.join("rocky.sqlite");
    let db =
        rusqlite::Connection::open_with_flags(&path, rusqlite::OpenFlags::SQLITE_OPEN_READ_ONLY)
            .ok()?;
    let _ = db.busy_timeout(Duration::from_secs(5));
    let bytes: i64 = db
        .query_row("SELECT bytes FROM secure_retained", [], |r| r.get(0))
        .ok()?;
    u64::try_from(bytes).ok()
}

/// The interval [`EVERY_ENV`] sets, [`CHECK_EVERY`] without it, or `None`
/// when it turns the checks off.
pub fn interval(setting: Option<&str>) -> Option<Duration> {
    match setting.map(|s| s.trim().parse::<u64>()) {
        None => Some(CHECK_EVERY),
        Some(Ok(0)) => None,
        Some(Ok(secs)) => Some(Duration::from_secs(secs)),
        Some(Err(_)) => {
            eprintln!(
                "prism-worker: {EVERY_ENV} is not a number of seconds; checking every minute"
            );
            Some(CHECK_EVERY)
        }
    }
}

/// Checks every `every` until the process ends.
pub async fn watch(client: Arc<PrismClient>, data_dir: PathBuf, every: Duration) {
    let mut ticker = tokio::time::interval(every);
    ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    let mut last: Option<String> = None;
    let mut summarized: Option<tokio::time::Instant> = None;
    loop {
        ticker.tick().await;
        let read = client.paced_status();
        tokio::pin!(read);
        // Rocky keeps processing an issued status request after its caller
        // times out. Keep waiting so this loop never queues a second read.
        let status = match tokio::time::timeout(SLOW_READ, &mut read).await {
            Ok(result) => result,
            Err(_) => {
                eprintln!("prism-worker: Rocky status read still pending after 30 seconds");
                read.await
            }
        };
        let line = match status {
            Ok((status, _)) => {
                // Use the same snapshot for checkpoint approval and logging.
                match client.approve_member_checkpoints_from_status(&status).await {
                    Ok(approved) if !approved.is_empty() => {
                        eprintln!("prism-worker: approved members' checkpoints {approved:?}");
                    }
                    Err(err) => eprintln!("prism-worker: approving members' checkpoints: {err}"),
                    Ok(_) => {}
                }
                let own = client.device_id().await.ok();
                let trouble = match &own {
                    Some(own) => replica_trouble(&status, own),
                    None => replica_blockers(&status),
                };
                for trouble in trouble {
                    eprintln!("prism-worker: rocky: {trouble}");
                }
                summary(&status)
            }
            Err(err) => format!("unreadable ({err})"),
        };
        let due = summarized.is_none_or(|at| at.elapsed() >= SUMMARY_EVERY);
        if last.as_deref() != Some(line.as_str()) || due {
            let file_mib = replica_bytes(&data_dir) / (1024 * 1024);
            let retained_mib = retained_bytes(&data_dir).map(|b| b / (1024 * 1024));
            match retained_mib {
                Some(ret) => eprintln!(
                    "prism-worker: rocky status: {line}; retained {ret} MiB (files {file_mib} MiB)"
                ),
                None => eprintln!("prism-worker: rocky status: {line}; files {file_mib} MiB"),
            }
            summarized = Some(tokio::time::Instant::now());
            last = Some(line);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_interval_follows_the_setting() {
        assert_eq!(interval(None), Some(CHECK_EVERY));
        assert_eq!(interval(Some("0")), None);
        assert_eq!(interval(Some("1800")), Some(Duration::from_secs(1800)));
        assert_eq!(interval(Some("soon")), Some(CHECK_EVERY));
    }

    #[test]
    fn history_near_limit_surfaces_alert() {
        assert_eq!(history_near_limit(&[]), None);
        let alert = rocky_sdk::Alert {
            kind: rocky_sdk::AlertKind::HistoryNearLimit {
                hard_bytes: 64 * 1024 * 1024,
            },
            since: None,
        };
        let msg = history_near_limit(&[alert]).expect("alert message");
        assert!(msg.contains("64 MiB"), "{msg}");
    }

    #[tokio::test]
    async fn a_fresh_replica_reports_its_coordination() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open");
        let status = client.rocky_status().await.expect("status");
        let line = summary(&status);
        assert!(line.starts_with("alerts ["), "{line}");
        assert!(line.contains("blockers ["), "{line}");
        assert!(replica_bytes(dir.path()) > 0);
        assert!(retained_bytes(dir.path()).is_some());
        let own = client.device_id().await.expect("device");
        assert!(replica_trouble(&status, &own).is_empty());
        client.close().await.expect("close");
    }
}
