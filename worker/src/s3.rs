//! The little of S3 that Prism needs: putting an object and asking for its
//! size, path-style, signed with AWS Signature Version 4.

use hmac::{Hmac, Mac};
use sha2::{Digest, Sha256};
use std::sync::OnceLock;
use std::time::Duration;

/// Every S3 server of our own takes any region, as long as it is signed.
const REGION: &str = "us-east-1";

pub(crate) struct Bucket<'a> {
    /// The server, without the bucket: `https://s3.example`.
    pub url: &'a str,
    pub name: &'a str,
    pub key_id: &'a str,
    pub secret: &'a str,
}

/// Why S3 didn't do it, in words that hold nothing of the request.
#[derive(Debug)]
pub(crate) enum S3Error {
    Unreachable,
    Status(u16),
}

impl std::fmt::Display for S3Error {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            S3Error::Unreachable => write!(f, "S3 can't be reached"),
            S3Error::Status(status) => write!(f, "S3 answered HTTP {status}"),
        }
    }
}

pub(crate) fn hex_sha256(data: &[u8]) -> String {
    data_encoding::HEXLOWER.encode(&Sha256::digest(data))
}

fn hmac(key: &[u8], data: &str) -> Vec<u8> {
    let mut mac = Hmac::<Sha256>::new_from_slice(key).expect("HMAC takes any key");
    mac.update(data.as_bytes());
    mac.finalize().into_bytes().to_vec()
}

/// The `Authorization` header for a request without a query. `headers` are the
/// signed ones, lowercase and sorted; `path` needs no escaping. `at` is
/// `YYYYMMDDTHHMMSSZ`.
fn authorization(
    (key_id, secret): (&str, &str),
    method: &str,
    path: &str,
    headers: &[(&str, &str)],
    body_sha256: &str,
    at: &str,
) -> String {
    let names: Vec<&str> = headers.iter().map(|(name, _)| *name).collect();
    let names = names.join(";");
    let lines: String = headers.iter().map(|(n, v)| format!("{n}:{v}\n")).collect();
    let request = format!("{method}\n{path}\n\n{lines}\n{names}\n{body_sha256}");
    let day = &at[..8];
    let scope = format!("{day}/{REGION}/s3/aws4_request");
    let to_sign = format!(
        "AWS4-HMAC-SHA256\n{at}\n{scope}\n{}",
        hex_sha256(request.as_bytes())
    );
    let key = [day, REGION, "s3", "aws4_request"]
        .iter()
        .fold(format!("AWS4{secret}").into_bytes(), |key, part| {
            hmac(&key, part)
        });
    let signature = data_encoding::HEXLOWER.encode(&hmac(&key, &to_sign));
    format!(
        "AWS4-HMAC-SHA256 Credential={key_id}/{scope},SignedHeaders={names},Signature={signature}"
    )
}

fn client() -> &'static reqwest::Client {
    static CLIENT: OnceLock<reqwest::Client> = OnceLock::new();
    CLIENT.get_or_init(|| {
        reqwest::Client::builder()
            .timeout(Duration::from_secs(60))
            .connect_timeout(Duration::from_secs(5))
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .expect("an HTTP client")
    })
}

impl Bucket<'_> {
    async fn request(
        &self,
        method: reqwest::Method,
        key: &str,
        body: Vec<u8>,
        content_type: Option<&str>,
    ) -> Result<reqwest::Response, S3Error> {
        debug_assert!(
            key.bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"/._-".contains(&b))
        );
        let path = format!("/{}/{key}", self.name);
        let url = reqwest::Url::parse(&format!("{}{path}", self.url.trim_end_matches('/')))
            .map_err(|_| S3Error::Unreachable)?;
        let host = match (url.host_str(), url.port()) {
            (Some(host), Some(port)) => format!("{host}:{port}"),
            (Some(host), None) => host.to_string(),
            (None, _) => return Err(S3Error::Unreachable),
        };
        let at = chrono::Utc::now().format("%Y%m%dT%H%M%SZ").to_string();
        let sha256 = hex_sha256(&body);
        let signed = [
            ("host", host.as_str()),
            ("x-amz-content-sha256", &sha256),
            ("x-amz-date", &at),
        ];
        let auth = authorization(
            (self.key_id, self.secret),
            method.as_str(),
            &path,
            &signed,
            &sha256,
            &at,
        );
        let mut request = client()
            .request(method, url)
            .header("x-amz-content-sha256", &sha256)
            .header("x-amz-date", &at)
            .header("authorization", auth);
        if let Some(content_type) = content_type {
            request = request.header("content-type", content_type).body(body);
        }
        request.send().await.map_err(|_| S3Error::Unreachable)
    }

    pub async fn put(&self, key: &str, content_type: &str, body: Vec<u8>) -> Result<(), S3Error> {
        let answer = self
            .request(reqwest::Method::PUT, key, body, Some(content_type))
            .await?;
        if answer.status().is_success() {
            Ok(())
        } else {
            Err(S3Error::Status(answer.status().as_u16()))
        }
    }

    /// The object's size; None when it isn't there.
    pub async fn size(&self, key: &str) -> Result<Option<u64>, S3Error> {
        let answer = self
            .request(reqwest::Method::HEAD, key, Vec::new(), None)
            .await?;
        match answer.status().as_u16() {
            404 => Ok(None),
            200 => Ok(answer
                .headers()
                .get("content-length")
                .and_then(|v| v.to_str().ok()?.parse().ok())),
            status => Err(S3Error::Status(status)),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The "GET Object" example of AWS's Signature Version 4 documentation.
    #[test]
    fn signs_as_aws_documents() {
        let empty = hex_sha256(b"");
        let auth = authorization(
            (
                "AKIAIOSFODNN7EXAMPLE",
                "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY",
            ),
            "GET",
            "/test.txt",
            &[
                ("host", "examplebucket.s3.amazonaws.com"),
                ("range", "bytes=0-9"),
                ("x-amz-content-sha256", &empty),
                ("x-amz-date", "20130524T000000Z"),
            ],
            &empty,
            "20130524T000000Z",
        );
        assert!(
            auth.ends_with(
                "Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41"
            ),
            "{auth}"
        );
    }
}
