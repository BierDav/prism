//! Services a machine publishes for a while (`publications`): `prism
//! publish` on a dev host forwards a local port from the host's NetBird
//! address, and edge Traefik routes `https://<name>.<domain>/` and the short
//! link `https://<short host>/<code>` there for as long as that process
//! keeps the publication's lease (docs/worker.md, "Publications").
//!
//! One row per publication, replaced on every write. Any worker may take a
//! renewal and any device may stop one, so the replicas can briefly hold two
//! rows of the same publication: reads keep the newest row, except that an
//! ended row always wins, so a renewal that raced a stop can't bring a
//! publication back.

use crate::client::{PrismClient, storage_err};
use crate::types::PrismError;
use rocky_sdk::{Row, params};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

/// Live: routed at the edge while the lease holds.
pub const PUBLICATION_LIVE: &str = "live";
/// Ended (stopped, lapsed or past its deadline): no longer routed.
pub const PUBLICATION_ENDED: &str = "ended";

/// The process ended it (Ctrl-C, SIGTERM).
pub const END_CLOSED: &str = "closed";
/// The owner stopped it from a Prism app.
pub const END_STOPPED: &str = "stopped";
/// The process stopped renewing its lease (killed, machine offline).
pub const END_EXPIRED: &str = "expired";
/// It reached its deadline (`prism publish --for`, or the workers' maximum).
pub const END_DEADLINE: &str = "deadline";

/// Pass the visitor's Host header on instead of the forwarder's address.
pub const PUBLICATION_KEEP_HOST: i64 = 1;
/// Only the owner, signed in with their QuickMe account, gets through.
pub const PUBLICATION_AUTHENTICATED: i64 = 2;

/// How long ended publications stay, so their codes are not handed out
/// again soon and the apps can show what ended.
pub const PUBLICATION_KEEP_SECS: i64 = 7 * 24 * 60 * 60;

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PublicationRow {
    pub publication_id: String,
    /// The machine that publishes, from its verified token.
    pub machine: String,
    /// The DNS label: `https://<name>.<domain>/`.
    pub name: String,
    /// The short link's four digits: `https://<short host>/<code>`.
    pub code: String,
    /// The machine's NetBird IPv4 address and the port the process forwards from.
    pub address: String,
    pub port: i64,
    /// What the process forwards to, as it said (`localhost:3000`).
    pub target: String,
    /// A few words about what is published, for the notification.
    pub title: String,
    /// `PUBLICATION_KEEP_HOST` and `PUBLICATION_AUTHENTICATED`, in the
    /// `keep_host` column, which schema 5 added before there was a second flag.
    pub flags: i64,
    pub created_at: i64,
    pub renewed_at: i64,
    /// The lease: unrenewed past this, the publication ends.
    pub expires_at: i64,
    /// When it ends regardless of its lease.
    pub deadline: i64,
    /// When the process saw the edge reach it through the public name; the
    /// phone is told only then.
    pub verified_at: i64,
    pub ended_at: i64,
    pub end_reason: String,
    /// Who ended it: the machine, a device, or the leader.
    pub ended_by: String,
    pub updated_at: i64,
}

impl PublicationRow {
    pub fn keep_host(&self) -> bool {
        self.flags & PUBLICATION_KEEP_HOST != 0
    }

    pub fn authenticated(&self) -> bool {
        self.flags & PUBLICATION_AUTHENTICATED != 0
    }

    /// Whether a new publication of `machine` may take this one's name and
    /// code again: its lease lapsed (the process lost the network or slept),
    /// it was not stopped, closed or past its deadline.
    pub fn resumable_by(&self, machine: &str, now: i64) -> bool {
        self.machine == machine && !self.live_at(now) && self.end_reason_at(now) == END_EXPIRED
    }

    /// Routed at `now`: not ended, its lease and deadline not passed.
    pub fn live_at(&self, now: i64) -> bool {
        self.ended_at == 0 && self.expires_at > now && (self.deadline == 0 || self.deadline > now)
    }

    pub fn state_at(&self, now: i64) -> &'static str {
        if self.live_at(now) {
            PUBLICATION_LIVE
        } else {
            PUBLICATION_ENDED
        }
    }

    /// Why a publication that is no longer live ended, ended or not yet
    /// marked so.
    pub fn end_reason_at(&self, now: i64) -> &str {
        if self.ended_at > 0 {
            &self.end_reason
        } else if self.deadline > 0 && self.deadline <= now {
            END_DEADLINE
        } else if self.expires_at <= now {
            END_EXPIRED
        } else {
            ""
        }
    }
}

/// What a machine asks to publish (`POST /v1/publications`).
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct NewPublication {
    pub publication_id: String,
    pub machine: String,
    pub name: String,
    pub code: String,
    pub address: String,
    pub port: i64,
    pub target: String,
    pub title: String,
    pub flags: i64,
    pub lease_secs: i64,
    /// 0: none.
    pub deadline: i64,
    /// The publication whose lease lapsed that this one takes over, with
    /// its name and code; empty: a new one.
    pub resumes: String,
}

/// A DNS label for a publication's name: lowercase letters, digits and
/// inner hyphens, at most 40 characters.
pub fn is_valid_publication_name(name: &str) -> bool {
    let b = name.as_bytes();
    !b.is_empty()
        && b.len() <= 40
        && b.iter()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || *c == b'-')
        && b[0] != b'-'
        && b[b.len() - 1] != b'-'
        && !name.contains("--")
}

/// Four digits.
pub fn is_valid_publication_code(code: &str) -> bool {
    code.len() == 4 && code.bytes().all(|c| c.is_ascii_digit())
}

fn text(row: &Row, col: &str) -> String {
    row.get::<String>(col).unwrap_or_default()
}

fn int(row: &Row, col: &str) -> i64 {
    row.get::<i64>(col).unwrap_or(0)
}

const COLUMNS: &str = "publication_id, machine, name, code, address, port, target, title, keep_host, created_at, renewed_at, expires_at, deadline, verified_at, ended_at, end_reason, ended_by, updated_at";

fn publication_row(r: &Row) -> PublicationRow {
    PublicationRow {
        publication_id: text(r, "publication_id"),
        machine: text(r, "machine"),
        name: text(r, "name"),
        code: text(r, "code"),
        address: text(r, "address"),
        port: int(r, "port"),
        target: text(r, "target"),
        title: text(r, "title"),
        flags: int(r, "keep_host"),
        created_at: int(r, "created_at"),
        renewed_at: int(r, "renewed_at"),
        expires_at: int(r, "expires_at"),
        deadline: int(r, "deadline"),
        verified_at: int(r, "verified_at"),
        ended_at: int(r, "ended_at"),
        end_reason: text(r, "end_reason"),
        ended_by: text(r, "ended_by"),
        updated_at: int(r, "updated_at"),
    }
}

/// Merges two rows of one publication: an ended row wins (the first to end
/// keeps its reason), otherwise the newer; it was verified if either was.
fn merge(have: PublicationRow, other: PublicationRow) -> PublicationRow {
    let verified_at = match (have.verified_at, other.verified_at) {
        (0, v) | (v, 0) => v,
        (a, b) => a.min(b),
    };
    let mut keep = match (have.ended_at, other.ended_at) {
        (0, 0) if other.updated_at > have.updated_at => other,
        (0, 0) => have,
        (0, _) => other,
        (_, 0) => have,
        (a, b) if b < a => other,
        _ => have,
    };
    keep.verified_at = verified_at;
    keep
}

impl PrismClient {
    /// Every publication kept (live and recently ended), one per id, newest
    /// first.
    pub async fn list_publications(&self) -> Result<Vec<PublicationRow>, PrismError> {
        let mut rows = self
            .db
            .query(&format!("SELECT {COLUMNS} FROM publications"), params![])
            .await
            .map_err(storage_err)?;
        let mut by_id: BTreeMap<String, PublicationRow> = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let row = publication_row(&r);
            let merged = match by_id.remove(&row.publication_id) {
                Some(have) => merge(have, row),
                None => row,
            };
            by_id.insert(merged.publication_id.clone(), merged);
        }
        let mut out: Vec<PublicationRow> = by_id.into_values().collect();
        out.sort_by(|a, b| {
            b.created_at
                .cmp(&a.created_at)
                .then_with(|| a.publication_id.cmp(&b.publication_id))
        });
        Ok(out)
    }

    /// The publications routed at `now`, newest first. When two share a
    /// name or a code (two workers took them at once), the older keeps it.
    pub async fn live_publications(&self, now: i64) -> Result<Vec<PublicationRow>, PrismError> {
        let mut live: Vec<PublicationRow> = self
            .list_publications()
            .await?
            .into_iter()
            .filter(|p| p.live_at(now))
            .collect();
        live.sort_by(|a, b| {
            a.created_at
                .cmp(&b.created_at)
                .then_with(|| a.publication_id.cmp(&b.publication_id))
        });
        let mut names = std::collections::BTreeSet::new();
        let mut codes = std::collections::BTreeSet::new();
        live.retain(|p| names.insert(p.name.clone()) && codes.insert(p.code.clone()));
        live.reverse();
        Ok(live)
    }

    pub async fn publication(&self, id: &str) -> Result<Option<PublicationRow>, PrismError> {
        Ok(self
            .list_publications()
            .await?
            .into_iter()
            .find(|p| p.publication_id == id))
    }

    /// Records a new publication. Its name must not be live already, and its
    /// code must not have been used by any publication kept (a week): an
    /// old short link never leads to someone else's service.
    pub async fn create_publication(
        &self,
        new: &NewPublication,
        now: i64,
    ) -> Result<PublicationRow, PrismError> {
        if !is_valid_publication_name(&new.name) {
            return Err(PrismError::InvalidInput(format!(
                "{:?} is not a valid name: lowercase letters, digits and inner hyphens, at most 40",
                new.name
            )));
        }
        if !is_valid_publication_code(&new.code) {
            return Err(PrismError::InvalidInput(
                "the code must be four digits".into(),
            ));
        }
        if new.lease_secs <= 0 {
            return Err(PrismError::InvalidInput(
                "the lease must be positive".into(),
            ));
        }
        let _guard = self.publications_lock.lock().await;
        let kept = self.list_publications().await?;
        if kept.iter().any(|p| p.publication_id == new.publication_id) {
            return Err(PrismError::Conflict("that publication exists".into()));
        }
        if kept.iter().any(|p| p.live_at(now) && p.name == new.name) {
            return Err(PrismError::Conflict(format!(
                "{} is published already",
                new.name
            )));
        }
        // A publication that resumes a lapsed one keeps its name and code:
        // the rows of that name and code whose leases lapsed are its own.
        let resumable = |p: &PublicationRow| {
            !new.resumes.is_empty() && p.name == new.name && p.resumable_by(&new.machine, now)
        };
        if !new.resumes.is_empty()
            && !kept
                .iter()
                .any(|p| p.publication_id == new.resumes && p.code == new.code && resumable(p))
        {
            return Err(PrismError::Conflict(format!(
                "{} can't be resumed: it was stopped, closed or ran out of time",
                new.name
            )));
        }
        if kept.iter().any(|p| p.code == new.code && !resumable(p)) {
            return Err(PrismError::Conflict(format!(
                "code {} was used recently",
                new.code
            )));
        }
        let row = PublicationRow {
            publication_id: new.publication_id.clone(),
            machine: new.machine.clone(),
            name: new.name.clone(),
            code: new.code.clone(),
            address: new.address.clone(),
            port: new.port,
            target: new.target.clone(),
            title: new.title.clone(),
            flags: new.flags,
            created_at: now,
            renewed_at: now,
            expires_at: now + new.lease_secs,
            deadline: new.deadline,
            updated_at: now,
            ..PublicationRow::default()
        };
        self.write_publication(&row).await?;
        Ok(row)
    }

    /// The codes kept publications use, which a new publication may not take.
    pub async fn used_publication_codes(
        &self,
    ) -> Result<std::collections::BTreeSet<String>, PrismError> {
        Ok(self
            .list_publications()
            .await?
            .into_iter()
            .map(|p| p.code)
            .collect())
    }

    /// Extends a live publication's lease by `lease_secs` from `now`, and
    /// marks it verified when asked. A publication that is not live any more
    /// (or not this machine's) is returned as it is, unchanged: the process
    /// stops.
    pub async fn renew_publication(
        &self,
        id: &str,
        machine: &str,
        lease_secs: i64,
        verified: bool,
        now: i64,
    ) -> Result<PublicationRow, PrismError> {
        let _guard = self.publications_lock.lock().await;
        let Some(mut row) = self.publication(id).await? else {
            return Err(PrismError::NotFound);
        };
        if row.machine != machine {
            return Err(PrismError::NotFound);
        }
        if !row.live_at(now) {
            return Ok(row);
        }
        row.renewed_at = now;
        row.expires_at = now + lease_secs;
        if verified && row.verified_at == 0 {
            row.verified_at = now;
        }
        row.updated_at = now;
        self.write_publication(&row).await?;
        Ok(row)
    }

    /// Ends a publication with `reason`, by `by`. Ending one that ended
    /// already changes nothing. `machine` set: only that machine's.
    pub async fn end_publication(
        &self,
        id: &str,
        machine: Option<&str>,
        reason: &str,
        by: &str,
        now: i64,
    ) -> Result<PublicationRow, PrismError> {
        let _guard = self.publications_lock.lock().await;
        let Some(mut row) = self.publication(id).await? else {
            return Err(PrismError::NotFound);
        };
        if machine.is_some_and(|m| m != row.machine) {
            return Err(PrismError::NotFound);
        }
        if row.ended_at > 0 {
            return Ok(row);
        }
        row.ended_at = now;
        row.end_reason = reason.to_owned();
        row.ended_by = by.to_owned();
        row.updated_at = now;
        self.write_publication(&row).await?;
        Ok(row)
    }

    /// Marks the publications whose lease or deadline passed as ended, so
    /// the phone hears of it; returns how many.
    pub async fn end_lapsed_publications(&self, by: &str, now: i64) -> Result<usize, PrismError> {
        let lapsed: Vec<PublicationRow> = self
            .list_publications()
            .await?
            .into_iter()
            .filter(|p| p.ended_at == 0 && !p.live_at(now))
            .collect();
        for p in &lapsed {
            let reason = p.end_reason_at(now).to_owned();
            self.end_publication(&p.publication_id, None, &reason, by, now)
                .await?;
        }
        Ok(lapsed.len())
    }

    /// Forgets publications that ended before `before`.
    pub async fn prune_publications(&self, before: i64) -> Result<(), PrismError> {
        let stale = self
            .list_publications()
            .await?
            .into_iter()
            .any(|p| p.ended_at > 0 && p.ended_at < before);
        if !stale {
            return Ok(());
        }
        let _guard = self.publications_lock.lock().await;
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM publications WHERE ended_at > 0 AND ended_at < ?",
                    params![before],
                )
                .await
            })
            .await
            .map(drop)
            .map_err(storage_err)
    }

    /// Replaces the publication's row on this replica.
    async fn write_publication(&self, row: &PublicationRow) -> Result<(), PrismError> {
        let r = row.clone();
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM publications WHERE publication_id = ?",
                    params![r.publication_id.clone()],
                )
                .await?;
                let id = tx.next_id("publications").await?;
                tx.execute(
                    &format!(
                        "INSERT INTO publications (id, {COLUMNS}) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                    ),
                    params![
                        id,
                        r.publication_id,
                        r.machine,
                        r.name,
                        r.code,
                        r.address,
                        r.port,
                        r.target,
                        r.title,
                        r.flags,
                        r.created_at,
                        r.renewed_at,
                        r.expires_at,
                        r.deadline,
                        r.verified_at,
                        r.ended_at,
                        r.end_reason,
                        r.ended_by,
                        r.updated_at
                    ],
                )
                .await
            })
            .await
            .map(drop)
            .map_err(storage_err)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn row(id: &str, updated_at: i64, ended_at: i64, verified_at: i64) -> PublicationRow {
        PublicationRow {
            publication_id: id.into(),
            updated_at,
            ended_at,
            verified_at,
            end_reason: if ended_at > 0 {
                "stopped".into()
            } else {
                String::new()
            },
            ..PublicationRow::default()
        }
    }

    #[test]
    fn names_and_codes() {
        for ok in ["demo", "a", "my-app-2", "1234"] {
            assert!(is_valid_publication_name(ok), "{ok}");
        }
        for bad in ["", "-a", "a-", "A", "a.b", "a--b", "ä", &"a".repeat(41)] {
            assert!(!is_valid_publication_name(bad), "{bad}");
        }
        assert!(is_valid_publication_code("0042"));
        assert!(!is_valid_publication_code("042"));
        assert!(!is_valid_publication_code("04a2"));
    }

    #[test]
    fn an_ended_row_wins_over_a_newer_renewal() {
        let renewed = row("p", 200, 0, 0);
        let stopped = row("p", 150, 150, 0);
        assert_eq!(merge(renewed.clone(), stopped.clone()).ended_at, 150);
        assert_eq!(merge(stopped, renewed).ended_at, 150);
        // Neither ended: the newer, verified if either was.
        let merged = merge(row("p", 100, 0, 90), row("p", 120, 0, 0));
        assert_eq!((merged.updated_at, merged.verified_at), (120, 90));
        // Both ended: the first.
        assert_eq!(
            merge(row("p", 300, 300, 0), row("p", 250, 250, 0)).ended_at,
            250
        );
    }

    #[test]
    fn live_until_lease_or_deadline() {
        let p = PublicationRow {
            expires_at: 100,
            deadline: 200,
            ..PublicationRow::default()
        };
        assert!(p.live_at(99));
        assert_eq!(p.end_reason_at(100), END_EXPIRED);
        let p = PublicationRow {
            expires_at: 300,
            deadline: 200,
            ..PublicationRow::default()
        };
        assert!(!p.live_at(200));
        assert_eq!(p.end_reason_at(200), END_DEADLINE);
    }
}
