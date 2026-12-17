//! Host metrics from ClickHouse's PromQL API (`observability.metrics`),
//! ported from the Go server's `metrics.go`.

use crate::config::Config;
use crate::t3::Secrets;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::{BTreeMap, BTreeSet};
use std::sync::Arc;
use std::time::{Duration, Instant};

/// How long the worker shares one ClickHouse host-metrics read across clients.
pub const REFRESH_EVERY: Duration = Duration::from_secs(15);

const METRICS_ONLINE_WINDOW_SECS: i64 = 3 * 60;
const METRICS_HISTORY_SECS: i64 = 2 * 60 * 60;
const METRICS_STEP_SECS: i64 = 2 * 60;

const PROM_CPU: &str = r#"1 - sum by (instance) (rate(node_cpu_seconds_total{mode="idle"}[5m])) / sum by (instance) (rate(node_cpu_seconds_total[5m]))"#;
const PROM_CORES: &str = r#"count by (instance) (node_cpu_seconds_total{mode="idle"})"#;
const PROM_MEMORY: &str = r#"1 - node_memory_MemAvailable_bytes / node_memory_MemTotal_bytes or (node_memory_internal_bytes - node_memory_purgeable_bytes + node_memory_wired_bytes + node_memory_compressed_bytes) / node_memory_total_bytes"#;
const PROM_LAST_SEEN: &str = r#"max by (instance) (last_over_time(node_time_seconds[7d]))"#;
const PROM_GAUGES: &str = r#"{__name__=~"node_load(1|5|15)|node_boot_time_seconds|node_memory_(MemTotal|MemAvailable|SwapTotal|SwapFree|total|internal|purgeable|wired|compressed|swap_total|swap_used)_bytes|node_power_supply_(current_capacity|charging)|node_filesystem_((size|avail)_bytes|readonly)"}"#;
const PROM_UNAME: &str = "node_uname_info";
const NET_DEVICES: &str = r#"device!~"lo|lo0|wg.*|nb-.*|wt[0-9]*|tun.*|utun.*|tailscale.*|veth.*|docker.*|br-.*|cilium.*|lxc.*|flannel.*""#;

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct Usage {
    pub used: i64,
    pub total: i64,
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct Filesystem {
    pub mount: String,
    pub used: i64,
    pub total: i64,
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct NetworkRate {
    pub receive: f64,
    pub transmit: f64,
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct Battery {
    pub level: f64,
    pub charging: bool,
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct HostHistory {
    pub start: i64,
    pub step: i64,
    pub cpu: Vec<Option<f64>>,
    pub memory: Vec<Option<f64>>,
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HostMetrics {
    pub name: String,
    /// Up: its newest sample is at most [`METRICS_ONLINE_WINDOW_SECS`] old,
    /// or Prism's own `/health` probes find it live ([`with_liveness`]).
    pub online: bool,
    /// Up by its probes, but its newest sample is older than the window (a
    /// vmagent backlog, slow ingest): the current values are left empty.
    #[serde(default)]
    pub metrics_delayed: bool,
    pub last_seen: i64,
    pub os: String,
    pub arch: String,
    pub boot_time: i64,
    pub cpu: Option<f64>,
    pub cores: i64,
    pub load: Vec<f64>,
    pub memory: Option<Usage>,
    pub swap: Option<Usage>,
    pub disk: Option<Filesystem>,
    pub filesystems: Vec<Filesystem>,
    pub network: Option<NetworkRate>,
    pub battery: Option<Battery>,
    pub history: HostHistory,
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct HostMetricsView {
    pub time: i64,
    pub hosts: Vec<HostMetrics>,
}

#[derive(Deserialize)]
struct PromResponse {
    status: String,
    #[serde(default)]
    error: String,
    #[serde(default)]
    data: PromData,
}

#[derive(Default, Deserialize)]
struct PromData {
    #[serde(default)]
    result: Vec<PromSeries>,
}

#[derive(Deserialize)]
struct PromSeries {
    #[serde(default)]
    metric: BTreeMap<String, String>,
    #[serde(default)]
    value: Vec<Value>,
    #[serde(default)]
    values: Vec<Vec<Value>>,
}

fn prom_point(p: &[Value]) -> Option<(i64, f64)> {
    if p.len() != 2 {
        return None;
    }
    let ts = p[0].as_f64()?;
    let val: f64 = p[1].as_str()?.parse().ok()?;
    if val.is_nan() || val.is_infinite() {
        return None;
    }
    Some((ts.round() as i64, val))
}

async fn prom_query(
    http: &reqwest::Client,
    cfg: &Config,
    secrets: &Secrets,
    api: &str,
    params: Vec<(&str, String)>,
) -> Result<Vec<PromSeries>, String> {
    let base = cfg.metrics_url.trim_end_matches('/');
    let mut url = url::Url::parse(&format!("{base}/api/v1/{api}")).map_err(|e| e.to_string())?;
    {
        let mut pairs = url.query_pairs_mut();
        for (k, v) in &params {
            pairs.append_pair(k, v);
        }
    }
    let mut req = http.get(url);
    if let Some(password) = secrets("PRISM_METRICS_PASSWORD")
        && !password.is_empty()
    {
        req = req.basic_auth(&cfg.metrics_user, Some(password));
    }
    let resp = req
        .send()
        .await
        .map_err(|e| format!("metrics {api}: {e}"))?;
    if !resp.status().is_success() {
        return Err(format!("metrics {api}: HTTP {}", resp.status()));
    }
    let out: PromResponse = resp
        .json()
        .await
        .map_err(|e| format!("metrics {api}: {e}"))?;
    if out.status != "success" {
        return Err(format!("metrics {api}: {}", out.error));
    }
    Ok(out.data.result)
}

/// Cached ClickHouse host metrics served by `GET /v1/machines/metrics`.
///
/// Host metrics change every scrape and never belong in Rocky's replicated
/// history; Prism clients read them directly from the worker, which caches
/// one ClickHouse query fan-out for [`REFRESH_EVERY`].
pub struct HostMetricsSource {
    cfg: Arc<Config>,
    secrets: Secrets,
    now_fn: Arc<dyn Fn() -> i64 + Send + Sync>,
    http: reqwest::Client,
    last: tokio::sync::Mutex<Option<(Instant, Arc<HostMetricsView>)>>,
}

impl HostMetricsSource {
    /// None when `metrics_url` is not configured.
    pub fn from_config(
        cfg: Arc<Config>,
        secrets: Secrets,
        now_fn: Arc<dyn Fn() -> i64 + Send + Sync>,
    ) -> Option<Arc<Self>> {
        if cfg.metrics_url.trim().is_empty() {
            return None;
        }
        let http = reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(5))
            .timeout(Duration::from_secs(20))
            .build()
            .ok()?;
        Some(Arc::new(Self {
            cfg,
            secrets,
            now_fn,
            http,
            last: tokio::sync::Mutex::new(None),
        }))
    }

    /// Returns the latest host metrics, refreshing from ClickHouse once
    /// [`REFRESH_EVERY`] has passed. Concurrent callers coalesce behind the
    /// mutex so a burst of requests runs one ClickHouse fan-out.
    pub async fn current(&self) -> Result<Arc<HostMetricsView>, String> {
        let mut last = self.last.lock().await;
        if let Some((at, view)) = last.as_ref()
            && at.elapsed() < REFRESH_EVERY
        {
            return Ok(Arc::clone(view));
        }
        let now = (self.now_fn)();
        let view = Arc::new(
            fetch_host_metrics_with_client(&self.http, &self.cfg, &self.secrets, now).await?,
        );
        *last = Some((Instant::now(), Arc::clone(&view)));
        Ok(view)
    }
}

/// One mounted filesystem as node-exporter reports it.
#[derive(Default)]
struct Mount {
    device: String,
    fstype: String,
    size: i64,
    avail: i64,
    readonly: bool,
}

/// Filesystems smaller than this are left out.
const MIN_FILESYSTEM_BYTES: i64 = 1 << 30;

/// The host's root filesystem: `/`, or the data volume on macOS.
fn is_main_mount(mount: &str) -> bool {
    mount == "/" || mount == "/System/Volumes/Data"
}

/// What a filesystem's space belongs to: APFS volumes share their
/// container's space (`/dev/disk3s1s1`, `/dev/disk3s5` → `disk3`), bind
/// mounts and btrfs subvolumes their device's.
fn disk_key(m: &Mount) -> String {
    if m.fstype == "apfs"
        && let Some(rest) = m.device.strip_prefix("/dev/disk")
    {
        let n: String = rest.chars().take_while(char::is_ascii_digit).collect();
        if !n.is_empty() {
            return format!("apfs:disk{n}");
        }
    }
    m.device.clone()
}

/// One filesystem per disk, the main one first, then by mount: of at least
/// 1 GiB, writable (mounted disk images and the sealed macOS system volume
/// are full by design; `/` itself always counts), on a disk (not tmpfs).
/// Where several share a disk, the main mount, else the shortest, stands
/// for it.
fn disks(mounts: Vec<(String, Mount)>) -> Vec<Filesystem> {
    let mut groups: BTreeMap<String, (String, Mount)> = BTreeMap::new();
    for (mount, m) in mounts {
        if m.size < MIN_FILESYSTEM_BYTES
            || (m.readonly && mount != "/")
            || matches!(m.fstype.as_str(), "tmpfs" | "ramfs" | "devtmpfs")
        {
            continue;
        }
        // The data volume over `/` (the sealed snapshot), any main mount
        // over the rest, then the shortest path.
        let rank = |p: &str| {
            (
                p != "/System/Volumes/Data",
                !is_main_mount(p),
                p.len(),
                p.to_string(),
            )
        };
        match groups.entry(disk_key(&m)) {
            std::collections::btree_map::Entry::Vacant(e) => {
                e.insert((mount, m));
            }
            std::collections::btree_map::Entry::Occupied(mut e) => {
                if rank(&mount) < rank(&e.get().0) {
                    e.insert((mount, m));
                }
            }
        }
    }
    let mut out: Vec<Filesystem> = groups
        .into_values()
        .map(|(mount, m)| Filesystem {
            mount,
            used: (m.size - m.avail).max(0),
            total: m.size,
        })
        .collect();
    out.sort_by(|a, b| {
        (!is_main_mount(&a.mount), &a.mount).cmp(&(!is_main_mount(&b.mount), &b.mount))
    });
    out
}

pub async fn fetch_host_metrics(
    cfg: &Config,
    secrets: &Secrets,
    now: i64,
) -> Result<HostMetricsView, String> {
    if cfg.metrics_url.is_empty() {
        return Err("Host metrics are not configured.".into());
    }
    let http = reqwest::Client::builder()
        .connect_timeout(Duration::from_secs(5))
        .timeout(Duration::from_secs(20))
        .build()
        .map_err(|e| e.to_string())?;
    fetch_host_metrics_with_client(&http, cfg, secrets, now).await
}

async fn fetch_host_metrics_with_client(
    http: &reqwest::Client,
    cfg: &Config,
    secrets: &Secrets,
    now: i64,
) -> Result<HostMetricsView, String> {
    if cfg.metrics_url.is_empty() {
        return Err("Host metrics are not configured.".into());
    }

    let at = now.to_string();
    let step = METRICS_STEP_SECS;
    let end = (now / step) * step;
    let start = end - METRICS_HISTORY_SECS;
    let points = ((end - start) / step + 1) as usize;

    let prom_rx =
        format!("sum by (instance) (rate(node_network_receive_bytes_total{{{NET_DEVICES}}}[5m]))");
    let prom_tx =
        format!("sum by (instance) (rate(node_network_transmit_bytes_total{{{NET_DEVICES}}}[5m]))");

    let (last_seen, cpu, cores, gauges, uname, rx, tx, cpu_hist, mem_hist) = tokio::try_join!(
        prom_query(
            http,
            cfg,
            secrets,
            "query",
            vec![("query", PROM_LAST_SEEN.into()), ("time", at.clone())]
        ),
        prom_query(
            http,
            cfg,
            secrets,
            "query",
            vec![("query", PROM_CPU.into()), ("time", at.clone())]
        ),
        prom_query(
            http,
            cfg,
            secrets,
            "query",
            vec![("query", PROM_CORES.into()), ("time", at.clone())]
        ),
        prom_query(
            http,
            cfg,
            secrets,
            "query",
            vec![("query", PROM_GAUGES.into()), ("time", at.clone())]
        ),
        prom_query(
            http,
            cfg,
            secrets,
            "query",
            vec![("query", PROM_UNAME.into()), ("time", at.clone())]
        ),
        prom_query(
            http,
            cfg,
            secrets,
            "query",
            vec![("query", prom_rx), ("time", at.clone())]
        ),
        prom_query(
            http,
            cfg,
            secrets,
            "query",
            vec![("query", prom_tx), ("time", at.clone())]
        ),
        prom_query(
            http,
            cfg,
            secrets,
            "query_range",
            vec![
                ("query", PROM_CPU.into()),
                ("start", start.to_string()),
                ("end", end.to_string()),
                ("step", step.to_string()),
            ]
        ),
        prom_query(
            http,
            cfg,
            secrets,
            "query_range",
            vec![
                ("query", PROM_MEMORY.into()),
                ("start", start.to_string()),
                ("end", end.to_string()),
                ("step", step.to_string()),
            ]
        ),
    )?;

    let mut hosts: BTreeMap<String, HostMetrics> = BTreeMap::new();
    fn ensure_host<'a>(
        hosts: &'a mut BTreeMap<String, HostMetrics>,
        name: &str,
        start: i64,
        step: i64,
        points: usize,
    ) -> &'a mut HostMetrics {
        hosts
            .entry(name.to_string())
            .or_insert_with(|| HostMetrics {
                name: name.to_string(),
                history: HostHistory {
                    start,
                    step,
                    cpu: vec![None; points],
                    memory: vec![None; points],
                },
                ..Default::default()
            })
    }

    for s in last_seen {
        if let (Some(inst), Some((_, val))) = (s.metric.get("instance"), prom_point(&s.value)) {
            let h = ensure_host(&mut hosts, inst, start, step, points);
            h.last_seen = val.round() as i64;
            h.online = now - h.last_seen <= METRICS_ONLINE_WINDOW_SECS;
        }
    }

    for s in uname {
        if let Some(inst) = s.metric.get("instance") {
            let h = ensure_host(&mut hosts, inst, start, step, points);
            let sys = s.metric.get("sysname").map(String::as_str).unwrap_or("");
            let rel = s.metric.get("release").map(String::as_str).unwrap_or("");
            h.os = format!("{sys} {rel}").trim().to_string();
            h.arch = s.metric.get("machine").cloned().unwrap_or_default();
        }
    }

    for s in cpu {
        if let (Some(inst), Some((_, val))) = (s.metric.get("instance"), prom_point(&s.value)) {
            let h = ensure_host(&mut hosts, inst, start, step, points);
            if h.online {
                h.cpu = Some(val.clamp(0.0, 1.0));
            }
        }
    }

    for s in cores {
        if let (Some(inst), Some((_, val))) = (s.metric.get("instance"), prom_point(&s.value)) {
            let h = ensure_host(&mut hosts, inst, start, step, points);
            h.cores = val.round() as i64;
        }
    }

    // Gauges: load, boot time, memory, swap, battery, filesystems
    let mut gauge_vals: BTreeMap<String, BTreeMap<String, f64>> = BTreeMap::new();
    let mut mounts: BTreeMap<(String, String), Mount> = BTreeMap::new();

    for s in gauges {
        let Some(inst) = s.metric.get("instance") else {
            continue;
        };
        let Some(name) = s.metric.get("__name__") else {
            continue;
        };
        let Some((_, val)) = prom_point(&s.value) else {
            continue;
        };
        if let Some(field) = name.strip_prefix("node_filesystem_") {
            if let Some(mount) = s.metric.get("mountpoint") {
                let m = mounts.entry((inst.clone(), mount.clone())).or_default();
                m.device = s.metric.get("device").cloned().unwrap_or_default();
                m.fstype = s.metric.get("fstype").cloned().unwrap_or_default();
                match field {
                    "size_bytes" => m.size = val.round() as i64,
                    "avail_bytes" => m.avail = val.round() as i64,
                    _ => m.readonly = val > 0.5,
                }
            }
            continue;
        }
        gauge_vals
            .entry(inst.clone())
            .or_default()
            .insert(name.clone(), val);
    }

    for (inst, g) in &gauge_vals {
        let h = ensure_host(&mut hosts, inst, start, step, points);
        if let Some(&bt) = g.get("node_boot_time_seconds") {
            h.boot_time = bt.round() as i64;
        }
        if !h.online {
            continue;
        }
        if let (Some(&l1), Some(&l5), Some(&l15)) = (
            g.get("node_load1"),
            g.get("node_load5"),
            g.get("node_load15"),
        ) {
            h.load = vec![l1, l5, l15];
        }
        if let (Some(&total), Some(&avail)) = (
            g.get("node_memory_MemTotal_bytes"),
            g.get("node_memory_MemAvailable_bytes"),
        ) && total > 0.0
        {
            h.memory = Some(Usage {
                used: (total - avail).max(0.0).round() as i64,
                total: total.round() as i64,
            });
        } else if let Some(&total) = g.get("node_memory_total_bytes")
            && total > 0.0
        {
            let internal = g.get("node_memory_internal_bytes").copied().unwrap_or(0.0);
            let purgeable = g.get("node_memory_purgeable_bytes").copied().unwrap_or(0.0);
            let wired = g.get("node_memory_wired_bytes").copied().unwrap_or(0.0);
            let compressed = g
                .get("node_memory_compressed_bytes")
                .copied()
                .unwrap_or(0.0);
            h.memory = Some(Usage {
                used: (internal - purgeable + wired + compressed).max(0.0).round() as i64,
                total: total.round() as i64,
            });
        }
        if let (Some(&total), Some(&free)) = (
            g.get("node_memory_SwapTotal_bytes"),
            g.get("node_memory_SwapFree_bytes"),
        ) && total > 0.0
        {
            h.swap = Some(Usage {
                used: (total - free).max(0.0).round() as i64,
                total: total.round() as i64,
            });
        } else if let (Some(&total), Some(&used)) = (
            g.get("node_memory_swap_total_bytes"),
            g.get("node_memory_swap_used_bytes"),
        ) && total > 0.0
        {
            h.swap = Some(Usage {
                used: used.max(0.0).round() as i64,
                total: total.round() as i64,
            });
        }
        if let Some(&cap) = g.get("node_power_supply_current_capacity") {
            let charging = g.get("node_power_supply_charging").copied().unwrap_or(0.0) > 0.5;
            h.battery = Some(Battery {
                level: (cap / 100.0).clamp(0.0, 1.0),
                charging,
            });
        }
    }

    let mut by_host: BTreeMap<String, Vec<(String, Mount)>> = BTreeMap::new();
    for ((inst, mount), m) in mounts {
        by_host.entry(inst).or_default().push((mount, m));
    }
    for (inst, list) in by_host {
        let h = ensure_host(&mut hosts, &inst, start, step, points);
        if !h.online {
            continue;
        }
        h.filesystems = disks(list);
        h.disk = h
            .filesystems
            .first()
            .filter(|fs| is_main_mount(&fs.mount))
            .cloned();
    }

    for s in rx {
        if let (Some(inst), Some((_, val))) = (s.metric.get("instance"), prom_point(&s.value)) {
            let h = ensure_host(&mut hosts, inst, start, step, points);
            if h.online {
                h.network.get_or_insert_with(Default::default).receive = val.max(0.0);
            }
        }
    }
    for s in tx {
        if let (Some(inst), Some((_, val))) = (s.metric.get("instance"), prom_point(&s.value)) {
            let h = ensure_host(&mut hosts, inst, start, step, points);
            if h.online {
                h.network.get_or_insert_with(Default::default).transmit = val.max(0.0);
            }
        }
    }

    for s in cpu_hist {
        if let Some(inst) = s.metric.get("instance") {
            let h = ensure_host(&mut hosts, inst, start, step, points);
            for p in &s.values {
                if let Some((ts, val)) = prom_point(p)
                    && ts >= start
                    && ts <= end
                {
                    let idx = ((ts - start) / step) as usize;
                    if idx < h.history.cpu.len() {
                        h.history.cpu[idx] = Some(val.clamp(0.0, 1.0));
                    }
                }
            }
        }
    }
    for s in mem_hist {
        if let Some(inst) = s.metric.get("instance") {
            let h = ensure_host(&mut hosts, inst, start, step, points);
            for p in &s.values {
                if let Some((ts, val)) = prom_point(p)
                    && ts >= start
                    && ts <= end
                {
                    let idx = ((ts - start) / step) as usize;
                    if idx < h.history.memory.len() {
                        h.history.memory[idx] = Some(val.clamp(0.0, 1.0));
                    }
                }
            }
        }
    }

    Ok(HostMetricsView {
        time: now,
        hosts: hosts.into_values().collect(),
    })
}

/// Marks hosts that Prism's own `/health` probes find live as online
/// although their newest sample is older than [`METRICS_ONLINE_WINDOW_SECS`]
/// (a vmagent backlog, slow ingest): either signal proves the machine is up.
/// Their current values stay empty, since they would be stale.
pub fn with_liveness(view: &mut HostMetricsView, live: &BTreeSet<String>) {
    for h in &mut view.hosts {
        if !h.online && live.contains(&h.name) {
            h.online = true;
            h.metrics_delayed = true;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{Router, extract::Query, routing::get};
    use serde_json::json;
    use std::sync::Arc;
    use tokio::net::TcpListener;

    #[tokio::test]
    async fn fetches_and_shapes_host_metrics() {
        let app = Router::new()
            .route(
                "/api/v1/query",
                get(|Query(q): Query<BTreeMap<String, String>>| async move {
                    let expr = q.get("query").map(String::as_str).unwrap_or("");
                    let result = if expr.contains("node_time_seconds") {
                        json!([{"metric": {"instance": "david-mb"}, "value": [1000, "995"]}])
                    } else if expr.contains("node_cpu_seconds_total") && expr.contains("count") {
                        json!([{"metric": {"instance": "david-mb"}, "value": [1000, "16"]}])
                    } else if expr.contains("node_cpu_seconds_total") {
                        json!([{"metric": {"instance": "david-mb"}, "value": [1000, "0.25"]}])
                    } else if expr.contains("node_uname_info") {
                        json!([{"metric": {"instance": "david-mb", "sysname": "Darwin", "release": "25.0", "machine": "arm64"}, "value": [1000, "1"]}])
                    } else {
                        json!([])
                    };
                    axum::Json(json!({"status": "success", "data": {"result": result}}))
                }),
            )
            .route(
                "/api/v1/query_range",
                get(|| async {
                    axum::Json(json!({"status": "success", "data": {"result": []}}))
                }),
            );
        let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind");
        let addr = listener.local_addr().expect("addr");
        tokio::spawn(async move {
            let _ = axum::serve(listener, app).await;
        });

        let mut cfg = Config::parse("{}").expect("cfg");
        cfg.metrics_url = format!("http://{addr}");
        let secrets: Secrets = Arc::new(|_| None);
        let view = fetch_host_metrics(&cfg, &secrets, 1000)
            .await
            .expect("metrics");
        assert_eq!(view.hosts.len(), 1);
        assert_eq!(view.hosts[0].name, "david-mb");
        assert!(view.hosts[0].online);
        assert_eq!(view.hosts[0].cores, 16);
        assert_eq!(view.hosts[0].cpu, Some(0.25));
        assert_eq!(view.hosts[0].os, "Darwin 25.0");
    }

    #[test]
    fn live_hosts_with_stale_metrics_count_as_online_and_delayed() {
        let host = |name: &str, online: bool| HostMetrics {
            name: name.into(),
            online,
            cpu: online.then_some(0.5),
            ..Default::default()
        };
        let mut view = HostMetricsView {
            time: 1000,
            hosts: vec![
                host("fresh", true),
                host("fresh-and-live", true),
                host("backlogged", false),
                host("gone", false),
            ],
        };
        let live: BTreeSet<String> = ["fresh-and-live", "backlogged", "not-in-metrics"]
            .map(String::from)
            .into();
        with_liveness(&mut view, &live);
        let state: Vec<_> = view
            .hosts
            .iter()
            .map(|h| (h.name.as_str(), h.online, h.metrics_delayed, h.cpu))
            .collect();
        assert_eq!(
            state,
            [
                ("fresh", true, false, Some(0.5)),
                ("fresh-and-live", true, false, Some(0.5)),
                ("backlogged", true, true, None),
                ("gone", false, false, None),
            ]
        );
    }

    fn mount(device: &str, fstype: &str, size: i64, avail: i64, readonly: bool) -> Mount {
        Mount {
            device: device.into(),
            fstype: fstype.into(),
            size,
            avail,
            readonly,
        }
    }

    #[test]
    fn one_filesystem_per_disk() {
        const GIB: i64 = 1 << 30;
        // david-mb: one APFS container behind `/`, the data volume and
        // /nix, a read-only installer image that is full, and an external
        // APFS disk.
        let mac = disks(vec![
            (
                "/".into(),
                mount("/dev/disk3s1s1", "apfs", 994610155520, 312773525504, true),
            ),
            (
                "/System/Volumes/Data".into(),
                mount("/dev/disk3s5", "apfs", 994610155520, 312773525504, false),
            ),
            (
                "/nix".into(),
                mount("/dev/disk3s7", "apfs", 994610155520, 312773660672, false),
            ),
            (
                "/Volumes/ChatGPT Installer".into(),
                mount("/dev/disk12s1", "hfs", 1526243328, 1966080, true),
            ),
            (
                "/Volumes/Backup".into(),
                mount("/dev/disk5s1", "apfs", 2000 * GIB, 500 * GIB, false),
            ),
        ]);
        assert_eq!(
            mac,
            vec![
                Filesystem {
                    mount: "/System/Volumes/Data".into(),
                    used: 994610155520 - 312773525504,
                    total: 994610155520
                },
                Filesystem {
                    mount: "/Volumes/Backup".into(),
                    used: 1500 * GIB,
                    total: 2000 * GIB
                },
            ]
        );

        // A Linux host: tmpfs, a bind mount of `/`, a small boot partition
        // and a second disk.
        let linux = disks(vec![
            (
                "/".into(),
                mount("/dev/nvme0n1p2", "ext4", 400 * GIB, 100 * GIB, false),
            ),
            (
                "/nix/store".into(),
                mount("/dev/nvme0n1p2", "ext4", 400 * GIB, 100 * GIB, true),
            ),
            (
                "/var/lib/docker".into(),
                mount("/dev/nvme0n1p2", "ext4", 400 * GIB, 100 * GIB, false),
            ),
            (
                "/boot".into(),
                mount("/dev/nvme0n1p1", "vfat", GIB / 2, GIB / 4, false),
            ),
            (
                "/run".into(),
                mount("tmpfs", "tmpfs", 16 * GIB, 16 * GIB, false),
            ),
            (
                "/data".into(),
                mount("/dev/sda1", "xfs", 4000 * GIB, 1000 * GIB, false),
            ),
        ]);
        assert_eq!(
            linux,
            vec![
                Filesystem {
                    mount: "/".into(),
                    used: 300 * GIB,
                    total: 400 * GIB
                },
                Filesystem {
                    mount: "/data".into(),
                    used: 3000 * GIB,
                    total: 4000 * GIB
                },
            ]
        );
    }

    #[tokio::test]
    async fn host_metrics_source_caches_reads() {
        use std::sync::atomic::{AtomicUsize, Ordering};
        let calls = Arc::new(AtomicUsize::new(0));
        let seen = Arc::clone(&calls);
        let app = Router::new()
            .route(
                "/api/v1/query",
                get(move |Query(q): Query<BTreeMap<String, String>>| {
                    let seen = Arc::clone(&seen);
                    async move {
                        let expr = q.get("query").map(String::as_str).unwrap_or("");
                        if expr.contains("node_time_seconds") {
                            seen.fetch_add(1, Ordering::SeqCst);
                            return axum::Json(json!({
                                "status": "success",
                                "data": {"result": [{"metric": {"instance": "david-mb"}, "value": [1000, "995"]}]}
                            }));
                        }
                        axum::Json(json!({"status": "success", "data": {"result": []}}))
                    }
                }),
            )
            .route(
                "/api/v1/query_range",
                get(|| async {
                    axum::Json(json!({"status": "success", "data": {"result": []}}))
                }),
            );
        let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind");
        let addr = listener.local_addr().expect("addr");
        tokio::spawn(async move {
            let _ = axum::serve(listener, app).await;
        });

        let mut cfg = Config::parse("{}").expect("cfg");
        cfg.metrics_url = format!("http://{addr}");
        let secrets: Secrets = Arc::new(|_| None);
        let source = HostMetricsSource::from_config(Arc::new(cfg), secrets, Arc::new(|| 1000))
            .expect("configured");

        let first = source.current().await.expect("first");
        assert_eq!(first.hosts[0].name, "david-mb");
        assert_eq!(calls.load(Ordering::SeqCst), 1);

        let second = source.current().await.expect("cached");
        assert_eq!(second, first);
        assert_eq!(calls.load(Ordering::SeqCst), 1);

        // Expire cache and verify a fresh ClickHouse read happens.
        *source.last.lock().await = Some((Instant::now() - REFRESH_EVERY, Arc::clone(&first)));
        let _ = source.current().await.expect("refreshed");
        assert_eq!(calls.load(Ordering::SeqCst), 2);
    }
}
