//! `prism host`'s adb to the owner's Android devices, with Prism's shell
//! server (`prism_shell`, Shizuku's API; `android/shizuku/README.md`) as the
//! way in when nothing else is.
//!
//! The host keeps the devices connected on its own adb server
//! (`127.0.0.1:5037`), so every tool on it sees them as it sees a USB device:
//! fleet's `adb`, `agent-device`, T3's device panel. The host gives that
//! server the devices' key (ADB_VENDOR_KEYS) and no TCP keepalive. Pairing
//! goes through a short-lived server with that key alone
//! (`PRISM_HOST_ADB_KEY_FILE`), since adb pairs its server's own key. With
//! `PRISM_HOST_ADB_SERVER=own` it runs an adb server of its own instead (port
//! 5038, no USB, no emulators, no mDNS connections, that key only).
//!
//! For each device (`PRISM_HOST_ADB_DEVICES`) it keeps, in this order of
//! preference:
//!
//! 1. **adbd over TLS**: wireless debugging on the device's NetBird address,
//!    on the port the device reported, found through the shell server
//!    (adbd's listening sockets in `/proc/net/tcp`), or a fixed one (the
//!    watch's, through the phone's bridge). Only a port that answers adb's
//!    CNXN with STLS is connected to.
//! 2. **the shell server's adb endpoint** on NetBird port 15555 (TLS, the
//!    keys in the device's `adb_keys` only, NetBird only): the way in on cellular, where wireless
//!    debugging is off.
//!
//! When neither answers it starts the shell server over adbd (TLS, or a
//! fixed plain port given as `start`: the TV's network debugging, which it
//! disconnects again once 15555 answers). It never runs `adb tcpip`: adbd on
//! TCP 5555 listens on every network.
//!
//! Signals on the relay topic `prism-shell` (a `down` with the
//! wireless-debugging port, a `pair` with the pairing port and code) wake the
//! device's keeper at once. Every minute it looks for its transport on the
//! local server and reconnects it when it is gone; every `check` seconds it
//! runs a command through it and looks for adbd's port again.
//!
//! The adb server holds one transport per device, so that tools that list
//! devices (agent-device) see the phone once: while adbd answers, 15555 is
//! only probed (CNXN → STLS), and connected only to find adbd's port.
//! Several hosts may start a server at once: the start command takes a lock
//! on the device, so only one runs the starter.
//!
//! What it knows goes to `<PRISM_HOST_ADB_DIR>/status.json`, which fleet's
//! `adb` reads to give the devices their names.

use crate::host::HostWork;
use futures_util::StreamExt;
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::collections::hash_map::DefaultHasher;
use std::hash::{Hash, Hasher};
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::sync::Notify;

const RECONNECT_WAIT: Duration = Duration::from_secs(10);
const ADB_TIMEOUT: Duration = Duration::from_secs(20);
const START_TIMEOUT: Duration = Duration::from_secs(60);
const PROBE_TIMEOUT: Duration = Duration::from_secs(15);
const CONNECT_TIMEOUT: Duration = Duration::from_secs(4);
const PAIR_MAX_AGE_SECS: i64 = 120;
const RETRY_MIN_SECS: u64 = 60;
const TOPIC: &str = "prism-shell";
const PRISM_PACKAGE: &str = "at.quickme.prism";

/// What a host tells Prism after `adb pair` succeeded (android/src/.../shell/Pairing.kt):
/// the pairing screen has no other way to learn it while the server already runs.
const PAIRED_BROADCAST: &str = "am broadcast -a at.quickme.prism.shell.PAIRED -p at.quickme.prism";

/// How long after pairing a host keeps trying to tell Prism (its screen gives up after 90 s).
const PAIRED_TELL_SECS: i64 = 90;
/// This host's own adb server, with `PRISM_HOST_ADB_KEY_FILE`.
const OWN_SERVER_PORT: u16 = 5038;
/// The host's shared adb server (adb's default), without.
const SHARED_SERVER_PORT: u16 = 5037;
/// The short-lived server that pairs the devices' key with the shared server.
const PAIR_SERVER_PORT: u16 = 5039;
const SHELL_UID: u32 = 2000;

/// adb's CNXN and STLS commands (little-endian ASCII).
const A_CNXN: u32 = 0x4e58_4e43;
const A_STLS: u32 = 0x534c_5453;

/// A device this host keeps a transport to (`PRISM_HOST_ADB_DEVICES`, a JSON list).
#[derive(Clone, Debug, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct Device {
    /// Its name, as its Prism signs its `prism-shell` messages and fleet's `adb` shows it.
    pub name: String,
    /// Its NetBird address (never taken from its messages).
    pub address: String,
    /// adbd's TLS port when it is fixed (the watch's 5557, through the phone's
    /// bridge); unset: the port the device reports or the shell server finds.
    #[serde(default)]
    pub adbd: Option<u16>,
    /// The shell server's adb endpoint; `null` for a device without one (the watch).
    #[serde(default = "default_shizuku")]
    pub shizuku: Option<u16>,
    /// A plain adbd port used only to start the shell server (the TV's network
    /// debugging on 5555), and only while nothing better answers.
    #[serde(default)]
    pub start: Option<u16>,
    /// A fixed pairing port, in place of the one its `pair` message names (the watch's 5558).
    #[serde(default)]
    pub pair: Option<u16>,
    /// The starter's ABI when `ro.product.cpu.abi` says otherwise (a 32-bit userspace).
    #[serde(default)]
    pub abi: Option<String>,
    /// Seconds between checks while connected.
    #[serde(default = "default_check")]
    pub check: u64,
    /// The longest wait between tries while nothing answers.
    #[serde(default = "default_retry_max")]
    pub retry_max: u64,
}

fn default_shizuku() -> Option<u16> {
    Some(15555)
}

fn default_check() -> u64 {
    900
}

fn default_retry_max() -> u64 {
    900
}

/// Parses `PRISM_HOST_ADB_DEVICES`.
pub fn parse_devices(raw: &str) -> Result<Vec<Device>, String> {
    let devices: Vec<Device> =
        serde_json::from_str(raw).map_err(|err| format!("PRISM_HOST_ADB_DEVICES: {err}"))?;
    for d in &devices {
        if d.name.trim().is_empty() || d.address.trim().is_empty() {
            return Err("PRISM_HOST_ADB_DEVICES: every device needs a name and an address".into());
        }
        if d.adbd.is_none() && d.shizuku.is_none() {
            return Err(format!("{}: neither adbd nor shizuku", d.name));
        }
        if d.start == Some(5555) && d.shizuku.is_none() {
            return Err(format!(
                "{}: plain adbd only to start a server it has no endpoint of",
                d.name
            ));
        }
    }
    Ok(devices)
}

/// A parsed `prism-shell` signal from a device (`android/shizuku/README.md`).
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ShellSignal {
    Down {
        adb_port: Option<u16>,
    },
    Up,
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

/// Parses a `prism-shell` JSON payload: the device it names and its signal.
pub fn parse_signal(raw: &str, now: i64) -> Option<(String, ShellSignal)> {
    let msg: RawSignal = serde_json::from_str(raw).ok()?;
    if msg.v != 1 || msg.phone.is_empty() {
        return None;
    }
    let adb_port = msg.adb_port.filter(|&p| port_ok(p));
    let signal = match msg.state.as_str() {
        "down" => ShellSignal::Down { adb_port },
        "up" => ShellSignal::Up,
        "pair" => {
            if msg.time > 0 && (now - msg.time).abs() > PAIR_MAX_AGE_SECS {
                return None;
            }
            let pair_port = msg.pair_port.filter(|&p| port_ok(p))?;
            let pair_code = msg.pair_code.filter(|c| code_ok(c))?;
            ShellSignal::Pair {
                pair_port,
                pair_code,
                adb_port,
            }
        }
        _ => return None,
    };
    Some((msg.phone, signal))
}

/// The `adb shell` command that starts `prism_shell` (`android/shizuku/README.md`, "Start").
///
/// It takes `/data/local/tmp/prism-start.lock` first, so that of several
/// hosts starting at once only one runs the starter (which kills an older
/// server); a lock older than two minutes is stale. It prints `running` when
/// the server runs already and `busy` when another host holds the lock.
pub fn starter_command(abi: &str) -> String {
    let lib_dir = if abi.starts_with("armeabi") {
        "armeabi-v7a"
    } else {
        "arm64-v8a"
    };
    format!(
        "sh -c 'l=/data/local/tmp/prism-start.lock; \
         if ! mkdir \"$l\" 2>/dev/null; then \
           if [ $(( $(date +%s) - $(stat -c %Y \"$l\" 2>/dev/null || echo 0) )) -lt 120 ]; then echo busy; exit 0; fi; \
           rmdir \"$l\"; mkdir \"$l\" || exit 1; \
         fi; \
         if pidof prism_shell >/dev/null; then rmdir \"$l\"; echo running; exit 0; fi; \
         p=$(pm path {PRISM_PACKAGE} | sed -n \"s/^package:\\(.*\\/base\\.apk\\)$/\\1/p\"); \
         unzip -o -p \"$p\" lib/{lib_dir}/libprism_starter.so > /data/local/tmp/libprism_starter.so \
         && chmod 700 /data/local/tmp/libprism_starter.so \
         && /data/local/tmp/libprism_starter.so; r=$?; rmdir \"$l\"; exit $r'"
    )
}

/// The ports adbd may listen on for wireless debugging, from `/proc/net/tcp`
/// and `/proc/net/tcp6` as the device's shell reads them: listening sockets
/// of uid 2000 in the ephemeral range. The shell server's own (`skip`) and
/// 5555 are left out: plain adbd is never used.
pub fn adbd_ports(proc_net_tcp: &str, skip: &[u16]) -> Vec<u16> {
    let mut ports = Vec::new();
    for line in proc_net_tcp.lines() {
        let fields: Vec<&str> = line.split_whitespace().collect();
        // sl local_address rem_address st tx:rx tr:tm retrnsmt uid ...
        if fields.len() < 8 || fields[3] != "0A" {
            continue;
        }
        let Some(port) = fields[1]
            .rsplit(':')
            .next()
            .and_then(|hex| u16::from_str_radix(hex, 16).ok())
        else {
            continue;
        };
        if fields[7].parse::<u32>() != Ok(SHELL_UID) || port < 1024 || port == 5555 {
            continue;
        }
        if !skip.contains(&port) && !ports.contains(&port) {
            ports.push(port);
        }
    }
    ports
}

// --- adb ---------------------------------------------------------------------

/// What the keeper needs from adb (and the network), so it can be tested
/// without a device.
pub trait AdbOps {
    /// `adb -s <serial> get-state`: `device`, `unauthorized`, `offline`, or `None` without a transport.
    fn state(&self, serial: &str) -> impl Future<Output = Option<String>> + Send;
    /// `adb connect`, then waits up to a few seconds for the transport to be a device.
    fn connect(&self, serial: &str) -> impl Future<Output = Result<(), String>> + Send;
    fn disconnect(&self, serial: &str) -> impl Future<Output = ()> + Send;
    fn shell(
        &self,
        serial: &str,
        command: &str,
        timeout: Duration,
    ) -> impl Future<Output = Result<String, String>> + Send;
    fn pair(&self, target: &str, code: &str) -> impl Future<Output = Result<(), String>> + Send;
    /// Whether an adb TLS server listens there (adbd's, or the shell
    /// server's endpoint): it answers CNXN with STLS.
    fn is_adbd_tls(&self, address: &str, port: u16) -> impl Future<Output = bool> + Send;
}

/// adb against this host's own server.
#[derive(Clone, Debug)]
pub struct Adb {
    bin: String,
    /// The HOME of this host's own server, which holds its key; `None` with
    /// the host's shared server, which has its keys already.
    home: Option<PathBuf>,
    port: u16,
    /// With the shared server: a HOME holding the devices' key, which
    /// pairing uses through a short-lived server of its own (the shared
    /// server would pair its own key instead).
    pair_home: Option<PathBuf>,
}

impl Adb {
    fn command(&self, args: &[&str]) -> tokio::process::Command {
        let mut cmd = tokio::process::Command::new(&self.bin);
        cmd.args(args)
            // An address adb treats as remote: a client never starts a server
            // of its own, only [`run_server`] does.
            .env("ADB_SERVER_SOCKET", format!("tcp:127.0.0.1:{}", self.port))
            .stdin(Stdio::null())
            .kill_on_drop(true);
        if let Some(home) = &self.home {
            cmd.env("HOME", home);
        }
        cmd
    }

    async fn run(
        &self,
        args: &[&str],
        stdin: Option<&str>,
        timeout: Duration,
    ) -> Result<String, String> {
        let mut cmd = self.command(args);
        cmd.stdout(Stdio::piped()).stderr(Stdio::piped());
        if stdin.is_some() {
            cmd.stdin(Stdio::piped());
        }
        let joined = args.join(" ");
        let mut child = cmd
            .spawn()
            .map_err(|err| format!("adb failed to start: {err}"))?;
        if let (Some(input), Some(mut pipe)) = (stdin, child.stdin.take()) {
            let _ = pipe.write_all(input.as_bytes()).await;
            let _ = pipe.write_all(b"\n").await;
        }
        let out = tokio::time::timeout(timeout, child.wait_with_output())
            .await
            .map_err(|_| format!("adb {joined} timed out"))?
            .map_err(|err| format!("adb {joined}: {err}"))?;
        let stdout = String::from_utf8_lossy(&out.stdout).into_owned();
        if out.status.success() {
            Ok(stdout)
        } else {
            let stderr = String::from_utf8_lossy(&out.stderr);
            Err(format!("{stdout}{stderr}").trim().to_string())
        }
    }
}

impl Adb {
    /// `adb pair` on this server, which pairs the server's own key. The code
    /// goes on stdin, not on the command line.
    async fn pair_on_server(&self, target: &str, code: &str) -> Result<(), String> {
        let out = self.run(&["pair", target], Some(code), ADB_TIMEOUT).await?;
        if out.contains("Successfully paired") {
            Ok(())
        } else {
            Err(out.trim().to_string())
        }
    }
}

impl AdbOps for Adb {
    async fn state(&self, serial: &str) -> Option<String> {
        self.run(&["-s", serial, "get-state"], None, Duration::from_secs(5))
            .await
            .ok()
            .map(|s| s.trim().to_string())
    }

    async fn connect(&self, serial: &str) -> Result<(), String> {
        // A connect that fails can still leave an `offline` transport, which
        // the adb server then reconnects several times a second for as long
        // as it is listed: each try wakes the device's radio. So every
        // failure drops it.
        let refused = match self.run(&["connect", serial], None, ADB_TIMEOUT).await {
            Ok(out) if out.contains("connected to") => None,
            Ok(out) => Some(out.trim().to_string()),
            Err(err) => Some(err),
        };
        if let Some(err) = refused {
            self.disconnect(serial).await;
            return Err(err);
        }
        // The TLS handshake and CNXN follow the TCP connection.
        let mut last = None;
        for _ in 0..8 {
            last = self.state(serial).await;
            if last.as_deref() == Some("device") {
                return Ok(());
            }
            tokio::time::sleep(Duration::from_millis(750)).await;
        }
        let state = last.unwrap_or_else(|| "gone".into());
        self.disconnect(serial).await;
        Err(format!("{serial} is {state}"))
    }

    async fn disconnect(&self, serial: &str) {
        let _ = self.run(&["disconnect", serial], None, ADB_TIMEOUT).await;
    }

    async fn shell(
        &self,
        serial: &str,
        command: &str,
        timeout: Duration,
    ) -> Result<String, String> {
        self.run(&["-s", serial, "shell", command], None, timeout)
            .await
    }

    async fn pair(&self, target: &str, code: &str) -> Result<(), String> {
        if let (None, Some(home)) = (&self.home, &self.pair_home) {
            return pair_with_key(&self.bin, home, target, code).await;
        }
        self.pair_on_server(target, code).await
    }

    async fn is_adbd_tls(&self, address: &str, port: u16) -> bool {
        is_adbd_tls(address, port).await
    }
}

/// Pairs the key in `home` through a short-lived adb server of its own on
/// [`PAIR_SERVER_PORT`] (no USB, no emulators): adb pairs its server's key.
async fn pair_with_key(bin: &str, home: &Path, target: &str, code: &str) -> Result<(), String> {
    let adb = Adb {
        bin: bin.into(),
        home: Some(home.to_path_buf()),
        port: PAIR_SERVER_PORT,
        pair_home: None,
    };
    let listen = format!("tcp:localhost:{PAIR_SERVER_PORT}");
    let mut cmd = adb.command(&["-L", &listen, "nodaemon", "server"]);
    cmd.env_remove("ADB_SERVER_SOCKET")
        .env("ADB_USB", "0")
        .env("ADB_EMU", "0")
        .env("ADB_MDNS_AUTO_CONNECT", "0")
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    // Killed when it goes out of scope.
    let _server = cmd
        .spawn()
        .map_err(|err| format!("adb server for pairing: {err}"))?;
    let mut up = false;
    for _ in 0..50 {
        if tokio::net::TcpStream::connect(("127.0.0.1", PAIR_SERVER_PORT))
            .await
            .is_ok()
        {
            up = true;
            break;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    if !up {
        return Err("the adb server for pairing didn't start".into());
    }
    adb.pair_on_server(target, code).await
}

/// CNXN, as adb's host sends it first: version, max payload, "host::".
fn cnxn() -> Vec<u8> {
    let payload = b"host::\0";
    let mut packet = Vec::with_capacity(24 + payload.len());
    for word in [
        A_CNXN,
        0x0100_0001,
        256 * 1024,
        payload.len() as u32,
        payload.iter().map(|&b| u32::from(b)).sum(),
        A_CNXN ^ 0xffff_ffff,
    ] {
        packet.extend_from_slice(&word.to_le_bytes());
    }
    packet.extend_from_slice(payload);
    packet
}

async fn is_adbd_tls(address: &str, port: u16) -> bool {
    let probe = async {
        let mut stream = tokio::net::TcpStream::connect((address, port)).await.ok()?;
        stream.write_all(&cnxn()).await.ok()?;
        let mut reply = [0u8; 24];
        stream.read_exact(&mut reply).await.ok()?;
        Some(u32::from_le_bytes([reply[0], reply[1], reply[2], reply[3]]) == A_STLS)
    };
    matches!(
        tokio::time::timeout(CONNECT_TIMEOUT, probe).await,
        Ok(Some(true))
    )
}

// --- the keeper ----------------------------------------------------------------

/// Which transport fleet's `adb` should use for a device.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Transport {
    /// adbd's wireless debugging (TLS).
    Adbd,
    /// The shell server's adb endpoint on NetBird.
    Shizuku,
    /// adbd on the plain `start` port, while the endpoint doesn't answer.
    Start,
}

/// What a host knows of one device, as `status.json` shows it.
#[derive(Clone, Debug, Default, Serialize, PartialEq, Eq)]
pub struct DeviceStatus {
    /// The serial fleet's `adb` uses for it on this host's server.
    pub serial: Option<String>,
    pub transport: Option<Transport>,
    /// The adbd TLS transport, while it is up.
    pub adbd: Option<String>,
    /// The endpoint's serial, while it answers. It is on the adb server only
    /// while it is the transport.
    pub shizuku: Option<String>,
    pub result: String,
    pub checked: i64,
    /// adbd's wireless-debugging port, as last reported or found.
    pub adbd_port: Option<u16>,
    pub last_start: Option<String>,
    pub last_pair: Option<String>,
    pub last_signal: Option<String>,
}

/// A device's state between its checks.
#[derive(Debug, Default)]
pub struct Keeper {
    pub status: DeviceStatus,
    /// The device said its server is down: its endpoint transport is dead.
    pub server_down: bool,
    /// The pairing port in use, never probed.
    pub pairing_port: Option<u16>,
    pub failures: u32,
    /// When a full check last ran a command through each transport.
    pub last_probe: i64,
    /// When this host paired, until it told Prism so.
    pub paired_at: Option<i64>,
}

impl Keeper {
    /// How long until the next check.
    pub fn wait(&self, device: &Device) -> Duration {
        if self.status.serial.is_some() && self.failures == 0 {
            return Duration::from_secs(device.check.max(RETRY_MIN_SECS));
        }
        let backoff =
            RETRY_MIN_SECS.saturating_mul(1u64 << self.failures.saturating_sub(1).min(10));
        Duration::from_secs(backoff.clamp(RETRY_MIN_SECS, device.retry_max.max(RETRY_MIN_SECS)))
    }
}

/// Whether an existing transport still works: a `device`, and, when `probe`,
/// a command through it (a transport whose peer went away stays `device`
/// without TCP keepalive). A dead one is disconnected.
async fn alive(adb: &impl AdbOps, serial: &str, probe: bool) -> bool {
    if adb.state(serial).await.as_deref() != Some("device") {
        return false;
    }
    if !probe {
        return true;
    }
    match adb.shell(serial, "echo ok", PROBE_TIMEOUT).await {
        Ok(out) if out.trim() == "ok" => true,
        _ => {
            adb.disconnect(serial).await;
            false
        }
    }
}

/// Connects `serial` unless a working transport is there already.
async fn ensure(adb: &impl AdbOps, serial: &str, probe: bool) -> Result<(), String> {
    if alive(adb, serial, probe).await {
        return Ok(());
    }
    adb.connect(serial).await
}

/// Starts the shell server through `serial` unless it runs. Ok(true) when this host started it.
async fn ensure_started(adb: &impl AdbOps, device: &Device, serial: &str) -> Result<bool, String> {
    if adb
        .shell(serial, "pidof prism_shell", ADB_TIMEOUT)
        .await
        .is_ok_and(|out| !out.trim().is_empty())
    {
        return Ok(false);
    }
    let pm = adb
        .shell(serial, &format!("pm path {PRISM_PACKAGE}"), ADB_TIMEOUT)
        .await?;
    if !pm.contains("base.apk") {
        return Err("Prism is not installed".into());
    }
    let abi = match &device.abi {
        Some(abi) => abi.clone(),
        None => adb
            .shell(serial, "getprop ro.product.cpu.abi", ADB_TIMEOUT)
            .await
            .unwrap_or_default()
            .trim()
            .to_string(),
    };
    let out = adb
        .shell(serial, &starter_command(&abi), START_TIMEOUT)
        .await?;
    let last = out.lines().last().unwrap_or("").trim().to_string();
    match last.as_str() {
        "running" => Ok(false),
        "busy" => Err("another host is starting it".into()),
        _ if last.contains("prism_shell pid is") => Ok(true),
        _ => Err(format!("the starter said: {last}")),
    }
}

/// adbd's TLS port: the fixed one, the reported one if it still answers, or
/// one the shell server finds among adbd's listening sockets.
async fn adbd_port(
    adb: &impl AdbOps,
    device: &Device,
    keeper: &Keeper,
    shizuku: Option<&str>,
) -> Option<u16> {
    if let Some(port) = device.adbd {
        return Some(port);
    }
    let known = keeper
        .status
        .adbd_port
        .filter(|&p| Some(p) != keeper.pairing_port);
    if let Some(port) = known
        && adb.is_adbd_tls(&device.address, port).await
    {
        return Some(port);
    }
    let serial = shizuku?;
    let table = adb
        .shell(serial, "cat /proc/net/tcp6 /proc/net/tcp", ADB_TIMEOUT)
        .await
        .ok()?;
    let mut skip: Vec<u16> = device
        .shizuku
        .into_iter()
        .chain(keeper.pairing_port)
        .collect();
    skip.extend(known);
    for port in adbd_ports(&table, &skip) {
        if adb.is_adbd_tls(&device.address, port).await {
            return Some(port);
        }
    }
    None
}

/// A quick check between full ones: whether the transport it keeps is still
/// on the adb server, and reconnects it when it is gone (an agent's `adb
/// kill-server`). It asks only the local server unless it is gone, so it
/// costs the device's radio nothing. False when a full check is needed.
pub async fn check_local(adb: &impl AdbOps, keeper: &mut Keeper, now: i64) -> bool {
    let Some(serial) = keeper.status.serial.clone() else {
        return false;
    };
    if keeper.server_down || ensure(adb, &serial, false).await.is_err() {
        return false;
    }
    keeper.status.checked = now;
    true
}

/// One check of a device: keeps the best transport there is and starts the
/// shell server when its endpoint doesn't answer.
pub async fn check(adb: &impl AdbOps, device: &Device, keeper: &mut Keeper, probe: bool, now: i64) {
    let addr = &device.address;
    if probe {
        keeper.last_probe = now;
    }
    let shizuku_serial = device.shizuku.map(|p| format!("{addr}:{p}"));
    if keeper.server_down
        && let Some(serial) = &shizuku_serial
    {
        adb.disconnect(serial).await;
    }

    // adbd over TLS: wireless debugging, the preferred transport.
    let mut adbd = None;
    if let Some(serial) = keeper.status.adbd.take() {
        if alive(adb, &serial, probe).await {
            adbd = Some(serial);
        } else {
            adb.disconnect(&serial).await;
        }
    }

    // The endpoint answers on every network, and finds adbd's port. Beside a
    // working adbd it is only probed: one transport per device on the server.
    // After a `down` it is still tried, on a fresh connection: the phone
    // sends `up` only once, and a host that missed it (its relay
    // subscription dropped, the phone on cellular) would otherwise never use
    // the endpoint again, though the server runs.
    let mut shizuku = None;
    let mut endpoint_up = false;
    if let (Some(serial), Some(port)) = (&shizuku_serial, device.shizuku) {
        if adbd.is_some() {
            endpoint_up = adb.is_adbd_tls(addr, port).await;
        } else if ensure(adb, serial, probe).await.is_ok() {
            shizuku = Some(serial.clone());
            endpoint_up = true;
        }
        if endpoint_up {
            keeper.server_down = false;
        }
    }
    if adbd.is_none()
        && let Some(port) = adbd_port(adb, device, keeper, shizuku.as_deref()).await
    {
        let serial = format!("{addr}:{port}");
        match ensure(adb, &serial, probe).await {
            Ok(()) => {
                keeper.status.adbd_port = Some(port);
                adbd = Some(serial);
            }
            Err(err) => keeper.status.result = format!("adbd on {port}: {err}"),
        }
    }

    // The shell server: started over adbd (TLS, else the plain `start` port)
    // when its endpoint doesn't answer, so that it is there on cellular.
    let mut start = None;
    let needs_server = !endpoint_up;
    if needs_server {
        let via = match (&adbd, device.start) {
            (Some(serial), _) => Some(serial.clone()),
            (None, Some(port)) => {
                let serial = format!("{addr}:{port}");
                match ensure(adb, &serial, false).await {
                    Ok(()) => Some(serial),
                    Err(err) => {
                        keeper.status.result = format!("adbd on {port}: {err}");
                        None
                    }
                }
            }
            (None, None) => None,
        };
        if let Some(via) = via {
            match ensure_started(adb, device, &via).await {
                Ok(started) => {
                    keeper.server_down = false;
                    if started {
                        keeper.status.last_start = Some(format!("started over {via} at {now}"));
                        eprintln!(
                            "prism-worker: adb: started prism_shell on {} over {via}",
                            device.name
                        );
                    }
                    if let (Some(serial), Some(port)) = (&shizuku_serial, device.shizuku) {
                        for _ in 0..5 {
                            endpoint_up = if adbd.is_some() {
                                adb.is_adbd_tls(addr, port).await
                            } else {
                                adb.connect(serial).await.is_ok()
                            };
                            if endpoint_up {
                                shizuku = adbd.is_none().then(|| serial.clone());
                                break;
                            }
                            tokio::time::sleep(Duration::from_secs(2)).await;
                        }
                    }
                }
                Err(err) => keeper.status.result = format!("starting prism_shell on {via}: {err}"),
            }
            if adbd.as_deref() != Some(via.as_str()) {
                start = Some(via);
            }
        }
    }
    // Plain adbd only while the endpoint doesn't answer.
    if let Some(serial) = &start
        && endpoint_up
    {
        adb.disconnect(serial).await;
        start = None;
    }
    // A plain transport an earlier check (or an earlier host) kept goes too,
    // once something better answers.
    if start.is_none()
        && (adbd.is_some() || endpoint_up)
        && let Some(port) = device.start
    {
        let serial = format!("{addr}:{port}");
        if adbd.as_deref() != Some(serial.as_str()) && adb.state(&serial).await.is_some() {
            adb.disconnect(&serial).await;
        }
    }
    // The endpoint leaves the server once adbd is there (it found adbd's
    // port, or an earlier check kept it).
    if adbd.is_some()
        && let Some(serial) = &shizuku_serial
        && (shizuku.take().is_some() || adb.state(serial).await.is_some())
    {
        adb.disconnect(serial).await;
    }

    let (serial, transport) = if let Some(s) = &adbd {
        (Some(s.clone()), Some(Transport::Adbd))
    } else if let Some(s) = &shizuku {
        (Some(s.clone()), Some(Transport::Shizuku))
    } else if let Some(s) = &start {
        (Some(s.clone()), Some(Transport::Start))
    } else {
        (None, None)
    };
    keeper.status.result = match transport {
        Some(Transport::Adbd) => "adbd".into(),
        Some(Transport::Shizuku) => "shizuku".into(),
        Some(Transport::Start) => "the endpoint doesn't answer; plain adbd until it does".into(),
        None if keeper.status.result.is_empty()
            || matches!(keeper.status.result.as_str(), "adbd" | "shizuku") =>
        {
            "unreachable: neither its endpoint nor adbd answers".into()
        }
        None => std::mem::take(&mut keeper.status.result),
    };
    keeper.failures = if serial.is_some() && transport != Some(Transport::Start) {
        0
    } else {
        keeper.failures.saturating_add(1)
    };
    keeper.status.serial = serial;
    keeper.status.transport = transport;
    keeper.status.adbd = adbd;
    keeper.status.shizuku = shizuku_serial.filter(|_| endpoint_up);
    keeper.status.checked = now;
}

/// Tells Prism's pairing screen that this host paired (`Keeper::paired_at`),
/// through the transport it keeps: a broadcast as adb's shell user, which
/// Prism's receiver requires. Gives up once the screen has.
pub async fn tell_paired(adb: &impl AdbOps, keeper: &mut Keeper, now: i64) {
    let Some(at) = keeper.paired_at else {
        return;
    };
    if now - at > PAIRED_TELL_SECS {
        keeper.paired_at = None;
        return;
    }
    let Some(serial) = keeper.status.serial.clone() else {
        return;
    };
    match adb.shell(&serial, PAIRED_BROADCAST, ADB_TIMEOUT).await {
        Ok(out) if out.contains("Broadcast completed") => keeper.paired_at = None,
        Ok(out) => eprintln!("prism-worker: adb: telling Prism it paired: {}", out.trim()),
        Err(err) => eprintln!("prism-worker: adb: telling Prism it paired: {err}"),
    }
}

// --- the host's loops ----------------------------------------------------------

struct Shared {
    devices: Vec<Device>,
    /// Each device's status after its last check.
    status: Vec<Mutex<DeviceStatus>>,
    /// What signals said since its keeper last looked.
    pending: Vec<Mutex<Pending>>,
    /// The pairing port while a pairing runs, which discovery leaves alone.
    pairing: Vec<Mutex<Option<u16>>>,
    wake: Vec<Notify>,
    status_file: PathBuf,
    server_port: u16,
}

/// Signals for a device's keeper, applied before its next check.
#[derive(Debug, Default)]
struct Pending {
    /// `Some(true)` after a `down`, `Some(false)` after an `up`: the latest wins.
    server_down: Option<bool>,
    adbd_port: Option<u16>,
    last_signal: Option<String>,
    last_pair: Option<String>,
    /// When this host paired the device.
    paired_at: Option<i64>,
}

impl Shared {
    fn index(&self, name: &str) -> Option<usize> {
        self.devices.iter().position(|d| d.name == name)
    }

    fn write_status(&self, now: i64) {
        #[derive(Serialize)]
        struct Status<'a> {
            server: String,
            updated: i64,
            devices: BTreeMap<&'a str, DeviceStatus>,
        }
        let devices = self
            .devices
            .iter()
            .zip(&self.status)
            .map(|(d, st)| {
                (
                    d.name.as_str(),
                    st.lock().map(|st| st.clone()).unwrap_or_default(),
                )
            })
            .collect();
        let status = Status {
            server: format!("tcp:127.0.0.1:{}", self.server_port),
            updated: now,
            devices,
        };
        let Ok(body) = serde_json::to_vec_pretty(&status) else {
            return;
        };
        let tmp = self.status_file.with_extension("json.tmp");
        if std::fs::write(&tmp, body)
            .and_then(|()| std::fs::rename(&tmp, &self.status_file))
            .is_err()
        {
            eprintln!(
                "prism-worker: adb: can't write {}",
                self.status_file.display()
            );
        }
    }
}

fn unix_now() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or_default()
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

/// Puts the key where adb looks for it (`$HOME/.android/adbkey`): adb makes
/// up a key of its own when there is none.
fn install_key(key_file: &Path, home: &Path) -> std::io::Result<()> {
    let dir = home.join(".android");
    std::fs::create_dir_all(&dir)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(home, std::fs::Permissions::from_mode(0o700))?;
        std::fs::set_permissions(&dir, std::fs::Permissions::from_mode(0o700))?;
    }
    for (from, to) in [
        (key_file.to_path_buf(), dir.join("adbkey")),
        (
            PathBuf::from(format!("{}.pub", key_file.display())),
            dir.join("adbkey.pub"),
        ),
    ] {
        match std::fs::read(&from) {
            Ok(bytes) => {
                let tmp = to.with_extension("tmp");
                std::fs::write(&tmp, bytes)?;
                #[cfg(unix)]
                {
                    use std::os::unix::fs::PermissionsExt;
                    std::fs::set_permissions(&tmp, std::fs::Permissions::from_mode(0o600))?;
                }
                std::fs::rename(&tmp, &to)?;
            }
            Err(err)
                if to.ends_with("adbkey.pub") && err.kind() == std::io::ErrorKind::NotFound =>
            {
                let _ = std::fs::remove_file(&to);
            }
            Err(err) => return Err(err),
        }
    }
    Ok(())
}

/// Runs this host's adb server and starts it again whenever it exits.
async fn run_server(adb: Adb, shared: Arc<Shared>) {
    let mut backoff = 2;
    loop {
        if tokio::net::TcpStream::connect(("127.0.0.1", adb.port))
            .await
            .is_ok()
        {
            // A server from this host's last run still serves (it outlives a
            // killed `prism host`): use it until it goes.
            tokio::time::sleep(Duration::from_secs(30)).await;
            continue;
        }
        let started = tokio::time::Instant::now();
        let listen = format!("tcp:localhost:{}", adb.port);
        let mut cmd = adb.command(&["-L", &listen, "nodaemon", "server"]);
        cmd.env_remove("ADB_SERVER_SOCKET")
            .env("ADB_USB", "0")
            .env("ADB_EMU", "0")
            .env("ADB_MDNS_AUTO_CONNECT", "0")
            // No probe every second through NetBird: it kept the phone's
            // radio awake (selfhosted-platform's shizuku-bootstrap measured
            // it). A dead transport is found by the keeper's checks instead.
            .env("ADB_TCP_KEEPALIVE_INTERVAL", "0")
            .stdout(Stdio::null())
            .stderr(Stdio::null());
        match cmd.spawn() {
            Ok(mut child) => {
                eprintln!(
                    "prism-worker: adb: server on 127.0.0.1:{} started",
                    adb.port
                );
                for wake in &shared.wake {
                    wake.notify_one();
                }
                let status = child.wait().await;
                eprintln!("prism-worker: adb: server exited: {status:?}");
            }
            Err(err) => eprintln!("prism-worker: adb: server can't start: {err}"),
        }
        backoff = if started.elapsed() > Duration::from_secs(60) {
            2
        } else {
            (backoff * 2).min(60)
        };
        tokio::time::sleep(Duration::from_secs(backoff)).await;
    }
}

/// How often the transports are looked for on the local adb server between
/// full checks.
const LOCAL_POLL: Duration = Duration::from_secs(60);

async fn keep_device(adb: Adb, shared: Arc<Shared>, index: usize) {
    let device = shared.devices[index].clone();
    let mut keeper = Keeper::default();
    // Let the server come up.
    tokio::time::sleep(Duration::from_secs(2)).await;
    let mut signaled = true;
    loop {
        let pending = std::mem::take(&mut *shared.pending[index].lock().expect("pending lock"));
        if let Some(down) = pending.server_down {
            keeper.server_down = down && device.shizuku.is_some();
        }
        if device.adbd.is_none() && pending.adbd_port.is_some() {
            keeper.status.adbd_port = pending.adbd_port;
        }
        keeper.status.last_signal = pending.last_signal.or(keeper.status.last_signal.take());
        keeper.status.last_pair = pending.last_pair.or(keeper.status.last_pair.take());
        keeper.paired_at = pending.paired_at.or(keeper.paired_at);
        keeper.pairing_port = *shared.pairing[index].lock().expect("pairing lock");

        let now = unix_now();
        let before = keeper.status.transport;
        // A full check when a signal came, when the last one failed, or every
        // `check` seconds (then with a command through each transport);
        // between them only the local server is asked.
        let due = now - keeper.last_probe >= device.check.max(RETRY_MIN_SECS) as i64;
        if signaled || due || keeper.failures > 0 || !check_local(&adb, &mut keeper, now).await {
            check(&adb, &device, &mut keeper, due && !signaled, now).await;
        }
        tell_paired(&adb, &mut keeper, unix_now()).await;
        if keeper.status.transport != before {
            eprintln!(
                "prism-worker: adb: {}: {} ({})",
                device.name,
                keeper.status.serial.as_deref().unwrap_or("no transport"),
                keeper.status.result
            );
        }
        *shared.status[index].lock().expect("status lock") = keeper.status.clone();
        shared.write_status(now);
        let wait = if keeper.paired_at.is_some() {
            // Prism's pairing screen is waiting to hear it.
            Duration::from_secs(5)
        } else if keeper.failures == 0 && keeper.status.serial.is_some() {
            keeper.wait(&device).min(LOCAL_POLL)
        } else {
            keeper.wait(&device)
        };
        signaled = tokio::time::timeout(wait, shared.wake[index].notified())
            .await
            .is_ok();
    }
}

async fn handle_signal(
    adb: &Adb,
    shared: &Shared,
    machine: &str,
    name: &str,
    signal: ShellSignal,
    now: i64,
) {
    let Some(index) = shared.index(name) else {
        return;
    };
    let device = &shared.devices[index];
    match signal {
        ShellSignal::Down { adb_port } => {
            let mut p = shared.pending[index].lock().expect("pending lock");
            p.server_down = Some(true);
            p.adbd_port = adb_port.or(p.adbd_port);
            p.last_signal = Some(format!("down at {now}"));
        }
        ShellSignal::Up => {
            let mut p = shared.pending[index].lock().expect("pending lock");
            p.server_down = Some(false);
            p.last_signal = Some(format!("up at {now}"));
        }
        ShellSignal::Pair {
            pair_port,
            pair_code,
            adb_port,
        } => {
            let port = device.pair.unwrap_or(pair_port);
            *shared.pairing[index].lock().expect("pairing lock") = Some(port);
            // Every host gets the message; the first to pair wins, and the
            // pairing port closes for the rest.
            tokio::time::sleep(random_jitter(machine, now)).await;
            let target = format!("{}:{port}", device.address);
            let mut paired = false;
            let result = match adb.pair(&target, &pair_code).await {
                Ok(()) => {
                    eprintln!("prism-worker: adb: paired with {} ({target})", device.name);
                    paired = true;
                    format!("paired at {now}")
                }
                Err(err) => {
                    eprintln!(
                        "prism-worker: adb: pairing with {} failed: {err}",
                        device.name
                    );
                    format!("failed at {now}: {err}")
                }
            };
            *shared.pairing[index].lock().expect("pairing lock") = None;
            let mut p = shared.pending[index].lock().expect("pending lock");
            p.last_pair = Some(result);
            p.adbd_port = adb_port.or(p.adbd_port);
            if paired {
                p.paired_at = Some(unix_now());
            }
        }
    }
    shared.wake[index].notify_one();
}

fn relay_token() -> Option<String> {
    if let Ok(path) = std::env::var("PRISM_HOST_SHIZUKU_RELAY_TOKEN_FILE")
        && !path.trim().is_empty()
    {
        return std::fs::read_to_string(path.trim())
            .ok()
            .map(|t| t.trim().to_string());
    }
    std::env::var("PRISM_HOST_SHIZUKU_RELAY_TOKEN")
        .ok()
        .map(|t| t.trim().to_string())
        .filter(|t| !t.is_empty())
}

async fn relay_url(work: &HostWork, devices: &[Device]) -> Option<String> {
    for device in devices {
        let url = work
            .client
            .get_setting(&format!("android.settings.{}", device.name))
            .await
            .ok()
            .flatten()
            .and_then(|row| serde_json::from_str::<serde_json::Value>(&row).ok())
            .and_then(|v| {
                v.get("settings")
                    .and_then(|s| s.get("relay_url"))
                    .and_then(|u| u.as_str())
                    .map(str::to_string)
            });
        if let Some(url) = url.filter(|u| !u.trim().is_empty()) {
            return Some(url);
        }
    }
    std::env::var("PRISM_HOST_SHIZUKU_RELAY_URL")
        .ok()
        .filter(|u| !u.trim().is_empty())
}

async fn watch_signals(work: Arc<HostWork>, adb: Adb, shared: Arc<Shared>) {
    let Some(token) = relay_token() else {
        eprintln!("prism-worker: adb: no relay token; checking the devices on a timer only");
        return;
    };
    let http = reqwest::Client::new();
    loop {
        let Some(base) = relay_url(&work, &shared.devices).await else {
            tokio::time::sleep(RECONNECT_WAIT).await;
            continue;
        };
        let url = format!("{}/{TOPIC}/json", base.trim().trim_end_matches('/'));
        let resp = http.get(&url).bearer_auth(&token).send().await;
        let Ok(resp) = resp.and_then(|r| r.error_for_status()) else {
            tokio::time::sleep(RECONNECT_WAIT).await;
            continue;
        };
        let mut stream = resp.bytes_stream();
        let mut buf = String::new();
        while let Some(Ok(chunk)) = stream.next().await {
            buf.push_str(&String::from_utf8_lossy(&chunk));
            while let Some(pos) = buf.find('\n') {
                let line = buf[..pos].trim().to_string();
                buf.drain(..=pos);
                let Ok(ev) = serde_json::from_str::<NtfyEvent>(&line) else {
                    continue;
                };
                if ev.event != "message" {
                    continue;
                }
                let now = (work.now)();
                if let Some((name, signal)) = parse_signal(&ev.message, now) {
                    let (adb, shared, machine) =
                        (adb.clone(), Arc::clone(&shared), work.machine.clone());
                    // A pairing waits; the stream doesn't.
                    tokio::spawn(async move {
                        handle_signal(&adb, &shared, &machine, &name, signal, now).await
                    });
                }
            }
        }
        tokio::time::sleep(RECONNECT_WAIT).await;
    }
}

fn env(name: &str) -> Option<String> {
    std::env::var(name).ok().filter(|s| !s.trim().is_empty())
}

/// Runs the host's adb server, a keeper per device and the signal listener,
/// when `PRISM_HOST_ADB_KEY_FILE` and `PRISM_HOST_ADB_DEVICES` are set.
pub async fn run(work: Arc<HostWork>) {
    let Some(devices) = env("PRISM_HOST_ADB_DEVICES") else {
        return;
    };
    let devices = match parse_devices(&devices) {
        Ok(devices) => devices,
        Err(err) => {
            eprintln!("prism-worker: adb: {err}");
            return;
        }
    };
    let dir = env("PRISM_HOST_ADB_DIR")
        .map(PathBuf::from)
        .unwrap_or_else(|| work.data_dir.parent().unwrap_or(&work.data_dir).join("adb"));
    if let Err(err) = std::fs::create_dir_all(&dir) {
        eprintln!("prism-worker: adb: {}: {err}", dir.display());
        return;
    }
    // The devices' key, if given, under `<dir>/home/.android/`. With
    // PRISM_HOST_ADB_SERVER=own the host runs an adb server of its own with
    // it; by default it uses the host's shared server (the one `adb`,
    // `agent-device` and T3 use, which has the key as ADB_VENDOR_KEYS), and
    // the key only pairs.
    let own_server = env("PRISM_HOST_ADB_SERVER").as_deref() == Some("own");
    let key_home = match env("PRISM_HOST_ADB_KEY_FILE") {
        Some(key_file) => {
            let home = dir.join("home");
            if let Err(err) = install_key(Path::new(&key_file), &home) {
                eprintln!("prism-worker: adb: the key {key_file}: {err}");
                return;
            }
            Some(home)
        }
        None => None,
    };
    if own_server && key_home.is_none() {
        eprintln!("prism-worker: adb: PRISM_HOST_ADB_SERVER=own needs PRISM_HOST_ADB_KEY_FILE");
        return;
    }
    let port = env("PRISM_HOST_ADB_PORT")
        .and_then(|p| p.parse().ok())
        .unwrap_or(if own_server {
            OWN_SERVER_PORT
        } else {
            SHARED_SERVER_PORT
        });
    let adb = Adb {
        bin: env("PRISM_HOST_ADB").unwrap_or_else(|| "adb".into()),
        home: key_home.clone().filter(|_| own_server),
        port,
        pair_home: key_home.filter(|_| !own_server),
    };
    let shared = Arc::new(Shared {
        status: devices.iter().map(|_| Mutex::default()).collect(),
        pending: devices.iter().map(|_| Mutex::default()).collect(),
        pairing: devices.iter().map(|_| Mutex::default()).collect(),
        wake: devices.iter().map(|_| Notify::new()).collect(),
        devices,
        status_file: dir.join("status.json"),
        server_port: port,
    });
    let mut tasks = vec![tokio::spawn(watch_signals(
        Arc::clone(&work),
        adb.clone(),
        Arc::clone(&shared),
    ))];
    if own_server {
        tasks.push(tokio::spawn(run_server(adb.clone(), Arc::clone(&shared))));
    }
    for index in 0..shared.devices.len() {
        tasks.push(tokio::spawn(keep_device(
            adb.clone(),
            Arc::clone(&shared),
            index,
        )));
    }
    // Ends (and takes the server down) when `prism host` aborts this task.
    struct AbortAll(Vec<tokio::task::JoinHandle<()>>);
    impl Drop for AbortAll {
        fn drop(&mut self) {
            for task in &self.0 {
                task.abort();
            }
        }
    }
    let _tasks = AbortAll(tasks);
    std::future::pending::<()>().await;
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::{BTreeSet, HashMap};

    #[test]
    fn starter_command_picks_abi_directory_and_locks() {
        let arm64 = starter_command("arm64-v8a");
        assert!(arm64.contains("lib/arm64-v8a/libprism_starter.so"));
        assert!(arm64.contains("mkdir \"$l\""));
        assert!(!arm64.contains("tcpip"));
        assert!(starter_command("armeabi-v7a").contains("lib/armeabi-v7a/libprism_starter.so"));
    }

    #[test]
    fn parse_signal_names_the_device() {
        let down = r#"{"v":1,"phone":"david-pixel","state":"down","adb_port":35533,"time":1000}"#;
        assert_eq!(
            parse_signal(down, 1005),
            Some((
                "david-pixel".into(),
                ShellSignal::Down {
                    adb_port: Some(35533)
                }
            ))
        );
        let watch = r#"{"v":1,"phone":"david-watch","state":"up","time":1000}"#;
        assert_eq!(
            parse_signal(watch, 1005),
            Some(("david-watch".into(), ShellSignal::Up))
        );

        let pair = r#"{"v":1,"phone":"david-pixel","state":"pair","pair_port":40917,"pair_code":"123456","adb_port":35533,"time":1000}"#;
        assert_eq!(
            parse_signal(pair, 1010),
            Some((
                "david-pixel".into(),
                ShellSignal::Pair {
                    pair_port: 40917,
                    pair_code: "123456".into(),
                    adb_port: Some(35533),
                }
            ))
        );
        // Expired pair (> 120s old) is ignored, and so is a bad code or port.
        assert_eq!(parse_signal(pair, 1200), None);
        assert_eq!(parse_signal(&pair.replace("123456", "12345x"), 1010), None);
        assert_eq!(parse_signal(&pair.replace("40917", "80"), 1010), None);
    }

    #[test]
    fn devices_parse_with_defaults() {
        let devices = parse_devices(
            r#"[{"name":"david-pixel","address":"100.123.37.9"},
                {"name":"flaty-linz","address":"100.123.41.157","start":5555,"check":120},
                {"name":"david-watch","address":"100.123.37.9","adbd":5557,"shizuku":null,"pair":5558,"abi":"armeabi-v7a","retry_max":3600}]"#,
        )
        .unwrap();
        assert_eq!(devices[0].shizuku, Some(15555));
        assert_eq!(devices[0].adbd, None);
        assert_eq!(devices[1].start, Some(5555));
        assert_eq!(devices[2].shizuku, None);
        assert!(
            parse_devices(r#"[{"name":"x","address":"1.2.3.4","adbd":null,"shizuku":null}]"#)
                .is_err()
        );
        assert!(parse_devices(r#"[{"name":"x","address":"1.2.3.4","tcpip":5555}]"#).is_err());
    }

    #[test]
    fn adbd_ports_are_the_shell_users_listening_sockets() {
        let table = "\
  sl  local_address                         remote_address                        st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
   0: 00000000000000000000000000000000:15B3 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000  2000        0 1
   1: 00000000000000000000000000000000:A1E9 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000  2000        0 2
   2: 0000000000000000FFFF0000097B7B64:3CC3 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000  2000        0 3
   3: 00000000000000000000000000000000:A1EA 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000 10123        0 4
   4: 00000000000000000000000000000000:A1EB 0100007F:1234                         01 00000000:00000000 00:00000000 00000000  2000        0 5
  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
   0: 0100007F:B000 00000000:0000 0A 00000000:00000000 00:00000000 00000000  2000        0 6
";
        // 5555 (plain adbd), 15555 (the endpoint), another uid's and a
        // connected socket are left out.
        assert_eq!(adbd_ports(table, &[15555]), vec![0xA1E9, 0xB000]);
        assert_eq!(adbd_ports(table, &[15555, 0xB000]), vec![0xA1E9]);
    }

    #[test]
    fn cnxn_is_adbs_first_packet() {
        let packet = cnxn();
        assert_eq!(&packet[..4], b"CNXN");
        assert_eq!(packet.len(), 24 + 7);
        assert_eq!(&packet[24..], b"host::\0");
    }

    #[test]
    fn keeper_backs_off_while_unreachable() {
        let device = parse_devices(r#"[{"name":"d","address":"a","retry_max":600}]"#)
            .unwrap()
            .remove(0);
        let mut k = Keeper {
            failures: 1,
            ..Keeper::default()
        };
        assert_eq!(k.wait(&device), Duration::from_secs(60));
        k.failures = 3;
        assert_eq!(k.wait(&device), Duration::from_secs(240));
        k.failures = 9;
        assert_eq!(k.wait(&device), Duration::from_secs(600));
        k.failures = 0;
        k.status.serial = Some("a:15555".into());
        assert_eq!(k.wait(&device), Duration::from_secs(900));
    }

    /// A fake network: which serials answer, which addresses speak STLS, and
    /// whether the shell server runs.
    #[derive(Default)]
    struct Fake {
        answers: Mutex<BTreeSet<String>>,
        tls: BTreeSet<(String, u16)>,
        connected: Mutex<BTreeSet<String>>,
        server: Mutex<bool>,
        /// The server's endpoint answers once it runs.
        endpoint: Option<String>,
        proc_net: String,
        log: Mutex<Vec<String>>,
        shells: Mutex<HashMap<String, u32>>,
    }

    impl Fake {
        fn connected(&self) -> BTreeSet<String> {
            self.connected.lock().unwrap().clone()
        }
        fn log(&self) -> Vec<String> {
            self.log.lock().unwrap().clone()
        }
    }

    impl AdbOps for Fake {
        async fn state(&self, serial: &str) -> Option<String> {
            self.connected
                .lock()
                .unwrap()
                .contains(serial)
                .then(|| "device".into())
        }
        async fn connect(&self, serial: &str) -> Result<(), String> {
            self.log.lock().unwrap().push(format!("connect {serial}"));
            let up = self.answers.lock().unwrap().contains(serial)
                || (Some(serial) == self.endpoint.as_deref() && *self.server.lock().unwrap());
            if up {
                self.connected.lock().unwrap().insert(serial.into());
                Ok(())
            } else {
                Err("refused".into())
            }
        }
        async fn disconnect(&self, serial: &str) {
            self.log
                .lock()
                .unwrap()
                .push(format!("disconnect {serial}"));
            self.connected.lock().unwrap().remove(serial);
        }
        async fn shell(
            &self,
            serial: &str,
            command: &str,
            _timeout: Duration,
        ) -> Result<String, String> {
            if !self.connected.lock().unwrap().contains(serial) {
                return Err("no transport".into());
            }
            *self
                .shells
                .lock()
                .unwrap()
                .entry(serial.into())
                .or_default() += 1;
            let running = *self.server.lock().unwrap();
            Ok(match command {
                "echo ok" => "ok\n".into(),
                "pidof prism_shell" => {
                    if running {
                        "123\n".into()
                    } else {
                        String::new()
                    }
                }
                c if c.starts_with("pm path") => "package:/data/app/x/base.apk\n".into(),
                PAIRED_BROADCAST => {
                    self.log
                        .lock()
                        .unwrap()
                        .push(format!("paired broadcast over {serial}"));
                    "Broadcasting: Intent { act=at.quickme.prism.shell.PAIRED }\nBroadcast completed: result=0\n".into()
                }
                "getprop ro.product.cpu.abi" => "arm64-v8a\n".into(),
                c if c.starts_with("cat /proc/net") => self.proc_net.clone(),
                c if c.contains("libprism_starter.so") => {
                    self.log
                        .lock()
                        .unwrap()
                        .push(format!("start over {serial}"));
                    *self.server.lock().unwrap() = true;
                    "info: prism_shell pid is 123\n".into()
                }
                other => return Err(format!("unexpected {other}")),
            })
        }
        async fn pair(&self, _target: &str, _code: &str) -> Result<(), String> {
            Ok(())
        }
        async fn is_adbd_tls(&self, address: &str, port: u16) -> bool {
            self.tls.contains(&(address.to_string(), port))
                || (self.endpoint.as_deref() == Some(&format!("{address}:{port}"))
                    && *self.server.lock().unwrap())
        }
    }

    /// One check against a real device, by hand: an adb server on
    /// `PRISM_LIVE_ADB_PORT` whose HOME (`PRISM_LIVE_HOME`) holds the devices'
    /// key, `PRISM_LIVE_DEVICE` one device's JSON, `PRISM_LIVE_ADBD_PORT` its
    /// reported wireless-debugging port.
    #[tokio::test]
    #[ignore = "needs a device and an adb server"]
    async fn live_check() {
        let var = |name| std::env::var(name).unwrap_or_default();
        let adb = Adb {
            bin: "adb".into(),
            home: Some(PathBuf::from(var("PRISM_LIVE_HOME"))),
            port: var("PRISM_LIVE_ADB_PORT").parse().unwrap(),
            pair_home: None,
        };
        let device = parse_devices(&format!("[{}]", var("PRISM_LIVE_DEVICE")))
            .unwrap()
            .remove(0);
        let mut k = Keeper {
            status: DeviceStatus {
                adbd_port: var("PRISM_LIVE_ADBD_PORT").parse().ok(),
                ..DeviceStatus::default()
            },
            ..Keeper::default()
        };
        check(&adb, &device, &mut k, true, unix_now()).await;
        eprintln!("{}", serde_json::to_string_pretty(&k.status).unwrap());
    }

    fn phone() -> Device {
        parse_devices(r#"[{"name":"david-pixel","address":"p"}]"#)
            .unwrap()
            .remove(0)
    }

    const PROC_NET: &str = "   0: 00000000000000000000000000000000:A1E9 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000  2000        0 1\n";

    #[tokio::test]
    async fn phone_on_wifi_prefers_wireless_debugging_and_keeps_the_endpoint_ready() {
        // After a reboot: the server is down, the phone reported its port.
        let fake = Fake {
            answers: Mutex::new(["p:41449".to_string()].into()),
            tls: [("p".to_string(), 41449)].into(),
            endpoint: Some("p:15555".into()),
            proc_net: PROC_NET.into(),
            ..Fake::default()
        };
        let mut k = Keeper {
            server_down: true,
            status: DeviceStatus {
                adbd_port: Some(41449),
                ..DeviceStatus::default()
            },
            ..Keeper::default()
        };
        check(&fake, &phone(), &mut k, false, 1).await;
        assert_eq!(k.status.transport, Some(Transport::Adbd));
        assert_eq!(k.status.serial.as_deref(), Some("p:41449"));
        assert_eq!(k.status.shizuku.as_deref(), Some("p:15555"));
        assert!(fake.log().contains(&"start over p:41449".to_string()));
        assert!(!k.server_down);
        // One transport on the server: agent-device lists the phone once.
        assert_eq!(fake.connected(), ["p:41449".to_string()].into());

        // A later check probes the endpoint without connecting it, and drops
        // one an earlier check (or an older host) left on the server.
        fake.connected.lock().unwrap().insert("p:15555".into());
        fake.log.lock().unwrap().clear();
        check(&fake, &phone(), &mut k, true, 2).await;
        assert_eq!(k.status.transport, Some(Transport::Adbd));
        assert_eq!(k.status.shizuku.as_deref(), Some("p:15555"));
        assert_eq!(fake.log(), vec!["disconnect p:15555".to_string()]);
        assert_eq!(fake.connected(), ["p:41449".to_string()].into());
        assert!(check_local(&fake, &mut k, 3).await);
        assert_eq!(fake.connected(), ["p:41449".to_string()].into());
    }

    #[tokio::test]
    async fn phone_on_cellular_uses_the_endpoint() {
        // The server runs; wireless debugging is off (nothing speaks STLS).
        let fake = Fake {
            endpoint: Some("p:15555".into()),
            server: Mutex::new(true),
            proc_net: PROC_NET.into(),
            ..Fake::default()
        };
        let mut k = Keeper {
            status: DeviceStatus {
                adbd_port: Some(41449),
                ..DeviceStatus::default()
            },
            ..Keeper::default()
        };
        check(&fake, &phone(), &mut k, false, 1).await;
        assert_eq!(k.status.transport, Some(Transport::Shizuku));
        assert_eq!(k.status.serial.as_deref(), Some("p:15555"));
        assert_eq!(k.failures, 0);
        assert!(!fake.log().iter().any(|l| l.starts_with("start")));

        // Back on Wi-Fi: the shell server finds adbd's new port.
        let fake = Fake {
            answers: Mutex::new(["p:41449".to_string()].into()),
            tls: [("p".to_string(), 0xA1E9)].into(),
            ..fake
        };
        fake.answers.lock().unwrap().insert(format!("p:{}", 0xA1E9));
        check(&fake, &phone(), &mut k, true, 2).await;
        assert_eq!(k.status.transport, Some(Transport::Adbd));
        assert_eq!(k.status.adbd_port, Some(0xA1E9));
        // The endpoint found the port, then left the server.
        assert_eq!(fake.connected(), [format!("p:{}", 0xA1E9)].into());
        assert_eq!(k.status.shizuku.as_deref(), Some("p:15555"));
    }

    #[tokio::test]
    async fn phone_rebooted_on_cellular_is_unreachable() {
        let fake = Fake {
            endpoint: Some("p:15555".into()),
            ..Fake::default()
        };
        let mut k = Keeper::default();
        check(&fake, &phone(), &mut k, false, 1).await;
        assert_eq!(k.status.serial, None);
        assert_eq!(k.failures, 1);
        assert!(
            k.status.result.starts_with("unreachable"),
            "{}",
            k.status.result
        );
        // Never plain adbd.
        assert!(!fake.log().iter().any(|l| l.contains(":5555")));
    }

    #[tokio::test]
    async fn tv_starts_over_network_debugging_then_drops_it() {
        let tv = parse_devices(r#"[{"name":"flaty-linz","address":"t","start":5555}]"#)
            .unwrap()
            .remove(0);
        let fake = Fake {
            answers: Mutex::new(["t:5555".to_string()].into()),
            endpoint: Some("t:15555".into()),
            ..Fake::default()
        };
        let mut k = Keeper::default();
        check(&fake, &tv, &mut k, false, 1).await;
        assert_eq!(k.status.transport, Some(Transport::Shizuku));
        assert!(fake.log().contains(&"start over t:5555".to_string()));
        assert!(fake.log().contains(&"disconnect t:5555".to_string()));
        assert_eq!(fake.connected(), ["t:15555".to_string()].into());
    }

    #[tokio::test]
    async fn tv_keeps_plain_adbd_while_the_endpoint_is_silent() {
        // The server runs but its endpoint doesn't listen (no adb_keys yet).
        let tv = parse_devices(r#"[{"name":"flaty-linz","address":"t","start":5555}]"#)
            .unwrap()
            .remove(0);
        let fake = Fake {
            answers: Mutex::new(["t:5555".to_string()].into()),
            server: Mutex::new(true),
            ..Fake::default()
        };
        let mut k = Keeper::default();
        check(&fake, &tv, &mut k, false, 1).await;
        assert_eq!(k.status.transport, Some(Transport::Start));
        assert_eq!(k.status.serial.as_deref(), Some("t:5555"));
        assert_eq!(k.failures, 1);

        // adb_keys arrives: the endpoint listens, and a later check drops 5555.
        let fake = Fake {
            endpoint: Some("t:15555".into()),
            ..fake
        };
        check(&fake, &tv, &mut k, false, 2).await;
        assert_eq!(k.status.transport, Some(Transport::Shizuku));
        assert!(fake.log().contains(&"disconnect t:5555".to_string()));
        assert_eq!(fake.connected(), ["t:15555".to_string()].into());
    }

    #[tokio::test]
    async fn watch_uses_its_fixed_tls_port() {
        let watch = parse_devices(
            r#"[{"name":"david-watch","address":"p","adbd":5557,"shizuku":null,"abi":"armeabi-v7a"}]"#,
        )
        .unwrap()
        .remove(0);
        let fake = Fake {
            answers: Mutex::new(["p:5557".to_string()].into()),
            ..Fake::default()
        };
        let mut k = Keeper::default();
        check(&fake, &watch, &mut k, false, 1).await;
        assert_eq!(k.status.transport, Some(Transport::Adbd));
        assert!(fake.log().contains(&"start over p:5557".to_string()));
        assert_eq!(k.failures, 0);
    }

    /// `adb connect` that fails, by its exit code or only in its output,
    /// leaves no transport for the adb server to keep reconnecting.
    #[tokio::test]
    async fn a_failed_connect_drops_its_transport() {
        use std::os::unix::fs::PermissionsExt;
        for exit in [1, 0] {
            let dir = tempfile::tempdir().unwrap();
            let (bin, log) = (dir.path().join("adb"), dir.path().join("log"));
            std::fs::write(
                &bin,
                format!(
                    "#!/bin/sh\necho \"$*\" >> '{}'\n[ \"$1\" = connect ] || exit 0\necho \"failed to connect to $2\"\nexit {exit}\n",
                    log.display()
                ),
            )
            .unwrap();
            std::fs::set_permissions(&bin, std::fs::Permissions::from_mode(0o755)).unwrap();
            let adb = Adb {
                bin: bin.display().to_string(),
                home: None,
                port: 1,
                pair_home: None,
            };
            let err = adb.connect("p:5557").await.unwrap_err();
            assert!(err.contains("failed to connect to p:5557"), "{err}");
            assert_eq!(
                std::fs::read_to_string(&log).unwrap(),
                "connect p:5557\ndisconnect p:5557\n"
            );
        }
    }

    #[tokio::test]
    async fn the_local_check_reconnects_after_kill_server() {
        let fake = Fake {
            endpoint: Some("p:15555".into()),
            server: Mutex::new(true),
            ..Fake::default()
        };
        let mut k = Keeper::default();
        check(&fake, &phone(), &mut k, false, 1).await;
        assert!(check_local(&fake, &mut k, 2).await);
        // Nothing but the local server was asked.
        assert_eq!(fake.log(), vec!["connect p:15555".to_string()]);
        // An agent's `adb kill-server`: the transport is gone, and comes back.
        fake.connected.lock().unwrap().clear();
        assert!(check_local(&fake, &mut k, 3).await);
        assert_eq!(fake.connected(), ["p:15555".to_string()].into());
        // The endpoint is gone too: a full check is due.
        fake.connected.lock().unwrap().clear();
        *fake.server.lock().unwrap() = false;
        assert!(!check_local(&fake, &mut k, 4).await);
        // Nothing kept yet: always a full check.
        assert!(!check_local(&fake, &mut Keeper::default(), 5).await);
    }

    #[tokio::test]
    async fn a_host_that_paired_tells_prism_through_its_transport() {
        // The server already runs: no new server attaches, so only the
        // broadcast tells the pairing screen.
        let fake = Fake {
            endpoint: Some("p:15555".into()),
            server: Mutex::new(true),
            ..Fake::default()
        };
        let mut k = Keeper {
            paired_at: Some(10),
            ..Keeper::default()
        };
        // No transport yet: it waits.
        tell_paired(&fake, &mut k, 11).await;
        assert_eq!(k.paired_at, Some(10));
        check(&fake, &phone(), &mut k, false, 12).await;
        tell_paired(&fake, &mut k, 12).await;
        assert_eq!(k.paired_at, None);
        assert!(
            fake.log()
                .contains(&"paired broadcast over p:15555".to_string())
        );
        // After the screen gave up, nothing more is sent.
        let mut late = Keeper {
            paired_at: Some(10),
            ..Keeper::default()
        };
        late.status.serial = Some("p:15555".into());
        tell_paired(&fake, &mut late, 10 + PAIRED_TELL_SECS + 1).await;
        assert_eq!(late.paired_at, None);
        assert_eq!(
            fake.log()
                .iter()
                .filter(|l| l.starts_with("paired broadcast"))
                .count(),
            1
        );
    }

    #[tokio::test]
    async fn a_dead_transport_is_dropped_on_a_timed_check() {
        let fake = Fake {
            endpoint: Some("p:15555".into()),
            server: Mutex::new(true),
            ..Fake::default()
        };
        let mut k = Keeper::default();
        check(&fake, &phone(), &mut k, false, 1).await;
        assert_eq!(k.status.transport, Some(Transport::Shizuku));
        // The phone said its server is down (a reboot): the transport goes.
        *fake.server.lock().unwrap() = false;
        k.server_down = true;
        check(&fake, &phone(), &mut k, false, 2).await;
        assert_eq!(k.status.serial, None);
        assert!(fake.log().contains(&"disconnect p:15555".to_string()));
    }

    #[tokio::test]
    async fn a_missed_up_still_finds_the_endpoint() {
        // The phone said down, then its server came back, but this host
        // never heard the one `up` (on cellular, no wireless debugging).
        let fake = Fake {
            endpoint: Some("p:15555".into()),
            server: Mutex::new(true),
            ..Fake::default()
        };
        let mut k = Keeper {
            server_down: true,
            ..Keeper::default()
        };
        check(&fake, &phone(), &mut k, false, 1).await;
        assert_eq!(k.status.transport, Some(Transport::Shizuku));
        assert_eq!(k.status.serial.as_deref(), Some("p:15555"));
        assert!(!k.server_down);
    }
}
