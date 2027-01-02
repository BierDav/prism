//! Fleet publishes one encrypted and signed bundle to several hosts. The phone
//! selects the highest valid revision. No host needs the decryption key.

use crate::admin::{error, unavailable};
use crate::authorize::{DeviceIdentity, MachineIdentity};
use crate::http::AppState;
use axum::{
    Extension, Json,
    body::Bytes,
    extract::State,
    http::{StatusCode, header},
    response::{IntoResponse, Response},
};
use data_encoding::BASE64;
use prism_state::{Notification, SettingRow};
use ring::signature::{ECDSA_P256_SHA256_ASN1, UnparsedPublicKey};
use serde::{Deserialize, Serialize};
use serde_json::json;

pub const SETTINGS_KEY: &str = "android.bundle.";
const MAX_BODY: usize = 64 << 10;
const SIGNER: &str = "PRISM_SETTINGS_SIGNER";

// Serialize compare-and-save on this host. Only its local process publishes.
static WRITER: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

#[derive(Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
struct Bundle {
    device: String,
    revision: i64,
    bundle: String,
    signature: String,
}

impl Bundle {
    fn valid(&self, signer: &str) -> bool {
        if self.revision <= 0 || !crate::auth::is_valid_machine_name(&self.device) {
            return false;
        }
        let (Ok(key), Ok(sealed), Ok(signature)) = (
            BASE64.decode(signer.as_bytes()),
            BASE64.decode(self.bundle.as_bytes()),
            BASE64.decode(self.signature.as_bytes()),
        ) else {
            return false;
        };
        let mut message =
            format!("prism-settings-v1\n{}\n{}\n", self.device, self.revision).into_bytes();
        message.extend_from_slice(&sealed);
        sealed.len() > 12 + 16
            && UnparsedPublicKey::new(&ECDSA_P256_SHA256_ASN1, key)
                .verify(&message, &signature)
                .is_ok()
    }
}

async fn stored(state: &AppState, device: &str) -> Result<Option<Bundle>, String> {
    let value = state
        .client
        .get_setting(&format!("{SETTINGS_KEY}{device}"))
        .await
        .map_err(|e| e.to_string())?;
    value
        .map(|s| {
            serde_json::from_str::<Bundle>(&s)
                .ok()
                .filter(|b| b.device == device)
                .ok_or_else(|| "bad stored bundle".to_owned())
        })
        .transpose()
}

/// The identity comes only from the authenticated device token.
pub(crate) async fn get_settings(
    State(state): State<AppState>,
    Extension(DeviceIdentity(device)): Extension<DeviceIdentity>,
) -> Response {
    match stored(&state, &device).await {
        Ok(Some(bundle)) => ([(header::CACHE_CONTROL, "no-store")], Json(bundle)).into_response(),
        Ok(None) => error(
            StatusCode::NOT_FOUND,
            "No settings for this device.",
            "not_found",
        ),
        Err(r) => unavailable("android settings", r),
    }
}

pub(crate) async fn put_settings(
    State(state): State<AppState>,
    Extension(MachineIdentity(publisher)): Extension<MachineIdentity>,
    body: Bytes,
) -> Response {
    if body.len() > MAX_BODY {
        return error(
            StatusCode::PAYLOAD_TOO_LARGE,
            "Settings bundle too large.",
            "invalid",
        );
    }
    let Some(signer) = (state.secrets)(SIGNER) else {
        return unavailable("android settings", "no trusted publisher key");
    };
    let Some(bundle) = serde_json::from_slice::<Bundle>(&body)
        .ok()
        .filter(|b| b.valid(&signer))
    else {
        return error(
            StatusCode::BAD_REQUEST,
            "Invalid signed settings bundle.",
            "invalid",
        );
    };
    let _guard = WRITER.lock().await;
    let current = match stored(&state, &bundle.device).await {
        Ok(c) => c,
        Err(r) => return unavailable("android settings", r),
    };
    if current
        .as_ref()
        .is_some_and(|c| c != &bundle && c.revision >= bundle.revision)
    {
        return error(
            StatusCode::CONFLICT,
            "Settings revision is stale or already used.",
            "conflict",
        );
    }
    let changed = current.as_ref() != Some(&bundle);
    if changed {
        let key = format!("{SETTINGS_KEY}{}", bundle.device);
        let value = serde_json::to_string(&bundle).expect("serializing a settings bundle");
        if let Err(err) = state
            .client
            .set_setting(&key, &value, (state.now_fn)())
            .await
        {
            return unavailable("android settings", err);
        }
        eprintln!(
            "prism-worker: signed settings published for {} by {publisher}",
            bundle.device
        );
    }
    Json(json!({ "device": bundle.device, "changed": changed })).into_response()
}

/// The push carries no settings or credentials. All mirrors use the same event ID.
pub fn settings_pushes(rows: &[SettingRow], now: i64) -> Vec<Notification> {
    rows.iter()
        .filter(|row| now - row.updated_at < 86_400)
        .filter_map(|row| {
            let device = row.key.strip_prefix(SETTINGS_KEY)?;
            let bundle: Bundle = serde_json::from_str(&row.value).ok()?;
            Some(Notification {
                kind: "app.settings".into(),
                key: format!("app.settings:{device}:{}", bundle.revision),
                time: row.updated_at,
                title: "Prism settings".into(),
                body: format!("New settings for {device}."),
                device: device.to_string(),
                ..Notification::default()
            })
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    // Disposable key and bundle generated by android/publish.py. The app tests
    // decrypt this same fixture.
    const SIGNER: &str =
        "BPnfwdJuAV8Oycdq8mkcJaSwvzrb6/PWIP/5pE0haQLOstxgSvrmSjr64r9sV7ZAdEDIa89FabPb5uLKHHYF2pw=";
    const BUNDLE: &str = r#"{"device":"demo-pixel","revision":1798817882763379,"bundle":"V+HtooBMP2Cgo0bVf6Llk2NXlVued31KHxyOe/IzcUTWPfrcRhxsTeNPo4avCw4TOSZEMaLTgzc4cYgHshS8oDvXODw4e6+6IgS5J5fNaYxmJqc=","signature":"MEUCIQC//HwEyAd/hE3gElDvUayNgBepcHEEq8j4SidoqjtiDQIgZ/6YGVXNz6fYVdz6O2a4eVt/h5SE4Etagxe0DUF62dY="}"#;

    #[test]
    fn signature_binds_ciphertext_recipient_and_revision() {
        let mut b: Bundle = serde_json::from_str(BUNDLE).unwrap();
        assert!(b.valid(SIGNER));
        b.revision += 1;
        assert!(!b.valid(SIGNER));
        b.revision -= 1;
        b.device = "other".into();
        assert!(!b.valid(SIGNER));
        b.device = "demo-pixel".into();
        b.bundle.replace_range(0..1, "W");
        assert!(!b.valid(SIGNER));
        assert!(
            serde_json::from_str::<Bundle>(r#"{"device":"demo-pixel","settings":{"key":"value"}}"#)
                .is_err()
        );
    }
}
