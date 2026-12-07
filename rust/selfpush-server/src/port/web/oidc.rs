//! Go's oidc.go: sign-in and identity linking with an OpenID provider, with
//! what go-oidc and oauth2 check done here: discovery, the authorization
//! request with PKCE, the code exchange, ID token and UserInfo validation.

use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use axum::response::Response;
use base64::Engine;
use base64::engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD};
use jsonwebtoken::jwk::{Jwk, JwkSet};
use jsonwebtoken::{Algorithm, DecodingKey, Validation};
use rusqlite::{OptionalExtension, params};
use serde_json::Value;
use sha2::{Digest, Sha256, Sha384, Sha512};

use super::App;
use super::admin::{AdminErr, INVITE_LINK, use_invite};
use super::auth::{
    Actor, MAX_USERNAME_LEN, StartError, go_quote, normalize_username, valid_username,
};
use super::config::OidcConfig;
use super::goenc::{self, constant_time_eq, now_unix, rand_text, random_bytes};
use super::gotmpl::{self, obj};
use super::httpx::{self, Cookie, Req, Resp};
use super::limiter::KeyedLimiter;
use super::urlx::{encode_values, query_escape};

pub const CALLBACK_PATH: &str = "/auth/oidc/callback";
const TXN_TIMEOUT: i64 = 600;
const MAX_PENDING: usize = 1000;
const HTTP_TIMEOUT: Duration = Duration::from_secs(10);
/// go-oidc's allowance for a `nbf` in the future.
const NBF_LEEWAY: i64 = 300;

/// The asymmetric algorithms Go accepts, in Go's order. jsonwebtoken cannot
/// verify ES512, so such a token never finds a key here.
const GO_SIGNING_ALGS: &[&str] = &[
    "RS256", "RS384", "RS512", "ES256", "ES384", "ES512", "PS256", "PS384", "PS512", "EdDSA",
];
/// One authorization request, bound to the browser by a cookie.
#[derive(Clone, Default)]
pub struct Txn {
    state: String,
    nonce: String,
    verifier: String,
    pub link_user: String,
    pub link_invite: String,
    expires: i64,
}

struct Identity {
    subject: String,
    username: String,
    groups: Vec<String>,
}

/// The provider's metadata, fetched once.
struct Provider {
    auth_url: String,
    token_url: String,
    userinfo_url: String,
    jwks_url: String,
}

/// Why a code exchange or validation failed. `Unavailable` is a provider
/// that could not be reached, as Go's `errOIDCUnavailable`.
enum VerifyErr {
    Unavailable(String),
    Invalid(String),
}

pub struct Oidc {
    pub cfg: OidcConfig,
    redirect_url: String,
    cookie_name: String,
    http: reqwest::Client,
    start_limit: KeyedLimiter,
    provider: tokio::sync::Mutex<Option<Arc<Provider>>>,
    keys: Mutex<Vec<Jwk>>,
    pending: Mutex<HashMap<String, Txn>>,
}

impl Oidc {
    pub fn new(cfg: OidcConfig, public_url: &str, secure: bool) -> Oidc {
        Oidc {
            cfg,
            redirect_url: format!("{public_url}{CALLBACK_PATH}"),
            cookie_name: if secure {
                "__Host-selfpush_oidc".into()
            } else {
                "selfpush_oidc".into()
            },
            http: reqwest::Client::builder()
                .timeout(HTTP_TIMEOUT)
                .build()
                // INFALLIBLE: Go's http.Client cannot fail to build; reqwest fails only if the TLS backend cannot start.
                .expect("OIDC HTTP client"),
            start_limit: KeyedLimiter::new(6.0, 20, 10000),
            provider: tokio::sync::Mutex::new(None),
            keys: Mutex::new(Vec::new()),
            pending: Mutex::new(HashMap::new()),
        }
    }

    fn pending(&self) -> std::sync::MutexGuard<'_, HashMap<String, Txn>> {
        self.pending.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn put(&self, key: String, txn: Txn, now: i64) -> bool {
        let mut p = self.pending();
        if p.len() >= MAX_PENDING {
            p.retain(|_, v| now < v.expires);
            if p.len() >= MAX_PENDING {
                return false;
            }
        }
        p.insert(key, txn);
        true
    }

    /// Removes the transaction, so each authorization response works once.
    fn take(&self, key: &str, now: i64) -> Option<Txn> {
        self.pending().remove(key).filter(|t| now < t.expires)
    }

    /// Whether the groups admit the identity, and whether they make it an administrator.
    fn admission(&self, groups: &[String]) -> (bool, bool) {
        let mut allowed = false;
        let mut admin = false;
        for g in groups {
            admin = admin || self.cfg.admin_groups.contains(g);
            allowed = allowed || self.cfg.allowed_groups.contains(g);
        }
        (allowed || admin, admin)
    }

    /// Fetches provider metadata once; failures are not cached.
    async fn discover(&self) -> Result<Arc<Provider>, String> {
        let mut p = self.provider.lock().await;
        if let Some(p) = p.as_ref() {
            return Ok(p.clone());
        }
        let url = format!(
            "{}/.well-known/openid-configuration",
            self.cfg.issuer.trim_end_matches('/')
        );
        let resp = self
            .http
            .get(&url)
            .send()
            .await
            .map_err(|e| goenc::go_http_error("GET", &url, &e))?;
        let status = resp.status();
        let body = resp.bytes().await.map_err(|e| e.to_string())?;
        if status != reqwest::StatusCode::OK {
            return Err(format!("{status}: {}", String::from_utf8_lossy(&body)));
        }
        let doc: Value = serde_json::from_slice(&body)
            .map_err(|e| format!("oidc: failed to decode provider discovery object: {e}"))?;
        let field = |k: &str| doc.get(k).and_then(Value::as_str).unwrap_or("").to_string();
        if field("issuer") != self.cfg.issuer {
            return Err(format!(
                "oidc: issuer did not match the issuer returned by provider, expected {:?} got {:?}",
                self.cfg.issuer,
                field("issuer")
            ));
        }
        let provider = Arc::new(Provider {
            auth_url: field("authorization_endpoint"),
            token_url: field("token_endpoint"),
            userinfo_url: field("userinfo_endpoint"),
            jwks_url: field("jwks_uri"),
        });
        *p = Some(provider.clone());
        Ok(provider)
    }

    /// oauth2's `AuthCodeURL` with the nonce and an S256 challenge.
    fn auth_code_url(&self, p: &Provider, txn: &Txn) -> String {
        let challenge = URL_SAFE_NO_PAD.encode(Sha256::digest(txn.verifier.as_bytes()));
        let query = encode_values(&[
            ("response_type", "code"),
            ("client_id", &self.cfg.client_id),
            ("redirect_uri", &self.redirect_url),
            ("scope", "openid profile groups"),
            ("state", &txn.state),
            ("nonce", &txn.nonce),
            ("code_challenge_method", "S256"),
            ("code_challenge", &challenge),
        ]);
        let sep = if p.auth_url.contains('?') { '&' } else { '?' };
        format!("{}{sep}{query}", p.auth_url)
    }

    /// Go's `verifyOIDC`: redeems the code and validates the ID token and
    /// UserInfo. The code itself is never logged.
    async fn verify(&self, code: &str, txn: &Txn) -> Result<Identity, VerifyErr> {
        use VerifyErr::{Invalid, Unavailable};
        if code.is_empty() {
            return Err(Invalid("missing authorization code".into()));
        }
        let p = self
            .discover()
            .await
            .map_err(|e| Unavailable(format!("discovery: {e}")))?;
        let (access, token_type, raw) = self.exchange(&p, code, txn).await?;
        if raw.is_empty() {
            return Err(Invalid("token response has no ID token".into()));
        }
        let (claims, alg) = self
            .verify_id_token(&p, &raw)
            .await
            .map_err(|e| Invalid(format!("ID token: {e}")))?;
        let subject = claims.get("sub").and_then(Value::as_str).unwrap_or("");
        if subject.is_empty() {
            return Err(Invalid("ID token has no subject".into()));
        }
        let nonce = claims.get("nonce").and_then(Value::as_str).unwrap_or("");
        if !constant_time_eq(nonce.as_bytes(), txn.nonce.as_bytes()) {
            return Err(Invalid("ID token nonce mismatch".into()));
        }
        let at_hash = claims.get("at_hash").and_then(Value::as_str).unwrap_or("");
        if !at_hash.is_empty() && access_token_hash(&alg, &access) != at_hash {
            return Err(Invalid(
                "ID token: access token hash does not match value in ID token".into(),
            ));
        }
        let info = self
            .userinfo(&p, &access, &token_type)
            .await
            .map_err(|e| Invalid(format!("UserInfo: {e}")))?;
        if info.get("sub").and_then(Value::as_str).unwrap_or("") != subject {
            return Err(Invalid(
                "UserInfo subject does not match the ID token".into(),
            ));
        }
        let username = go_string(&info, "preferred_username", "")
            .map_err(|e| Invalid(format!("UserInfo claims: {e}")))?;
        let groups = match info.get("groups") {
            None | Some(Value::Null) => Vec::new(),
            Some(Value::Array(a)) => {
                let mut out = Vec::new();
                for g in a {
                    match g {
                        Value::String(s) => out.push(s.clone()),
                        Value::Null => out.push(String::new()),
                        v => {
                            return Err(Invalid(format!(
                                "UserInfo claims: json: cannot unmarshal {} into Go struct field .groups of type string",
                                goenc::json_kind(v)
                            )));
                        }
                    }
                }
                out
            }
            Some(v) => {
                return Err(Invalid(format!(
                    "UserInfo claims: json: cannot unmarshal {} into Go struct field .groups of type []string",
                    goenc::json_kind(v)
                )));
            }
        };
        Ok(Identity {
            subject: subject.to_string(),
            username,
            groups,
        })
    }

    /// oauth2's `Exchange` with the client in the Authorization header:
    /// the access token, its type and the raw ID token.
    async fn exchange(
        &self,
        p: &Provider,
        code: &str,
        txn: &Txn,
    ) -> Result<(String, String, String), VerifyErr> {
        use VerifyErr::{Invalid, Unavailable};
        let body = encode_values(&[
            ("grant_type", "authorization_code"),
            ("code", code),
            ("redirect_uri", &self.redirect_url),
            ("code_verifier", &txn.verifier),
        ]);
        let basic = STANDARD.encode(format!(
            "{}:{}",
            query_escape(&self.cfg.client_id),
            query_escape(&self.cfg.client_secret)
        ));
        let resp = self
            .http
            .post(&p.token_url)
            .header("content-type", "application/x-www-form-urlencoded")
            .header("authorization", format!("Basic {basic}"))
            .body(body)
            .send()
            .await
            .map_err(|e| {
                Unavailable(format!(
                    "token request: {}",
                    goenc::go_http_error("POST", &p.token_url, &e)
                ))
            })?;
        let status = resp.status().as_u16();
        let ctype = resp
            .headers()
            .get("content-type")
            .and_then(|v| v.to_str().ok())
            .unwrap_or("")
            .to_string();
        let bytes = resp
            .bytes()
            .await
            .map_err(|e| Unavailable(format!("token request: {e}")))?;
        let bytes = &bytes[..bytes.len().min(1 << 20)];
        let media = ctype.split(';').next().unwrap_or("").trim().to_string();
        let form = media == "application/x-www-form-urlencoded" || media == "text/plain";
        let field = |k: &str| -> String {
            if form {
                form_value(bytes, k)
            } else {
                serde_json::from_slice::<Value>(bytes)
                    .ok()
                    .and_then(|v| v.get(k).and_then(Value::as_str).map(str::to_string))
                    .unwrap_or_default()
            }
        };
        if !(200..=299).contains(&status) {
            let code = field("error");
            return Err(Invalid(format!(
                "token request rejected: {}",
                truncate(&code, 64)
            )));
        }
        if !form && serde_json::from_slice::<Value>(bytes).is_err() {
            return Err(Unavailable(
                "token request: oauth2: cannot parse json".into(),
            ));
        }
        let access = field("access_token");
        if access.is_empty() {
            return Err(Unavailable(
                "token request: oauth2: server response missing access_token".into(),
            ));
        }
        Ok((access, field("token_type"), field("id_token")))
    }

    /// go-oidc's `IDTokenVerifier.Verify`: the algorithm, then the signature
    /// with the provider's keys (fetched again when none of them fits), then
    /// the claims.
    async fn verify_id_token(&self, p: &Provider, raw: &str) -> Result<(Value, String), String> {
        let (alg_name, kid) = parse_signed(raw).map_err(|e| format!("oidc: malformed jwt: {e}"))?;
        self.verify_signature(p, raw, &alg_name, &kid)
            .await
            .map_err(|e| format!("failed to verify signature: {e}"))?;
        let parts: Vec<&str> = raw.split('.').collect();
        let bad_claims = |e: &str| format!("oidc: failed to unmarshal claims: {e}");
        let claims: Value = URL_SAFE_NO_PAD
            .decode(parts[1])
            .map_err(|e| bad_claims(&e.to_string()))
            .and_then(|b| serde_json::from_slice(&b).map_err(|e| bad_claims(&e.to_string())))?;
        if !claims.is_object() {
            return Err(bad_claims(&format!(
                "json: cannot unmarshal {} into Go value of type oidc.idToken",
                goenc::json_kind(&claims)
            )));
        }
        for field in ["iss", "sub", "nonce", "at_hash"] {
            go_string(&claims, field, "idToken").map_err(|e| bad_claims(&e))?;
        }
        let audience: Vec<String> = match claims.get("aud") {
            None => Vec::new(),
            Some(Value::Null) => vec![String::new()],
            Some(Value::String(a)) => vec![a.clone()],
            Some(Value::Array(list)) => {
                let mut out = Vec::new();
                for v in list {
                    match v {
                        Value::String(a) => out.push(a.clone()),
                        Value::Null => out.push(String::new()),
                        v => {
                            return Err(bad_claims(&format!(
                                "json: cannot unmarshal {} into Go value of type string",
                                goenc::json_kind(v)
                            )));
                        }
                    }
                }
                out
            }
            Some(v) => {
                return Err(bad_claims(&format!(
                    "json: cannot unmarshal {} into Go value of type []string",
                    goenc::json_kind(v)
                )));
            }
        };
        let exp = go_json_time(&claims, "exp").map_err(|e| bad_claims(&e))?;
        go_json_time(&claims, "iat").map_err(|e| bad_claims(&e))?;
        let nbf = match claims.get("nbf") {
            None | Some(Value::Null) => None,
            _ => go_json_time(&claims, "nbf").map_err(|e| bad_claims(&e))?,
        };
        let issuer = claims.get("iss").and_then(Value::as_str).unwrap_or("");
        if issuer != self.cfg.issuer {
            return Err(format!(
                "oidc: id token issued by a different provider, expected {:?} got {issuer:?}",
                self.cfg.issuer
            ));
        }
        if !audience.contains(&self.cfg.client_id) {
            let got: Vec<String> = audience.iter().map(|a| format!("{a:?}")).collect();
            return Err(format!(
                "oidc: expected audience {:?} got [{}]",
                self.cfg.client_id,
                got.join(" ")
            ));
        }
        let now = goenc::now_nanos() as i64;
        let (now_s, now_n) = (
            now.div_euclid(1_000_000_000),
            now.rem_euclid(1_000_000_000) as u32,
        );
        let expired = match exp {
            None => true,
            Some(e) => e < now_s || (e == now_s && now_n > 0),
        };
        if expired {
            let expiry = exp.map_or(goenc::GO_ZERO_TIME.to_string(), |e| {
                goenc::go_time(e, 0, false)
            });
            return Err(format!("oidc: token is expired (Token Expiry: {expiry})"));
        }
        if let Some(nbf) = nbf
            && now_s + NBF_LEEWAY < nbf
        {
            return Err(format!(
                "oidc: current time {} before the nbf (not before) time: {}",
                goenc::go_time(now_s, now_n, true),
                goenc::go_time(nbf, 0, false)
            ));
        }
        Ok((claims, alg_name.to_string()))
    }

    /// go-oidc's `RemoteKeySet.verify`: the cached keys, then the provider's
    /// current ones when none of them fits.
    async fn verify_signature(
        &self,
        p: &Provider,
        raw: &str,
        alg_name: &str,
        kid: &str,
    ) -> Result<(), String> {
        let alg: Option<Algorithm> = alg_name.parse().ok();
        let fits = |keys: &[Jwk]| match alg {
            Some(a) => verify_with(raw, a, kid, keys),
            None if alg_name == "ES512" => verify_es512(raw, kid, keys),
            None => false,
        };
        let cached = self.keys.lock().unwrap_or_else(|e| e.into_inner()).clone();
        if fits(&cached) {
            return Ok(());
        }
        let fresh = self
            .fetch_keys(p)
            .await
            .map_err(|e| format!("fetching keys {e}"))?;
        let ok = fits(&fresh);
        *self.keys.lock().unwrap_or_else(|e| e.into_inner()) = fresh;
        if ok {
            Ok(())
        } else {
            Err("failed to verify id token signature".into())
        }
    }

    /// go-oidc's `RemoteKeySet.updateKeys`.
    async fn fetch_keys(&self, p: &Provider) -> Result<Vec<Jwk>, String> {
        let resp = self
            .http
            .get(&p.jwks_url)
            .header("cache-control", "no-cache")
            .send()
            .await
            .map_err(|e| {
                format!(
                    "oidc: get keys failed {}",
                    goenc::go_http_error("GET", &p.jwks_url, &e)
                )
            })?;
        let status = resp.status();
        let ctype = resp
            .headers()
            .get("content-type")
            .and_then(|v| v.to_str().ok())
            .unwrap_or("")
            .to_string();
        let body = resp
            .bytes()
            .await
            .map_err(|e| format!("unable to read response body: {e}"))?;
        let text = String::from_utf8_lossy(&body);
        if status != reqwest::StatusCode::OK {
            return Err(format!("oidc: get keys failed: {status} {text}"));
        }
        let set: JwkSet = serde_json::from_slice(&body).map_err(|e| {
            let why = if media_type(&ctype) == "application/json" {
                format!("got Content-Type = application/json, but could not unmarshal as JSON: {e}")
            } else {
                format!("expected Content-Type = application/json, got {ctype:?}: {e}")
            };
            format!("oidc: failed to decode keys: {why} {text}")
        })?;
        Ok(set.keys)
    }

    /// go-oidc's `UserInfo`.
    async fn userinfo(
        &self,
        p: &Provider,
        access: &str,
        token_type: &str,
    ) -> Result<Value, String> {
        if p.userinfo_url.is_empty() {
            return Err("oidc: user info endpoint is not supported by this provider".into());
        }
        let kind = if token_type.eq_ignore_ascii_case("bearer") || token_type.is_empty() {
            "Bearer".to_string()
        } else if token_type.eq_ignore_ascii_case("mac") {
            "MAC".into()
        } else if token_type.eq_ignore_ascii_case("basic") {
            "Basic".into()
        } else {
            token_type.to_string()
        };
        let resp = self
            .http
            .get(&p.userinfo_url)
            .header("authorization", format!("{kind} {access}"))
            .send()
            .await
            .map_err(|e| goenc::go_http_error("GET", &p.userinfo_url, &e))?;
        let status = resp.status();
        let ctype = resp
            .headers()
            .get("content-type")
            .and_then(|v| v.to_str().ok())
            .unwrap_or("")
            .to_string();
        let mut body = resp.bytes().await.map_err(|e| e.to_string())?.to_vec();
        if status != reqwest::StatusCode::OK {
            return Err(format!("{status}: {}", String::from_utf8_lossy(&body)));
        }
        // A provider may sign the claims; they are checked with its keys.
        if media_type(&ctype) == "application/jwt" {
            let raw = String::from_utf8_lossy(&body).into_owned();
            let checked = match parse_signed(&raw) {
                Err(e) => Err(format!("oidc: malformed jwt: {e}")),
                Ok((alg, kid)) => self.verify_signature(p, &raw, &alg, &kid).await,
            };
            checked.map_err(|e| format!("oidc: invalid userinfo jwt signature {e}"))?;
            body = raw
                .split('.')
                .nth(1)
                .and_then(|b| URL_SAFE_NO_PAD.decode(b).ok())
                .unwrap_or_default();
        }
        let bad = |e: String| format!("oidc: failed to decode userinfo: {e}");
        let info: Value = serde_json::from_slice(&body).map_err(|e| bad(e.to_string()))?;
        if !info.is_object() {
            return Err(bad(format!(
                "json: cannot unmarshal {} into Go value of type oidc.userInfoRaw",
                goenc::json_kind(&info)
            )));
        }
        for field in ["sub", "profile", "email"] {
            go_string(&info, field, "userInfoRaw").map_err(bad)?;
        }
        Ok(info)
    }
}

/// Tries each key with the token's key ID, or every key when it has none.
/// go-jose's `ParseSigned` with Go's algorithms: the algorithm and key ID.
fn parse_signed(raw: &str) -> Result<(String, String), String> {
    let parts: Vec<&str> = raw.split('.').collect();
    if parts.len() != 3 {
        return Err("go-jose/go-jose: compact JWS format must have three parts".into());
    }
    let header: Value = URL_SAFE_NO_PAD
        .decode(parts[0])
        .map_err(|e| e.to_string())
        .and_then(|b| serde_json::from_slice(&b).map_err(|e| e.to_string()))?;
    let alg = header.get("alg").and_then(Value::as_str).unwrap_or("");
    if !GO_SIGNING_ALGS.contains(&alg) {
        let expected: Vec<String> = GO_SIGNING_ALGS.iter().map(|a| format!("{a:?}")).collect();
        return Err(format!(
            "unexpected signature algorithm {alg:?}; expected [{}]",
            expected.join(" ")
        ));
    }
    let kid = header.get("kid").and_then(Value::as_str).unwrap_or("");
    Ok((alg.to_string(), kid.to_string()))
}

/// The media type of a Content-Type, lower case, as `mime.ParseMediaType`.
fn media_type(ctype: &str) -> String {
    ctype
        .split(';')
        .next()
        .unwrap_or("")
        .trim()
        .to_ascii_lowercase()
}

/// ES512, which jsonwebtoken cannot verify: P-521 with SHA-512, the
/// signature as r and s of 66 bytes each.
fn verify_es512(raw: &str, kid: &str, keys: &[Jwk]) -> bool {
    use jsonwebtoken::jwk::{AlgorithmParameters, EllipticCurve};
    use p521::ecdsa::signature::Verifier;
    use p521::ecdsa::{Signature, VerifyingKey};
    let Some((input, sig)) = raw.rsplit_once('.') else {
        return false;
    };
    let Some(sig) = URL_SAFE_NO_PAD
        .decode(sig)
        .ok()
        .and_then(|b| Signature::from_slice(&b).ok())
    else {
        return false;
    };
    let coord = |c: &str| -> Option<Vec<u8>> {
        let b = URL_SAFE_NO_PAD.decode(c).ok()?;
        (b.len() <= 66).then(|| [vec![0; 66 - b.len()], b].concat())
    };
    keys.iter()
        .filter(|k| kid.is_empty() || k.common.key_id.as_deref() == Some(kid))
        .any(|k| match &k.algorithm {
            AlgorithmParameters::EllipticCurve(ec) if ec.curve == EllipticCurve::P521 => {
                let (Some(x), Some(y)) = (coord(&ec.x), coord(&ec.y)) else {
                    return false;
                };
                let point = [vec![4], x, y].concat();
                VerifyingKey::from_sec1_bytes(&point)
                    .is_ok_and(|vk| vk.verify(input.as_bytes(), &sig).is_ok())
            }
            _ => false,
        })
}

fn verify_with(raw: &str, alg: Algorithm, kid: &str, keys: &[Jwk]) -> bool {
    let mut v = Validation::new(alg);
    v.validate_exp = false;
    v.validate_nbf = false;
    v.validate_aud = false;
    v.required_spec_claims.clear();
    v.leeway = 0;
    keys.iter()
        .filter(|k| kid.is_empty() || k.common.key_id.as_deref() == Some(kid))
        .filter_map(|k| DecodingKey::from_jwk(k).ok())
        .any(|key| jsonwebtoken::decode::<Value>(raw, &key, &v).is_ok())
}

/// A string field of a Go struct: absent or null is empty; any other kind is
/// encoding/json's type error.
fn go_string(obj: &Value, field: &str, typ: &str) -> Result<String, String> {
    match obj.get(field) {
        None | Some(Value::Null) => Ok(String::new()),
        Some(Value::String(s)) => Ok(s.clone()),
        Some(v) => Err(format!(
            "json: cannot unmarshal {} into Go struct field {typ}.{field} of type string",
            goenc::json_kind(v)
        )),
    }
}

/// go-oidc's `jsonTime`: a number, or a string holding one, as whole Unix
/// seconds. Absent is `None`; null fails as the empty number does.
fn go_json_time(obj: &Value, field: &str) -> Result<Option<i64>, String> {
    let text = match obj.get(field) {
        None => return Ok(None),
        Some(Value::Null) => String::new(),
        Some(Value::Number(n)) => n.to_string(),
        Some(Value::String(s)) if goenc::is_json_number(s) => s.clone(),
        Some(Value::String(s)) => {
            return Err(format!(
                "json: invalid number literal, trying to unmarshal {:?} into Number",
                format!("{s:?}")
            ));
        }
        Some(v) => {
            return Err(format!(
                "json: cannot unmarshal {} into Go value of type json.Number",
                goenc::json_kind(v)
            ));
        }
    };
    if let Ok(i) = text.parse::<i64>() {
        return Ok(Some(i));
    }
    match text.parse::<f64>() {
        Ok(f) if !text.is_empty() => Ok(Some(f as i64)),
        _ => Err(format!(
            "strconv.ParseFloat: parsing {text:?}: invalid syntax"
        )),
    }
}

/// The `at_hash` of an access token: the left half of its hash.
fn access_token_hash(alg: &str, access: &str) -> String {
    let sum: Vec<u8> = match alg {
        "RS384" | "ES384" | "PS384" => Sha384::digest(access).to_vec(),
        "RS512" | "ES512" | "PS512" | "EdDSA" => Sha512::digest(access).to_vec(),
        _ => Sha256::digest(access).to_vec(),
    };
    URL_SAFE_NO_PAD.encode(&sum[..sum.len() / 2])
}

fn form_value(body: &[u8], key: &str) -> String {
    let text = String::from_utf8_lossy(body);
    goenc::parse_query(&text)
        .0
        .into_iter()
        .find(|(k, _)| k == key)
        .map(|(_, v)| v)
        .unwrap_or_default()
}

/// Go's `truncate`: at most `n` bytes.
pub fn truncate(s: &str, n: usize) -> String {
    if s.len() > n {
        String::from_utf8_lossy(&s.as_bytes()[..n]).into_owned()
    } else {
        s.to_string()
    }
}

/// oauth2's `GenerateVerifier`: 32 random bytes in unpadded base64url.
fn generate_verifier() -> String {
    URL_SAFE_NO_PAD.encode(random_bytes(32))
}

/// Go's `freeUsername`: an unused username from the provider's preferred one.
fn free_username(tx: &rusqlite::Connection, preferred: &str) -> Result<String, AdminErr> {
    let mut base = normalize_username(preferred);
    if !valid_username(&base) {
        base = "user".into();
    }
    for i in 1..=1000 {
        let name = if i > 1 {
            let suffix = format!("-{i}");
            let cut = base.len().min(MAX_USERNAME_LEN - suffix.len());
            format!("{}{suffix}", &base[..cut])
        } else {
            base.clone()
        };
        let taken: bool = tx.query_row(
            "SELECT EXISTS(SELECT 1 FROM users WHERE username = ?)",
            [&name],
            |r| r.get(0),
        )?;
        if !taken {
            return Ok(name);
        }
    }
    Err(AdminErr::Db("no free username".into()))
}

impl App {
    fn oidc(&self) -> &Oidc {
        self.oidc.as_ref().expect("OIDC configured")
    }

    /// Go's `CheckOIDCProvider`: discovery once, so problems show in the log.
    pub async fn check_oidc_provider(self: Arc<Self>) {
        let Some(o) = &self.oidc else { return };
        match o.discover().await {
            Err(e) => httpx::log(
                "WARN",
                "OIDC provider unavailable; sign-in will retry",
                &[("issuer", &o.cfg.issuer), ("error", &e)],
            ),
            Ok(_) => httpx::log("INFO", "OIDC provider ready", &[("issuer", &o.cfg.issuer)]),
        }
    }

    pub fn oidc_fail(&self, resp: Resp, status: u16, retry: &str, message: &str) -> Response {
        let data = obj([
            ("Name", super::DISPLAY_NAME.into()),
            ("Error", message.into()),
            ("Retry", retry.into()),
        ]);
        resp.html(
            status,
            gotmpl::page("oidc-error.html", false).execute(&data),
        )
    }

    /// `GET /auth/oidc/login`.
    pub(super) async fn page_oidc_login(&self, r: Req) -> Response {
        match self.current_user(&r) {
            Err(e) => Resp::new().server_error("load session", e),
            Ok(Some(_)) => Resp::new().redirect(&r.method, "/", 303),
            Ok(None) => self.begin_oidc(&r.method, &r.remote, Txn::default()).await,
        }
    }

    /// `GET /auth/oidc/link`: links the signed-in local account. Linking is
    /// only started from this site, so another site cannot attach an
    /// identity unprompted.
    pub(super) async fn page_oidc_link(&self, r: Req) -> Response {
        let site = r.header("sec-fetch-site");
        if !site.is_empty() && site != "same-origin" && site != "none" {
            return self.oidc_fail(
                Resp::new(),
                403,
                "/",
                "Start linking from the Selfpush home page.",
            );
        }
        match self.current_user(&r) {
            Err(e) => Resp::new().server_error("load session", e),
            Ok(None) => Resp::new().redirect(&r.method, "/login", 303),
            Ok(Some(user)) => {
                let txn = Txn {
                    link_user: user.id,
                    ..Default::default()
                };
                self.begin_oidc(&r.method, &r.remote, txn).await
            }
        }
    }

    /// Go's `beginOIDC`: a new transaction and a redirect to the provider.
    pub async fn begin_oidc(
        &self,
        method: &axum::http::Method,
        remote: &str,
        link: Txn,
    ) -> Response {
        let o = self.oidc();
        let retry = if !link.link_user.is_empty() {
            "/auth/oidc/link"
        } else if !link.link_invite.is_empty() {
            "/link"
        } else {
            "/auth/oidc/login"
        };
        if !o.start_limit.allow(remote, goenc::now_nanos()) {
            let mut resp = Resp::new();
            resp.set("retry-after", "60");
            return self.oidc_fail(
                resp,
                429,
                retry,
                "Too many sign-in attempts. Wait a minute and try again.",
            );
        }
        let p = match o.discover().await {
            Ok(p) => p,
            Err(e) => {
                httpx::log(
                    "WARN",
                    "OIDC discovery failed",
                    &[("issuer", &o.cfg.issuer), ("error", &e)],
                );
                return self.oidc_fail(
                    Resp::new(),
                    503,
                    retry,
                    "Authelia is unreachable. Try again later.",
                );
            }
        };
        let now = now_unix();
        let txn = Txn {
            state: rand_text(),
            nonce: rand_text(),
            verifier: generate_verifier(),
            link_user: link.link_user,
            link_invite: link.link_invite,
            expires: now + TXN_TIMEOUT,
        };
        let key = rand_text();
        let url = o.auth_code_url(&p, &txn);
        if !o.put(key.clone(), txn, now) {
            return self.oidc_fail(
                Resp::new(),
                503,
                retry,
                "Too many sign-ins are in progress. Try again in a few minutes.",
            );
        }
        let mut resp = Resp::new();
        resp.cookie(&Cookie {
            name: o.cookie_name.clone(),
            value: key,
            max_age: TXN_TIMEOUT,
            http_only: true,
            secure: self.secure,
        });
        resp.redirect(method, &url, 303)
    }

    /// `GET /auth/oidc/callback`.
    pub(super) async fn page_oidc_callback(&self, r: Req) -> Response {
        let o = self.oidc();
        let txn = r
            .cookie(&o.cookie_name)
            .and_then(|c| o.take(&c, now_unix()));
        let mut resp = Resp::new();
        resp.cookie(&Cookie {
            name: o.cookie_name.clone(),
            value: String::new(),
            max_age: -1,
            http_only: true,
            secure: self.secure,
        });
        let retry = if self.cfg.login_mode == "local" {
            "/"
        } else {
            "/auth/oidc/login"
        };
        let ip = r.remote.clone();
        let state = r.query("state");
        let txn = match txn {
            Some(t) if constant_time_eq(state.as_bytes(), t.state.as_bytes()) => t,
            _ => {
                httpx::log(
                    "WARN",
                    "OIDC callback rejected",
                    &[
                        ("reason", "unknown, expired, or mismatched state"),
                        ("remote", &ip),
                    ],
                );
                return self.oidc_fail(
                    resp,
                    400,
                    retry,
                    "This sign-in attempt expired or was started in another browser. Start again.",
                );
            }
        };
        // RFC 9207: a provider that names itself must be the configured one.
        let iss = r.query("iss");
        if !iss.is_empty() && iss != o.cfg.issuer {
            httpx::log(
                "WARN",
                "OIDC callback rejected",
                &[("reason", "issuer mismatch"), ("remote", &ip)],
            );
            return self.oidc_fail(
                resp,
                400,
                retry,
                "The sign-in response came from an unexpected provider.",
            );
        }
        let error = r.query("error");
        if !error.is_empty() {
            httpx::log(
                "INFO",
                "OIDC provider declined sign-in",
                &[("error", &truncate(&error, 64)), ("remote", &ip)],
            );
            return self.oidc_fail(resp, 400, retry, "Authelia did not complete the sign-in.");
        }
        let id = match o.verify(&r.query("code"), &txn).await {
            Ok(id) => id,
            Err(VerifyErr::Unavailable(e)) => {
                httpx::log(
                    "WARN",
                    "OIDC sign-in failed",
                    &[("error", &e), ("remote", &ip)],
                );
                return self.oidc_fail(
                    resp,
                    503,
                    retry,
                    "Authelia is unreachable. Try again later.",
                );
            }
            Err(VerifyErr::Invalid(e)) => {
                httpx::log(
                    "WARN",
                    "OIDC callback rejected",
                    &[("reason", &e), ("remote", &ip)],
                );
                return self.oidc_fail(
                    resp,
                    400,
                    retry,
                    "Authelia's response could not be verified. Start again.",
                );
            }
        };
        let (allowed, admin) = o.admission(&id.groups);
        if !allowed {
            httpx::log("WARN", "OIDC identity not admitted", &[("remote", &ip)]);
            return self.oidc_fail(
                resp,
                403,
                "/",
                "Your Authelia account is not in a group allowed to use Selfpush.",
            );
        }
        if !txn.link_user.is_empty() {
            return self.link_oidc_identity(resp, &r, &txn.link_user, &id);
        }
        if !txn.link_invite.is_empty() {
            return self.finish_link_invite(resp, &r, &txn.link_invite, &id.subject);
        }
        self.sign_in_oidc_identity(resp, &r, &id, admin)
    }

    /// Go's `signInOIDCIdentity`: maps (issuer, subject) to an account,
    /// creating one for an admitted identity seen for the first time.
    fn sign_in_oidc_identity(
        &self,
        mut resp: Resp,
        r: &Req,
        id: &Identity,
        admin: bool,
    ) -> Response {
        let o = self.oidc();
        let issuer = o.cfg.issuer.clone();
        let manage_admin = !o.cfg.admin_groups.is_empty();
        let ip = r.remote.clone();
        let mut username = String::new();
        let mut created = false;
        let started = self.start_session(r, &mut resp, |tx| {
            let now = now_unix();
            let found: Option<String> = tx
                .query_row(
                    "UPDATE identities SET last_login_at = ? WHERE issuer = ? AND subject = ? RETURNING user_id",
                    params![now, issuer, id.subject],
                    |r| r.get(0),
                )
                .optional()?;
            let Some(user_id) = found else {
                username = free_username(tx, &id.username)?;
                let user_id = rand_text();
                created = true;
                tx.execute(
                    "INSERT INTO users (id, username, password_hash, is_admin, created_at, updated_at) VALUES (?, ?, '', ?, ?, ?)",
                    params![user_id, username, admin, now, now],
                )?;
                tx.execute(
                    "INSERT INTO identities (issuer, subject, user_id, created_at, last_login_at) VALUES (?, ?, ?, ?, ?)",
                    params![issuer, id.subject, user_id, now, now],
                )?;
                let mut detail = "first Authelia sign-in".to_string();
                if admin {
                    detail.push_str("; administrator by group");
                }
                let who = Actor { id: user_id.clone(), name: username.clone(), remote: ip.clone() };
                self.audit(tx, &who, "account.create", &user_id, &username, &detail)?;
                return Ok(user_id);
            };
            let disabled: bool = tx.query_row(
                "SELECT disabled_at IS NOT NULL FROM users WHERE id = ?",
                [&user_id],
                |r| r.get(0),
            )?;
            if disabled {
                return Err(AdminErr::Disabled);
            }
            username = tx.query_row("SELECT username FROM users WHERE id = ?", [&user_id], |r| r.get(0))?;
            if manage_admin {
                let n = tx.execute(
                    "UPDATE users SET is_admin = ?, updated_at = ? WHERE id = ? AND is_admin != ?",
                    params![admin, now, user_id, admin],
                )?;
                if n == 0 {
                    return Ok(user_id);
                }
                let action = if admin { "account.admin.grant" } else { "account.admin.revoke" };
                let who = Actor { id: user_id.clone(), name: username.clone(), remote: ip.clone() };
                self.audit(tx, &who, action, &user_id, &username, "Authelia group membership")?;
            }
            Ok(user_id)
        });
        match started {
            Err(StartError::Prepare(AdminErr::Disabled)) => {
                httpx::log(
                    "WARN",
                    "OIDC login rejected",
                    &[("reason", "account disabled"), ("remote", &ip)],
                );
                self.oidc_fail(
                    resp,
                    403,
                    "/",
                    "This Selfpush account is disabled. Ask an administrator.",
                )
            }
            Err(StartError::Prepare(e)) => resp.server_error("OIDC sign-in", e),
            Err(StartError::Db(e)) => resp.server_error("OIDC sign-in", e),
            Ok(()) => {
                httpx::log(
                    "INFO",
                    "OIDC login succeeded",
                    &[
                        ("user", &username),
                        ("created", if created { "true" } else { "false" }),
                        ("remote", &ip),
                    ],
                );
                resp.redirect(&r.method, "/", 303)
            }
        }
    }

    /// Go's `linkOIDCIdentity`: attaches a verified identity to the signed-in
    /// account that started the link, keeping its session.
    fn link_oidc_identity(&self, resp: Resp, r: &Req, link_user: &str, id: &Identity) -> Response {
        let user = match self.current_user(r) {
            Ok(u) => u,
            Err(e) => return resp.server_error("load session", e),
        };
        let Some(user) = user.filter(|u| u.id == link_user) else {
            return self.oidc_fail(
                resp,
                403,
                "/",
                "Your Selfpush session changed during linking. Sign in and start again.",
            );
        };
        let issuer = self.oidc().cfg.issuer.clone();
        let fail = |resp: Resp, e: rusqlite::Error| resp.server_error("link identity", e);
        let mut db = self.db();
        let tx = match db.transaction() {
            Ok(t) => t,
            Err(e) => return fail(resp, e),
        };
        let owner: Option<String> = match tx
            .query_row(
                "SELECT user_id FROM identities WHERE issuer = ? AND subject = ?",
                params![issuer, id.subject],
                |r| r.get(0),
            )
            .optional()
        {
            Ok(o) => o,
            Err(e) => return fail(resp, e),
        };
        match owner {
            Some(o) if o == user.id => return resp.redirect(&r.method, "/", 303),
            Some(_) => {
                httpx::log(
                    "WARN",
                    "OIDC link rejected",
                    &[
                        ("reason", "identity linked to another account"),
                        ("user", &user.username),
                    ],
                );
                return self.oidc_fail(
                    resp,
                    409,
                    "/",
                    "This Authelia account is already linked to another Selfpush account.",
                );
            }
            None => {}
        }
        let existing: Option<String> = match tx
            .query_row(
                "SELECT subject FROM identities WHERE issuer = ? AND user_id = ?",
                params![issuer, user.id],
                |r| r.get(0),
            )
            .optional()
        {
            Ok(e) => e,
            Err(e) => return fail(resp, e),
        };
        if existing.is_some() {
            return self.oidc_fail(
                resp,
                409,
                "/",
                "Your Selfpush account is already linked to a different Authelia account.",
            );
        }
        if let Err(e) = tx.execute(
            "INSERT INTO identities (issuer, subject, user_id, created_at) VALUES (?, ?, ?, ?)",
            params![issuer, id.subject, user.id, now_unix()],
        ) {
            return fail(resp, e);
        }
        let who = Actor {
            id: user.id.clone(),
            name: user.username.clone(),
            remote: r.remote.clone(),
        };
        if let Err(e) = self.audit(
            &tx,
            &who,
            "identity.link",
            &user.id,
            &user.username,
            "self-service",
        ) {
            return fail(resp, e);
        }
        if let Err(e) = tx.commit() {
            return fail(resp, e);
        }
        drop(db);
        httpx::log(
            "WARN",
            "OIDC identity linked",
            &[("user", &user.username), ("remote", &r.remote)],
        );
        resp.redirect(&r.method, "/", 303)
    }

    /// Go's `finishLinkInvite`: completes a link invite once the provider
    /// verified the identity. No session changes; the person signs in separately.
    fn finish_link_invite(&self, resp: Resp, r: &Req, invite_id: &str, subject: &str) -> Response {
        let ip = r.remote.clone();
        let issuer = self.oidc().cfg.issuer.clone();
        match self.link_invited_identity(invite_id, &issuer, subject, &ip) {
            Err((_, AdminErr::InviteInvalid)) => {
                httpx::log(
                    "WARN",
                    "link invite rejected at callback",
                    &[("remote", &ip)],
                );
                self.oidc_fail(
                    resp,
                    400,
                    "/",
                    "This invitation expired, was cancelled, or was already used. Ask your administrator for a new one.",
                )
            }
            Err((username, AdminErr::IdentityTaken)) => {
                httpx::log(
                    "WARN",
                    "link invite rejected",
                    &[
                        ("reason", "identity linked to another account"),
                        ("remote", &ip),
                    ],
                );
                self.oidc_fail(
                    resp,
                    409,
                    "/",
                    &format!(
                        "Your Authelia account is already linked to the Selfpush account {}. Ask your administrator to resolve this; accounts are never merged.",
                        go_quote(&username)
                    ),
                )
            }
            Err((_, AdminErr::AlreadyLinked)) => self.oidc_fail(
                resp,
                409,
                "/",
                "That Selfpush account is already linked to a different Authelia account.",
            ),
            Err((_, e)) => resp.server_error("link invited identity", e),
            Ok(username) => self.render_link(
                resp,
                200,
                LinkPage {
                    done: true,
                    username,
                    ..Default::default()
                },
            ),
        }
    }

    /// Go's `linkInvitedIdentity`: consumes a link invite and attaches the
    /// identity to its account. If the identity belongs to another account,
    /// nothing changes. The error carries the username to show.
    fn link_invited_identity(
        &self,
        invite_id: &str,
        issuer: &str,
        subject: &str,
        remote: &str,
    ) -> Result<String, (String, AdminErr)> {
        let plain = |e: AdminErr| (String::new(), e);
        let db_err = |e: rusqlite::Error| (String::new(), AdminErr::from(e));
        let mut db = self.db();
        let tx = db.transaction().map_err(db_err)?;
        let user_id = use_invite(&tx, invite_id, INVITE_LINK).map_err(plain)?;
        let username: String = tx
            .query_row("SELECT username FROM users WHERE id = ?", [&user_id], |r| {
                r.get(0)
            })
            .map_err(db_err)?;
        let owner: Option<String> = tx
            .query_row(
                "SELECT user_id FROM identities WHERE issuer = ? AND subject = ?",
                params![issuer, subject],
                |r| r.get(0),
            )
            .optional()
            .map_err(db_err)?;
        match owner {
            Some(o) if o == user_id => {
                tx.commit().map_err(db_err)?;
                return Ok(username);
            }
            Some(o) => {
                let other: String = tx
                    .query_row("SELECT username FROM users WHERE id = ?", [&o], |r| {
                        r.get(0)
                    })
                    .map_err(db_err)?;
                return Err((other, AdminErr::IdentityTaken));
            }
            None => {}
        }
        let linked: bool = tx
            .query_row(
                "SELECT EXISTS(SELECT 1 FROM identities WHERE user_id = ? AND issuer = ?)",
                params![user_id, issuer],
                |r| r.get(0),
            )
            .map_err(db_err)?;
        if linked {
            return Err((username, AdminErr::AlreadyLinked));
        }
        tx.execute(
            "INSERT INTO identities (issuer, subject, user_id, created_at) VALUES (?, ?, ?, ?)",
            params![issuer, subject, user_id, now_unix()],
        )
        .map_err(db_err)?;
        let invited_by: String = tx
            .query_row(
                "SELECT coalesce(u.username, 'a removed account') FROM invites i
		LEFT JOIN users u ON u.id = i.created_by WHERE i.id = ?",
                [invite_id],
                |r| r.get(0),
            )
            .map_err(db_err)?;
        let who = Actor {
            id: user_id.clone(),
            name: username.clone(),
            remote: remote.into(),
        };
        self.audit(
            &tx,
            &who,
            "identity.link",
            &user_id,
            &username,
            &format!("invite from {invited_by}"),
        )
        .map_err(db_err)?;
        tx.commit().map_err(db_err)?;
        Ok(username)
    }

    pub fn render_link(&self, resp: Resp, status: u16, page: LinkPage) -> Response {
        let mut resp = resp;
        resp.set("content-security-policy", super::admin::CODE_PAGE_CSP);
        let data = obj([
            ("Name", super::DISPLAY_NAME.into()),
            ("Code", page.code.into()),
            ("Username", page.username.into()),
            ("Error", page.error.into()),
            ("Confirm", page.confirm.into()),
            ("Done", page.done.into()),
            ("OIDCMode", (self.cfg.login_mode == "oidc").into()),
        ]);
        resp.html(status, gotmpl::page("link.html", false).execute(&data))
    }

    /// `GET /link`.
    pub(super) fn page_link(&self) -> Response {
        self.render_link(Resp::new(), 200, LinkPage::default())
    }

    /// `POST /link`: checks a link invite, asks to confirm the account it
    /// names, then starts the provider sign-in that proves the identity.
    pub(super) async fn page_link_submit(&self, mut r: Req) -> Response {
        let Ok(form) = r.parse_form(super::auth::MAX_FORM_BYTES).await else {
            return self.render_link(
                Resp::new(),
                400,
                LinkPage {
                    error: "The form could not be read.".into(),
                    ..Default::default()
                },
            );
        };
        let code = form.post("code");
        if !self.ip_limit.allow(&r.remote, goenc::now_nanos()) {
            let mut resp = Resp::new();
            resp.set("retry-after", "60");
            return self.render_link(
                resp,
                429,
                LinkPage {
                    error: "Too many attempts. Wait a minute and try again.".into(),
                    ..Default::default()
                },
            );
        }
        let found = super::admin::find_invite(&self.db(), INVITE_LINK, &code);
        let (inv, _, username) = match found {
            Ok(v) => v,
            Err(AdminErr::InviteInvalid) => {
                httpx::log("INFO", "link invite rejected", &[("remote", &r.remote)]);
                return self.render_link(
                    Resp::new(),
                    400,
                    LinkPage {
                        error: "This invitation code is not valid. It may have expired, been cancelled, or been used. Ask your administrator for a new one.".into(),
                        ..Default::default()
                    },
                );
            }
            Err(e) => return Resp::new().server_error("find invite", e),
        };
        if form.post("confirm") != "yes" {
            return self.render_link(
                Resp::new(),
                200,
                LinkPage {
                    code: goenc::normalize_code(&code),
                    username,
                    confirm: true,
                    ..Default::default()
                },
            );
        }
        let txn = Txn {
            link_invite: inv.id,
            ..Default::default()
        };
        self.begin_oidc(&r.method, &r.remote, txn).await
    }
}

/// Go's `linkPage` without the fields `renderLink` fills in.
#[derive(Default)]
pub struct LinkPage {
    pub code: String,
    pub username: String,
    pub error: String,
    pub confirm: bool,
    pub done: bool,
}
