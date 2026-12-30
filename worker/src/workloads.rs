//! Workload records: how long each build, test and agent turn took on which
//! host, for the scheduler (docs/proposals/lobby-and-scheduler.md, "The
//! scheduler") to learn each host's speed per workload from.
//!
//! **Source.** Every `prism host` with an MCP session reads its own T3's
//! thread activity (`t3_thread_read`, view `activity`) every 30 seconds:
//! the commands its agents ran (`command_execution` items) and the turns
//! (`recentRuns`). Nothing wraps a command and no devshell changes; any
//! build an agent runs on the host is seen, in a Space or not. What that
//! source gives, and what it doesn't:
//!
//! - A command item carries its command line, its final status (`completed`
//!   or `failed`, and Claude's `Exit code N` in the output) and `updatedAt`,
//!   the time it ended. It has no start time: the start is taken as the end
//!   of the item before it (the model's reasoning or the previous tool),
//!   never before its turn started ([`advance`]), so the wall time includes
//!   the moment the model took to issue the command. Two commands run in
//!   parallel may be shortened by the overlap.
//! - A command started in the background (`run_in_background`) is left
//!   out: its item ends when it starts.
//! - Turns have exact `startedAt` and `completedAt`.
//! - CPU seconds are not available from T3; `cpu_seconds` stays NULL. The
//!   host's CPU load during the run is recorded instead ([`crate::host_load`]).
//!
//! Only commands whose normalized key ([`normalize_command`]) classifies as
//! a build or a test are recorded, never the raw command line (it may hold
//! secrets): the key drops environment assignments, wrappers, redirections
//! and output filters, and replaces temp paths, hashes, ports and
//! timestamps.
//!
//! **Storage.** ClickHouse at `run_records_url`, with the telemetry
//! credential as the run records ([`crate::run_records`]):
//! `observability.prism_workloads`, a `ReplacingMergeTree` keyed by host,
//! thread and item, so reading the same activity again after a restart
//! writes nothing new; and the hosts' load once a minute,
//! `observability.prism_host_load`. The DDL is in docs/worker.md.

use crate::config::Config;
use crate::host_load::{LoadHistory, LoadSummary};
use crate::t3::{Secrets, T3Hub};
use crate::threads::ListedThread;
use chrono::DateTime;
use regex::Regex;
use rocky_prism::HostLoad;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::{Arc, LazyLock};
use std::time::Duration;

const WORKLOADS_TABLE: &str = "observability.prism_workloads";
const LOAD_TABLE: &str = "observability.prism_host_load";
/// The key of every agent turn.
pub const TURN_KEY: &str = "agent turn";

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Kind {
    Build,
    Test,
    Turn,
}

/// A command's workload: what kind and its normalized key.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Workload {
    pub kind: Kind,
    pub key: String,
}

// ---------------------------------------------------------------------------
// Normalization

#[derive(Clone, Debug, PartialEq, Eq)]
enum Tok {
    Word(String),
    /// `&&`, `||`, `;`, `|`, `|&`, `&`, `(`, `)`, a newline.
    Op(&'static str),
    /// A redirection; `true` when the next word is its target.
    Redirect(bool),
}

/// Splits a shell command line into words, operators and redirections.
/// Quotes are removed, nothing is expanded; a `#` starting a word ends the
/// line.
fn tokenize(line: &str) -> Vec<Tok> {
    let chars: Vec<char> = line.chars().collect();
    let mut out = Vec::new();
    let mut word = String::new();
    let mut in_word = false;
    let mut i = 0;
    macro_rules! flush {
        () => {
            if in_word {
                out.push(Tok::Word(std::mem::take(&mut word)));
                in_word = false;
            }
        };
    }
    while i < chars.len() {
        let c = chars[i];
        match c {
            ' ' | '\t' => {
                flush!();
                i += 1;
            }
            '\n' => {
                flush!();
                out.push(Tok::Op("\n"));
                i += 1;
            }
            '#' if !in_word => break,
            '\'' => {
                in_word = true;
                i += 1;
                while i < chars.len() && chars[i] != '\'' {
                    word.push(chars[i]);
                    i += 1;
                }
                i += 1;
            }
            '"' => {
                in_word = true;
                i += 1;
                while i < chars.len() && chars[i] != '"' {
                    if chars[i] == '\\'
                        && i + 1 < chars.len()
                        && matches!(chars[i + 1], '"' | '\\' | '$' | '`')
                    {
                        i += 1;
                    }
                    word.push(chars[i]);
                    i += 1;
                }
                i += 1;
            }
            '\\' => {
                in_word = true;
                if i + 1 < chars.len() {
                    word.push(chars[i + 1]);
                }
                i += 2;
            }
            ';' | '(' | ')' => {
                flush!();
                out.push(Tok::Op(match c {
                    ';' => ";",
                    '(' => "(",
                    _ => ")",
                }));
                i += 1;
            }
            '|' => {
                flush!();
                let op = match chars.get(i + 1) {
                    Some('|') => "||",
                    Some('&') => "|&",
                    _ => "|",
                };
                i += op.len();
                out.push(Tok::Op(op));
            }
            '&' if chars.get(i + 1) == Some(&'>') => {
                flush!();
                i += 2;
                if chars.get(i) == Some(&'>') {
                    i += 1;
                }
                out.push(Tok::Redirect(true));
            }
            '&' => {
                flush!();
                if chars.get(i + 1) == Some(&'&') {
                    out.push(Tok::Op("&&"));
                    i += 2;
                } else {
                    out.push(Tok::Op("&"));
                    i += 1;
                }
            }
            '<' | '>' => {
                // A word of digits right before it is the descriptor.
                if in_word && word.chars().all(|d| d.is_ascii_digit()) {
                    word.clear();
                    in_word = false;
                }
                flush!();
                i += 1;
                while i < chars.len() && matches!(chars[i], '<' | '>') {
                    i += 1;
                }
                if chars.get(i) == Some(&'&') {
                    // `2>&1`, `>&-`: a duplication, no target word.
                    i += 1;
                    while i < chars.len() && (chars[i].is_ascii_digit() || chars[i] == '-') {
                        i += 1;
                    }
                    out.push(Tok::Redirect(false));
                } else {
                    out.push(Tok::Redirect(true));
                }
            }
            _ => {
                in_word = true;
                word.push(c);
                i += 1;
            }
        }
    }
    if in_word {
        out.push(Tok::Word(word));
    }
    out
}

/// One simple command's words, with the redirections removed.
fn simple_commands(tokens: Vec<Tok>) -> Vec<Vec<String>> {
    let mut segments = Vec::new();
    let mut current: Vec<String> = Vec::new();
    // Only the first command of a pipeline runs the work; the rest filter
    // its output (`| tail -50`).
    let mut in_pipe_tail = false;
    let mut skip_target = false;
    for tok in tokens {
        match tok {
            Tok::Word(w) => {
                if skip_target {
                    skip_target = false;
                } else if !in_pipe_tail {
                    current.push(w);
                }
            }
            Tok::Redirect(target) => skip_target = target,
            Tok::Op("|") | Tok::Op("|&") => in_pipe_tail = true,
            Tok::Op(_) => {
                if !current.is_empty() {
                    segments.push(std::mem::take(&mut current));
                }
                in_pipe_tail = false;
                skip_target = false;
            }
        }
    }
    if !current.is_empty() {
        segments.push(current);
    }
    segments
}

fn is_assignment(w: &str) -> bool {
    static RE: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"^[A-Za-z_][A-Za-z0-9_]*=").expect("regex"));
    RE.is_match(w)
}

/// Removes what only runs the command (`env`, `time`, `timeout 600`,
/// `nix develop -c`, …) and returns the command it runs. A shell's `-c`
/// string is returned as `Err` to be parsed on its own.
fn unwrap(mut words: &[String]) -> Result<&[String], String> {
    loop {
        let Some(first) = words.first() else {
            return Ok(words);
        };
        let base = first.rsplit('/').next().unwrap_or(first);
        let rest = &words[1..];
        let skip_flags =
            |w: &[String]| -> usize { w.iter().take_while(|a| a.starts_with('-')).count() };
        words = match base {
            _ if is_assignment(first) => rest,
            "time" | "command" | "exec" | "nohup" | "builtin" => rest,
            "sudo" | "caffeinate" | "stdbuf" | "xcrun" => &rest[skip_flags(rest)..],
            "env" => {
                let mut n = 0;
                while n < rest.len() && (rest[n].starts_with('-') || is_assignment(&rest[n])) {
                    n += if matches!(rest[n].as_str(), "-u" | "--unset" | "-C" | "--chdir") {
                        2
                    } else {
                        1
                    };
                }
                &rest[n.min(rest.len())..]
            }
            "nice" | "ionice" => {
                let mut n = 0;
                while n < rest.len() && rest[n].starts_with('-') {
                    n += if matches!(rest[n].as_str(), "-n" | "-c") {
                        2
                    } else {
                        1
                    };
                }
                &rest[n.min(rest.len())..]
            }
            "timeout" | "gtimeout" => {
                let mut n = 0;
                while n < rest.len() && rest[n].starts_with('-') {
                    n += if matches!(rest[n].as_str(), "-s" | "-k" | "--signal" | "--kill-after") {
                        2
                    } else {
                        1
                    };
                }
                // The duration.
                &rest[(n + 1).min(rest.len())..]
            }
            "direnv" if rest.first().is_some_and(|a| a == "exec") => &rest[2.min(rest.len())..],
            "nix" if matches!(rest.first().map(String::as_str), Some("shell" | "develop")) => {
                match rest.iter().position(|a| a == "-c" || a == "--command") {
                    Some(p) => &rest[p + 1..],
                    None => return Ok(&[]),
                }
            }
            "nix-shell" => match rest.iter().position(|a| a == "--run" || a == "--command") {
                Some(p) => return Err(rest.get(p + 1).cloned().unwrap_or_default()),
                None => return Ok(&[]),
            },
            "bash" | "sh" | "zsh" | "dash" => {
                match rest
                    .iter()
                    .position(|a| a.starts_with('-') && !a.starts_with("--") && a.contains('c'))
                {
                    Some(p) => return Err(rest.get(p + 1).cloned().unwrap_or_default()),
                    None => return Ok(words),
                }
            }
            _ => return Ok(words),
        };
    }
}

/// The first argument that isn't a flag, skipping the values of the flags
/// in `with_value`.
fn first_positional<'a>(args: &'a [String], with_value: &[&str]) -> Option<&'a str> {
    let mut i = 0;
    while i < args.len() {
        let a = args[i].as_str();
        if with_value.contains(&a) {
            i += 2;
        } else if a.starts_with('-') || a.starts_with('+') {
            i += 1;
        } else {
            return Some(a);
        }
    }
    None
}

fn positionals<'a>(args: &'a [String], with_value: &[&str]) -> Vec<&'a str> {
    let mut out = Vec::new();
    let mut i = 0;
    while i < args.len() {
        let a = args[i].as_str();
        if a == "--" {
            break;
        }
        if with_value.contains(&a) {
            i += 2;
            continue;
        }
        if !a.starts_with('-') {
            out.push(a);
        }
        i += 1;
    }
    out
}

fn by_name(name: &str) -> Option<Kind> {
    let n = name.to_ascii_lowercase();
    if n.contains("test") || n.contains("check") || n.contains("spec") {
        Some(Kind::Test)
    } else if [
        "build",
        "assemble",
        "compile",
        "bundle",
        "lint",
        "typecheck",
        "package",
    ]
    .iter()
    .any(|w| n.contains(w))
    {
        Some(Kind::Build)
    } else {
        None
    }
}

/// Whether a program with these arguments is a build or a test. A fixed
/// table of build tools: which work counts, never how fast anything is.
fn classify(program: &str, args: &[String]) -> Option<Kind> {
    let name = program.rsplit('/').next().unwrap_or(program);
    let name = name.strip_suffix(".sh").unwrap_or(name);
    match name {
        "cargo" => match first_positional(args, &["-C", "-Z", "--config"])? {
            "build" | "b" | "check" | "c" | "clippy" | "doc" | "rustc" => Some(Kind::Build),
            "test" | "t" | "nextest" | "bench" | "llvm-cov" | "miri" => Some(Kind::Test),
            _ => None,
        },
        "kotlin" | "amper" => match first_positional(args, &[])? {
            "test" => Some(Kind::Test),
            "build" | "package" | "publish" => Some(Kind::Build),
            _ => None,
        },
        "gradle" | "gradlew" => {
            let tasks = positionals(args, &["-p", "--project-dir", "-x"]);
            if tasks.iter().any(|t| by_name(t) == Some(Kind::Test)) {
                Some(Kind::Test)
            } else if tasks.iter().any(|t| by_name(t) == Some(Kind::Build)) {
                Some(Kind::Build)
            } else {
                None
            }
        }
        "nix" => {
            let p = positionals(args, &["--option", "-I", "--override-input"]);
            match p.as_slice() {
                ["build", ..] => Some(Kind::Build),
                ["flake", "check", ..] => Some(Kind::Test),
                _ => None,
            }
        }
        "nix-build" => Some(Kind::Build),
        "go" => match first_positional(args, &[])? {
            "build" | "install" | "vet" => Some(Kind::Build),
            "test" => Some(Kind::Test),
            _ => None,
        },
        "swift" | "dotnet" | "zig" | "bazel" | "bazelisk" | "flutter" => {
            match first_positional(args, &[])? {
                "build" => Some(Kind::Build),
                "test" => Some(Kind::Test),
                _ => None,
            }
        }
        "xcodebuild" => {
            let p = positionals(
                args,
                &[
                    "-scheme",
                    "-project",
                    "-workspace",
                    "-destination",
                    "-configuration",
                    "-sdk",
                    "-target",
                    "-derivedDataPath",
                    "-only-testing",
                    "-skip-testing",
                    "-resultBundlePath",
                    "-testPlan",
                ],
            );
            if p.iter()
                .any(|a| matches!(*a, "test" | "test-without-building"))
            {
                Some(Kind::Test)
            } else {
                Some(Kind::Build)
            }
        }
        "npm" | "pnpm" | "yarn" | "bun" => {
            let with_value = [
                "--filter",
                "-F",
                "--workspace",
                "-w",
                "--prefix",
                "-C",
                "--cwd",
            ];
            let p = positionals(args, &with_value);
            let script = match p.as_slice() {
                ["run" | "run-script", script, ..] => *script,
                ["test" | "t", ..] => return Some(Kind::Test),
                ["install" | "i" | "ci" | "add" | "exec" | "x" | "dlx", ..] => return None,
                [script, ..] => script,
                [] => return None,
            };
            by_name(script)
        }
        "npx" | "bunx" | "pnpx" => match first_positional(args, &[])? {
            "tsc" => Some(Kind::Build),
            "vitest" | "jest" | "playwright" | "mocha" => Some(Kind::Test),
            _ => None,
        },
        "tsc" => Some(Kind::Build),
        "vitest" | "jest" | "pytest" | "ctest" => Some(Kind::Test),
        "python" | "python3" => match args {
            [m, module, ..] if m == "-m" && matches!(module.as_str(), "pytest" | "unittest") => {
                Some(Kind::Test)
            }
            _ => None,
        },
        "make" | "gmake" | "ninja" => {
            let targets = positionals(args, &["-C", "-f", "-j", "-l"]);
            if targets.iter().any(|t| by_name(t) == Some(Kind::Test)) {
                Some(Kind::Test)
            } else {
                Some(Kind::Build)
            }
        }
        "cmake" if args.iter().any(|a| a == "--build") => Some(Kind::Build),
        "just" | "mvn" | "mvnw" => {
            let p = positionals(args, &["-f", "--justfile", "-pl", "-P"]);
            match p.first() {
                Some(r) if matches!(*r, "verify") => Some(Kind::Test),
                Some(r) if matches!(*r, "install") => Some(Kind::Build),
                Some(r) => by_name(r),
                None => None,
            }
        }
        _ => None,
    }
}

/// Flags that change only what a command prints.
const NOISE_FLAGS: [&str; 10] = [
    "-q",
    "--quiet",
    "-v",
    "--verbose",
    "--no-color",
    "-L",
    "--print-build-logs",
    "--show-trace",
    "--nocapture",
    "--no-capture",
];
const NOISE_PREFIXES: [&str; 5] = [
    "--color=",
    "--message-format=",
    "--console=",
    "--progress=",
    "--log-format=",
];
const NOISE_WITH_VALUE: [&str; 5] = [
    "--color",
    "--message-format",
    "--console",
    "--progress",
    "--log-format",
];

/// Replaces what changes from run to run in one word: worktree roots,
/// temp and home paths, Nix store hashes, UUIDs, timestamps, hashes and
/// ports.
fn normalize_word(word: &str, roots: &[&str]) -> String {
    static TEMP: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"(^|[=:])(/private)?(/tmp|/var/folders|/var/tmp)/\S*|\$\{?TMPDIR\}?\S*")
            .expect("regex")
    });
    static HOME: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"(/Users|/home)/[^/\s]+").expect("regex"));
    static STORE: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"/nix/store/[0-9a-z]{32}-").expect("regex"));
    static UUID: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"(?i)\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b")
            .expect("regex")
    });
    static DATE: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(
            r"(^|[^0-9])\d{4}-\d{2}-\d{2}(?:[T_ ]\d{2}[:\-]?\d{2}(?:[:\-]?\d{2}(?:\.\d+)?)?(?:Z|[+-]\d{2}:?\d{2})?)?",
        )
        .expect("regex")
    });
    // Unix seconds or milliseconds of this century's first half.
    static EPOCH: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"(^|[^0-9])1\d{9}(?:\d{3})?($|[^0-9])").expect("regex"));
    static HASH: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"\b[0-9a-fA-F]{7,64}\b").expect("regex"));
    static PORT: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"([A-Za-z0-9.\-\]]):\d{2,5}\b").expect("regex"));

    let mut w = word.to_string();
    for root in roots {
        let root = root.trim_end_matches('/');
        if root.len() < 2 {
            continue;
        }
        if w == root {
            w = ".".into();
        } else {
            w = w.replace(&format!("{root}/"), "");
        }
    }
    let w = TEMP.replace_all(&w, "${1}<tmp>");
    let w = HOME.replace_all(&w, "~");
    let w = STORE.replace_all(&w, "/nix/store/<hash>-");
    let w = UUID.replace_all(&w, "<id>");
    let w = DATE.replace_all(&w, "${1}<time>");
    let w = EPOCH.replace_all(&w, "${1}<time>${2}");
    let w = HASH.replace_all(&w, |c: &regex::Captures| {
        let m = &c[0];
        if m.chars().any(|ch| ch.is_ascii_digit()) && m.chars().any(|ch| ch.is_ascii_alphabetic()) {
            "<hash>".to_string()
        } else {
            m.to_string()
        }
    });
    let w = PORT.replace_all(&w, "${1}:<port>");
    w.into_owned()
}

fn quote(word: &str) -> String {
    if word.is_empty() || word.chars().any(char::is_whitespace) {
        format!("'{word}'")
    } else {
        word.to_string()
    }
}

/// The program as the key names it: a script in the worktree as `./x`,
/// another absolute path by its name (`/nix/store/…/bin/cargo` is `cargo`).
fn normalize_program(program: &str, roots: &[&str]) -> String {
    if program.starts_with('/') || program.starts_with('~') {
        for root in roots {
            let root = root.trim_end_matches('/');
            if root.len() >= 2
                && let Some(rest) = program.strip_prefix(&format!("{root}/"))
            {
                return format!("./{rest}");
            }
        }
        return program.rsplit('/').next().unwrap_or(program).to_string();
    }
    program.to_string()
}

fn normalize_args(args: &[String], roots: &[&str]) -> Vec<String> {
    let mut out = Vec::new();
    let mut i = 0;
    while i < args.len() {
        let a = args[i].as_str();
        i += 1;
        if NOISE_FLAGS.contains(&a) || NOISE_PREFIXES.iter().any(|p| a.starts_with(p)) {
            continue;
        }
        if NOISE_WITH_VALUE.contains(&a) {
            let takes = a != "--color"
                || args
                    .get(i)
                    .is_some_and(|v| matches!(v.as_str(), "always" | "never" | "auto"));
            if takes {
                i += 1;
            }
            continue;
        }
        if a == "--port" || a == "-port" {
            out.push(a.to_string());
            if i < args.len() {
                out.push("<port>".into());
                i += 1;
            }
            continue;
        }
        if a.starts_with("--port=") {
            out.push("--port=<port>".into());
            continue;
        }
        out.push(normalize_word(a, roots));
    }
    out
}

/// The workload a command line runs, or None when it is no build or test.
///
/// The key keeps the program, its subcommand and its target selectors
/// (`-p prism-worker`, `-m android`, `.#x`, a test filter) and drops what
/// varies between runs of the same work: environment assignments, wrappers
/// (`time`, `timeout 600`, `nix develop -c`, `bash -c`), redirections,
/// output filters after a pipe, flags that change only the output, and
/// in what is left the worktree path (`roots`: the thread's worktree and
/// project root; paths in it become relative), temp paths, home
/// directories, hashes, UUIDs, ports and timestamps. A `cd` into a
/// directory of the worktree stays (`cd worker && cargo test`). Several
/// builds or tests joined by `&&` or `;` are one workload.
pub fn normalize_command(command: &str, roots: &[&str]) -> Option<Workload> {
    let mut parts: Vec<String> = Vec::new();
    let mut kind = None;
    let mut cwd = String::new();
    let mut emitted_cwd = String::new();
    collect(
        command,
        roots,
        0,
        &mut parts,
        &mut kind,
        &mut cwd,
        &mut emitted_cwd,
    );
    Some(Workload {
        kind: kind?,
        key: parts.join(" && "),
    })
}

fn collect(
    command: &str,
    roots: &[&str],
    depth: u8,
    parts: &mut Vec<String>,
    kind: &mut Option<Kind>,
    cwd: &mut String,
    emitted_cwd: &mut String,
) {
    for words in simple_commands(tokenize(command)) {
        let words = match unwrap(&words) {
            Ok(w) => w,
            Err(inner) => {
                if depth < 2 {
                    collect(&inner, roots, depth + 1, parts, kind, cwd, emitted_cwd);
                }
                continue;
            }
        };
        let Some((program, args)) = words.split_first() else {
            continue;
        };
        if matches!(program.as_str(), "cd" | "pushd") {
            let dir = args
                .first()
                .map(|d| normalize_word(d, roots))
                .unwrap_or_default();
            let dir = dir.trim_end_matches('/').trim_start_matches("./");
            *cwd = if dir.is_empty() || dir == "." || dir == "-" || dir == "~" {
                String::new()
            } else if dir.starts_with('/') || dir.starts_with('~') || cwd.is_empty() {
                dir.to_string()
            } else {
                format!("{cwd}/{dir}")
            };
            continue;
        }
        let Some(k) = classify(program, args) else {
            continue;
        };
        *kind = match (*kind, k) {
            (Some(Kind::Test), _) | (_, Kind::Test) => Some(Kind::Test),
            _ => Some(Kind::Build),
        };
        if cwd != emitted_cwd {
            parts.push(format!("cd {}", quote(cwd)));
            emitted_cwd.clone_from(cwd);
        }
        let mut key = vec![normalize_program(program, roots)];
        key.extend(normalize_args(args, roots).iter().map(|a| quote(a)));
        parts.push(key.join(" "));
    }
}

/// A repository URL as `host/owner/name`, lower case, as T3's
/// `repositoryIdentity.canonicalKey` names it: `git@github.com:BierDav/prism.git`
/// and `https://github.com/BierDav/prism` are both `github.com/bierdav/prism`.
pub fn normalize_repository(url: &str) -> String {
    let mut s = url.trim();
    for scheme in ["https://", "http://", "ssh://", "git://", "git+ssh://"] {
        if let Some(rest) = s.strip_prefix(scheme) {
            s = rest;
            break;
        }
    }
    let s = s.rsplit_once('@').map_or(s, |(_, host)| host);
    // scp-like `host:owner/name`; a port (`host:22/…`) goes too.
    let s = match s.split_once(':') {
        Some((host, rest)) if !host.contains('/') => {
            let rest = rest.trim_start_matches(|c: char| c.is_ascii_digit());
            format!("{host}/{}", rest.trim_start_matches('/'))
        }
        _ => s.to_string(),
    };
    s.trim_end_matches('/')
        .trim_end_matches(".git")
        .to_ascii_lowercase()
}

// ---------------------------------------------------------------------------
// T3 activity

fn null_default<'de, D, T>(d: D) -> Result<T, D::Error>
where
    D: serde::Deserializer<'de>,
    T: Default + Deserialize<'de>,
{
    Ok(Option::<T>::deserialize(d)?.unwrap_or_default())
}

/// One item of `t3_thread_read`'s `activity` view.
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ActivityItem {
    #[serde(default)]
    pub position: i64,
    #[serde(default, deserialize_with = "null_default")]
    pub item_id: String,
    #[serde(default, deserialize_with = "null_default")]
    pub run_id: String,
    #[serde(default, rename = "type", deserialize_with = "null_default")]
    pub kind: String,
    #[serde(default, deserialize_with = "null_default")]
    pub status: String,
    #[serde(default, deserialize_with = "null_default")]
    pub text: String,
    #[serde(default, deserialize_with = "null_default")]
    pub updated_at: String,
}

/// One of `recentRuns`: a turn.
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ActivityRun {
    #[serde(default, deserialize_with = "null_default")]
    pub run_id: String,
    #[serde(default, deserialize_with = "null_default")]
    pub status: String,
    #[serde(default, deserialize_with = "null_default")]
    pub model: String,
    #[serde(default, deserialize_with = "null_default")]
    pub started_at: String,
    #[serde(default, deserialize_with = "null_default")]
    pub completed_at: String,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ActivityThread {
    #[serde(default, deserialize_with = "null_default")]
    pub thread_id: String,
    #[serde(default, deserialize_with = "null_default")]
    pub project_id: String,
    #[serde(default, deserialize_with = "null_default")]
    pub worktree_path: String,
}

/// A page of `t3_thread_read` with `view: "activity"`.
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ActivityPage {
    #[serde(default, deserialize_with = "null_default")]
    pub thread: ActivityThread,
    #[serde(default, deserialize_with = "null_default")]
    pub recent_runs: Vec<ActivityRun>,
    #[serde(default, deserialize_with = "null_default")]
    pub items: Vec<ActivityItem>,
    #[serde(default)]
    pub has_more: bool,
}

/// A workload seen in a thread's activity, before the host's load and
/// repository are added.
#[derive(Clone, Debug, PartialEq)]
pub struct Observed {
    /// The command item's id, or the run's id for a turn.
    pub item_id: String,
    pub kind: Kind,
    pub key: String,
    pub model: String,
    /// Unix seconds, millisecond precision.
    pub started_at: f64,
    pub ended_at: f64,
    /// The start is the end of the item before it ([`advance`]).
    pub start_estimated: bool,
    pub exit_code: Option<i32>,
    pub succeeded: bool,
}

/// How far a host has read one thread's activity.
#[derive(Clone, Debug, Default)]
pub struct ThreadCursor {
    /// The last position read (None: not read yet).
    pub after: Option<i64>,
    /// When the last few items read ended, newest last.
    recent_ends: VecDeque<f64>,
    /// The turns recorded.
    turns: HashSet<String>,
    /// The thread's `updatedAt` when it was last read.
    pub read_updated_at: String,
    /// When a listing last named it.
    pub last_listed: i64,
}

/// How many item ends [`ThreadCursor`] keeps to find a command's start.
const RECENT_ENDS: usize = 8;

fn parse_ts(text: &str) -> Option<f64> {
    DateTime::parse_from_rfc3339(text)
        .ok()
        .map(|t| t.timestamp_millis() as f64 / 1000.0)
}

/// An item that will not change any more.
fn is_final(status: &str) -> bool {
    matches!(
        status,
        "completed" | "failed" | "interrupted" | "cancelled" | "canceled" | "declined" | "error"
    )
}

/// The exit code a command's output reports (`Exit code 1`, `exit code: 2`).
fn exit_code_in(text: &str) -> Option<i32> {
    static RE: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"(?i)exit code:?\s*(-?\d+)").expect("regex"));
    RE.captures_iter(text)
        .last()
        .and_then(|c| c[1].parse().ok())
}

/// The workloads in `page` that `cursor` hasn't seen, advancing it.
///
/// Commands are read in order and only once they are final; reading stops
/// at a command still running, to read it again next time. A command's
/// start is the latest end among the items before it that ended before it
/// did, never before its turn started; a command with neither (the first
/// item of a first read) is left out. Turns are recorded once each.
pub fn advance(cursor: &mut ThreadCursor, page: &ActivityPage, roots: &[&str]) -> Vec<Observed> {
    let mut out = Vec::new();
    let run_starts: HashMap<&str, f64> = page
        .recent_runs
        .iter()
        .filter_map(|r| Some((r.run_id.as_str(), parse_ts(&r.started_at)?)))
        .collect();
    let mut items: Vec<&ActivityItem> = page.items.iter().collect();
    items.sort_by_key(|i| i.position);
    for item in items {
        if cursor.after.is_some_and(|after| item.position <= after) {
            continue;
        }
        let ended = parse_ts(&item.updated_at);
        if item.kind == "command_execution" {
            if !is_final(&item.status) {
                break;
            }
            if let Some(end) = ended
                && let Some(o) = observe_command(item, end, cursor, &run_starts, roots)
            {
                out.push(o);
            }
        }
        cursor.after = Some(item.position);
        if let Some(end) = ended {
            cursor.recent_ends.push_back(end);
            if cursor.recent_ends.len() > RECENT_ENDS {
                cursor.recent_ends.pop_front();
            }
        }
    }
    for run in &page.recent_runs {
        if !matches!(run.status.as_str(), "completed" | "failed")
            || cursor.turns.contains(&run.run_id)
        {
            continue;
        }
        let (Some(start), Some(end)) = (parse_ts(&run.started_at), parse_ts(&run.completed_at))
        else {
            continue;
        };
        cursor.turns.insert(run.run_id.clone());
        if end < start {
            continue;
        }
        out.push(Observed {
            item_id: run.run_id.clone(),
            kind: Kind::Turn,
            key: TURN_KEY.into(),
            model: run.model.clone(),
            started_at: start,
            ended_at: end,
            start_estimated: false,
            exit_code: None,
            succeeded: run.status == "completed",
        });
    }
    out
}

fn observe_command(
    item: &ActivityItem,
    end: f64,
    cursor: &ThreadCursor,
    run_starts: &HashMap<&str, f64>,
    roots: &[&str],
) -> Option<Observed> {
    if !matches!(item.status.as_str(), "completed" | "failed") {
        return None;
    }
    let (first, output) = item.text.split_once('\n').unwrap_or((&item.text, ""));
    let line = first.strip_prefix("$ ")?;
    if output.contains("running in background with ID") {
        return None;
    }
    let workload = normalize_command(line, roots)?;
    let before = cursor
        .recent_ends
        .iter()
        .copied()
        .filter(|t| *t <= end)
        .fold(None, |m: Option<f64>, t| Some(m.map_or(t, |m| m.max(t))));
    let run_start = run_starts.get(item.run_id.as_str()).copied();
    let start = match (before, run_start) {
        (Some(b), Some(r)) => b.max(r),
        (Some(b), None) => b,
        (None, Some(r)) => r,
        (None, None) => return None,
    };
    if start > end {
        return None;
    }
    let exit_code = exit_code_in(output).or((item.status == "completed").then_some(0));
    Some(Observed {
        item_id: item.item_id.clone(),
        kind: workload.kind,
        key: workload.key,
        model: String::new(),
        started_at: start,
        ended_at: end,
        start_estimated: true,
        exit_code,
        succeeded: item.status == "completed",
    })
}

// ---------------------------------------------------------------------------
// Records

fn datetime_ms(secs: f64) -> String {
    DateTime::from_timestamp_millis((secs * 1000.0).round() as i64)
        .map(|t| t.format("%Y-%m-%d %H:%M:%S%.3f").to_string())
        .unwrap_or_default()
}

/// One row of `observability.prism_workloads`.
#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct WorkloadRecord {
    pub host: String,
    pub thread_id: String,
    pub item_id: String,
    pub repository: String,
    pub kind: Kind,
    pub workload_key: String,
    pub model: String,
    pub started_at: String,
    pub ended_at: String,
    pub wall_seconds: f64,
    /// Not available from T3's activity: always None for now.
    pub cpu_seconds: Option<f64>,
    pub start_estimated: bool,
    pub exit_code: Option<i32>,
    pub succeeded: bool,
    /// The host's load while it ran ([`LoadHistory::during`]).
    pub load_samples: u32,
    pub load_cpus: u32,
    pub load_cpu_busy: Option<f64>,
    pub load_avg1: Option<f64>,
    pub load_memory_used: Option<f64>,
    pub load_running_threads: Option<u32>,
    pub recorded_at: String,
}

impl WorkloadRecord {
    pub fn new(
        host: &str,
        thread_id: &str,
        repository: &str,
        o: &Observed,
        load: &LoadSummary,
        now: i64,
    ) -> Self {
        Self {
            host: host.into(),
            thread_id: thread_id.into(),
            item_id: o.item_id.clone(),
            repository: repository.into(),
            kind: o.kind,
            workload_key: o.key.clone(),
            model: o.model.clone(),
            started_at: datetime_ms(o.started_at),
            ended_at: datetime_ms(o.ended_at),
            wall_seconds: ((o.ended_at - o.started_at) * 1000.0).round() / 1000.0,
            cpu_seconds: None,
            start_estimated: o.start_estimated,
            exit_code: o.exit_code,
            succeeded: o.succeeded,
            load_samples: load.samples,
            load_cpus: load.cpus,
            load_cpu_busy: load.cpu_busy,
            load_avg1: load.load_avg1,
            load_memory_used: load.memory_used,
            load_running_threads: load.running_threads,
            recorded_at: datetime_ms(now as f64),
        }
    }
}

/// One row of `observability.prism_host_load`.
pub fn load_row(host: &str, load: &HostLoad) -> Value {
    json!({
        "at": datetime_ms(load.at as f64),
        "host": host,
        "cpus": load.cpus,
        "cpu_busy": load.cpu_busy,
        "load_avg1": load.load_avg1,
        "memory_total_bytes": load.memory_total_bytes,
        "memory_used_bytes": load.memory_used_bytes,
        "running_threads": load.running_threads,
        "running_spaces": load.running_spaces,
    })
}

/// Writes workload and load rows to ClickHouse, best effort, as the run
/// records do.
pub struct WorkloadLog {
    url: String,
    user: String,
    password: String,
    http: reqwest::Client,
}

impl WorkloadLog {
    /// None when `run_records_url` is not configured.
    pub fn from_config(cfg: &Config, secrets: &Secrets) -> Option<Arc<Self>> {
        let url = cfg.run_records_url.trim_end_matches('/');
        if url.is_empty() {
            return None;
        }
        let http = reqwest::Client::builder()
            .timeout(Duration::from_secs(10))
            .connect_timeout(Duration::from_secs(3))
            .build()
            .ok()?;
        Some(Arc::new(Self {
            url: url.to_string(),
            user: cfg.telemetry_user.clone(),
            password: secrets(crate::telemetry::PASSWORD_SECRET).unwrap_or_default(),
            http,
        }))
    }

    pub fn workloads(self: &Arc<Self>, records: &[WorkloadRecord]) {
        let rows: Vec<String> = records
            .iter()
            .filter_map(|r| serde_json::to_string(r).ok())
            .collect();
        self.send(WORKLOADS_TABLE, rows);
    }

    pub fn load(self: &Arc<Self>, host: &str, load: &HostLoad) {
        self.send(LOAD_TABLE, vec![load_row(host, load).to_string()]);
    }

    fn send(self: &Arc<Self>, table: &'static str, rows: Vec<String>) {
        if rows.is_empty() {
            return;
        }
        let this = Arc::clone(self);
        tokio::spawn(async move {
            let body: String = rows.iter().map(|r| format!("{r}\n")).collect();
            let result = this
                .http
                .post(&this.url)
                .query(&[("query", format!("INSERT INTO {table} FORMAT JSONEachRow"))])
                .basic_auth(&this.user, Some(&this.password))
                .body(body)
                .send()
                .await;
            match result {
                Ok(resp) if resp.status().is_success() => {}
                Ok(resp) => {
                    let status = resp.status();
                    let text = resp.text().await.unwrap_or_default();
                    eprintln!(
                        "prism-worker: writing {table} failed: {status}: {}",
                        text.chars().take(200).collect::<String>()
                    );
                }
                Err(err) => eprintln!("prism-worker: writing {table} failed: {err}"),
            }
        });
    }
}

// ---------------------------------------------------------------------------
// Harvesting

/// Threads a listing no longer names are forgotten after this long.
const FORGET_SECS: i64 = 60 * 60;
/// A thread that ended this recently is read once more for its last items.
const ENDED_RECENT_SECS: i64 = 10 * 60;
/// The project catalogue is read again after this long.
const PROJECTS_EVERY_SECS: i64 = 5 * 60;
/// Pages read per thread per round.
const MAX_PAGES: usize = 5;

/// A T3 project's repository and where its checkout is.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct ProjectInfo {
    pub repository: String,
    pub root: String,
}

/// `t3_project_list`'s projects by id: T3's canonical repository key
/// (`repositoryIdentity.canonicalKey`), else the project's title.
pub fn parse_projects(val: &Value) -> HashMap<String, ProjectInfo> {
    let mut out = HashMap::new();
    for p in val
        .get("projects")
        .and_then(Value::as_array)
        .into_iter()
        .flatten()
    {
        let Some(id) = p.get("id").and_then(Value::as_str) else {
            continue;
        };
        let identity = p.get("repositoryIdentity");
        let repository = identity
            .and_then(|i| i.get("canonicalKey"))
            .and_then(Value::as_str)
            .map(str::to_ascii_lowercase)
            .or_else(|| {
                identity
                    .and_then(|i| i.pointer("/locator/remoteUrl"))
                    .and_then(Value::as_str)
                    .map(normalize_repository)
            })
            .or_else(|| p.get("title").and_then(Value::as_str).map(str::to_string))
            .unwrap_or_default();
        let root = p
            .get("workspaceRoot")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_string();
        out.insert(id.to_string(), ProjectInfo { repository, root });
    }
    out
}

/// One host's reading of its own T3's activity, round after round.
#[derive(Default)]
pub struct Harvester {
    threads: HashMap<String, ThreadCursor>,
    projects: HashMap<String, ProjectInfo>,
    projects_at: Option<i64>,
}

/// What one round found.
#[derive(Debug, Default)]
pub struct Round {
    pub records: Vec<WorkloadRecord>,
    /// Threads running on the T3 now (None: it didn't answer).
    pub running_threads: Option<u32>,
}

/// A thread status that uses the host now.
fn running(status: &str) -> bool {
    matches!(status, "preparing" | "starting" | "running")
}

impl Harvester {
    /// Reads the activity of every thread on `machine`'s T3 that changed
    /// since the last round, and returns the workloads that ended, with the
    /// host's load while they ran from `history`.
    pub async fn round(
        &mut self,
        t3: &T3Hub,
        machine: &str,
        spaces: &[rocky_prism::SpaceRow],
        history: &LoadHistory,
        now: i64,
    ) -> Round {
        let mut round = Round::default();
        let active = crate::threads::list_active_on(t3, machine).await;
        let Some(active) = active.into_iter().next().and_then(|s| s.threads) else {
            return round;
        };
        round.running_threads = Some(active.iter().filter(|t| running(&t.status)).count() as u32);
        let ended = crate::threads::list_ended_on(t3, machine, 50)
            .await
            .unwrap_or_default();
        if self
            .projects_at
            .is_none_or(|at| now - at >= PROJECTS_EVERY_SECS)
            && let Ok(val) = t3.call(machine, "", "t3_project_list", json!({})).await
        {
            self.projects = parse_projects(&val);
            self.projects_at = Some(now);
        }

        // Every active thread, and the ended ones read before (for their
        // last items) or that ended lately; each only when it changed.
        let mut due: Vec<ListedThread> = Vec::new();
        let mut seen = HashSet::new();
        let listed = active
            .into_iter()
            .map(|t| (t, true))
            .chain(ended.into_iter().map(|t| (t, false)));
        for (t, is_active) in listed {
            if t.thread_id.is_empty() || !seen.insert(t.thread_id.clone()) {
                continue;
            }
            let recent = DateTime::parse_from_rfc3339(&t.updated_at)
                .is_ok_and(|at| now - at.timestamp() <= ENDED_RECENT_SECS);
            match self.threads.get_mut(&t.thread_id) {
                Some(c) => {
                    c.last_listed = now;
                    if c.read_updated_at == t.updated_at {
                        continue;
                    }
                }
                None if !is_active && !recent => continue,
                None => {}
            }
            due.push(t);
        }

        for t in due {
            let records = self
                .read_thread(t3, machine, &t, spaces, history, now)
                .await;
            round.records.extend(records);
        }
        self.threads
            .retain(|_, c| now - c.last_listed <= FORGET_SECS);
        round
    }

    async fn read_thread(
        &mut self,
        t3: &T3Hub,
        machine: &str,
        t: &ListedThread,
        spaces: &[rocky_prism::SpaceRow],
        history: &LoadHistory,
        now: i64,
    ) -> Vec<WorkloadRecord> {
        let mut cursor = self.threads.remove(&t.thread_id).unwrap_or_default();
        cursor.last_listed = now;
        let mut out = Vec::new();
        let mut complete = false;
        for _ in 0..MAX_PAGES {
            let mut args = json!({
                "threadId": t.thread_id,
                "view": "activity",
                "limit": 100,
                "maxCharsPerItem": 600,
            });
            if let Some(after) = cursor.after {
                args["afterPosition"] = json!(after);
            }
            let Ok(val) = t3.call(machine, "", "t3_thread_read", args).await else {
                break;
            };
            let page: ActivityPage = serde_json::from_value(val).unwrap_or_default();
            let project = self.projects.get(&page.thread.project_id);
            let space = spaces.iter().find(|s| {
                !s.work_path.is_empty()
                    && !page.thread.worktree_path.is_empty()
                    && (page.thread.worktree_path == s.work_path
                        || page
                            .thread
                            .worktree_path
                            .starts_with(&format!("{}/", s.work_path.trim_end_matches('/'))))
            });
            let repository = project
                .map(|p| p.repository.clone())
                .filter(|r| !r.is_empty())
                .or_else(|| space.map(|s| normalize_repository(&s.repo_url)))
                .unwrap_or_default();
            let mut roots: Vec<&str> = vec![page.thread.worktree_path.as_str()];
            if let Some(p) = project {
                roots.push(p.root.as_str());
            }
            if let Some(s) = space {
                roots.push(s.work_path.as_str());
            }
            let before = cursor.after;
            let first_read = before.is_none();
            for o in advance(&mut cursor, &page, &roots) {
                let load = history.during(o.started_at, o.ended_at);
                out.push(WorkloadRecord::new(
                    machine,
                    &t.thread_id,
                    &repository,
                    &o,
                    &load,
                    now,
                ));
            }
            // A first read takes the newest page only; later reads go on
            // while there is more and the cursor moves.
            if first_read || !page.has_more || cursor.after == before {
                complete = true;
                break;
            }
        }
        if complete {
            cursor.read_updated_at = t.updated_at.clone();
        }
        self.threads.insert(t.thread_id.clone(), cursor);
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const WT: &str = "/Users/dev/AgentWorktrees/prism/t3-a187b71a";

    fn key(cmd: &str) -> Option<(Kind, String)> {
        normalize_command(cmd, &[WT]).map(|w| (w.kind, w.key))
    }

    fn k(cmd: &str) -> String {
        key(cmd).map(|(_, k)| k).unwrap_or_else(|| "<none>".into())
    }

    #[test]
    fn keeps_subcommands_and_target_selectors() {
        assert_eq!(
            key("cargo test -p prism-worker"),
            Some((Kind::Test, "cargo test -p prism-worker".into()))
        );
        assert_eq!(
            key("./kotlin test -m android"),
            Some((Kind::Test, "./kotlin test -m android".into()))
        );
        assert_eq!(
            key("nix build .#prism-worker"),
            Some((Kind::Build, "nix build .#prism-worker".into()))
        );
        assert_eq!(
            k("cargo test -p prism-worker -- workloads::tests --test-threads 1"),
            "cargo test -p prism-worker -- workloads::tests --test-threads 1"
        );
        assert_eq!(
            k("cargo build --release --features scripts"),
            "cargo build --release --features scripts"
        );
        assert_eq!(key("cargo clippy --workspace").unwrap().0, Kind::Build);
        assert_eq!(key("nix flake check").unwrap().0, Kind::Test);
        assert_eq!(
            key("xcodebuild -scheme Prism -destination 'platform=macOS' test").unwrap(),
            (
                Kind::Test,
                "xcodebuild -scheme Prism -destination platform=macOS test".into()
            )
        );
        assert_eq!(key("./gradlew :app:assembleDebug").unwrap().0, Kind::Build);
        assert_eq!(
            key("pnpm --filter web run test:unit").unwrap().0,
            Kind::Test
        );
        assert_eq!(key("bun run build").unwrap().0, Kind::Build);
        assert_eq!(key("python3 -m pytest tests/").unwrap().0, Kind::Test);
        assert_eq!(key("go test ./...").unwrap().0, Kind::Test);
        assert_eq!(key("make -j8").unwrap(), (Kind::Build, "make -j8".into()));
    }

    #[test]
    fn other_commands_are_no_workload() {
        for cmd in [
            "git status",
            "ls -la worker/src",
            "cargo run -p prism-worker -- host",
            "cargo fmt --all",
            "nix develop",
            "npm install",
            "grep -rn cargo .",
            "Preparing workspace",
            "",
        ] {
            assert_eq!(key(cmd), None, "{cmd}");
        }
    }

    #[test]
    fn drops_wrappers_environment_redirections_and_output_filters() {
        assert_eq!(
            k("RUST_LOG=debug CARGO_INCREMENTAL=0 time cargo test -p prism-worker 2>&1 | tail -50"),
            "cargo test -p prism-worker"
        );
        assert_eq!(
            k("timeout 600 cargo test -p rocky-prism > /tmp/out.log 2>&1"),
            "cargo test -p rocky-prism"
        );
        assert_eq!(
            k("nix develop .#ci -c cargo build --locked"),
            "cargo build --locked"
        );
        assert_eq!(
            k("nix shell nixpkgs#protobuf -c cargo build"),
            "cargo build"
        );
        assert_eq!(k("bash -lc 'cargo test -q --color=always'"), "cargo test");
        assert_eq!(
            k("env -u FOO BAR=1 cargo check --message-format json"),
            "cargo check"
        );
        assert_eq!(k("nix build .#x -L --show-trace"), "nix build .#x");
        assert_eq!(
            k("/nix/store/0123456789abcdfghijklmnpqrsvwxyz-cargo/bin/cargo build"),
            "cargo build"
        );
    }

    #[test]
    fn worktree_paths_become_relative_and_cd_stays() {
        assert_eq!(
            k(&format!("cd {WT} && cargo test -p prism-worker")),
            "cargo test -p prism-worker"
        );
        assert_eq!(
            k(&format!("cd {WT}/worker && cargo test")),
            "cd worker && cargo test"
        );
        assert_eq!(
            k(&format!(
                "cargo test --manifest-path {WT}/worker/Cargo.toml"
            )),
            "cargo test --manifest-path worker/Cargo.toml"
        );
        assert_eq!(
            k(&format!("{WT}/kotlin test -m android")),
            "./kotlin test -m android"
        );
        // Two hosts, two worktrees, one key.
        assert_eq!(
            normalize_command("cd /work/space-1/worker && cargo test", &["/work/space-1"]),
            normalize_command(
                "cd /home/dev/AgentWorktrees/prism/t3-x/worker && cargo test",
                &["/home/dev/AgentWorktrees/prism/t3-x"]
            )
        );
        assert_eq!(
            k("cargo build && cargo test -p prism-worker"),
            "cargo build && cargo test -p prism-worker"
        );
        assert_eq!(key("cargo build && cargo test").unwrap().0, Kind::Test);
    }

    #[test]
    fn strips_temp_paths_hashes_ports_and_timestamps() {
        assert_eq!(
            k("cargo test --target-dir /tmp/prism-build-8f3a2c"),
            "cargo test --target-dir <tmp>"
        );
        assert_eq!(
            k("cargo build --target-dir=/private/var/folders/xy/T/abc"),
            "cargo build --target-dir=<tmp>"
        );
        assert_eq!(
            k("cargo build --target-dir $TMPDIR/b"),
            "cargo build --target-dir <tmp>"
        );
        assert_eq!(
            k("nix build github:BierDav/prism/84959bd1a2#prism-worker"),
            "nix build github:BierDav/prism/<hash>#prism-worker"
        );
        assert_eq!(
            k("cargo test -p prism-worker -- --port 41873 run_2026-12-03T14:18:44Z"),
            "cargo test -p prism-worker -- --port <port> run_<time>"
        );
        assert_eq!(
            k("pnpm test -- --base-url http://localhost:5173/app"),
            "pnpm test -- --base-url http://localhost:<port>/app"
        );
        assert_eq!(
            k("cargo test -- --exact snapshot_1733234324"),
            "cargo test -- --exact snapshot_<time>"
        );
        assert_eq!(
            k("cargo test --config /Users/dev/.cargo/c.toml -p a"),
            "cargo test --config ~/.cargo/c.toml -p a"
        );
        assert_eq!(
            k("make test RUN=0b9c1d2e-1234-4abc-9def-0123456789ab"),
            "make test RUN=<id>"
        );
        // Words that only look like numbers stay.
        assert_eq!(
            k("cargo test -p prism-worker --jobs 8"),
            "cargo test -p prism-worker --jobs 8"
        );
    }

    #[test]
    fn tokenizer_handles_quotes_and_operators() {
        assert_eq!(
            simple_commands(tokenize(
                r#"echo "a && b" && cargo test 'x y'; ls|wc -l &> /dev/null"#
            )),
            vec![
                vec!["echo".to_string(), "a && b".into()],
                vec!["cargo".into(), "test".into(), "x y".into()],
                vec!["ls".into()],
            ]
        );
        assert_eq!(k("cargo test 'some filter'"), "cargo test 'some filter'");
        assert_eq!(k("cargo build # comment"), "cargo build");
    }

    #[test]
    fn repositories_normalize_like_t3() {
        for url in [
            "git@github.com:BierDav/prism.git",
            "https://github.com/BierDav/prism",
            "https://github.com/BierDav/prism.git/",
            "ssh://git@github.com:22/BierDav/prism.git",
        ] {
            assert_eq!(
                normalize_repository(url),
                "github.com/bierdav/prism",
                "{url}"
            );
        }
    }

    /// Activity as `t3_thread_read` (view `activity`) answers it, trimmed:
    /// a turn with reasoning, a failing test, a background build, an
    /// ordinary command, a test still running.
    fn sample() -> Value {
        json!({
            "thread": {
                "threadId": "thr-1",
                "projectId": "proj-1",
                "worktreePath": WT,
                "status": "running"
            },
            "recentRuns": [
                {"runId": "run-2", "status": "running", "model": "claude-x/opus",
                 "startedAt": "2026-12-03T14:20:00.000Z", "completedAt": null},
                {"runId": "run-1", "status": "completed", "model": "claude-x/opus",
                 "startedAt": "2026-12-03T14:17:51.932Z", "completedAt": "2026-12-03T14:19:30.000Z"}
            ],
            "items": [
                {"position": 0, "itemId": "msg-0", "runId": "run-1", "type": "user_message",
                 "status": "completed", "text": "Build it", "updatedAt": "2026-12-03T14:17:50.843Z"},
                {"position": 1, "itemId": "think-1", "runId": "run-1", "type": "reasoning",
                 "status": "completed", "text": "I'll test.", "updatedAt": "2026-12-03T14:18:42.401Z"},
                {"position": 2, "itemId": "toolu_test", "runId": "run-1", "type": "command_execution",
                 "status": "failed",
                 "text": format!("$ cd {WT} && cargo test -p prism-worker 2>&1 | tail -20\ntest result: FAILED\nError: Exit code 101"),
                 "updatedAt": "2026-12-03T14:19:12.401Z"},
                {"position": 3, "itemId": "toolu_bg", "runId": "run-1", "type": "command_execution",
                 "status": "completed",
                 "text": "$ cargo build --release\nCommand running in background with ID: b1",
                 "updatedAt": "2026-12-03T14:19:13.000Z"},
                {"position": 4, "itemId": "toolu_ls", "runId": "run-1", "type": "command_execution",
                 "status": "completed", "text": "$ ls\nCargo.toml", "updatedAt": "2026-12-03T14:19:14.000Z"},
                {"position": 5, "itemId": "toolu_build", "runId": "run-1", "type": "command_execution",
                 "status": "completed", "text": "$ nix build .#prism-worker\n", "updatedAt": "2026-12-03T14:19:29.500Z"},
                {"position": 6, "itemId": "think-2", "runId": "run-2", "type": "reasoning",
                 "status": "completed", "text": "Again.", "updatedAt": "2026-12-03T14:20:03.000Z"},
                {"position": 7, "itemId": "toolu_running", "runId": "run-2", "type": "command_execution",
                 "status": "running", "text": "$ cargo test", "updatedAt": "2026-12-03T14:20:04.000Z"}
            ],
            "nextPosition": 7,
            "hasMore": false
        })
    }

    #[test]
    fn records_from_sample_activity() {
        let page: ActivityPage = serde_json::from_value(sample()).unwrap();
        let mut cursor = ThreadCursor::default();
        let got = advance(&mut cursor, &page, &[WT]);
        assert_eq!(got.len(), 3, "{got:#?}");

        let test = &got[0];
        assert_eq!(test.item_id, "toolu_test");
        assert_eq!(test.kind, Kind::Test);
        assert_eq!(test.key, "cargo test -p prism-worker");
        // Started when the reasoning before it ended.
        assert!((test.ended_at - test.started_at - 30.0).abs() < 1e-6);
        assert!(test.start_estimated);
        assert_eq!(test.exit_code, Some(101));
        assert!(!test.succeeded);

        let build = &got[1];
        assert_eq!(build.key, "nix build .#prism-worker");
        assert_eq!(build.kind, Kind::Build);
        // Started when `ls` ended.
        assert!((build.ended_at - build.started_at - 15.5).abs() < 1e-6);
        assert_eq!(build.exit_code, Some(0));
        assert!(build.succeeded);

        let turn = &got[2];
        assert_eq!(turn.kind, Kind::Turn);
        assert_eq!(turn.key, TURN_KEY);
        assert_eq!(turn.item_id, "run-1");
        assert_eq!(turn.model, "claude-x/opus");
        assert!((turn.ended_at - turn.started_at - 98.068).abs() < 1e-6);
        assert!(!turn.start_estimated);

        // Stopped before the running test, to read it again.
        assert_eq!(cursor.after, Some(6));
        assert!(advance(&mut cursor, &page, &[WT]).is_empty());

        // The running test ends; run-2 completes.
        let mut later = sample();
        later["items"][7]["status"] = json!("completed");
        later["items"][7]["updatedAt"] = json!("2026-12-03T14:21:03.000Z");
        later["recentRuns"][0]["status"] = json!("completed");
        later["recentRuns"][0]["completedAt"] = json!("2026-12-03T14:21:10.000Z");
        let page: ActivityPage = serde_json::from_value(later).unwrap();
        let got = advance(&mut cursor, &page, &[WT]);
        assert_eq!(got.len(), 2);
        assert_eq!(got[0].key, "cargo test");
        assert!((got[0].ended_at - got[0].started_at - 60.0).abs() < 1e-6);
        assert_eq!(got[1].item_id, "run-2");
        assert_eq!(cursor.after, Some(7));
    }

    #[test]
    fn a_command_never_starts_before_its_turn_or_after_it_ended() {
        // The first item of a first read: only the turn's start bounds it.
        let page: ActivityPage = serde_json::from_value(json!({
            "recentRuns": [{"runId": "r", "status": "running", "startedAt": "2026-12-03T10:00:00Z"}],
            "items": [
                {"position": 40, "itemId": "a", "runId": "r", "type": "command_execution",
                 "status": "completed", "text": "$ cargo build", "updatedAt": "2026-12-03T10:00:20Z"},
                // Parallel: ended before the one above was listed.
                {"position": 41, "itemId": "b", "runId": "r", "type": "command_execution",
                 "status": "completed", "text": "$ cargo test", "updatedAt": "2026-12-03T10:00:05Z"}
            ]
        }))
        .unwrap();
        let got = advance(&mut ThreadCursor::default(), &page, &[]);
        assert_eq!(got.len(), 2);
        assert_eq!(got[0].ended_at - got[0].started_at, 20.0);
        // Not after its own end: the turn's start again.
        assert_eq!(got[1].ended_at - got[1].started_at, 5.0);

        // Without a turn start and no item before: left out.
        let page: ActivityPage = serde_json::from_value(json!({
            "items": [{"position": 9, "itemId": "a", "type": "command_execution",
                       "status": "completed", "text": "$ cargo build", "updatedAt": "2026-12-03T10:00:20Z"}]
        }))
        .unwrap();
        assert!(advance(&mut ThreadCursor::default(), &page, &[]).is_empty());
    }

    #[test]
    fn records_serialize_for_clickhouse() {
        let o = Observed {
            item_id: "toolu_1".into(),
            kind: Kind::Test,
            key: "cargo test -p prism-worker".into(),
            model: String::new(),
            started_at: 1_764_771_522.401,
            ended_at: 1_764_771_552.401,
            start_estimated: true,
            exit_code: Some(101),
            succeeded: false,
        };
        let load = LoadSummary {
            samples: 2,
            cpus: 10,
            cpu_busy: Some(0.5),
            load_avg1: Some(4.0),
            memory_used: Some(0.25),
            running_threads: Some(3),
        };
        let rec = WorkloadRecord::new(
            "demo-mb",
            "thr-1",
            "github.com/bierdav/prism",
            &o,
            &load,
            1_764_771_560,
        );
        let row: Value = serde_json::from_str(&serde_json::to_string(&rec).unwrap()).unwrap();
        assert_eq!(
            row,
            json!({
                "host": "demo-mb",
                "thread_id": "thr-1",
                "item_id": "toolu_1",
                "repository": "github.com/bierdav/prism",
                "kind": "test",
                "workload_key": "cargo test -p prism-worker",
                "model": "",
                "started_at": "2025-12-03 14:18:42.401",
                "ended_at": "2025-12-03 14:19:12.401",
                "wall_seconds": 30.0,
                "cpu_seconds": null,
                "start_estimated": true,
                "exit_code": 101,
                "succeeded": false,
                "load_samples": 2,
                "load_cpus": 10,
                "load_cpu_busy": 0.5,
                "load_avg1": 4.0,
                "load_memory_used": 0.25,
                "load_running_threads": 3,
                "recorded_at": "2025-12-03 14:19:20.000",
            })
        );
        let load = HostLoad {
            at: 1_764_771_560,
            cpus: 10,
            cpu_busy: 0.5,
            load_avg1: 4.0,
            memory_total_bytes: 32,
            memory_used_bytes: 8,
            running_threads: 3,
            running_spaces: 1,
        };
        assert_eq!(load_row("demo-mb", &load)["at"], "2025-12-03 14:19:20.000");
        assert_eq!(load_row("demo-mb", &load)["running_spaces"], 1);
    }

    #[test]
    fn projects_name_their_repository() {
        let p = parse_projects(&json!({"projects": [
            {"id": "a", "title": "landing", "workspaceRoot": "/w/a",
             "repositoryIdentity": {"canonicalKey": "gitea.example.org/example-team/Landing"}},
            {"id": "b", "title": "scratch", "workspaceRoot": "/w/b", "repositoryIdentity": null},
            {"id": "c", "title": "c", "repositoryIdentity": {"locator": {"remoteUrl": "git@github.com:BierDav/prism.git"}}}
        ]}));
        assert_eq!(
            p["a"],
            ProjectInfo {
                repository: "gitea.example.org/example-team/landing".into(),
                root: "/w/a".into()
            }
        );
        assert_eq!(p["b"].repository, "scratch");
        assert_eq!(p["c"].repository, "github.com/bierdav/prism");
    }

    #[tokio::test]
    async fn rows_reach_clickhouse() {
        use axum::{Router, extract::Query, routing::post};
        use std::collections::BTreeMap;
        let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel::<(String, String)>();
        let app = Router::new().route(
            "/",
            post(
                move |Query(q): Query<BTreeMap<String, String>>, body: String| {
                    let tx = tx.clone();
                    async move {
                        let _ = tx.send((q.get("query").cloned().unwrap_or_default(), body));
                        ""
                    }
                },
            ),
        );
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            let _ = axum::serve(listener, app).await;
        });
        let mut cfg = Config::parse("{}").unwrap();
        let secrets: Secrets = Arc::new(|_| Some("pw".into()));
        assert!(WorkloadLog::from_config(&cfg, &secrets).is_none());
        cfg.run_records_url = format!("http://{addr}/");
        let log = WorkloadLog::from_config(&cfg, &secrets).unwrap();
        log.load(
            "demo-tp",
            &HostLoad {
                at: 1,
                cpus: 4,
                ..HostLoad::default()
            },
        );
        let (query, body) = rx.recv().await.unwrap();
        assert_eq!(
            query,
            "INSERT INTO observability.prism_host_load FORMAT JSONEachRow"
        );
        assert!(body.contains("\"host\":\"demo-tp\""), "{body}");
        log.workloads(&[]);
        let page: ActivityPage = serde_json::from_value(sample()).unwrap();
        let obs = advance(&mut ThreadCursor::default(), &page, &[WT]);
        let recs: Vec<_> = obs
            .iter()
            .map(|o| WorkloadRecord::new("demo-tp", "thr-1", "r", o, &LoadSummary::default(), 2))
            .collect();
        log.workloads(&recs);
        let (query, body) = rx.recv().await.unwrap();
        assert_eq!(
            query,
            "INSERT INTO observability.prism_workloads FORMAT JSONEachRow"
        );
        assert_eq!(body.lines().count(), 3);
    }
}
