//! Decentralized Shizuku (`prism_shell`) bootstrapper embedded in `prism host`.
//!
//! Replaces the central `shizuku-bootstrap` container:
//! - **USB watcher**: every [`USB_POLL`], checks `adb devices -l` for USB-attached
//!   Android devices with `at.quickme.prism` installed. If `prism_shell` is not
//!   running, starts it immediately over USB.
//! - **Wireless listener**: subscribes to the ntfy `prism-shell` topic and, on
//!   `pair` or `down` from the configured phone, waits a random jitter so a
//!   random online `prism host` pairs/connects over NetBird and starts
//!   `prism_shell`.

use crate::host::HostWork;
use futures_util::StreamExt;
use serde::Deserialize;
use std::collections::hash_map::DefaultHasher;
use std::hash::{Hash, Hasher};
use std::process::Command;
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

const USB_POLL: Duration = Duration::from_secs(10);
const RECONNECT_WAIT: Duration = Duration::from_secs(10);
const ADB_TIMEOUT: Duration = Duration::from_secs(20);
const PAIR_MAX_AGE_SECS: i64 = 120;
const TOPIC: &str = "prism-shell";
const PRISM_PACKAGE: &str = "at.quickme.prism";

/// A parsed `prism-shell` signal from the phone (`android/shizuku/README.md`).
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ShellSignal {
    Down {
        adb_port: Option<u16>,
    },
    Pair {
        pair_port: u16,
        pair_code: String,
        adb_port: Option<u16>,
    },
}

#[derive(Deserialize)]
struct NtfyEvent {
    #[serde(default)]
    event: String,
    #[serde(default)]
    message: String,
}

#[derive(Deserialize)]
struct RawSignal {
    #[serde(default)]
    v: u32,
    #[serde(default)]
    phone: String,
    #[serde(default)]
    state: String,
    adb_port: Option<u16>,
    pair_port: Option<u16>,
    pair_code: Option<String>,
    #[serde(default)]
    time: i64,
}

fn port_ok(port: u16) -> bool {
    port >= 1024
}

fn code_ok(code: &str) -> bool {
    code.len() == 6 && code.bytes().all(|b| b.is_ascii_digit())
}

/// Parses a `prism-shell` JSON payload for `expected_phone`.
pub fn parse_signal(raw: &str, now: i64, expected_phone: &str) -> Option<ShellSignal> {
    let msg: RawSignal = serde_json::from_str(raw).ok()?;
    if msg.v != 1 || msg.phone != expected_phone {
        return None;
    }
    let adb_port = msg.adb_port.filter(|&p| port_ok(p));
    match msg.state.as_str() {
        "down" => Some(ShellSignal::Down { adb_port }),
        "pair" => {
            if msg.time > 0 && (now - msg.time).abs() > PAIR_MAX_AGE_SECS {
                return None;
            }
            let pair_port = msg.pair_port.filter(|&p| port_ok(p))?;
            let pair_code = msg.pair_code.filter(|c| code_ok(c))?;
            Some(ShellSignal::Pair {
                pair_port,
                pair_code,
                adb_port,
            })
        }
        _ => None,
    }
}

/// Extracts online USB device serials from `adb devices -l` output.
pub fn parse_usb_devices(output: &str) -> Vec<String> {
    let mut serials = Vec::new();
    for line in output.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() || trimmed.starts_with("List of devices") || trimmed.starts_with('*')
        {
            continue;
        }
        let mut parts = trimmed.split_whitespace();
        let Some(serial) = parts.next() else {
            continue;
        };
        let Some(state) = parts.next() else {
            continue;
        };
        if state != "device" || serial.starts_with("emulator-") || serial.contains(':') {
            continue;
        }
        if parts.any(|token| token.starts_with("usb:")) {
            serials.push(serial.to_string());
        }
    }
    serials
}

/// Returns the `adb shell` command that extracts and runs `libprism_starter.so`.
pub fn starter_command(abi: &str) -> String {
    let lib_dir = if abi.starts_with("armeabi") {
        "armeabi-v7a"
    } else {
        "arm64-v8a"
    };
    format!(
        "sh -c 'p=$(pm path {PRISM_PACKAGE} | sed -n \"s/^package:\\(.*\\/base\\.apk\\)$/\\1/p\"); \
         unzip -o -p \"$p\" lib/{lib_dir}/libprism_starter.so > /data/local/tmp/libprism_starter.so \
         && chmod 700 /data/local/tmp/libprism_starter.so \
         && exec /data/local/tmp/libprism_starter.so'"
    )
}

fn adb_bin() -> String {
    std::env::var("PRISM_HOST_ADB")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| "adb".to_string())
}

async fn run_adb(args: &[&str]) -> Result<String, String> {
    let bin = adb_bin();
    let owned_args: Vec<String> = args.iter().map(|s| (*s).to_string()).collect();
    let joined = owned_args.join(" ");
    let fut = tokio::task::spawn_blocking(move || Command::new(&bin).args(&owned_args).output());
    let out = tokio::time::timeout(ADB_TIMEOUT, fut)
        .await
        .map_err(|_| format!("adb {joined} timed out"))?
        .map_err(|err| format!("adb task failed: {err}"))?
        .map_err(|err| format!("adb failed to start: {err}"))?;
    if out.status.success() {
        Ok(String::from_utf8_lossy(&out.stdout).into_owned())
    } else {
        let stderr = String::from_utf8_lossy(&out.stderr);
        let stdout = String::from_utf8_lossy(&out.stdout);
        Err(format!("{stdout}{stderr}").trim().to_string())
    }
}

async fn ensure_started_on_serial(serial: &str) -> Result<bool, String> {
    if run_adb(&["-s", serial, "shell", "pidof", "prism_shell"])
        .await
        .is_ok_and(|out| !out.trim().is_empty())
    {
        return Ok(false);
    }
    let pm = run_adb(&["-s", serial, "shell", "pm", "path", PRISM_PACKAGE]).await?;
    if !pm.contains("base.apk") {
        return Ok(false);
    }
    let abi = run_adb(&["-s", serial, "shell", "getprop", "ro.product.cpu.abi"])
        .await
        .unwrap_or_default();
    let cmd = starter_command(abi.trim());
    let out = run_adb(&["-s", serial, "shell", &cmd]).await?;
    eprintln!(
        "prism-worker: shizuku: started prism_shell on {serial}: {}",
        out.lines().last().unwrap_or("ok")
    );
    Ok(true)
}

fn random_jitter(machine: &str, now: i64) -> Duration {
    let mut hasher = DefaultHasher::new();
    machine.hash(&mut hasher);
    now.hash(&mut hasher);
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .subsec_nanos()
        .hash(&mut hasher);
    Duration::from_millis(hasher.finish() % 2500)
}

async fn watch_usb() {
    let mut ticker = tokio::time::interval(USB_POLL);
    ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    loop {
        ticker.tick().await;
        let Ok(out) = run_adb(&["devices", "-l"]).await else {
            continue;
        };
        for serial in parse_usb_devices(&out) {
            if let Err(err) = ensure_started_on_serial(&serial).await {
                eprintln!("prism-worker: shizuku usb ({serial}): {err}");
            }
        }
    }
}

async fn handle_wireless(address: &str, signal: ShellSignal) {
    match signal {
        ShellSignal::Pair {
            pair_port,
            pair_code,
            adb_port,
        } => {
            let target = format!("{address}:{pair_port}");
            match run_adb(&["pair", &target, &pair_code]).await {
                Ok(_) => eprintln!("prism-worker: shizuku: paired with {target}"),
                Err(err) => {
                    eprintln!("prism-worker: shizuku: pair {target} failed: {err}");
                    return;
                }
            }
            if let Some(port) = adb_port {
                let connect_target = format!("{address}:{port}");
                if run_adb(&["connect", &connect_target]).await.is_ok() {
                    let _ = ensure_started_on_serial(&connect_target).await;
                }
            }
        }
        ShellSignal::Down { adb_port } => {
            if let Some(port) = adb_port {
                let target = format!("{address}:{port}");
                if run_adb(&["connect", &target]).await.is_ok()
                    && let Err(err) = ensure_started_on_serial(&target).await
                {
                    eprintln!("prism-worker: shizuku wireless ({target}): {err}");
                }
            }
        }
    }
}

async fn watch_wireless(work: Arc<HostWork>) {
    let phone = std::env::var("PRISM_HOST_SHIZUKU_PHONE")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| "david-pixel".to_string());
    let address = std::env::var("PRISM_HOST_SHIZUKU_ADDRESS")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| format!("{phone}.netbird.cloud"));
    let http = reqwest::Client::new();

    loop {
        let relay_url = work
            .client
            .get_setting(&format!("android.settings.{phone}"))
            .await
            .ok()
            .flatten()
            .and_then(|row| serde_json::from_str::<serde_json::Value>(&row).ok())
            .and_then(|v| {
                v.get("settings")
                    .and_then(|s| s.get("relay_url"))
                    .and_then(|u| u.as_str())
                    .map(str::to_string)
            })
            .or_else(|| std::env::var("PRISM_HOST_SHIZUKU_RELAY_URL").ok());

        let Some(base) = relay_url.filter(|u| !u.trim().is_empty()) else {
            tokio::time::sleep(RECONNECT_WAIT).await;
            continue;
        };
        let url = format!("{}/{TOPIC}/json", base.trim().trim_end_matches('/'));
        let mut req = http.get(&url);
        if let Ok(token) = std::env::var("PRISM_HOST_SHIZUKU_RELAY_TOKEN")
            && !token.trim().is_empty()
        {
            req = req.bearer_auth(token.trim());
        }
        let Ok(resp) = req.send().await else {
            tokio::time::sleep(RECONNECT_WAIT).await;
            continue;
        };
        if !resp.status().is_success() {
            tokio::time::sleep(RECONNECT_WAIT).await;
            continue;
        }
        let mut stream = resp.bytes_stream();
        let mut buf = String::new();
        while let Some(Ok(chunk)) = stream.next().await {
            buf.push_str(&String::from_utf8_lossy(&chunk));
            while let Some(pos) = buf.find('\n') {
                let line = buf[..pos].trim().to_string();
                buf.drain(..=pos);
                if line.is_empty() {
                    continue;
                }
                let Ok(ev) = serde_json::from_str::<NtfyEvent>(&line) else {
                    continue;
                };
                if ev.event != "message" {
                    continue;
                }
                let now = (work.now)();
                if let Some(signal) = parse_signal(&ev.message, now, &phone) {
                    tokio::time::sleep(random_jitter(&work.machine, now)).await;
                    handle_wireless(&address, signal).await;
                }
            }
        }
        tokio::time::sleep(RECONNECT_WAIT).await;
    }
}

/// Runs the USB watcher and wireless `prism-shell` listener for `prism host`.
pub async fn run(work: Arc<HostWork>) {
    tokio::join!(watch_usb(), watch_wireless(work));
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_usb_devices_selects_only_online_usb_phones() {
        let out = "\
List of devices attached
66121FDKX001MF         device usb:0-1 product:grizzly model:Pixel_11_Pro device:grizzly transport_id:2
emulator-5554          device usb:1-1 transport_id:1
100.123.93.38:5555     device product:grizzly transport_id:3
UNAUTH123              unauthorized usb:0-2 transport_id:4
";
        assert_eq!(parse_usb_devices(out), vec!["66121FDKX001MF"]);
    }

    #[test]
    fn starter_command_picks_abi_directory() {
        assert!(starter_command("arm64-v8a").contains("lib/arm64-v8a/libprism_starter.so"));
        assert!(starter_command("armeabi-v7a").contains("lib/armeabi-v7a/libprism_starter.so"));
    }

    #[test]
    fn parse_signal_validates_down_and_pair() {
        let down = r#"{"v":1,"phone":"david-pixel","state":"down","adb_port":35533,"time":1000}"#;
        assert_eq!(
            parse_signal(down, 1005, "david-pixel"),
            Some(ShellSignal::Down {
                adb_port: Some(35533)
            })
        );
        assert_eq!(parse_signal(down, 1005, "other-phone"), None);

        let pair = r#"{"v":1,"phone":"david-pixel","state":"pair","pair_port":40917,"pair_code":"123456","adb_port":35533,"time":1000}"#;
        assert_eq!(
            parse_signal(pair, 1010, "david-pixel"),
            Some(ShellSignal::Pair {
                pair_port: 40917,
                pair_code: "123456".into(),
                adb_port: Some(35533),
            })
        );
        // Expired pair (> 120s old) is ignored.
        assert_eq!(parse_signal(pair, 1200, "david-pixel"), None);
    }
}
