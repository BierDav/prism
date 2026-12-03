//! `prism space move <id> --to <host>`: moves a Space to another dev host
//! through this host's `prism host` (`POST /v1/spaces/{id}/move`), which
//! passes it on to the Space's host when that is another one.

use crate::client::Client;
use serde_json::{Value, json};
use std::time::Duration;

pub const USAGE: &str = "usage: prism space move <id> --to <host>";

/// How long a move may take: the target sets the worktree up and warms the
/// devshell before it answers.
const MOVE_TIMEOUT: Duration = Duration::from_secs(65 * 60);

/// `move <id> --to <host>` (or `--to=<host>`).
pub fn parse(args: &[String]) -> Result<(String, String), String> {
    let [command, rest @ ..] = args else {
        return Err(USAGE.into());
    };
    if command != "move" {
        return Err(USAGE.into());
    }
    let (mut id, mut to) = (None, None);
    let mut i = 0;
    while i < rest.len() {
        let arg = &rest[i];
        if let Some(value) = arg.strip_prefix("--to=") {
            to = Some(value.to_owned());
        } else if arg == "--to" {
            i += 1;
            to = Some(rest.get(i).ok_or(USAGE)?.clone());
        } else if arg.starts_with('-') || id.is_some() {
            return Err(USAGE.into());
        } else {
            id = Some(arg.clone());
        }
        i += 1;
    }
    match (id, to) {
        (Some(id), Some(to)) if !id.is_empty() && !to.is_empty() => Ok((id, to)),
        _ => Err(USAGE.into()),
    }
}

/// The refusal's own text when the server sent one.
fn explain(err: String) -> String {
    err.split_once("): ")
        .and_then(|(_, body)| serde_json::from_str::<Value>(body).ok())
        .and_then(|v| v["error"].as_str().map(str::to_owned))
        .unwrap_or(err)
}

pub fn run(args: &[String], client: Client) -> Result<String, String> {
    let (id, to) = parse(args)?;
    let mut client = client.once();
    client.timeout = MOVE_TIMEOUT;
    let path = format!("/v1/spaces/{}/move", crate::url_segment(&id));
    let out = client
        .json("POST", &path, Some(&json!({ "to": to })))
        .map_err(explain)?;
    Ok(render(&id, &out))
}

fn render(id: &str, out: &Value) -> String {
    let carried = &out["carried"];
    let received = &out["received"];
    let mut lines = vec![format!(
        "Space {id} moved from {} to {} ({}).",
        out["from"].as_str().unwrap_or("?"),
        out["space"]["host"].as_str().unwrap_or("?"),
        out["space"]["workPath"].as_str().unwrap_or("?"),
    )];
    lines.push(format!(
        "Carried: {} commit(s), {} byte(s) of uncommitted changes, {} untracked file(s), {} session file(s){}.",
        carried["commits"].as_u64().unwrap_or(0),
        carried["patchBytes"].as_u64().unwrap_or(0),
        carried["untrackedFiles"].as_u64().unwrap_or(0),
        received["sessions"].as_u64().unwrap_or(0),
        if received["devshellWarmed"].as_bool() == Some(true) {
            "; devshell warmed"
        } else {
            ""
        },
    ));
    for skipped in carried["skipped"].as_array().into_iter().flatten() {
        lines.push(format!("Left behind: {}", skipped.as_str().unwrap_or("")));
    }
    for warning in out["warnings"].as_array().into_iter().flatten() {
        lines.push(format!("Warning: {}", warning.as_str().unwrap_or("")));
    }
    lines.join("\n")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn s(args: &[&str]) -> Vec<String> {
        args.iter().map(|a| a.to_string()).collect()
    }

    #[test]
    fn parses_move() {
        assert_eq!(
            parse(&s(&["move", "sp-1", "--to", "david-tp"])),
            Ok(("sp-1".into(), "david-tp".into()))
        );
        assert_eq!(
            parse(&s(&["move", "--to=david-mb", "sp-1"])),
            Ok(("sp-1".into(), "david-mb".into()))
        );
        for bad in [
            &["move", "sp-1"][..],
            &["move", "--to", "x"],
            &["move", "a", "b", "--to", "x"],
            &["list"],
            &[],
            &["move", "sp-1", "--to"],
        ] {
            assert_eq!(parse(&s(bad)), Err(USAGE.into()), "{bad:?}");
        }
    }

    #[test]
    fn explains_refusals_with_their_text() {
        assert_eq!(
            explain(r#"Prism rejected the request (409): {"error":"a thread is running","code":"thread_running"}"#.into()),
            "a thread is running"
        );
        assert_eq!(explain("timed out".into()), "timed out");
    }

    #[test]
    fn renders_the_outcome() {
        let out = json!({
            "from": "david-mb",
            "space": {"host": "david-tp", "workPath": "/work/demo"},
            "carried": {"commits": 2, "patchBytes": 10, "untrackedFiles": 1, "skipped": ["result (a symlink out of the Space, to /nix/store/x)"]},
            "received": {"sessions": 1, "devshellWarmed": true},
            "warnings": [],
        });
        let text = render("sp-1", &out);
        assert!(text.starts_with("Space sp-1 moved from david-mb to david-tp (/work/demo)."));
        assert!(text.contains("2 commit(s)"));
        assert!(text.contains("devshell warmed"));
        assert!(text.contains("Left behind: result"));
    }
}
