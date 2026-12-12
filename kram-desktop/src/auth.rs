use crate::{
    Result,
    profiles::{self, Profile},
};
use base64::Engine;
use serde::Deserialize;
use sha2::{Digest, Sha256};
use std::{
    io::{Read, Write},
    net::TcpListener,
    time::{Duration, Instant},
};
use url::Url;

pub const CALLBACK: &str = "http://127.0.0.1:43821/callback";

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct AuthConfig {
    enabled: bool,
    issuer: String,
    #[serde(default)]
    desktop_client_id: Option<String>,
    audience: String,
    scopes: String,
    authorization_endpoint: String,
    token_endpoint: String,
}

/// System-browser Authorization Code + PKCE. Only access tokens enter the OS credential store.
pub fn login(profile: &Profile) -> Result<()> {
    let client = profiles::client(Some(profile))?;
    let response = profiles::request(
        &client,
        &profile.base_url,
        None,
        "GET",
        "/console/auth/config",
        None,
    )?;
    if response.status != 200 {
        return Err("The selected server did not provide an Auth0 configuration".into());
    }
    let config: AuthConfig = serde_json::from_str(&response.body).map_err(|e| e.to_string())?;
    if !config.enabled {
        return Err("Auth0 is not configured on the selected server".into());
    }
    let issuer = Url::parse(&config.issuer).map_err(|e| e.to_string())?;
    let mut authorize = trusted_endpoint(&issuer, &config.authorization_endpoint)?;
    let token_endpoint = trusted_endpoint(&issuer, &config.token_endpoint)?;
    let client_id = config
        .desktop_client_id
        .as_deref()
        .filter(|s| !s.is_empty())
        .ok_or("Configure KRAM_AUTH0_DESKTOP_CLIENT_ID with an Auth0 Native application")?;
    if client_id.is_empty() {
        return Err("Auth0 desktop client ID is missing".into());
    }
    let listener = TcpListener::bind("127.0.0.1:43821").map_err(|_| "Cannot bind the local Auth0 callback on port 43821. Close another sign-in window and retry.".to_owned())?;
    listener.set_nonblocking(true).map_err(|e| e.to_string())?;
    let state = crate::random_secret()?;
    let nonce = crate::random_secret()?;
    let verifier = crate::random_secret()?;
    let challenge = base64::engine::general_purpose::URL_SAFE_NO_PAD
        .encode(Sha256::digest(verifier.as_bytes()));
    authorize.query_pairs_mut().extend_pairs([
        ("response_type", "code"),
        ("client_id", client_id),
        ("redirect_uri", CALLBACK),
        ("scope", config.scopes.as_str()),
        ("audience", config.audience.as_str()),
        ("state", state.as_str()),
        ("nonce", nonce.as_str()),
        ("code_challenge", challenge.as_str()),
        ("code_challenge_method", "S256"),
    ]);
    open::that(authorize.as_str()).map_err(|e| format!("Cannot open system browser: {e}"))?;
    let code = callback(&listener, &state, Duration::from_secs(180))?;
    // Never forward a server profile's client certificate to the identity provider.
    let response = profiles::client(None)?
        .post(token_endpoint)
        .form(&[
            ("grant_type", "authorization_code"),
            ("client_id", client_id),
            ("code", code.as_str()),
            ("redirect_uri", CALLBACK),
            ("code_verifier", verifier.as_str()),
        ])
        .send()
        .map_err(|e| e.to_string())?;
    if !response.status().is_success() {
        return Err("Auth0 rejected the authorization code. Sign in again.".into());
    }
    let result: serde_json::Value = response.json().map_err(|e| e.to_string())?;
    let id_token = result
        .get("id_token")
        .and_then(|s| s.as_str())
        .ok_or("Auth0 did not return an ID token")?;
    validate_identity(id_token, &issuer, client_id, &nonce)?;
    let token = result
        .get("access_token")
        .and_then(|s| s.as_str())
        .ok_or_else(|| "Auth0 did not return an access token".to_owned())?;
    profiles::set_token(profile, token)
}

fn validate_identity(token: &str, issuer: &Url, client_id: &str, nonce: &str) -> Result<()> {
    use jsonwebtoken::{Algorithm, DecodingKey, Validation, decode, decode_header, jwk::JwkSet};
    let header = decode_header(token).map_err(|_| "Invalid Auth0 ID token")?;
    if header.alg != Algorithm::RS256 {
        return Err("Auth0 ID token must use RS256".into());
    }
    let kid = header.kid.ok_or("Auth0 ID token has no signing key ID")?;
    let keys: JwkSet = profiles::client(None)?
        .get(
            issuer
                .join(".well-known/jwks.json")
                .map_err(|e| e.to_string())?,
        )
        .send()
        .map_err(|e| e.to_string())?
        .error_for_status()
        .map_err(|e| e.to_string())?
        .json()
        .map_err(|e| e.to_string())?;
    let key = keys
        .find(&kid)
        .ok_or("Auth0 ID token signing key is unavailable")?;
    let mut validation = Validation::new(Algorithm::RS256);
    validation.set_audience(&[client_id]);
    validation.set_issuer(&[issuer.as_str()]);
    validation.set_required_spec_claims(&["exp", "iss", "aud", "sub", "iat"]);
    validation.validate_nbf = true;
    let claims = decode::<serde_json::Value>(
        token,
        &DecodingKey::from_jwk(key).map_err(|e| e.to_string())?,
        &validation,
    )
    .map_err(|_| "Auth0 ID token signature or claims are invalid")?
    .claims;
    if claims.get("nonce").and_then(|v| v.as_str()) != Some(nonce) {
        return Err("Auth0 ID token nonce does not match this sign-in".into());
    }
    if claims
        .get("azp")
        .and_then(|v| v.as_str())
        .is_some_and(|value| value != client_id)
        || (claims
            .get("aud")
            .and_then(|v| v.as_array())
            .is_some_and(|values| values.len() > 1)
            && claims.get("azp").and_then(|v| v.as_str()) != Some(client_id))
    {
        return Err("Auth0 ID token authorized party does not match this application".into());
    }
    if claims
        .get("sub")
        .and_then(|v| v.as_str())
        .is_none_or(str::is_empty)
    {
        return Err("Auth0 ID token subject is missing".into());
    }
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_err(|e| e.to_string())?
        .as_secs();
    if claims
        .get("iat")
        .and_then(|v| v.as_u64())
        .is_none_or(|issued| issued > now + 60)
    {
        return Err("Auth0 ID token issued-at time is invalid".into());
    }
    Ok(())
}

fn trusted_endpoint(issuer: &Url, endpoint: &str) -> Result<Url> {
    let endpoint = Url::parse(endpoint).map_err(|e| e.to_string())?;
    if issuer.scheme() != "https"
        || endpoint.scheme() != "https"
        || endpoint.origin() != issuer.origin()
        || !endpoint.username().is_empty()
        || endpoint.password().is_some()
        || endpoint.fragment().is_some()
    {
        return Err("Auth0 endpoints must share the configured HTTPS issuer origin".into());
    }
    Ok(endpoint)
}

fn callback(listener: &TcpListener, state: &str, timeout: Duration) -> Result<String> {
    let deadline = Instant::now() + timeout;
    loop {
        if Instant::now() >= deadline {
            return Err("Auth0 sign-in timed out. Retry when ready.".into());
        }
        match listener.accept() {
            Ok((mut stream, _)) => {
                stream
                    .set_read_timeout(Some(Duration::from_secs(2)))
                    .map_err(|e| e.to_string())?;
                let mut bytes = [0u8; 8192];
                let count = stream.read(&mut bytes).map_err(|e| e.to_string())?;
                let request = String::from_utf8_lossy(&bytes[..count]);
                let path = request
                    .lines()
                    .next()
                    .and_then(|line| line.strip_prefix("GET "))
                    .and_then(|line| line.strip_suffix(" HTTP/1.1"))
                    .unwrap_or("");
                let parsed = Url::parse(&format!("http://127.0.0.1:43821{path}"));
                let result = parsed
                    .ok()
                    .filter(|url| url.path() == "/callback")
                    .and_then(|url| {
                        let params: std::collections::HashMap<_, _> = url.query_pairs().collect();
                        if params.get("state").map(|s| s.as_ref()) != Some(state) {
                            return None;
                        }
                        if params.contains_key("error") {
                            return Some(Err("Auth0 sign-in was declined".to_owned()));
                        }
                        params.get("code").map(|code| Ok(code.to_string()))
                    });
                let (status, body) = if result.is_some() {
                    (
                        "200 OK",
                        "Sign-in received. You can close this tab and return to Kram Admin.",
                    )
                } else {
                    ("400 Bad Request", "Invalid sign-in callback.")
                };
                let _ = write!(
                    stream,
                    "HTTP/1.1 {status}\r\nContent-Type: text/plain; charset=utf-8\r\nCache-Control: no-store\r\nConnection: close\r\nContent-Length: {}\r\n\r\n{body}",
                    body.len()
                );
                if let Some(result) = result {
                    return result;
                }
            }
            Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                std::thread::sleep(Duration::from_millis(100))
            }
            Err(e) => return Err(e.to_string()),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn provider_endpoints_cannot_redirect_codes_to_another_origin() {
        let issuer = Url::parse("https://tenant.auth0.com/").unwrap();
        assert!(trusted_endpoint(&issuer, "https://tenant.auth0.com/oauth/token").is_ok());
        assert!(trusted_endpoint(&issuer, "https://evil.example/oauth/token").is_err());
        assert!(trusted_endpoint(&issuer, "http://tenant.auth0.com/oauth/token").is_err());
    }
}
