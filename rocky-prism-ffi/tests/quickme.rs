//! QuickMe and Moodle through the apps' API (docs/quickme.md): the sign-in
//! the app hands over, what the apps read back, signing out, and the
//! settings they keep.

use rocky_prism_ffi::{ApiRequest, Replica, open_replica};
use serde_json::{Value, json};
use std::time::{SystemTime, UNIX_EPOCH};

async fn call(replica: &Replica, method: &str, path: &str, body: Option<Value>) -> (i32, Value) {
    let response = replica
        .call(ApiRequest {
            method: method.into(),
            path: path.into(),
            body: body.map(|b| b.to_string()),
            device: "demo-pixel".into(),
            cluster_machine: "demo-mm".into(),
            wait_seconds: 0,
            prism_url: String::new(),
        })
        .await;
    let body = serde_json::from_str(&response.body).expect("JSON body");
    (response.status, body)
}

fn now() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .expect("clock")
        .as_secs() as i64
}

/// An unsigned ID token with `claims` (the API doesn't check signatures).
fn id_token(claims: Value) -> String {
    use std::fmt::Write;
    // base64url without padding, by hand: the test has no base64 crate.
    const ABC: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let enc = |bytes: &[u8]| {
        let mut out = String::new();
        for chunk in bytes.chunks(3) {
            let n = chunk
                .iter()
                .enumerate()
                .fold(0u32, |n, (i, b)| n | u32::from(*b) << (16 - 8 * i));
            for i in 0..=chunk.len() {
                let _ = write!(out, "{}", ABC[(n >> (18 - 6 * i) & 63) as usize] as char);
            }
        }
        out
    };
    format!(
        "{}.{}.signature",
        enc(br#"{"alg":"ES384"}"#),
        enc(claims.to_string().as_bytes())
    )
}

#[tokio::test(flavor = "multi_thread")]
async fn signing_in_reading_and_signing_out() {
    let dir = tempfile::tempdir().expect("temp dir");
    let replica = open_replica(dir.path().display().to_string(), false)
        .await
        .expect("open");

    let (status, body) = call(&replica, "GET", "/v1/quickme", None).await;
    assert_eq!(status, 200);
    assert_eq!(body["signedIn"], false);
    let (status, body) = call(&replica, "GET", "/v1/quickme/access-token", None).await;
    assert_eq!((status, body["code"].as_str()), (404, Some("not_found")));

    // A mail account of the owner's own, and one QuickMe added.
    let accounts = json!({"accounts": [
        {"id": "w", "email": "me@world4you.at", "protocol": "imap_smtp", "password": "p"},
        {"id": "g", "email": "me@gmail.com", "protocol": "imap_smtp", "auth": "quickme", "quickmeTarget": "gmail"},
    ]});
    let (status, body) = call(&replica, "PUT", "/v1/settings/mail", Some(accounts.clone())).await;
    assert_eq!((status, &body), (200, &accounts));
    let (status, body) = call(
        &replica,
        "PUT",
        "/v1/settings/mail",
        Some(json!({"accounts": [{"id": "x", "email": "x@gmail.com", "protocol": "imap_smtp", "auth": "quickme"}]})),
    )
    .await;
    assert_eq!((status, body["code"].as_str()), (400, Some("invalid")));

    let sign_in = json!({
        "refreshToken": "rt-secret",
        "accessToken": "at-secret",
        "expiresIn": 3600,
        "idToken": id_token(json!({"sub": "u1", "username": "david", "email": "d@quickme.at", "name": "David"})),
    });
    let (status, body) = call(
        &replica,
        "PUT",
        "/v1/quickme/session",
        Some(sign_in.clone()),
    )
    .await;
    assert_eq!(status, 200, "{body}");
    assert_eq!(
        (
            &body["signedIn"],
            &body["username"],
            &body["email"],
            &body["name"],
            &body["identities"],
            &body["error"]
        ),
        (
            &json!(true),
            &json!("david"),
            &json!("d@quickme.at"),
            &json!("David"),
            &json!([]),
            &json!("")
        )
    );
    let expires = body["expiresAt"].as_i64().unwrap();
    assert!(
        (now() + 3590..=now() + 3600).contains(&expires),
        "{expires}"
    );
    assert!(!body.to_string().contains("secret"));
    let (_, read) = call(&replica, "GET", "/v1/quickme", None).await;
    assert_eq!(read, body);

    // The token the phone's mail tools use.
    let (status, body) = call(&replica, "GET", "/v1/quickme/access-token", None).await;
    assert_eq!(
        (status, body),
        (
            200,
            json!({"accessToken": "at-secret", "expiresAt": expires})
        )
    );

    // Bad hand-overs are refused.
    for (field, value) in [
        ("refreshToken", json!("")),
        ("expiresIn", json!(0)),
        ("idToken", json!("not-a-jwt")),
        ("idToken", json!(id_token(json!({"email": "no subject"})))),
    ] {
        let mut bad = sign_in.clone();
        bad[field] = value;
        let (status, body) = call(&replica, "PUT", "/v1/quickme/session", Some(bad)).await;
        assert_eq!(status, 400, "{field}: {body}");
    }

    // Signing out forgets the session and the accounts it connected.
    let (status, body) = call(&replica, "DELETE", "/v1/quickme", None).await;
    assert_eq!((status, &body["signedIn"]), (200, &json!(false)));
    let (_, body) = call(&replica, "GET", "/v1/quickme", None).await;
    assert_eq!(body["signedIn"], false);
    let (status, _) = call(&replica, "GET", "/v1/quickme/access-token", None).await;
    assert_eq!(status, 404);
    let (_, mail) = call(&replica, "GET", "/v1/settings/mail", None).await;
    assert_eq!(
        mail["accounts"]
            .as_array()
            .unwrap()
            .iter()
            .map(|a| a["id"].as_str().unwrap())
            .collect::<Vec<_>>(),
        ["w"]
    );
    // Again: nothing left to remove.
    let (status, _) = call(&replica, "DELETE", "/v1/quickme", None).await;
    assert_eq!(status, 200);
    replica.shutdown().await.expect("shutdown");
}

#[tokio::test(flavor = "multi_thread")]
async fn moodle_sites_round_trip() {
    let dir = tempfile::tempdir().expect("temp dir");
    let replica = open_replica(dir.path().display().to_string(), false)
        .await
        .expect("open");
    let (status, body) = call(&replica, "GET", "/v1/settings/moodle", None).await;
    assert_eq!((status, body), (200, json!({"sites": []})));
    let sites = json!({"sites": [{
        "url": "https://elearning.fh-ooe.at",
        "token": "wstoken",
        "userId": 42,
        "fullName": "David",
        "siteName": "university eLearning",
    }]});
    let (status, body) = call(&replica, "PUT", "/v1/settings/moodle", Some(sites.clone())).await;
    assert_eq!((status, &body), (200, &sites));
    let (_, body) = call(&replica, "GET", "/v1/settings/moodle", None).await;
    assert_eq!(body, sites);
    for bad in [
        json!({}),
        json!({"sites": [{"url": "https://x"}]}),
        json!({"sites": [{"token": "t"}]}),
        json!({"sites": [{"url": "elearning", "token": "t"}]}),
        json!({"sites": ["x"]}),
    ] {
        let (status, body) = call(&replica, "PUT", "/v1/settings/moodle", Some(bad.clone())).await;
        assert_eq!(
            (status, body["code"].as_str()),
            (400, Some("invalid")),
            "{bad}"
        );
    }
    replica.shutdown().await.expect("shutdown");
}
