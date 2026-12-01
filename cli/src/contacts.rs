//! `prism contacts`: the owner's Google Contacts for agents on the dev hosts,
//! through the worker's `/v1/contacts` (worker/src/contacts.rs). Prints JSON.

use crate::client::Client;
use serde_json::{Value, json};
use std::io::Read;

pub const USAGE: &str = "usage: prism contacts list|search <words>|get <id>|create <json|->|update <id> <json|->|delete <id>|nickname <id> add|remove <name>";

/// A query's value, percent-encoded.
fn encode(s: &str) -> String {
    s.bytes()
        .map(|b| match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                (b as char).to_string()
            }
            _ => format!("%{b:02X}"),
        })
        .collect()
}

fn id_path(id: &str) -> Result<String, String> {
    let id = id.trim().strip_prefix("people/").unwrap_or(id.trim());
    if id.is_empty() || !id.bytes().all(|b| b.is_ascii_alphanumeric()) {
        return Err(format!(
            "{id:?} is not a contact's ID (c123, as `id` in the list)"
        ));
    }
    Ok(format!("/v1/contacts/{id}"))
}

fn body(arg: &str, stdin: impl Read) -> Result<Value, String> {
    let text = if arg == "-" {
        let mut s = String::new();
        let mut input = stdin;
        input.read_to_string(&mut s).map_err(|e| e.to_string())?;
        s
    } else {
        arg.to_string()
    };
    serde_json::from_str(&text).map_err(|e| format!("the contact is not JSON: {e}"))
}

/// The contact's nicknames with [name] added or removed (any case), or None
/// when that changes nothing.
pub fn nicknames(contact: &Value, add: bool, name: &str) -> Option<Value> {
    let name = name.trim();
    let mut list: Vec<Value> = contact["nicknames"].as_array().cloned().unwrap_or_default();
    let same = |v: &Value| {
        v["value"]
            .as_str()
            .is_some_and(|n| n.trim().eq_ignore_ascii_case(name))
    };
    let had = list.iter().any(same);
    if add == had || name.is_empty() {
        return None;
    }
    if add {
        list.push(json!({"value": name}));
    } else {
        list.retain(|v| !same(v));
    }
    Some(json!({"etag": contact["etag"], "nicknames": list}))
}

pub fn run(args: &[String], client: &Client, stdin: impl Read) -> Result<Value, String> {
    // A change goes out once: a lost answer must not make a second contact.
    let writer = client.clone().once();
    // A refusal (4xx but 424) changed nothing; anything else may have.
    let unknown = |e: String| {
        if e.starts_with("Prism rejected the request (4")
            && !e.starts_with("Prism rejected the request (424)")
        {
            e
        } else {
            format!(
                "{e} (the change may or may not have happened: check with prism contacts get or search before trying again)"
            )
        }
    };
    let arg = |i: usize| {
        args.get(i)
            .map(String::as_str)
            .ok_or_else(|| USAGE.to_string())
    };
    match (args.first().map(String::as_str), args.len()) {
        (Some("list"), 1) => client.json("GET", "/v1/contacts", None),
        (Some("search"), n) if n >= 2 => client.json(
            "GET",
            &format!("/v1/contacts?q={}", encode(&args[1..].join(" "))),
            None,
        ),
        (Some("get"), 2) => client.json("GET", &id_path(arg(1)?)?, None),
        (Some("create"), 2) => writer
            .json("POST", "/v1/contacts", Some(&body(arg(1)?, stdin)?))
            .map_err(unknown),
        (Some("update"), 3) => writer
            .json("PATCH", &id_path(arg(1)?)?, Some(&body(arg(2)?, stdin)?))
            .map_err(unknown),
        (Some("delete"), 2) => {
            writer
                .send("DELETE", &id_path(arg(1)?)?, None)
                .map_err(unknown)?;
            Ok(json!({"deleted": arg(1)?}))
        }
        (Some("nickname"), n) if n >= 4 && (args[2] == "add" || args[2] == "remove") => {
            let path = id_path(arg(1)?)?;
            let contact = client.json("GET", &path, None)?["contact"].clone();
            match nicknames(&contact, args[2] == "add", &args[3..].join(" ")) {
                Some(patch) => writer.json("PATCH", &path, Some(&patch)).map_err(unknown),
                None => Ok(json!({"contact": contact})),
            }
        }
        _ => Err(USAGE.to_string()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn nicknames_are_added_and_removed_once() {
        let c = json!({"etag": "e1", "nicknames": [{"value": "Xandi"}]});
        assert_eq!(
            nicknames(&c, true, "Alex"),
            Some(json!({"etag": "e1", "nicknames": [{"value": "Xandi"}, {"value": "Alex"}]}))
        );
        assert_eq!(nicknames(&c, true, "xandi"), None);
        assert_eq!(
            nicknames(&c, false, "XANDI"),
            Some(json!({"etag": "e1", "nicknames": []}))
        );
        assert_eq!(nicknames(&c, false, "Alex"), None);
        assert_eq!(
            nicknames(&json!({"etag": "e"}), true, "Alex"),
            Some(json!({"etag": "e", "nicknames": [{"value": "Alex"}]}))
        );
    }

    #[test]
    fn ids_and_queries() {
        assert_eq!(id_path("people/c12").unwrap(), "/v1/contacts/c12");
        assert!(id_path("../x").is_err());
        assert_eq!(encode("Alex Müller"), "Alex%20M%C3%BCller");
    }
}
