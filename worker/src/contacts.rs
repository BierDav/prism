//! The owner's Google Contacts for the fleet's agents (`prism contacts`,
//! docs/prism-api.md, "Contacts"): Google's People API with the token of the
//! Gmail account linked in QuickMe, whose connector asks for the contacts
//! scope (docs/quickme.md). Only the dev hosts (`publish.machines`) may read
//! or change them, with their machine token.
//!
//! - `GET /v1/contacts[?q=…]`: every contact, or those whose name, nickname,
//!   number or address holds all of `q`'s words.
//! - `POST /v1/contacts` with a People API `Person`: a new contact.
//! - `GET`, `PATCH` (a partial `Person`: the fields given replace the
//!   contact's), `DELETE /v1/contacts/{id}`.
//!
//! A contact is the People API's `Person` with `id` added: its
//! `resourceName` without `people/`.

use crate::authorize::MachineIdentity;
use crate::http::AppState;
use crate::quickme::MailTokens;
use axum::{
    Extension, Json,
    body::Bytes,
    extract::{Path, Query, State},
    http::StatusCode,
    response::{IntoResponse, Response},
};
use serde_json::{Map, Value, json};
use std::collections::HashMap;
use std::time::Duration;

const DEFAULT_URL: &str = "https://people.googleapis.com";

/// What a contact carries.
pub const PERSON_FIELDS: &str = "names,nicknames,phoneNumbers,emailAddresses,organizations,birthdays,addresses,\
biographies,relations,urls,userDefined,memberships,metadata";

/// The fields a `PATCH` may replace.
const UPDATABLE: [&str; 11] = [
    "names",
    "nicknames",
    "phoneNumbers",
    "emailAddresses",
    "organizations",
    "birthdays",
    "addresses",
    "biographies",
    "relations",
    "urls",
    "userDefined",
];

/// Why a call failed, as the answer to the agent.
#[derive(Debug, PartialEq)]
pub struct Refusal {
    pub status: StatusCode,
    pub message: String,
}

impl Refusal {
    fn new(status: StatusCode, message: impl Into<String>) -> Self {
        Self {
            status,
            message: message.into(),
        }
    }
}

impl IntoResponse for Refusal {
    fn into_response(self) -> Response {
        (self.status, Json(json!({"error": self.message}))).into_response()
    }
}

/// The People API with one access token.
pub struct People {
    http: reqwest::Client,
    base: String,
    token: String,
}

impl People {
    pub fn new(base: &str, token: &str) -> Self {
        Self {
            http: reqwest::Client::builder()
                .timeout(Duration::from_secs(30))
                .build()
                .unwrap_or_default(),
            base: base.trim_end_matches('/').to_string(),
            token: token.to_string(),
        }
    }

    /// At `PRISM_PEOPLE_URL`, Google's by default.
    pub fn from_env(token: &str) -> Self {
        let url = std::env::var("PRISM_PEOPLE_URL").unwrap_or_default();
        Self::new(
            if url.trim().is_empty() {
                DEFAULT_URL
            } else {
                url.trim()
            },
            token,
        )
    }

    async fn call(
        &self,
        method: reqwest::Method,
        path: &str,
        query: &[(&str, &str)],
        body: Option<&Value>,
    ) -> Result<Value, Refusal> {
        let write = method != reqwest::Method::GET;
        let mut req = self
            .http
            .request(method, format!("{}{path}", self.base))
            .bearer_auth(&self.token)
            .query(query);
        if let Some(b) = body {
            req = req.json(b);
        }
        let resp = req.send().await.map_err(|e| {
            Refusal::new(
                StatusCode::BAD_GATEWAY,
                format!("Google's People API does not answer: {}", e.without_url()),
            )
        })?;
        let status = resp.status();
        let read: Result<Value, _> = resp.json().await;
        if status.is_success() {
            // A delete answers `{}`; anything else must come whole.
            return match read {
                Ok(v) if v.is_object() => Ok(v),
                _ if write => Err(Refusal::new(
                    StatusCode::FAILED_DEPENDENCY,
                    "Google's answer to the change was cut off: it may have happened; check the contacts before trying again",
                )),
                _ => Err(Refusal::new(
                    StatusCode::BAD_GATEWAY,
                    "Google's answer was cut off; try again",
                )),
            };
        }
        let data = read.unwrap_or(Value::Null);
        let said = data["error"]["message"].as_str().unwrap_or("").to_string();
        Err(match status.as_u16() {
            401 | 403
                if said.contains("scope") || said.contains("insufficient") || status == 401 =>
            {
                Refusal::new(
                    StatusCode::SERVICE_UNAVAILABLE,
                    format!(
                        "Google refused the Gmail account's token for contacts ({said}). Re-link Gmail in QuickMe's \
                     Account Center so it grants the contacts scope, and enable the People API in its Google Cloud project."
                    ),
                )
            }
            404 => Refusal::new(StatusCode::NOT_FOUND, "no such contact"),
            400 | 409 | 412 => Refusal::new(
                StatusCode::BAD_REQUEST,
                format!("Google refused it: {said}"),
            ),
            // A write Google may have made anyway: not 5xx, which the client retries.
            _ if write => Refusal::new(
                StatusCode::FAILED_DEPENDENCY,
                format!(
                    "Google answered {status} ({said}); check the contacts before trying again"
                ),
            ),
            _ => Refusal::new(
                StatusCode::BAD_GATEWAY,
                format!("Google answered {status} ({said})"),
            ),
        })
    }

    /// Every contact.
    pub async fn list(&self) -> Result<Vec<Value>, Refusal> {
        let mut out = Vec::new();
        let mut page = String::new();
        loop {
            let mut query = vec![("personFields", PERSON_FIELDS), ("pageSize", "1000")];
            if !page.is_empty() {
                query.push(("pageToken", &page));
            }
            let body = self
                .call(
                    reqwest::Method::GET,
                    "/v1/people/me/connections",
                    &query,
                    None,
                )
                .await?;
            out.extend(
                body["connections"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .map(with_id),
            );
            match body["nextPageToken"].as_str() {
                Some(t) if !t.is_empty() && out.len() < 50_000 => page = t.to_string(),
                _ => return Ok(out),
            }
        }
    }

    pub async fn get(&self, id: &str) -> Result<Value, Refusal> {
        let body = self
            .call(
                reqwest::Method::GET,
                &format!("/v1/people/{}", resource_id(id)?),
                &[("personFields", PERSON_FIELDS)],
                None,
            )
            .await?;
        if contact_source(&body).is_none() {
            return Err(Refusal::new(StatusCode::NOT_FOUND, "no such contact"));
        }
        Ok(with_id(&body))
    }

    pub async fn create(&self, person: &Value) -> Result<Value, Refusal> {
        let person = fields(person, false)?;
        let body = self
            .call(
                reqwest::Method::POST,
                "/v1/people:createContact",
                &[("personFields", PERSON_FIELDS)],
                Some(&Value::Object(person)),
            )
            .await?;
        Ok(with_id(&body))
    }

    /// Replaces the fields [patch] gives; reads the contact's etag first
    /// unless [patch] has it.
    pub async fn update(&self, id: &str, patch: &Value) -> Result<Value, Refusal> {
        let id = resource_id(id)?;
        let mut person = fields(patch, true)?;
        let names: Vec<&str> = UPDATABLE
            .iter()
            .copied()
            .filter(|f| person.contains_key(*f))
            .collect();
        let mask = names.join(",");
        // Google wants the contact's source (with its etag) in the change.
        let current = self.get(id).await?;
        let source = contact_source(&current).cloned().unwrap_or(Value::Null);
        // The caller's etag when it gave one (Google refuses a stale one), else the one just read.
        let now = current["etag"].as_str().unwrap_or("").to_string();
        let etag = match person.remove("etag") {
            // A change made on what the caller read: refused if the contact changed since.
            Some(Value::String(e)) if !e.is_empty() && e != now => {
                return Err(Refusal::new(
                    StatusCode::CONFLICT,
                    "the contact changed since it was read (its etag differs): read it again and make the change on that",
                ));
            }
            _ => now,
        };
        person.insert("etag".into(), Value::String(etag));
        person.insert("metadata".into(), json!({"sources": [source]}));
        let body = self
            .call(
                reqwest::Method::PATCH,
                &format!("/v1/people/{id}:updateContact"),
                &[
                    ("updatePersonFields", &mask),
                    ("personFields", PERSON_FIELDS),
                ],
                Some(&Value::Object(person)),
            )
            .await?;
        Ok(with_id(&body))
    }

    pub async fn delete(&self, id: &str) -> Result<(), Refusal> {
        self.call(
            reqwest::Method::DELETE,
            &format!("/v1/people/{}:deleteContact", resource_id(id)?),
            &[],
            None,
        )
        .await
        .map(|_| ())
    }
}

/// A contact's ID ("c123", or its resource name "people/c123") checked.
fn resource_id(id: &str) -> Result<&str, Refusal> {
    let id = id.trim().strip_prefix("people/").unwrap_or(id.trim());
    // A saved contact's ID is "c…"; "me" or a Google profile's ID isn't one.
    if !id.starts_with('c')
        || id.len() < 2
        || id.len() > 100
        || !id.bytes().all(|b| b.is_ascii_alphanumeric())
    {
        return Err(Refusal::new(
            StatusCode::BAD_REQUEST,
            format!("{id:?} is not a contact's ID"),
        ));
    }
    Ok(id)
}

/// [p]'s source of type CONTACT: what makes it a saved contact.
fn contact_source(p: &Value) -> Option<&Value> {
    p["metadata"]["sources"]
        .as_array()?
        .iter()
        .find(|s| s["type"] == "CONTACT")
}

/// The contact with `id` added.
fn with_id(p: &Value) -> Value {
    let mut p = p.clone();
    if let Some(id) = p["resourceName"]
        .as_str()
        .and_then(|r| r.strip_prefix("people/"))
    {
        p["id"] = Value::String(id.to_string());
    }
    p
}

/// The writable fields of [person] (plus its etag when [update]); refuses
/// any other field, and an update that changes nothing.
fn fields(person: &Value, update: bool) -> Result<Map<String, Value>, Refusal> {
    let Some(obj) = person.as_object() else {
        return Err(Refusal::new(
            StatusCode::BAD_REQUEST,
            "give a contact: a JSON object",
        ));
    };
    let mut out = Map::new();
    for (k, v) in obj {
        match k.as_str() {
            "id" | "resourceName" | "metadata" | "memberships" => {}
            "etag" if update => {
                out.insert(k.clone(), v.clone());
            }
            f if UPDATABLE.contains(&f) => {
                out.insert(k.clone(), v.clone());
            }
            f => {
                return Err(Refusal::new(
                    StatusCode::BAD_REQUEST,
                    format!(
                        "{f:?} is not a contact field this changes ({})",
                        UPDATABLE.join(", ")
                    ),
                ));
            }
        }
    }
    if !out.keys().any(|k| k != "etag") {
        return Err(Refusal::new(
            StatusCode::BAD_REQUEST,
            format!("give at least one of {}", UPDATABLE.join(", ")),
        ));
    }
    Ok(out)
}

fn words(s: &str) -> Vec<String> {
    s.to_lowercase()
        .split(|c: char| !c.is_alphanumeric() && c != '@' && c != '+')
        .filter(|w| !w.is_empty())
        .map(str::to_string)
        .collect()
}

/// The owner's country, for numbers written without one ("0660 …").
const HOME_COUNTRY: &str = "43";

/// [number]'s digits with its country code: "+43 660 1", "0043 660 1" and
/// "0660 1" are all "436601".
fn international(number: &str) -> String {
    // "+43 (0)660 …": the trunk 0 in brackets isn't dialled with the country.
    let t = number.trim().replace("(0)", "");
    let t = t.as_str();
    let d: String = t.chars().filter(char::is_ascii_digit).collect();
    if t.starts_with('+') {
        d
    } else if let Some(rest) = d.strip_prefix("00") {
        rest.to_string()
    } else if let Some(rest) = d.strip_prefix('0') {
        format!("{HOME_COUNTRY}{rest}")
    } else {
        d
    }
}

/// Whether [p]'s names, nicknames, numbers or addresses hold all of [q]'s
/// words (numbers compared by their digits).
pub fn matches(p: &Value, q: &str) -> bool {
    let wanted = words(q);
    if wanted.is_empty() {
        return true;
    }
    // A number as one: a whole one ("+43 660 1234567", "0660 1234567") equal
    // in international form, a part of one ("212555") anywhere in its digits.
    let qd: String = q.chars().filter(char::is_ascii_digit).collect();
    if qd.len() >= 4
        && q.chars()
            .all(|c| c.is_ascii_digit() || " +-/()".contains(c))
    {
        let whole = international(q);
        return p["phoneNumbers"].as_array().into_iter().flatten().any(|n| {
            // Google's E.164 form when it could read the number.
            let raw = n["canonicalForm"]
                .as_str()
                .filter(|c| !c.is_empty())
                .or(n["value"].as_str())
                .unwrap_or("");
            let d: String = raw.chars().filter(char::is_ascii_digit).collect();
            if whole.len() >= 9 {
                international(raw) == whole
            } else {
                d.contains(&qd)
            }
        });
    }
    let mut hay: Vec<String> = Vec::new();
    for (list, key) in [
        ("names", "displayName"),
        ("nicknames", "value"),
        ("emailAddresses", "value"),
        ("organizations", "name"),
    ] {
        for e in p[list].as_array().into_iter().flatten() {
            hay.extend(words(e[key].as_str().unwrap_or("")));
        }
    }
    let digits: Vec<String> = p["phoneNumbers"]
        .as_array()
        .into_iter()
        .flatten()
        .map(|n| {
            n["value"]
                .as_str()
                .unwrap_or("")
                .chars()
                .filter(char::is_ascii_digit)
                .collect()
        })
        .collect();
    wanted.iter().all(|w| {
        let d: String = w.chars().filter(char::is_ascii_digit).collect();
        hay.iter().any(|h| h.starts_with(w.as_str()))
            || (d.len() >= 4
                && d.len() == w.trim_start_matches('+').len()
                && digits.iter().any(|n| n.ends_with(&d) || n.contains(&d)))
    })
}

/// The People API for [machine], a dev host, or why not.
async fn people(state: &AppState, machine: &str) -> Result<People, Box<Response>> {
    if !state.cfg.publish.machines.contains_key(machine) {
        return Err(Refusal::new(
            StatusCode::FORBIDDEN,
            format!("{machine} may not use the owner's contacts: only the dev hosts (publish.machines) may"),
        )
        .into_response()
        .into());
    }
    let tokens = MailTokens::load(&state.client, &state.cfg, (state.now_fn)()).await;
    let token = tokens
        .provider_token("gmail")
        .await
        .map_err(|e| Box::new(Refusal::new(StatusCode::SERVICE_UNAVAILABLE, e).into_response()))?;
    Ok(People::from_env(&token))
}

fn json_body(body: &Bytes) -> Result<Value, Box<Response>> {
    serde_json::from_slice(body).map_err(|_| {
        Box::new(Refusal::new(StatusCode::BAD_REQUEST, "invalid JSON").into_response())
    })
}

pub(crate) async fn list_contacts(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    Query(q): Query<HashMap<String, String>>,
) -> Response {
    let people = match people(&state, &machine).await {
        Ok(p) => p,
        Err(r) => return *r,
    };
    let q = q.get("q").map(String::as_str).unwrap_or("");
    match people.list().await {
        Ok(all) => {
            let contacts: Vec<Value> = all.into_iter().filter(|p| matches(p, q)).collect();
            Json(json!({"contacts": contacts})).into_response()
        }
        Err(r) => r.into_response(),
    }
}

pub(crate) async fn create_contact(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    body: Bytes,
) -> Response {
    let people = match people(&state, &machine).await {
        Ok(p) => p,
        Err(r) => return *r,
    };
    let person = match json_body(&body) {
        Ok(v) => v,
        Err(r) => return *r,
    };
    match people.create(&person).await {
        Ok(c) => (StatusCode::CREATED, Json(json!({"contact": c}))).into_response(),
        Err(r) => r.into_response(),
    }
}

pub(crate) async fn get_contact(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    Path(id): Path<String>,
) -> Response {
    let people = match people(&state, &machine).await {
        Ok(p) => p,
        Err(r) => return *r,
    };
    match people.get(&id).await {
        Ok(c) => Json(json!({"contact": c})).into_response(),
        Err(r) => r.into_response(),
    }
}

pub(crate) async fn update_contact(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    Path(id): Path<String>,
    body: Bytes,
) -> Response {
    let people = match people(&state, &machine).await {
        Ok(p) => p,
        Err(r) => return *r,
    };
    let patch = match json_body(&body) {
        Ok(v) => v,
        Err(r) => return *r,
    };
    match people.update(&id, &patch).await {
        Ok(c) => Json(json!({"contact": c})).into_response(),
        Err(r) => r.into_response(),
    }
}

pub(crate) async fn delete_contact(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    Path(id): Path<String>,
) -> Response {
    let people = match people(&state, &machine).await {
        Ok(p) => p,
        Err(r) => return *r,
    };
    match people.delete(&id).await {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(r) => r.into_response(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testutil::serve;
    use axum::{
        Router,
        extract::{Path as AxPath, Query as AxQuery},
        http::HeaderMap as AxHeaders,
        routing::{get, post},
    };
    use std::sync::{Arc, Mutex};

    type Seen = Arc<Mutex<Vec<String>>>;

    fn person(id: &str, name: &str, nick: &str, number: &str) -> Value {
        json!({
            "resourceName": format!("people/{id}"), "etag": format!("e-{id}"),
            "metadata": {"sources": [{"type": "CONTACT", "id": id, "etag": format!("s-{id}")}]},
            "names": [{"displayName": name}],
            "nicknames": if nick.is_empty() { json!([]) } else { json!([{"value": nick}]) },
            "phoneNumbers": [{"value": number}],
        })
    }

    async fn fake(seen: Seen) -> String {
        let s1 = seen.clone();
        let s2 = seen.clone();
        let s3 = seen.clone();
        let app = Router::new()
            .route(
                "/v1/people/me/connections",
                get(move |h: AxHeaders, AxQuery(q): AxQuery<HashMap<String, String>>| {
                    let seen = s1.clone();
                    async move {
                        seen.lock().unwrap().push(format!(
                            "list {} {}",
                            h["authorization"].to_str().unwrap(),
                            q.get("pageToken").cloned().unwrap_or_default()
                        ));
                        if !q.contains_key("pageToken") {
                            Json(json!({"connections": [person("c1", "Alexander Nikolaus", "Alex", "+43 660 1234567")], "nextPageToken": "p2"}))
                        } else {
                            Json(json!({"connections": [person("c2", "Christoph Krassnigg", "", "0664 7654321")]}))
                        }
                    }
                }),
            )
            .route(
                "/v1/people:createContact",
                post(move |Json(b): Json<Value>| {
                    let seen = s2.clone();
                    async move {
                        seen.lock().unwrap().push(format!("create {b}"));
                        let mut p = b.clone();
                        p["resourceName"] = json!("people/c9");
                        Json(p)
                    }
                }),
            )
            .route(
                "/v1/people/{id}",
                get(|AxPath(id): AxPath<String>| async move {
                    match id.as_str() {
                        "c1" => Json(person("c1", "Alexander Nikolaus", "Alex", "+43 660 1234567")).into_response(),
                        "c403" => (
                            StatusCode::FORBIDDEN,
                            Json(json!({"error": {"message": "Request had insufficient authentication scopes."}})),
                        )
                            .into_response(),
                        _ => (StatusCode::NOT_FOUND, Json(json!({"error": {"message": "not found"}}))).into_response(),
                    }
                })
                .patch(
                    move |AxPath(rest): AxPath<String>, AxQuery(q): AxQuery<HashMap<String, String>>, Json(b): Json<Value>| {
                        let seen = s3.clone();
                        async move {
                            if b["metadata"]["sources"][0]["type"] != "CONTACT" || b["metadata"]["sources"][0]["etag"] != "s-c1" {
                                return (StatusCode::BAD_REQUEST, Json(json!({"error": {"message": "person.metadata.sources is required"}}))).into_response();
                            }
                            seen.lock().unwrap().push(format!("update {rest} {} {b}", q["updatePersonFields"]));
                            let mut p = b.clone();
                            p["resourceName"] = json!("people/c1");
                            Json(p).into_response()
                        }
                    },
                ),
            );
        serve(app).await
    }

    #[tokio::test]
    async fn contacts_through_the_people_api() {
        let seen: Seen = Arc::default();
        let people = People::new(&fake(seen.clone()).await, "ya29.gmail");

        // Every page, each contact with its ID.
        let all = people.list().await.unwrap();
        assert_eq!(
            all.iter()
                .map(|p| p["id"].as_str().unwrap())
                .collect::<Vec<_>>(),
            ["c1", "c2"]
        );
        assert_eq!(
            seen.lock().unwrap()[..2],
            [
                "list Bearer ya29.gmail ".to_string(),
                "list Bearer ya29.gmail p2".to_string()
            ]
        );

        // Search by name, nickname, number.
        let hits = |q: &str| {
            all.iter()
                .filter(|p| matches(p, q))
                .map(|p| p["id"].as_str().unwrap().to_string())
                .collect::<Vec<_>>()
        };
        assert_eq!(hits("alex"), ["c1"]);
        assert_eq!(hits("Krassnigg christoph"), ["c2"]);
        assert_eq!(hits("7654321"), ["c2"]);
        assert_eq!(hits("+43 660 1234567"), ["c1"]);
        assert_eq!(hits("0660 1234567"), ["c1"]);
        assert_eq!(hits("+43 664 7654321"), ["c2"]);
        assert!(hits("+43 660 7654321").is_empty());
        assert_eq!(hits("1234"), ["c1"]);
        assert_eq!(hits("660 123"), ["c1"]);
        assert_eq!(international("+1 212 555 0123"), "12125550123");
        assert_ne!(
            international("+1 212 555 0123"),
            international("+1 312 555 0123")
        );
        assert_eq!(international("0043 660 1"), international("0660 1"));
        assert_eq!(
            international("+43 (0)660 1234567"),
            international("+43 660 1234567")
        );
        let longer = json!({"phoneNumbers": [{"value": "+43 660 12345678"}]});
        assert!(
            !matches(&longer, "+43 660 1234567"),
            "a whole number isn't part of a longer one"
        );
        let canonical = json!({"phoneNumbers": [{"value": "0660/123 45 67", "canonicalForm": "+436601234567"}]});
        assert!(matches(&canonical, "+43 660 1234567"));
        assert!(matches(&canonical, "123 45"));
        assert_eq!(hits("Alex Krassnigg"), Vec::<String>::new());
        assert_eq!(hits("").len(), 2);

        // One, by ID or resource name; an unknown one; a bad ID.
        assert_eq!(people.get("people/c1").await.unwrap()["id"], "c1");
        assert_eq!(
            people.get("c7").await.unwrap_err().status,
            StatusCode::NOT_FOUND
        );
        for bad in ["../me", "me", "people/me", "117"] {
            assert_eq!(
                people.get(bad).await.unwrap_err().status,
                StatusCode::BAD_REQUEST,
                "{bad}"
            );
        }

        // A missing scope says how to grant it.
        let scope = people.get("c403").await.unwrap_err();
        assert_eq!(scope.status, StatusCode::SERVICE_UNAVAILABLE);
        assert!(scope.message.contains("Re-link Gmail"), "{}", scope.message);

        // Create: only writable fields.
        let made = people
            .create(&json!({"names": [{"givenName": "Anna"}], "id": "x"}))
            .await
            .unwrap();
        assert_eq!(made["id"], "c9");
        assert!(
            seen.lock()
                .unwrap()
                .iter()
                .any(|s| s == r#"create {"names":[{"givenName":"Anna"}]}"#)
        );
        assert_eq!(
            people
                .create(&json!({"photos": []}))
                .await
                .unwrap_err()
                .status,
            StatusCode::BAD_REQUEST
        );
        assert_eq!(
            people.create(&json!({})).await.unwrap_err().status,
            StatusCode::BAD_REQUEST
        );

        // Update: the etag read first, the mask from the fields given.
        let nick = json!({"nicknames": [{"value": "Alex"}, {"value": "Xandi"}]});
        people.update("c1", &nick).await.unwrap();
        let last = seen.lock().unwrap().last().cloned().unwrap();
        assert_eq!(
            last,
            r#"update c1:updateContact nicknames {"etag":"e-c1","metadata":{"sources":[{"etag":"s-c1","id":"c1","type":"CONTACT"}]},"nicknames":[{"value":"Alex"},{"value":"Xandi"}]}"#
        );
        assert_eq!(
            people
                .update("c1", &json!({"etag": "stale", "nicknames": []}))
                .await
                .unwrap_err()
                .status,
            StatusCode::CONFLICT
        );
        assert_eq!(
            people
                .update("c1", &json!({"etag": "e"}))
                .await
                .unwrap_err()
                .status,
            StatusCode::BAD_REQUEST
        );
    }

    #[tokio::test]
    async fn only_dev_hosts_with_quickme_reach_the_contacts() {
        use axum::body::Body;
        use axum::http::Request;
        use rocky_prism::PrismClient;
        use tower::ServiceExt;
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .unwrap(),
        );
        let key = b"test-event-key-0123456789abcdef0123456789";
        let mut cfg = crate::config::Config::default();
        cfg.publish
            .machines
            .insert("david-mb".into(), "100.64.0.1".into());
        let app = crate::http::router(
            AppState::new(client, Some(key.to_vec())).with_config(Arc::new(cfg)),
        );
        let get = |machine: &str| {
            let token = crate::auth::machine_token(key, machine).unwrap();
            app.clone().oneshot(
                Request::builder()
                    .uri("/v1/contacts?q=alex")
                    .header("authorization", format!("Bearer {token}"))
                    .body(Body::empty())
                    .unwrap(),
            )
        };
        assert_eq!(
            get("david-server-node").await.unwrap().status(),
            StatusCode::FORBIDDEN
        );
        // A dev host, but Prism isn't signed in to QuickMe.
        assert_eq!(
            get("david-mb").await.unwrap().status(),
            StatusCode::SERVICE_UNAVAILABLE
        );
    }
}
