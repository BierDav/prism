//! A dev host's live load: what `prism host` samples every
//! [`HOST_LOAD_EVERY_SECS`] and answers in `/health` ([`HostLoad`]), keeps
//! for a few hours ([`LoadHistory`]) so each workload record can say what
//! the host's load was while it ran ([`LoadHistory::during`]), and writes
//! once a minute to ClickHouse (`observability.prism_host_load`,
//! [`crate::workloads::WorkloadLog`]).
//!
//! CPU and memory come from the OS without a helper process: `/proc` on
//! Linux, Mach's host statistics and `sysctl` on macOS. Elsewhere (the
//! apps' library on a phone) there is nothing to sample and no load is
//! reported. The scheduler (docs/proposals/lobby-and-scheduler.md) reads
//! only these numbers; nothing here names a host or an OS for it.

use rocky_prism::{HOST_LOAD_EVERY_SECS, HostLoad};
use std::collections::VecDeque;

/// How long a host keeps its samples: longer than any build it records.
pub const KEEP_SECS: i64 = 6 * 60 * 60;

/// CPU time counters, cumulative since boot, in the OS's ticks.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct CpuTicks {
    pub busy: u64,
    pub total: u64,
}

/// The share of the CPUs busy between two readings, 0 to 1 (0 when the
/// counters didn't move or went back, as after a counter reset).
pub fn busy_between(before: CpuTicks, after: CpuTicks) -> f64 {
    let total = after.total.saturating_sub(before.total);
    let busy = after.busy.saturating_sub(before.busy);
    if total == 0 || after.total < before.total {
        return 0.0;
    }
    (busy as f64 / total as f64).clamp(0.0, 1.0)
}

/// The machine's counters at one moment.
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Reading {
    pub cpus: u32,
    pub ticks: CpuTicks,
    pub load_avg1: f64,
    pub memory_total_bytes: u64,
    pub memory_used_bytes: u64,
}

/// `/proc/stat`'s first line (`cpu  user nice system idle iowait irq
/// softirq steal …`): idle and iowait are idle, the rest (guest time is
/// already in user) busy.
pub fn parse_proc_stat(text: &str) -> Option<CpuTicks> {
    let line = text.lines().find(|l| l.starts_with("cpu "))?;
    let fields: Vec<u64> = line
        .split_whitespace()
        .skip(1)
        .take(8)
        .map(|f| f.parse().ok())
        .collect::<Option<_>>()?;
    if fields.len() < 4 {
        return None;
    }
    let total: u64 = fields.iter().sum();
    let idle = fields[3] + fields.get(4).copied().unwrap_or(0);
    Some(CpuTicks {
        busy: total - idle,
        total,
    })
}

/// `/proc/meminfo`: (total, used) in bytes, used being total minus
/// `MemAvailable`.
pub fn parse_proc_meminfo(text: &str) -> Option<(u64, u64)> {
    let field = |name: &str| -> Option<u64> {
        let line = text.lines().find(|l| l.starts_with(name))?;
        let kib: u64 = line[name.len()..]
            .trim()
            .trim_end_matches("kB")
            .trim()
            .parse()
            .ok()?;
        Some(kib * 1024)
    };
    let total = field("MemTotal:")?;
    let available = field("MemAvailable:")?;
    Some((total, total.saturating_sub(available)))
}

/// `/proc/loadavg`'s first number.
pub fn parse_proc_loadavg(text: &str) -> Option<f64> {
    text.split_whitespace().next()?.parse().ok()
}

#[cfg(target_os = "linux")]
pub fn read() -> Option<Reading> {
    let ticks = parse_proc_stat(&std::fs::read_to_string("/proc/stat").ok()?)?;
    let (memory_total_bytes, memory_used_bytes) =
        parse_proc_meminfo(&std::fs::read_to_string("/proc/meminfo").ok()?)?;
    let load_avg1 = std::fs::read_to_string("/proc/loadavg")
        .ok()
        .and_then(|t| parse_proc_loadavg(&t))
        .unwrap_or(0.0);
    let cpus = std::thread::available_parallelism().map_or(1, |n| n.get() as u32);
    Some(Reading {
        cpus,
        ticks,
        load_avg1,
        memory_total_bytes,
        memory_used_bytes,
    })
}

#[cfg(target_os = "macos")]
#[allow(deprecated)] // libc's Mach bindings point at the `mach2` crate.
pub fn read() -> Option<Reading> {
    use std::mem::size_of;
    // SAFETY: Mach host statistics into correctly sized, zeroed buffers,
    // and sysctl into a u64; every call's result is checked.
    unsafe {
        let host = libc::mach_host_self();
        let mut cpu: libc::host_cpu_load_info = std::mem::zeroed();
        let mut count = libc::HOST_CPU_LOAD_INFO_COUNT;
        if libc::host_statistics(
            host,
            libc::HOST_CPU_LOAD_INFO,
            (&mut cpu as *mut libc::host_cpu_load_info).cast(),
            &mut count,
        ) != libc::KERN_SUCCESS
        {
            return None;
        }
        let t = cpu.cpu_ticks.map(u64::from);
        let ticks = CpuTicks {
            busy: t[libc::CPU_STATE_USER as usize]
                + t[libc::CPU_STATE_SYSTEM as usize]
                + t[libc::CPU_STATE_NICE as usize],
            total: t.iter().sum(),
        };

        let mut vm: libc::vm_statistics64 = std::mem::zeroed();
        let mut count = libc::HOST_VM_INFO64_COUNT;
        if libc::host_statistics64(
            host,
            libc::HOST_VM_INFO64,
            (&mut vm as *mut libc::vm_statistics64).cast(),
            &mut count,
        ) != libc::KERN_SUCCESS
        {
            return None;
        }
        let page = libc::sysconf(libc::_SC_PAGESIZE).max(0) as u64;
        // Activity Monitor's "memory used": app memory, wired, compressed.
        let used_pages = u64::from(vm.internal_page_count)
            .saturating_sub(u64::from(vm.purgeable_count))
            + u64::from(vm.wire_count)
            + u64::from(vm.compressor_page_count);

        let mut total: u64 = 0;
        let mut len = size_of::<u64>();
        if libc::sysctlbyname(
            c"hw.memsize".as_ptr(),
            (&mut total as *mut u64).cast(),
            &mut len,
            std::ptr::null_mut(),
            0,
        ) != 0
        {
            return None;
        }
        let mut avg = [0f64; 1];
        let load_avg1 = if libc::getloadavg(avg.as_mut_ptr(), 1) == 1 {
            avg[0]
        } else {
            0.0
        };
        let cpus = std::thread::available_parallelism().map_or(1, |n| n.get() as u32);
        Some(Reading {
            cpus,
            ticks,
            load_avg1,
            memory_total_bytes: total,
            memory_used_bytes: (used_pages * page).min(total),
        })
    }
}

#[cfg(not(any(target_os = "linux", target_os = "macos")))]
pub fn read() -> Option<Reading> {
    None
}

/// Turns readings into [`HostLoad`] samples: CPU busy is measured between
/// two readings, so the first reading gives no sample.
#[derive(Debug, Default)]
pub struct Sampler {
    last: Option<CpuTicks>,
}

impl Sampler {
    pub fn sample(
        &mut self,
        reading: Reading,
        running_threads: u32,
        running_spaces: u32,
        now: i64,
    ) -> Option<HostLoad> {
        let before = self.last.replace(reading.ticks)?;
        Some(HostLoad {
            at: now,
            cpus: reading.cpus,
            cpu_busy: busy_between(before, reading.ticks),
            load_avg1: reading.load_avg1,
            memory_total_bytes: reading.memory_total_bytes,
            memory_used_bytes: reading.memory_used_bytes,
            running_threads,
            running_spaces,
        })
    }
}

/// What a host's load was over one span, from its samples.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct LoadSummary {
    /// How many samples it was taken from (0: none, the rest unset).
    pub samples: u32,
    pub cpus: u32,
    /// Means over the span.
    pub cpu_busy: Option<f64>,
    pub load_avg1: Option<f64>,
    /// Memory in use as a share of the total, mean.
    pub memory_used: Option<f64>,
    /// The most threads running at once on its T3.
    pub running_threads: Option<u32>,
}

/// The samples of the last [`KEEP_SECS`], oldest first.
#[derive(Debug, Default)]
pub struct LoadHistory {
    samples: VecDeque<HostLoad>,
}

impl LoadHistory {
    pub fn push(&mut self, load: HostLoad) {
        let keep_from = load.at - KEEP_SECS;
        self.samples.push_back(load);
        while self.samples.front().is_some_and(|s| s.at < keep_from) {
            self.samples.pop_front();
        }
    }

    pub fn latest(&self) -> Option<&HostLoad> {
        self.samples.back()
    }

    /// The load from `start` to `end` (Unix seconds): the samples taken in
    /// that span plus the first one after it (each sample covers the time
    /// since the one before). A span shorter than a sample interval gets
    /// the sample that covers its end.
    pub fn during(&self, start: f64, end: f64) -> LoadSummary {
        let slack = HOST_LOAD_EVERY_SECS as f64 * 2.0;
        let mut picked: Vec<&HostLoad> = Vec::new();
        for s in &self.samples {
            let at = s.at as f64;
            if at >= start && at <= end {
                picked.push(s);
            } else if at > end {
                if at <= end + slack {
                    picked.push(s);
                }
                break;
            }
        }
        if picked.is_empty() {
            return LoadSummary::default();
        }
        let n = picked.len() as f64;
        let mean = |f: &dyn Fn(&HostLoad) -> f64| picked.iter().map(|s| f(s)).sum::<f64>() / n;
        LoadSummary {
            samples: picked.len() as u32,
            cpus: picked.iter().map(|s| s.cpus).max().unwrap_or(0),
            cpu_busy: Some(mean(&|s| s.cpu_busy)),
            load_avg1: Some(mean(&|s| s.load_avg1)),
            memory_used: Some(mean(&|s| {
                if s.memory_total_bytes == 0 {
                    0.0
                } else {
                    s.memory_used_bytes as f64 / s.memory_total_bytes as f64
                }
            })),
            running_threads: picked.iter().map(|s| s.running_threads).max(),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn load(at: i64, busy: f64, threads: u32) -> HostLoad {
        HostLoad {
            at,
            cpus: 8,
            cpu_busy: busy,
            load_avg1: busy * 8.0,
            memory_total_bytes: 1000,
            memory_used_bytes: 250,
            running_threads: threads,
            running_spaces: 1,
        }
    }

    #[test]
    fn proc_files_parse() {
        let stat = "cpu  100 5 50 800 20 3 2 0 0 0\ncpu0 50 2 25 400 10 1 1 0 0 0\n";
        assert_eq!(
            parse_proc_stat(stat),
            Some(CpuTicks {
                busy: 160,
                total: 980
            })
        );
        assert_eq!(parse_proc_stat("intr 1 2 3"), None);
        let meminfo =
            "MemTotal:       16000000 kB\nMemFree:  1000 kB\nMemAvailable:    4000000 kB\n";
        assert_eq!(
            parse_proc_meminfo(meminfo),
            Some((16_000_000 * 1024, 12_000_000 * 1024))
        );
        assert_eq!(parse_proc_meminfo("MemTotal: 1 kB\n"), None);
        assert_eq!(
            parse_proc_loadavg("3.52 2.10 1.00 4/900 1234\n"),
            Some(3.52)
        );
    }

    #[test]
    fn busy_share_is_measured_between_readings() {
        let a = CpuTicks {
            busy: 100,
            total: 1000,
        };
        let b = CpuTicks {
            busy: 400,
            total: 1400,
        };
        assert!((busy_between(a, b) - 0.75).abs() < 1e-9);
        assert_eq!(busy_between(a, a), 0.0);
        // A counter that went back (a reset) says nothing.
        assert_eq!(busy_between(b, a), 0.0);

        let mut sampler = Sampler::default();
        let reading = |ticks| Reading {
            cpus: 4,
            ticks,
            load_avg1: 2.0,
            memory_total_bytes: 100,
            memory_used_bytes: 40,
        };
        assert_eq!(sampler.sample(reading(a), 1, 0, 10), None);
        let s = sampler
            .sample(reading(b), 3, 2, 25)
            .expect("second reading");
        assert_eq!(s.at, 25);
        assert_eq!(s.cpus, 4);
        assert!((s.cpu_busy - 0.75).abs() < 1e-9);
        assert_eq!((s.running_threads, s.running_spaces), (3, 2));
    }

    #[test]
    fn load_during_a_span() {
        let mut h = LoadHistory::default();
        for (i, busy) in [0.1, 0.9, 0.7, 0.2].into_iter().enumerate() {
            h.push(load(1000 + 15 * i as i64, busy, i as u32));
        }
        // 1010..1040: the samples at 1015 and 1030, plus 1045 (it covers 1030..1045).
        let s = h.during(1010.0, 1040.0);
        assert_eq!(s.samples, 3);
        assert!((s.cpu_busy.unwrap() - 0.6).abs() < 1e-9);
        assert!((s.memory_used.unwrap() - 0.25).abs() < 1e-9);
        assert_eq!(s.running_threads, Some(3));
        assert_eq!(s.cpus, 8);
        // A 2-second command gets the sample that covers its end.
        let s = h.during(1016.0, 1018.0);
        assert_eq!(s.samples, 1);
        assert!((s.cpu_busy.unwrap() - 0.7).abs() < 1e-9);
        // Before the first sample or long after the last: nothing.
        assert_eq!(h.during(100.0, 200.0), LoadSummary::default());
        assert_eq!(h.during(2000.0, 2100.0), LoadSummary::default());
    }

    #[test]
    fn history_keeps_six_hours() {
        let mut h = LoadHistory::default();
        h.push(load(0, 0.5, 0));
        h.push(load(KEEP_SECS, 0.5, 0));
        h.push(load(KEEP_SECS + 1, 0.5, 0));
        assert_eq!(h.samples.len(), 2);
        assert_eq!(h.latest().unwrap().at, KEEP_SECS + 1);
    }

    #[test]
    fn this_machine_can_be_read() {
        if cfg!(any(target_os = "linux", target_os = "macos")) {
            let r = read().expect("reading");
            assert!(r.cpus >= 1);
            assert!(r.memory_total_bytes > 0);
            assert!(r.memory_used_bytes <= r.memory_total_bytes);
            assert!(r.ticks.total >= r.ticks.busy);
        }
    }
}
