//! The e-reader's config, `/var/local/prism/config.json`, which fleet's
//! enrollment writes (hosts/demo-eb in fleet).

use serde::Deserialize;
use std::net::SocketAddr;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Config {
    /// This device's name (`demo-eb`): who requested an action.
    pub device: String,
    /// The client's local state directory.
    pub directory: String,
    /// The Prism hosts that answer this device's requests (origins, the
    /// preferred one first), the file with its token there, and the PEM
    /// file their TLS is checked against (empty: the public certificates).
    #[serde(default)]
    pub hosts: Vec<String>,
    #[serde(default)]
    pub token_file: String,
    #[serde(default)]
    pub ca_file: String,
    /// Where the API listens; loopback only.
    #[serde(default = "default_listen")]
    pub listen: SocketAddr,
    /// The Prism server's public URL (for host metrics).
    #[serde(default)]
    pub prism_url: String,
    /// The T3 host agents start on by default; empty: the host's default.
    #[serde(default)]
    pub cluster_machine: String,
}

fn default_listen() -> SocketAddr {
    SocketAddr::from(([127, 0, 0, 1], 7413))
}

impl Config {
    pub fn load(path: &str) -> Result<Config, String> {
        let text = std::fs::read_to_string(path).map_err(|err| err.to_string())?;
        Config::parse(&text)
    }

    pub fn parse(text: &str) -> Result<Config, String> {
        let config: Config = serde_json::from_str(text).map_err(|err| err.to_string())?;
        if config.device.trim().is_empty() {
            return Err("device is empty".into());
        }
        if config.directory.is_empty() {
            return Err("directory is required".into());
        }
        // Anyone who reaches the port acts as the owner: never off the device.
        if !config.listen.ip().is_loopback() {
            return Err(format!(
                "listen {} is not a loopback address",
                config.listen
            ));
        }
        Ok(config)
    }
}

#[cfg(test)]
mod tests {
    use super::Config;

    #[test]
    fn reads_fleets_config() {
        let config = Config::parse(
            r#"{"device": "demo-eb", "directory": "/var/local/prism/client",
                "hosts": ["https://demo-mm.netbird.cloud:7414"],
                "tokenFile": "/var/local/prism/token",
                "prismUrl": "https://prism.example.org"}"#,
        )
        .unwrap();
        assert_eq!(config.device, "demo-eb");
        assert_eq!(config.listen.to_string(), "127.0.0.1:7413");
        assert_eq!(config.hosts.len(), 1);
    }

    #[test]
    fn refuses_a_listener_off_the_device() {
        let err = Config::parse(
            r#"{"device": "demo-eb", "directory": "d",
                "listen": "0.0.0.0:7413"}"#,
        )
        .unwrap_err();
        assert!(err.contains("loopback"), "{err}");
    }

    #[test]
    fn refuses_unknown_fields_and_missing_ones() {
        assert!(Config::parse(r#"{"device": "x", "directory": "d", "port": 1}"#).is_err());
        assert!(Config::parse(r#"{"device": "", "directory": "d"}"#).is_err());
        assert!(Config::parse(r#"{"device": "x", "directory": ""}"#).is_err());
    }
}
