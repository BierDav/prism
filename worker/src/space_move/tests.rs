use super::package::{self, HarnessHomes, Receiver, claude_project_dir};
use super::*;
use crate::spaces::{SpaceLifecycle, SpacePolicy};
use rocky_prism::{NewSpace, SPACE_RUNNING};
use std::os::unix::fs::symlink;
use std::process::Command;

const KEY: &[u8] = b"test-event-key-0123456789abcdef!";
const SESSION: &str = "0b7c1d2e-session.jsonl";

fn git(dir: &Path, args: &[&str]) -> String {
    let out = Command::new("git")
        .arg("-C")
        .arg(dir)
        .args([
            "-c",
            "user.name=Test",
            "-c",
            "user.email=test@example.invalid",
            "-c",
            "commit.gpgsign=false",
            "-c",
            "core.hooksPath=/dev/null",
        ])
        .args(args)
        .output()
        .expect("git");
    assert!(
        out.status.success(),
        "git {args:?}: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    String::from_utf8_lossy(&out.stdout).trim().to_owned()
}

/// One machine's view: its work root and home under `tmp/<name>`.
struct Side {
    work: PathBuf,
    home: PathBuf,
}

impl Side {
    fn new(tmp: &Path, name: &str) -> Self {
        let side = Self {
            work: tmp.join(name).join("work"),
            home: tmp.join(name).join("home"),
        };
        std::fs::create_dir_all(&side.work).unwrap();
        std::fs::create_dir_all(&side.home).unwrap();
        side
    }

    fn homes(&self) -> HarnessHomes {
        HarnessHomes {
            home: Some(self.home.clone()),
            homes: vec![".claude".into()],
        }
    }

    fn receiver(&self) -> Receiver {
        Receiver {
            lifecycle: SpaceLifecycle::new(SpacePolicy::new(
                Some(self.home.clone()),
                self.work.clone(),
            )),
            homes: self.homes(),
            warm_devshell: false,
        }
    }

    fn row(&self) -> SpaceRow {
        SpaceRow {
            id: "sp-demo".into(),
            name: "demo".into(),
            host: "dev-a".into(),
            work_path: self.work.join("demo").display().to_string(),
            status: SPACE_RUNNING.into(),
            ..SpaceRow::default()
        }
    }

    fn session_dir(&self) -> PathBuf {
        self.home
            .join(".claude/projects")
            .join(claude_project_dir(&self.row().work_path))
    }
}

/// A remote with `main`, and the source Space cloned from it on branch
/// `feature` with: a commit of its own, an unstaged change to a text and a
/// binary file, a staged new file, untracked files (one a symlink inside
/// the Space), a symlink out, ignored files, and a Claude Code session.
fn source_space(tmp: &Path, src: &Side) -> PathBuf {
    let remote = tmp.join("remote.git");
    let seed = tmp.join("seed");
    std::fs::create_dir_all(&seed).unwrap();
    git(
        tmp,
        &[
            "init",
            "-q",
            "--bare",
            "-b",
            "main",
            remote.to_str().unwrap(),
        ],
    );
    git(&seed, &["init", "-q", "-b", "main"]);
    std::fs::write(seed.join("README.md"), "hello\n").unwrap();
    std::fs::write(seed.join("bin.dat"), [0u8, 1, 2, 3, 255]).unwrap();
    git(&seed, &["add", "."]);
    git(&seed, &["commit", "-q", "-m", "initial"]);
    git(
        &seed,
        &["remote", "add", "origin", remote.to_str().unwrap()],
    );
    git(&seed, &["push", "-q", "origin", "main"]);

    let wp = src.work.join("demo");
    git(
        tmp,
        &[
            "clone",
            "-q",
            remote.to_str().unwrap(),
            wp.to_str().unwrap(),
        ],
    );
    git(&wp, &["checkout", "-q", "-b", "feature"]);
    std::fs::write(wp.join(".gitignore"), "ignored.log\ntarget/\n").unwrap();
    std::fs::write(wp.join("feature.txt"), "a commit of its own\n").unwrap();
    git(&wp, &["add", "."]);
    git(&wp, &["commit", "-q", "-m", "feature"]);

    std::fs::write(wp.join("README.md"), "hello\nuncommitted line\n").unwrap();
    std::fs::write(wp.join("bin.dat"), [9u8, 0, 8, 0, 7]).unwrap();
    std::fs::write(wp.join("staged.txt"), "staged, never committed\n").unwrap();
    git(&wp, &["add", "staged.txt"]);
    std::fs::create_dir_all(wp.join("notes")).unwrap();
    std::fs::write(wp.join("notes/todo.txt"), "untracked\n").unwrap();
    symlink("notes/todo.txt", wp.join("link-in")).unwrap();
    symlink("/etc/hosts", wp.join("link-out")).unwrap();
    std::fs::write(wp.join("ignored.log"), "ignored\n").unwrap();
    std::fs::create_dir_all(wp.join("target")).unwrap();
    std::fs::write(wp.join("target/build.bin"), "ignored\n").unwrap();

    std::fs::create_dir_all(src.session_dir()).unwrap();
    std::fs::write(src.session_dir().join(SESSION), "{\"type\":\"user\"}\n").unwrap();
    wp
}

fn pack_to(src: &Side, tmp: &Path) -> (PathBuf, PackReport) {
    let scratch = tmp.join("pack-scratch");
    std::fs::create_dir_all(&scratch).unwrap();
    let out = tmp.join("package.tar");
    let report = package::pack(&src.row(), &src.homes(), &scratch, &out).expect("pack");
    (out, report)
}

fn unpack_scratch(tmp: &Path) -> PathBuf {
    let scratch = tmp.join(format!("unpack-scratch-{}", nonce()));
    std::fs::create_dir_all(&scratch).unwrap();
    scratch
}

#[test]
fn round_trip_carries_commits_changes_and_untracked_files_but_not_ignored_ones() {
    let tmp = tempfile::tempdir().unwrap();
    let (src, dst) = (Side::new(tmp.path(), "src"), Side::new(tmp.path(), "dst"));
    let src_wp = source_space(tmp.path(), &src);
    let head = git(&src_wp, &["rev-parse", "HEAD"]);

    let (pkg, carried) = pack_to(&src, tmp.path());
    assert!(carried.git);
    assert_eq!(carried.commits, 1);
    assert!(carried.patch_bytes > 0);
    assert_eq!(carried.untracked_files, 2, "notes/todo.txt and link-in");
    assert_eq!(carried.sessions, 1);
    assert!(
        carried.skipped.iter().any(|s| s.starts_with("link-out")),
        "{:?}",
        carried.skipped
    );

    let received = package::unpack(
        &dst.receiver(),
        &dst.row(),
        &pkg,
        &unpack_scratch(tmp.path()),
    )
    .expect("unpack");
    let wp = dst.work.join("demo");
    assert_eq!(received.untracked_entries, 2);
    assert_eq!(received.sessions, 1);
    assert!(received.patched_files >= 3);

    // The commit and branch.
    assert_eq!(git(&wp, &["rev-parse", "HEAD"]), head);
    assert_eq!(git(&wp, &["rev-parse", "--abbrev-ref", "HEAD"]), "feature");
    assert_eq!(
        std::fs::read_to_string(wp.join("feature.txt")).unwrap(),
        "a commit of its own\n"
    );
    // The uncommitted changes, binary included (unstaged on the target).
    assert_eq!(
        std::fs::read_to_string(wp.join("README.md")).unwrap(),
        "hello\nuncommitted line\n"
    );
    assert_eq!(
        std::fs::read(wp.join("bin.dat")).unwrap(),
        [9u8, 0, 8, 0, 7]
    );
    assert_eq!(
        std::fs::read_to_string(wp.join("staged.txt")).unwrap(),
        "staged, never committed\n"
    );
    // Untracked files and the symlink inside the Space.
    assert_eq!(
        std::fs::read_to_string(wp.join("notes/todo.txt")).unwrap(),
        "untracked\n"
    );
    assert_eq!(
        std::fs::read_link(wp.join("link-in")).unwrap(),
        Path::new("notes/todo.txt")
    );
    // Not carried: ignored files, the symlink out.
    assert!(!wp.join("ignored.log").exists());
    assert!(!wp.join("target").exists());
    assert!(std::fs::symlink_metadata(wp.join("link-out")).is_err());
    // The session, under the target's home for the same working directory.
    assert_eq!(
        std::fs::read_to_string(dst.session_dir().join(SESSION)).unwrap(),
        "{\"type\":\"user\"}\n"
    );
    // The remote is still origin, and the scratch ref is gone.
    assert!(git(&wp, &["remote", "get-url", "origin"]).ends_with("remote.git"));
    assert!(git(&wp, &["for-each-ref", "refs/prism-move"]).is_empty());
}

#[test]
fn round_trip_without_commits_of_its_own_and_without_git() {
    let tmp = tempfile::tempdir().unwrap();
    let (src, dst) = (Side::new(tmp.path(), "src"), Side::new(tmp.path(), "dst"));
    let src_wp = source_space(tmp.path(), &src);
    // Back on origin/main: no bundle, only a change and an untracked file.
    git(&src_wp, &["checkout", "-q", "-f", "main"]);
    std::fs::write(src_wp.join("README.md"), "changed on main\n").unwrap();
    let (pkg, carried) = pack_to(&src, tmp.path());
    assert_eq!(carried.commits, 0);
    package::unpack(
        &dst.receiver(),
        &dst.row(),
        &pkg,
        &unpack_scratch(tmp.path()),
    )
    .expect("unpack");
    let wp = dst.work.join("demo");
    assert_eq!(git(&wp, &["rev-parse", "--abbrev-ref", "HEAD"]), "main");
    assert_eq!(
        std::fs::read_to_string(wp.join("README.md")).unwrap(),
        "changed on main\n"
    );
    assert!(wp.join("notes/todo.txt").exists());

    // A Space that isn't a Git worktree moves as plain files.
    let tmp2 = tempfile::tempdir().unwrap();
    let (src, dst) = (Side::new(tmp2.path(), "src"), Side::new(tmp2.path(), "dst"));
    let plain = src.work.join("demo");
    std::fs::create_dir_all(plain.join("sub")).unwrap();
    std::fs::write(plain.join("sub/a.txt"), "a\n").unwrap();
    let (pkg, carried) = pack_to(&src, tmp2.path());
    assert!(!carried.git);
    package::unpack(
        &dst.receiver(),
        &dst.row(),
        &pkg,
        &unpack_scratch(tmp2.path()),
    )
    .expect("unpack");
    assert_eq!(
        std::fs::read_to_string(dst.work.join("demo/sub/a.txt")).unwrap(),
        "a\n"
    );
}

/// An archive entry with any name, link name and type: `tar::Builder`
/// refuses `..` and absolute names, a hostile source doesn't.
fn raw_entry(
    tar: &mut tar::Builder<std::fs::File>,
    name: &str,
    kind: tar::EntryType,
    link: &str,
    data: &[u8],
) {
    let mut header = tar::Header::new_old();
    {
        let old = header.as_old_mut();
        old.name[..name.len()].copy_from_slice(name.as_bytes());
        old.linkname[..link.len()].copy_from_slice(link.as_bytes());
    }
    header.set_entry_type(kind);
    header.set_mode(if kind == tar::EntryType::Directory {
        0o755
    } else {
        0o644
    });
    header.set_size(data.len() as u64);
    header.set_cksum();
    tar.append(&header, data).unwrap();
}

#[test]
fn untracked_entries_that_escape_the_space_are_rejected() {
    use tar::EntryType::{Directory, Link, Regular, Symlink};
    let tmp = tempfile::tempdir().unwrap();
    let dst = Side::new(tmp.path(), "dst");
    let outside = tmp.path().join("outside");
    std::fs::create_dir_all(&outside).unwrap();
    let policy = dst.receiver().lifecycle.policy;

    let cases: &[(&str, tar::EntryType, &str)] = &[
        ("../escape.txt", Regular, ""),
        ("sub/../../escape.txt", Regular, ""),
        ("/tmp/prism-absolute-escape.txt", Regular, ""),
        ("out", Symlink, "../../outside"),
        ("abs", Symlink, "/etc"),
        (".git/hooks/post-checkout", Regular, ""),
        ("prism-root.key", Regular, ""),
        ("hard", Link, "README.md"),
        ("docs/x.txt", Regular, ""),
    ];
    for (i, (name, kind, link)) in cases.iter().enumerate() {
        let wp = dst.work.join(format!("case{i}"));
        std::fs::create_dir_all(&wp).unwrap();
        // A symlink already in the Space that leads out (a tracked one).
        symlink(&outside, wp.join("docs")).unwrap();
        let archive = tmp.path().join(format!("case{i}.tar"));
        let mut tar = tar::Builder::new(std::fs::File::create(&archive).unwrap());
        raw_entry(&mut tar, "fine.txt", Regular, "", b"ok");
        raw_entry(&mut tar, name, *kind, link, b"payload");
        tar.into_inner().unwrap();

        let err = package::unpack_untracked(&policy, &wp, &archive)
            .expect_err(&format!("{name} must be rejected"));
        assert!(!err.is_empty());
        assert!(!tmp.path().join("dst/escape.txt").exists());
        assert!(!dst.work.join("escape.txt").exists());
        assert!(!Path::new("/tmp/prism-absolute-escape.txt").exists());
        assert!(
            !outside.join("x.txt").exists(),
            "{name} wrote out of the Space"
        );
    }

    // Symlinks that stay inside and directories are fine.
    let wp = dst.work.join("ok");
    std::fs::create_dir_all(&wp).unwrap();
    let archive = tmp.path().join("ok.tar");
    let mut tar = tar::Builder::new(std::fs::File::create(&archive).unwrap());
    raw_entry(&mut tar, "dir", Directory, "", b"");
    raw_entry(&mut tar, "dir/a.txt", Regular, "", b"a");
    raw_entry(&mut tar, "dir/up", Symlink, "../dir/a.txt", b"");
    tar.into_inner().unwrap();
    assert_eq!(
        package::unpack_untracked(&policy, &wp, &archive).unwrap(),
        3
    );
    assert_eq!(std::fs::read(wp.join("dir/up")).unwrap(), b"a");
}

#[test]
fn symlink_escape_rule() {
    use package::symlink_escapes;
    assert!(!symlink_escapes(Path::new("a"), Path::new("b")));
    assert!(!symlink_escapes(Path::new("x/a"), Path::new("../b")));
    assert!(symlink_escapes(Path::new("a"), Path::new("../b")));
    assert!(symlink_escapes(Path::new("x/a"), Path::new("../../b")));
    assert!(symlink_escapes(Path::new("a"), Path::new("/etc/passwd")));
    assert!(symlink_escapes(Path::new("a"), Path::new("")));
}

#[test]
fn numstat_paths_reads_renames() {
    let raw = b"1\t0\ta.txt\0-\t-\tbin.dat\x003\t1\t\0old.txt\0new.txt\0";
    assert_eq!(
        package::numstat_paths(raw),
        vec!["a.txt", "bin.dat", "old.txt", "new.txt"]
    );
}

#[test]
fn a_failed_unpack_removes_everything_it_wrote() {
    let tmp = tempfile::tempdir().unwrap();
    let (src, dst) = (Side::new(tmp.path(), "src"), Side::new(tmp.path(), "dst"));
    let src_wp = source_space(tmp.path(), &src);
    // The P8 denylist stops the target after it cloned and checked out.
    std::fs::write(src_wp.join("prism-root.key"), "not a key\n").unwrap();
    let (pkg, _) = pack_to(&src, tmp.path());
    let err = package::unpack(
        &dst.receiver(),
        &dst.row(),
        &pkg,
        &unpack_scratch(tmp.path()),
    )
    .expect_err("prism-root.key is denied");
    assert!(err.contains("P8"), "{err}");
    assert!(
        !dst.work.join("demo").exists(),
        "the partial copy is removed"
    );
    assert!(!dst.session_dir().join(SESSION).exists());

    // A path that exists already is never touched.
    std::fs::create_dir_all(dst.work.join("demo")).unwrap();
    std::fs::write(dst.work.join("demo/keep.txt"), "mine").unwrap();
    std::fs::remove_file(src_wp.join("prism-root.key")).unwrap();
    let (pkg, _) = pack_to(&src, tmp.path());
    let err = package::unpack(
        &dst.receiver(),
        &dst.row(),
        &pkg,
        &unpack_scratch(tmp.path()),
    )
    .expect_err("exists");
    assert!(err.contains("already exists"), "{err}");
    assert_eq!(
        std::fs::read(dst.work.join("demo/keep.txt")).unwrap(),
        b"mine"
    );
}

#[test]
fn a_local_remote_in_a_sibling_space_is_not_cloned() {
    let tmp = tempfile::tempdir().unwrap();
    let (src, dst) = (Side::new(tmp.path(), "src"), Side::new(tmp.path(), "dst"));
    let src_wp = source_space(tmp.path(), &src);
    // The Space's origin is another Space's repository on the target.
    let sibling = dst.work.join("other");
    let remote = tmp.path().join("remote.git");
    git(
        tmp.path(),
        &[
            "clone",
            "-q",
            "--bare",
            remote.to_str().unwrap(),
            sibling.to_str().unwrap(),
        ],
    );
    git(
        &src_wp,
        &["remote", "set-url", "origin", sibling.to_str().unwrap()],
    );
    let (pkg, _) = pack_to(&src, tmp.path());
    let err = package::unpack(
        &dst.receiver(),
        &dst.row(),
        &pkg,
        &unpack_scratch(tmp.path()),
    )
    .expect_err("a sibling Space is denied");
    assert!(err.contains("P8"), "{err}");
    assert!(!dst.work.join("demo").exists());
}

// ---------------------------------------------------------------------------
// The move over HTTP: dev-a (source) and dev-b (target) share one replica.
// ---------------------------------------------------------------------------

fn config() -> Arc<Config> {
    let mut cfg = Config::default();
    for (m, a) in [("dev-a", "100.64.0.1"), ("dev-b", "100.64.0.2")] {
        cfg.publish.machines.insert(m.into(), a.into());
    }
    Arc::new(cfg)
}

fn no_threads() -> ThreadCheck {
    Arc::new(|_| Box::pin(async { Ok(Vec::new()) }))
}

fn mover(
    machine: &str,
    side: &Side,
    data: &Path,
    threads: ThreadCheck,
    target: &str,
) -> Arc<SpaceMover> {
    let target = target.to_owned();
    let mut m = SpaceMover::new(
        machine,
        side.receiver(),
        data.join(machine).join("space-moves"),
        threads,
        Arc::new(move |_| Some(target.clone())),
    );
    m.row_wait = Duration::from_millis(500);
    Arc::new(m)
}

async fn serve(router: axum::Router) -> String {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(listener, router).await.unwrap();
    });
    format!("http://{addr}")
}

async fn shared_client(tmp: &Path) -> Arc<PrismClient> {
    let dir = tmp.join("replica");
    std::fs::create_dir_all(&dir).unwrap();
    Arc::new(
        PrismClient::open_or_create(dir.display().to_string(), None)
            .await
            .expect("replica"),
    )
}

async fn space_row(client: &PrismClient, side: &Side) {
    client
        .create_space(
            NewSpace {
                id: "sp-demo".into(),
                name: "demo".into(),
                host: "dev-a".into(),
                work_path: side.row().work_path,
                ..NewSpace::default()
            },
            100,
        )
        .await
        .unwrap();
    client
        .update_space_status("sp-demo", SPACE_RUNNING, 101)
        .await
        .unwrap();
    let app = crate::micro_apps::parse_micro_app_config(
        "prism-app.json",
        r#"{"name":"demo","kind":"http","port":47000,"auth":"owner","space_id":"sp-demo","card":{"title":"Demo"}}"#,
    )
    .unwrap();
    client.register_micro_app("dev-a", &app).await.unwrap();
}

fn now() -> i64 {
    chrono::Utc::now().timestamp()
}

/// A target whose real receive route fails after it started writing (P8
/// rejects a file it carries): the row goes back to dev-a and `running`,
/// the target's partial copy is removed, and the source keeps its worktree.
#[tokio::test]
async fn failed_move_returns_the_space_to_its_source() {
    let tmp = tempfile::tempdir().unwrap();
    let (src, dst) = (Side::new(tmp.path(), "src"), Side::new(tmp.path(), "dst"));
    let src_wp = source_space(tmp.path(), &src);
    std::fs::write(src_wp.join("prism-root.key"), "denied on the target\n").unwrap();
    let client = shared_client(tmp.path()).await;
    // The row names the target's path: both "hosts" share one filesystem
    // here, so the source packs from its own copy below.
    space_row(&client, &dst).await;

    let target_mover = mover("dev-b", &dst, tmp.path(), no_threads(), "");
    let state = AppState::new(Arc::clone(&client), Some(KEY.to_vec()))
        .with_node("dev-b")
        .with_config(config())
        .with_space_mover(Arc::clone(&target_mover));
    let target = serve(crate::http::router(state)).await;

    // The source packs from its own worktree path.
    let source = mover("dev-a", &src, tmp.path(), no_threads(), &target);
    let row = client.get_space("sp-demo").await.unwrap().unwrap();
    let mut src_row = row.clone();
    src_row.work_path = src.row().work_path;
    source.outgoing.lock().unwrap().insert(row.id.clone());
    let err = {
        let before = client
            .begin_space_move("sp-demo", "dev-a", now())
            .await
            .unwrap();
        let mut sent = false;
        let err = source
            .transfer(&client, KEY, &src_row, "dev-b", &target, &now, &mut sent)
            .await
            .expect_err("the target refuses");
        assert!(sent);
        source.abort_target(KEY, "sp-demo", &target).await;
        client
            .restore_space_after_move(&before, now())
            .await
            .unwrap();
        err
    };
    let MoveError::Refused(_, code, msg) = err else {
        panic!("{err:?}")
    };
    assert_eq!(code, "target_failed");
    assert!(msg.contains("P8"), "{msg}");

    let after = client.get_space("sp-demo").await.unwrap().unwrap();
    assert_eq!(
        (after.host.as_str(), after.status.as_str()),
        ("dev-a", SPACE_RUNNING)
    );
    assert!(!dst.work.join("demo").exists(), "the target's copy is gone");
    assert!(
        src_wp.join("feature.txt").exists(),
        "the source keeps its worktree"
    );
    assert!(!target_mover.marker("sp-demo").exists());
    let registry = client.micro_app_registry().await.unwrap();
    assert_eq!(registry.apps[0].machine, "dev-a");
}

#[tokio::test]
async fn move_out_refuses_while_a_thread_runs_and_rolls_back_when_the_target_is_down() {
    let tmp = tempfile::tempdir().unwrap();
    let src = Side::new(tmp.path(), "src");
    let src_wp = source_space(tmp.path(), &src);
    let client = shared_client(tmp.path()).await;
    space_row(&client, &src).await;

    let busy: ThreadCheck = Arc::new(|path: PathBuf| {
        Box::pin(async move {
            assert!(path.ends_with("demo"));
            Ok(vec!["Fix the build".to_owned()])
        })
    });
    let source = mover("dev-a", &src, tmp.path(), busy, "http://127.0.0.1:9");
    let err = source
        .move_out(&client, KEY, "sp-demo", "dev-b", &now)
        .await
        .expect_err("a thread runs");
    assert!(matches!(
        err,
        MoveError::Refused(StatusCode::CONFLICT, "thread_running", _)
    ));
    let row = client.get_space("sp-demo").await.unwrap().unwrap();
    assert_eq!(row.status, SPACE_RUNNING);

    // Nothing listens on the target: the row returns to dev-a.
    let source = mover(
        "dev-a",
        &src,
        tmp.path(),
        no_threads(),
        "http://127.0.0.1:9",
    );
    let err = source
        .move_out(&client, KEY, "sp-demo", "dev-b", &now)
        .await
        .expect_err("target down");
    assert!(
        matches!(err, MoveError::Refused(_, "target_unreachable", _)),
        "{err:?}"
    );
    let row = client.get_space("sp-demo").await.unwrap().unwrap();
    assert_eq!(
        (row.host.as_str(), row.status.as_str()),
        ("dev-a", SPACE_RUNNING)
    );
    assert!(src_wp.join("feature.txt").exists());
    assert!(source.outgoing.lock().unwrap().is_empty());

    // Elsewhere, `auto` and the host itself are refused.
    for to in ["auto", "dev-a"] {
        assert!(matches!(
            source.move_out(&client, KEY, "sp-demo", to, &now).await,
            Err(MoveError::Refused(StatusCode::BAD_REQUEST, _, _))
        ));
    }
    let other = mover("dev-c", &src, tmp.path(), no_threads(), "");
    assert!(matches!(
        other.move_out(&client, KEY, "sp-demo", "dev-b", &now).await,
        Err(MoveError::NotHere(h)) if h == "dev-a"
    ));
}

/// The whole move against a target that unpacks into its own root: the row,
/// the micro-app and the worktree all end up on dev-b.
#[tokio::test]
async fn move_out_commits_and_removes_the_source_worktree() {
    let tmp = tempfile::tempdir().unwrap();
    let (src, dst) = (Side::new(tmp.path(), "src"), Side::new(tmp.path(), "dst"));
    let src_wp = source_space(tmp.path(), &src);
    let client = shared_client(tmp.path()).await;
    space_row(&client, &src).await;

    let receiver = dst.receiver();
    let dst_row = dst.row();
    let scratch_root = tmp.path().join("fake-target");
    std::fs::create_dir_all(&scratch_root).unwrap();
    let fake = axum::Router::new().route(
        "/v1/spaces/{id}/receive",
        axum::routing::post(move |body: Bytes| {
            let (receiver, row, scratch_root) =
                (receiver.clone(), dst_row.clone(), scratch_root.clone());
            async move {
                let scratch = unpack_scratch(&scratch_root);
                let pkg = scratch.join("in.tar");
                std::fs::write(&pkg, &body).unwrap();
                match package::unpack(&receiver, &row, &pkg, &scratch) {
                    Ok(r) => Json(json!({"received": r})).into_response(),
                    Err(e) => (StatusCode::UNPROCESSABLE_ENTITY, Json(json!({"error": e})))
                        .into_response(),
                }
            }
        }),
    );
    let target = serve(fake).await;
    let source = mover("dev-a", &src, tmp.path(), no_threads(), &target);
    let outcome = source
        .move_out(&client, KEY, "sp-demo", "dev-b", &now)
        .await
        .expect("move");
    assert!(outcome.warnings.is_empty(), "{:?}", outcome.warnings);
    assert_eq!(outcome.carried.commits, 1);
    assert_eq!(outcome.received.sessions, 1);

    let row = client.get_space("sp-demo").await.unwrap().unwrap();
    assert_eq!(
        (row.host.as_str(), row.status.as_str()),
        ("dev-b", SPACE_RUNNING)
    );
    let registry = client.micro_app_registry().await.unwrap();
    assert_eq!(
        registry.apps[0].machine, "dev-b",
        "the micro-app follows the row"
    );
    assert!(
        !src_wp.exists(),
        "the source worktree goes once the target confirmed"
    );
    assert!(dst.work.join("demo/feature.txt").exists());
}

#[tokio::test]
async fn receive_takes_only_a_move_from_the_spaces_host() {
    let tmp = tempfile::tempdir().unwrap();
    let dst = Side::new(tmp.path(), "dst");
    let client = shared_client(tmp.path()).await;
    space_row(&client, &dst).await;
    let target_mover = mover("dev-b", &dst, tmp.path(), no_threads(), "");
    let app = crate::http::router(
        AppState::new(Arc::clone(&client), Some(KEY.to_vec()))
            .with_node("dev-b")
            .with_config(config())
            .with_space_mover(Arc::clone(&target_mover)),
    );
    let post_to = |path: &str, machine: &str, to: &str| {
        let token = crate::auth::machine_token(KEY, machine).unwrap();
        axum::http::Request::builder()
            .method("POST")
            .uri(path)
            .header("authorization", format!("Bearer {token}"))
            .header(TARGET, to)
            .body(Body::from("not a tar"))
            .unwrap()
    };
    let post = |path: &str, machine: &str| post_to(path, machine, "dev-b");
    use tower::ServiceExt;
    // A package meant for another host is refused.
    let resp = app
        .clone()
        .oneshot(post_to("/v1/spaces/sp-demo/receive", "dev-a", "dev-c"))
        .await
        .unwrap();
    assert_eq!(resp.status(), StatusCode::MISDIRECTED_REQUEST);
    // Not moving yet.
    let resp = app
        .clone()
        .oneshot(post("/v1/spaces/sp-demo/receive", "dev-a"))
        .await
        .unwrap();
    assert_eq!(resp.status(), StatusCode::CONFLICT);
    client
        .begin_space_move("sp-demo", "dev-a", now())
        .await
        .unwrap();
    // Moving, but from dev-a: dev-b itself can't send it.
    let resp = app
        .clone()
        .oneshot(post("/v1/spaces/sp-demo/receive", "dev-b"))
        .await
        .unwrap();
    assert_eq!(resp.status(), StatusCode::BAD_REQUEST);
    // A broken package is refused and leaves nothing behind.
    let resp = app
        .clone()
        .oneshot(post("/v1/spaces/sp-demo/receive", "dev-a"))
        .await
        .unwrap();
    assert_eq!(resp.status(), StatusCode::UNPROCESSABLE_ENTITY);
    assert!(!dst.work.join("demo").exists());
    assert!(!target_mover.marker("sp-demo").exists());
    // Only a dev host may call at all.
    let resp = app
        .oneshot(post("/v1/spaces/sp-demo/receive", "phone"))
        .await
        .unwrap();
    assert_eq!(resp.status(), StatusCode::FORBIDDEN);
}

#[tokio::test]
async fn sweeps_settle_moves_left_half_done() {
    let tmp = tempfile::tempdir().unwrap();
    let dst = Side::new(tmp.path(), "dst");
    let client = shared_client(tmp.path()).await;
    space_row(&client, &dst).await;
    client
        .begin_space_move("sp-demo", "dev-a", now())
        .await
        .unwrap();

    // dev-b holds a received copy, dev-a stopped mid-move.
    let target_mover = mover("dev-b", &dst, tmp.path(), no_threads(), "");
    std::fs::create_dir_all(&target_mover.dir).unwrap();
    std::fs::create_dir_all(dst.work.join("demo")).unwrap();
    std::fs::write(
        target_mover.marker("sp-demo"),
        serde_json::to_vec(&Marker {
            space_id: "sp-demo".into(),
            work_path: dst.row().work_path,
            from: "dev-a".into(),
        })
        .unwrap(),
    )
    .unwrap();
    // While the row says moving, the copy waits.
    assert!(target_mover.sweep_incoming(&client).await.is_empty());
    assert!(dst.work.join("demo").exists());

    let source_mover = mover("dev-a", &dst, tmp.path(), no_threads(), "");
    assert_eq!(
        source_mover.recover_outgoing(&client, now()).await,
        vec!["sp-demo".to_owned()]
    );
    let row = client.get_space("sp-demo").await.unwrap().unwrap();
    assert_eq!(
        (row.host.as_str(), row.status.as_str()),
        ("dev-a", SPACE_RUNNING)
    );
    // The move didn't land: dev-b removes its copy.
    assert_eq!(
        target_mover.sweep_incoming(&client).await,
        vec!["sp-demo".to_owned()]
    );
    assert!(!dst.work.join("demo").exists());
    assert!(!target_mover.marker("sp-demo").exists());
}
