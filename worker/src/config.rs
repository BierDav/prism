//! The worker's part of the Go server's config file (`PRISM_CONFIG`, JSON).
//! Field names and defaults are the Go server's (`config.go`),
//! so the same file and manifests carry over; keys this phase does not use
//! are ignored.

use crate::auth::is_valid_machine_name;
pub use crate::credential_proxy::IntegrationConfig;
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

pub const CLUSTER_TARGET: &str = "cluster";
pub const WORKER_NAMES: [&str; 3] = ["prism-worker-0", "prism-worker-1", "prism-worker-2"];
const DEFAULT_CONFIG_PATH: &str = "/config/config.json";

#[derive(Clone, Debug, Default, Deserialize, Serialize)]
pub struct PushConfig {
    #[serde(default)]
    pub url: String,
    #[serde(default)]
    pub topic: String,
}

#[derive(Clone, Debug, Default, PartialEq, Deserialize, Serialize)]
pub struct TextGenerationConfig {
    #[serde(default)]
    pub url: String,
    #[serde(default)]
    pub model: String,
    #[serde(skip)]
    pub(crate) requires_key: bool,
}

/// The owner's health data (`health_data.rs`, docs/health-data.md). Off until
/// it has a `clickhouse_url`, a named device or caller, and the passwords.
#[derive(Clone, Debug, PartialEq, Deserialize, Serialize)]
#[serde(default)]
pub struct HealthDataConfig {
    /// ClickHouse's HTTP (SQL) interface.
    pub clickhouse_url: String,
    /// May only insert into `health.records` (PRISM_HEALTH_WRITE_PASSWORD).
    pub write_user: String,
    /// May only read the aggregate views (PRISM_HEALTH_READ_PASSWORD).
    pub read_user: String,
    /// The devices (of `devices`) whose exports are taken.
    pub export_devices: Vec<String>,
    /// The devices whose assistant gets the health tools.
    pub query_devices: Vec<String>,
    /// The dev hosts whose agents get them: every agent on such a host, and
    /// what they read ends up in their transcripts.
    pub query_hosts: Vec<String>,
}

impl Default for HealthDataConfig {
    fn default() -> Self {
        Self {
            clickhouse_url: String::new(),
            write_user: "health_writer".into(),
            read_user: "health_reader".into(),
            export_devices: Vec::new(),
            query_devices: Vec::new(),
            query_hosts: Vec::new(),
        }
    }
}

impl HealthDataConfig {
    pub(crate) fn on(&self) -> bool {
        !self.clickhouse_url.trim().is_empty()
    }
}

/// The owner's recordings (`recordings.rs`, docs/recordings.md). Off until it
/// has an `s3_url`, a `bucket`, a named device and the bucket's keys
/// (PRISM_RECORDINGS_S3_KEY_ID, PRISM_RECORDINGS_S3_SECRET).
#[derive(Clone, Debug, Default, PartialEq, Deserialize, Serialize)]
#[serde(default)]
pub struct RecordingsConfig {
    /// The S3 server, without the bucket.
    pub s3_url: String,
    pub bucket: String,
    /// The devices (of `devices`) whose recordings are stored.
    pub devices: Vec<String>,
}

impl RecordingsConfig {
    pub(crate) fn on(&self) -> bool {
        !self.s3_url.trim().is_empty() && !self.bucket.is_empty()
    }
}

/// The owner's chats with the phone's assistant (`chats.rs`, docs/chats.md).
/// Off until it has a `clickhouse_url`, a named device and the user's password
/// (PRISM_CHATS_PASSWORD).
#[derive(Clone, Debug, PartialEq, Deserialize, Serialize)]
#[serde(default)]
pub struct ChatsConfig {
    pub clickhouse_url: String,
    /// May only insert into and select from `chats.chats`.
    pub user: String,
    /// The devices (of `devices`) whose chats are stored.
    pub devices: Vec<String>,
}

impl Default for ChatsConfig {
    fn default() -> Self {
        Self {
            clickhouse_url: String::new(),
            user: "chats".into(),
            devices: Vec::new(),
        }
    }
}

impl ChatsConfig {
    pub(crate) fn on(&self) -> bool {
        !self.clickhouse_url.trim().is_empty()
    }
}

/// The owner's MCP tool gateway (ADR 0004), for subscriptions
/// (docs/automations.md).
#[derive(Clone, Debug, Default, PartialEq, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub struct ToolGatewayConfig {
    /// Its MCP endpoint, e.g. `https://gateway.example/mcp`. Empty: none.
    #[serde(default)]
    pub url: String,
    /// The secret (NAME or NAME_FILE) holding the key it takes.
    #[serde(default)]
    pub secret: String,
    /// The tools that only read: the only ones `tools.read` calls, and only
    /// for a subscription whose owner allowed it. Exact names.
    #[serde(default)]
    pub read_tools: Vec<String>,
}

impl ToolGatewayConfig {
    pub fn on(&self) -> bool {
        !self.url.is_empty()
    }

    fn validate(&self) -> Result<(), String> {
        if !self.on() {
            return Ok(());
        }
        let url = url::Url::parse(&self.url).map_err(|e| format!("tool_gateway.url: {e}"))?;
        if !matches!(url.scheme(), "http" | "https") || url.host_str().is_none() {
            return Err("tool_gateway.url must be an http(s) URL".into());
        }
        if self.secret.is_empty() {
            return Err("tool_gateway.secret must name the gateway's key".into());
        }
        Ok(())
    }
}

/// The retired `publish` block (`prism publish`, removed): only its
/// `machines` are read, as [`Config::dev_hosts`] for configs that predate
/// that field; every other key in it is ignored. The config the leader
/// hands the hosts ([`crate::direct::leader_config`]) still carries the dev
/// hosts here too, for hosts that read only this. Remove once every config
/// says `dev_hosts` and every host reads it.
#[derive(Clone, Debug, Default, PartialEq, Deserialize, Serialize)]
pub struct LegacyPublish {
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub machines: BTreeMap<String, String>,
}

impl LegacyPublish {
    fn is_empty(&self) -> bool {
        self.machines.is_empty()
    }
}

/// Whether `address` is an IPv4 address in NetBird's 100.64.0.0/10.
pub fn netbird_address(address: &str) -> bool {
    address
        .parse::<std::net::Ipv4Addr>()
        .is_ok_and(|ip| ip.octets()[0] == 100 && (ip.octets()[1] & 0xc0) == 0x40)
}

#[derive(Clone, Debug, Default, PartialEq, Deserialize, Serialize)]
pub struct DeviceConfig {}

#[derive(Clone, Debug, Default, PartialEq, Deserialize, Serialize)]
pub struct MachineConfig {
    #[serde(default)]
    pub aliases: Vec<String>,
    /// The machine's T3 environment label; defaults to its name.
    #[serde(default)]
    pub environment: String,
    /// The origin of the machine's T3, e.g. http://10.250.0.1:3773 (no /mcp).
    #[serde(default)]
    pub t3_url: String,
    /// The secret (NAME or NAME_FILE) holding Prism's session with this T3.
    #[serde(default)]
    pub t3_token: String,
    /// false marks a machine without T3, worked on over SSH from a runner.
    #[serde(default)]
    pub t3: Option<bool>,
    /// The machine whose T3 links this one.
    #[serde(default)]
    pub via: String,
    /// The former name of cluster_machine.
    #[serde(default)]
    pub hub: bool,
    #[serde(default)]
    pub workspace: String,
    #[serde(default)]
    pub description: String,
    /// The origin of the machine's `prism host` HTTP API over NetBird, e.g.
    /// http://100.64.0.5:7412: the only address a server fetches the APKs
    /// this host stores from. A host's replicated registration (its health
    /// URL) is never used for that, so no replica can steer the fetch.
    #[serde(default)]
    pub prism_url: String,
}

impl MachineConfig {
    pub fn has_t3(&self) -> bool {
        self.t3.unwrap_or(true)
    }

    pub fn link_label<'a>(&'a self, name: &'a str) -> &'a str {
        if self.environment.is_empty() {
            name
        } else {
            &self.environment
        }
    }
}

#[derive(Clone, Debug, Default, Deserialize, Serialize)]
pub struct Config {
    #[serde(default)]
    pub push: PushConfig,
    #[serde(default)]
    pub cluster_machine: String,
    #[serde(default)]
    pub ssh_runners: Vec<String>,
    #[serde(default)]
    pub ssh_user: String,
    /// The cluster machine's MCP endpoint when it has no t3_url (old configs).
    #[serde(default)]
    pub t3_url: String,
    #[serde(default)]
    pub t3_workspace: String,
    #[serde(default)]
    pub alertmanager_url: String,
    /// Credential name to file path, for the host's server duties.
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub secret_files: BTreeMap<String, String>,
    /// Server-side credential proxy integrations.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub proxy_integrations: Vec<IntegrationConfig>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub fork_kit_forks: Vec<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub ci_watch: Vec<String>,
    #[serde(default)]
    pub machines: BTreeMap<String, MachineConfig>,
    #[serde(default)]
    pub machine_instructions: String,
    #[serde(default)]
    pub reconcile_grace_seconds: i64,
    #[serde(default)]
    pub reconcile_uptime_seconds: i64,
    #[serde(default)]
    pub netbird_domain: String,
    /// Where each machine serves T3's web app over NetBird (default 3774).
    #[serde(default)]
    pub t3_web_port: u16,
    #[serde(default)]
    pub metrics_url: String,
    #[serde(default)]
    pub metrics_user: String,
    /// Where the phone's metrics go (`POST /v1/telemetry/write`): a
    /// Prometheus remote write URL, with basic auth `telemetry_user` and the
    /// secret PRISM_TELEMETRY_PASSWORD. Empty turns the route off.
    #[serde(default)]
    pub telemetry_url: String,
    #[serde(default)]
    pub telemetry_user: String,
    /// ClickHouse's HTTP (SQL) interface the assistant's telemetry route
    /// writes to when `telemetry_url` is a remote-write URL
    /// (`assistant_routes.rs`), with the telemetry credential. The name is
    /// historical: it once also took the placement decision log.
    #[serde(default)]
    pub placement_log_url: String,
    /// ClickHouse's HTTP interface, where run records go
    /// (`observability.prism_run_records`, `run_records.rs`), with the
    /// telemetry credential. Empty turns them off.
    #[serde(default)]
    pub run_records_url: String,
    #[serde(default)]
    pub text_generation: TextGenerationConfig,
    #[serde(default)]
    pub health_data: HealthDataConfig,
    #[serde(default)]
    pub recordings: RecordingsConfig,
    #[serde(default)]
    pub chats: ChatsConfig,
    #[serde(default)]
    pub tool_gateway: ToolGatewayConfig,
    #[serde(default)]
    pub android_publishers: Vec<String>,
    #[serde(default)]
    pub devices: BTreeMap<String, DeviceConfig>,
    /// The dev hosts, each with its NetBird address: the machines that may
    /// use the dev-host APIs (the Prism SDK's memory, status and messages)
    /// and whose T3 threads get the Prism SDK. Formerly `publish.machines`,
    /// which is still read when this is absent.
    #[serde(default)]
    pub dev_hosts: BTreeMap<String, String>,
    /// The retired `publish` block; see [`LegacyPublish`].
    #[serde(default, skip_serializing_if = "LegacyPublish::is_empty")]
    pub publish: LegacyPublish,
    /// Set only in the config the leader publishes to the hosts and devices
    /// ([`crate::direct::leader_config`]), by a leader that leaves each
    /// host's T3 to its `prism host` (P10 step 6): that leader's identity,
    /// `<worker>@<node>`. A host scans its own T3, and says so in
    /// `/health`, only while this names the leader the replica's leader mark
    /// (`prism.leader`) names. A leader rolled back to an older binary
    /// republishes the config without it, and one that takes over from
    /// another names itself in the mark: either way a stale value hands the
    /// hosts nothing, and they leave the scans and the catalogue to it.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub host_scans_by: String,
}

impl Config {
    /// Reads `PRISM_CONFIG` (default /config/config.json). Without the
    /// variable and without the default file the worker runs with defaults.
    pub fn load_from_env() -> Result<Self, String> {
        match std::env::var("PRISM_CONFIG").ok().filter(|p| !p.is_empty()) {
            Some(path) => Self::load(&path),
            None if std::path::Path::new(DEFAULT_CONFIG_PATH).exists() => {
                Self::load(DEFAULT_CONFIG_PATH)
            }
            None => Self::parse("{}"),
        }
    }

    pub fn load(path: &str) -> Result<Self, String> {
        let raw = std::fs::read_to_string(path).map_err(|err| format!("{path}: {err}"))?;
        Self::parse(&raw).map_err(|err| format!("{path}: {err}"))
    }

    pub fn parse(raw: &str) -> Result<Self, String> {
        let mut c: Config = serde_json::from_str(raw).map_err(|err| err.to_string())?;
        c.apply_defaults();
        c.validate()?;
        Ok(c)
    }

    fn apply_defaults(&mut self) {
        if self.push.topic.is_empty() {
            self.push.topic = "prism-events".into();
        }
        if self.cluster_machine.is_empty()
            && let Some((name, _)) = self.machines.iter().find(|(_, m)| m.hub)
        {
            self.cluster_machine = name.clone();
        }
        if self.reconcile_grace_seconds == 0 {
            self.reconcile_grace_seconds = 180;
        }
        if self.reconcile_uptime_seconds == 0 {
            // Directly reported CronJob alerts reappear within one schedule
            // (20 minutes) after an Alertmanager restart empties its memory.
            self.reconcile_uptime_seconds = 30 * 60;
        }
        if self.netbird_domain.is_empty() {
            self.netbird_domain = "netbird.cloud".into();
        }
        if self.t3_web_port == 0 {
            self.t3_web_port = 3774;
        }
        if self.telemetry_user.is_empty() {
            self.telemetry_user = "prism_phone".into();
        }
        // A config from before `dev_hosts` names them in `publish.machines`.
        if self.dev_hosts.is_empty() {
            self.dev_hosts = std::mem::take(&mut self.publish.machines);
        }
        // Mirrored for hosts that read only `publish.machines`.
        self.publish.machines = self.dev_hosts.clone();
    }

    pub fn load_host() -> Result<Option<Self>, String> {
        const HOST_CONFIG: &str = "/etc/prism/config.json";
        match std::env::var("PRISM_CONFIG").ok().filter(|p| !p.is_empty()) {
            Some(path) => Self::load(&path).map(Some),
            None if std::path::Path::new(HOST_CONFIG).exists() => Self::load(HOST_CONFIG).map(Some),
            None => Ok(None),
        }
    }

    fn validate(&self) -> Result<(), String> {
        crate::credential_proxy::validate_integrations(&self.proxy_integrations)?;
        self.tool_gateway.validate()?;
        let mut names: BTreeMap<&str, &str> = BTreeMap::from([(CLUSTER_TARGET, CLUSTER_TARGET)]);
        for (name, m) in &self.machines {
            if !m.via.is_empty() && (!is_valid_machine_name(&m.via) || &m.via == name) {
                return Err(format!("machine {name}: via must name another machine"));
            }
            if !m.has_t3() && (!m.t3_url.is_empty() || !m.t3_token.is_empty() || !m.via.is_empty())
            {
                return Err(format!(
                    "machine {name} has no T3, so it takes no t3_url, t3_token or via"
                ));
            }
            if !m.t3_url.is_empty() && !valid_origin(&m.t3_url) {
                return Err(format!(
                    "machine {name}: t3_url must be an http(s) origin without a path"
                ));
            }
            if !m.prism_url.is_empty() && !valid_origin(&m.prism_url) {
                return Err(format!(
                    "machine {name}: prism_url must be an http(s) origin without a path"
                ));
            }
            if !m.t3_token.is_empty() && m.t3_url.is_empty() {
                return Err(format!("machine {name}: t3_token needs t3_url"));
            }
            for n in std::iter::once(name).chain(m.aliases.iter()) {
                if !is_valid_machine_name(n) {
                    return Err(format!("invalid machine name or alias {n:?}"));
                }
                if let Some(other) = names.insert(n, name) {
                    return Err(format!("machine name {n:?} is used by {other} too"));
                }
            }
        }
        for (name, address) in &self.dev_hosts {
            if !is_valid_machine_name(name) {
                return Err(format!("dev_hosts: invalid machine name {name:?}"));
            }
            if !netbird_address(address) {
                return Err(format!(
                    "dev_hosts: {name}'s address {address:?} is not a NetBird IPv4 address (100.64.0.0/10)"
                ));
            }
        }
        if !self.cluster_machine.is_empty()
            && !self
                .machines
                .get(&self.cluster_machine)
                .is_some_and(MachineConfig::has_t3)
        {
            return Err("cluster_machine must name a configured machine with T3".into());
        }
        for runner in &self.ssh_runners {
            if !self.machines.get(runner).is_some_and(MachineConfig::has_t3) {
                return Err(format!(
                    "ssh_runners must name configured machines with T3; {runner:?} does not"
                ));
            }
        }
        Ok(())
    }

    /// The cluster machine's MCP endpoint and the secret holding Prism's
    /// session with it.
    pub fn cluster_endpoint(&self) -> (String, String) {
        if let Some(m) = self.machines.get(&self.cluster_machine)
            && !m.t3_url.is_empty()
        {
            let secret = if m.t3_token.is_empty() {
                "T3_ACCESS_TOKEN".to_string()
            } else {
                m.t3_token.clone()
            };
            return (format!("{}/mcp", m.t3_url.trim_end_matches('/')), secret);
        }
        (self.t3_url.clone(), "T3_ACCESS_TOKEN".into())
    }

    /// The machines that work over SSH on machines without T3, by preference.
    pub fn ssh_runners(&self) -> Vec<String> {
        if !self.ssh_runners.is_empty() {
            self.ssh_runners.clone()
        } else if !self.cluster_machine.is_empty() {
            vec![self.cluster_machine.clone()]
        } else {
            Vec::new()
        }
    }

    /// The origin of a machine's T3 web app over NetBird.
    pub fn t3_web_origin(&self, machine: &str) -> String {
        let port = if self.t3_web_port == 0 {
            3774
        } else {
            self.t3_web_port
        };
        format!("https://{machine}.{}:{port}", self.netbird_domain)
    }

    /// A configured machine by name or alias.
    pub fn machine_by_name(&self, name: &str) -> Option<(String, MachineConfig)> {
        let name = name.to_lowercase();
        self.machines
            .iter()
            .find(|(key, m)| **key == name || m.aliases.contains(&name))
            .map(|(k, m)| (k.clone(), m.clone()))
    }
}

fn valid_origin(raw: &str) -> bool {
    let Some((scheme, rest)) = raw.split_once("://") else {
        return false;
    };
    let host = rest.strip_suffix('/').unwrap_or(rest);
    (scheme == "http" || scheme == "https")
        && !host.is_empty()
        && !host.contains(['/', '?', '#', '@'])
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn defaults_and_the_cluster_endpoint() {
        let c = Config::parse(
            r#"{"machines": {"demo-server": {"hub": true, "t3_url": "http://10.0.0.1:3773/", "workspace": "/srv/selfhosted-platform"}},
                "t3_workspace": "/srv/selfhosted-platform", "unknown_key": 1}"#,
        )
        .expect("config");
        assert!(c.push.url.is_empty());
        assert_eq!(c.push.topic, "prism-events");
        assert_eq!(c.cluster_machine, "demo-server");
        assert_eq!(c.reconcile_grace_seconds, 180);
        assert_eq!(
            c.cluster_endpoint(),
            ("http://10.0.0.1:3773/mcp".into(), "T3_ACCESS_TOKEN".into())
        );
        assert_eq!(c.ssh_runners(), vec!["demo-server".to_string()]);
    }

    #[test]
    fn refuses_what_go_refuses() {
        for bad in [
            r#"{"machines": {"a": {"t3": false, "t3_url": "http://x"}}}"#,
            r#"{"machines": {"a": {"t3_url": "http://x/mcp"}}}"#,
            r#"{"machines": {"a": {"t3_token": "T"}}}"#,
            r#"{"machines": {"a": {"aliases": ["cluster"]}}}"#,
            r#"{"cluster_machine": "nope"}"#,
            r#"{"machines": {"a": {"via": "a"}}}"#,
            r#"{"machines": {"a": {"prism_url": "http://100.64.0.5:7412/v1"}}}"#,
            r#"{"machines": {"a": {"prism_url": "http://x@100.64.0.5:7412"}}}"#,
            r#"{"machines": {"a": {"prism_url": "file:///etc/passwd"}}}"#,
        ] {
            assert!(Config::parse(bad).is_err(), "{bad}");
        }
    }

    /// The fleet's and the cluster's configs still have a `publish` block
    /// while `prism publish` goes away; a parallel change removes it. Both
    /// must load, in either order.
    #[test]
    fn the_retired_publish_block_loads_and_names_the_dev_hosts() {
        let legacy = Config::parse(
            r#"{"publish": {"machines": {"demo-mm": "100.64.0.10", "demo-server": "100.64.0.11"},
                "domain": "example.org", "short_host": "example.org", "port_min": 47000, "port_max": 47099,
                "max_seconds": 604800, "reserved": ["gitea"], "auth_url": "http://100.64.1.2:4180",
                "sign_in_url": "https://auth.example.org/", "links": {"x": 1}}}"#,
        )
        .expect("a config with the old publish block");
        assert_eq!(
            legacy.dev_hosts.keys().collect::<Vec<_>>(),
            ["demo-mm", "demo-server"]
        );

        let without = Config::parse(r#"{"machines": {}}"#).expect("a config without publish");
        assert!(without.dev_hosts.is_empty());

        let new = Config::parse(r#"{"dev_hosts": {"demo-tp": "100.64.0.12"}}"#).expect("dev_hosts");
        assert_eq!(new.dev_hosts.keys().collect::<Vec<_>>(), ["demo-tp"]);

        // dev_hosts wins over a leftover publish block.
        let both = Config::parse(
            r#"{"dev_hosts": {"demo-tp": "100.64.0.12"}, "publish": {"machines": {"old": "100.64.0.9"}, "port_min": 1}}"#,
        )
        .expect("both");
        assert_eq!(both.dev_hosts.keys().collect::<Vec<_>>(), ["demo-tp"]);

        // What the leader hands the hosts keeps `publish.machines` for hosts
        // that read only that, and nothing else of the old block.
        let out: serde_json::Value = serde_json::to_value(&both).expect("serialize");
        assert_eq!(
            out["publish"],
            serde_json::json!({"machines": {"demo-tp": "100.64.0.12"}})
        );
        assert_eq!(
            out["dev_hosts"],
            serde_json::json!({"demo-tp": "100.64.0.12"})
        );
        let again = Config::parse(&out.to_string()).expect("round trip");
        assert_eq!(again.dev_hosts, both.dev_hosts);

        for bad in [
            r#"{"dev_hosts": {"a": "10.0.0.1"}}"#,
            r#"{"publish": {"machines": {"a": "192.168.1.2"}}}"#,
            r#"{"dev_hosts": {"Not A Name": "100.64.0.1"}}"#,
        ] {
            assert!(Config::parse(bad).is_err(), "{bad}");
        }
    }

    #[test]
    fn a_hosts_prism_url_is_an_origin() {
        let c = Config::parse(
            r#"{"machines": {"demo-mm-east": {"t3": false, "prism_url": "http://100.64.0.5:7412"}}}"#,
        )
        .expect("config");
        assert_eq!(
            c.machines["demo-mm-east"].prism_url,
            "http://100.64.0.5:7412"
        );
    }
}
