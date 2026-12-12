//! Browser-independent PKCE and OIDC checks. Tokens never belong to persisted drafts.
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use sha2::{Digest, Sha256};
use url::Url;

pub const TRANSACTION_LIFETIME_SECONDS: i64 = 600;

#[derive(Clone, Debug, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AuthConfig {
    pub enabled: bool,
    pub issuer: String,
    pub client_id: String,
    pub desktop_client_id: String,
    pub audience: String,
    pub scopes: String,
    pub authorization_endpoint: String,
    pub token_endpoint: String,
    pub logout_endpoint: String,
}

impl AuthConfig {
    pub fn validate(&self) -> Result<(), String> {
        let issuer = Url::parse(&self.issuer).map_err(|_| "Invalid sign-in issuer")?;
        if !self.enabled
            || issuer.scheme() != "https"
            || issuer.host_str().is_none()
            || !issuer.username().is_empty()
            || issuer.password().is_some()
            || issuer.port_or_known_default() != Some(443)
            || issuer.path() != "/"
            || issuer.query().is_some()
            || issuer.fragment().is_some()
            || issuer.as_str() != self.issuer
            || self.client_id.trim().is_empty()
            || self.audience.trim().is_empty()
            || self.authorization_endpoint != format!("{}authorize", self.issuer)
            || self.token_endpoint != format!("{}oauth/token", self.issuer)
            || self.logout_endpoint != format!("{}v2/logout", self.issuer)
        {
            return Err(
                "Sign-in endpoints must belong to the configured HTTPS Auth0 issuer.".into(),
            );
        }
        let scopes: Vec<_> = self.scopes.split_whitespace().collect();
        if !scopes.contains(&"openid") || scopes.contains(&"offline_access") {
            return Err("Sign-in must request openid without offline_access.".into());
        }
        Ok(())
    }
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Transaction {
    pub state: String,
    pub verifier: String,
    pub nonce: String,
    pub created_at: i64,
    pub issuer: String,
    pub client_id: String,
    pub audience: String,
    pub redirect_uri: String,
}

impl Transaction {
    pub fn new(
        config: &AuthConfig,
        redirect_uri: String,
        state: String,
        verifier: String,
        nonce: String,
        now: i64,
    ) -> Result<Self, String> {
        config.validate()?;
        validate_redirect(&redirect_uri)?;
        if !secret_valid(&state) || !secret_valid(&verifier) || !secret_valid(&nonce) {
            return Err("Could not create a secure sign-in transaction.".into());
        }
        Ok(Self {
            state,
            verifier,
            nonce,
            created_at: now,
            issuer: config.issuer.clone(),
            client_id: config.client_id.clone(),
            audience: config.audience.clone(),
            redirect_uri,
        })
    }

    pub fn authorization_url(&self, config: &AuthConfig) -> Result<String, String> {
        config.validate()?;
        let mut url = Url::parse(&config.authorization_endpoint)
            .map_err(|_| "Invalid authorization endpoint")?;
        url.query_pairs_mut().extend_pairs([
            ("response_type", "code"),
            ("client_id", &self.client_id),
            ("redirect_uri", &self.redirect_uri),
            ("audience", &self.audience),
            ("scope", &config.scopes),
            ("state", &self.state),
            ("nonce", &self.nonce),
            ("code_challenge", &challenge(&self.verifier)),
            ("code_challenge_method", "S256"),
        ]);
        Ok(url.into())
    }

    pub fn callback_code(
        &self,
        callback_url: &str,
        config: &AuthConfig,
        redirect_uri: &str,
        now: i64,
    ) -> Result<String, String> {
        config.validate()?;
        if now
            .checked_sub(self.created_at)
            .is_none_or(|age| !(0..=TRANSACTION_LIFETIME_SECONDS).contains(&age))
            || self.issuer != config.issuer
            || self.client_id != config.client_id
            || self.audience != config.audience
            || self.redirect_uri != redirect_uri
            || !secret_valid(&self.state)
            || !secret_valid(&self.verifier)
            || !secret_valid(&self.nonce)
        {
            return Err(
                "Sign-in transaction expired or its server settings changed. Sign in again.".into(),
            );
        }
        if callback_url.len() > 16_384 {
            return Err("Invalid sign-in callback.".into());
        }
        let callback = Url::parse(callback_url).map_err(|_| "Invalid sign-in callback")?;
        let expected = Url::parse(redirect_uri).map_err(|_| "Invalid sign-in callback")?;
        if callback.origin() != expected.origin()
            || callback.path() != expected.path()
            || callback.fragment().is_some()
        {
            return Err("Sign-in returned to an unexpected callback.".into());
        }
        let parameter = |name: &str| -> Result<Option<String>, String> {
            let values: Vec<_> = callback
                .query_pairs()
                .filter(|(key, _)| key == name)
                .map(|(_, value)| value.into_owned())
                .collect();
            if values.len() > 1 {
                return Err("Duplicate sign-in callback parameter.".into());
            }
            Ok(values.into_iter().next())
        };
        if parameter("state")?.as_deref() != Some(self.state.as_str()) {
            return Err("Sign-in state did not match this browser tab. Sign in again.".into());
        }
        if parameter("iss")?.is_some_and(|issuer| issuer != self.issuer) {
            return Err("Unexpected sign-in issuer.".into());
        }
        if parameter("error")?.is_some() {
            return Err("Sign-in was cancelled or denied.".into());
        }
        let code =
            parameter("code")?.ok_or("Sign-in callback is missing its authorization code.")?;
        if code.is_empty() || code.len() > 4096 {
            return Err("Invalid authorization code.".into());
        }
        Ok(code)
    }

    pub fn token_body(&self, code: &str) -> String {
        url::form_urlencoded::Serializer::new(String::new())
            .extend_pairs([
                ("grant_type", "authorization_code"),
                ("client_id", &self.client_id),
                ("code_verifier", &self.verifier),
                ("code", code),
                ("redirect_uri", &self.redirect_uri),
            ])
            .finish()
    }
}

pub fn challenge(verifier: &str) -> String {
    URL_SAFE_NO_PAD.encode(Sha256::digest(verifier.as_bytes()))
}
pub fn encode_random(bytes: &[u8; 32]) -> String {
    URL_SAFE_NO_PAD.encode(bytes)
}
fn secret_valid(value: &str) -> bool {
    (43..=128).contains(&value.len())
        && value
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || b"-._~".contains(&byte))
}

pub fn validate_redirect(value: &str) -> Result<(), String> {
    let url = Url::parse(value).map_err(|_| "Invalid browser callback")?;
    let loopback = matches!(url.host_str(), Some("localhost" | "127.0.0.1" | "[::1]"));
    if (url.scheme() != "https" && !(url.scheme() == "http" && loopback))
        || !url.username().is_empty()
        || url.password().is_some()
        || url.path() != "/console/"
        || url.query().is_some()
        || url.fragment().is_some()
    {
        return Err("Browser sign-in requires an HTTPS console callback (HTTP is allowed only on loopback).".into());
    }
    Ok(())
}

pub fn jwt_parts(token: &str) -> Result<(Value, Value, Vec<u8>, Vec<u8>), String> {
    if token.len() > 16_384 {
        return Err("Sign-in token is too large.".into());
    }
    let parts: Vec<_> = token.split('.').collect();
    if parts.len() != 3 || parts.iter().any(|part| part.is_empty()) {
        return Err("Invalid sign-in token.".into());
    }
    let header = serde_json::from_slice(
        &URL_SAFE_NO_PAD
            .decode(parts[0])
            .map_err(|_| "Invalid token header")?,
    )
    .map_err(|_| "Invalid token header")?;
    let claims = serde_json::from_slice(
        &URL_SAFE_NO_PAD
            .decode(parts[1])
            .map_err(|_| "Invalid token claims")?,
    )
    .map_err(|_| "Invalid token claims")?;
    let signature = URL_SAFE_NO_PAD
        .decode(parts[2])
        .map_err(|_| "Invalid token signature")?;
    Ok((
        header,
        claims,
        signature,
        format!("{}.{}", parts[0], parts[1]).into_bytes(),
    ))
}

/// Call only after verifying the ID token's RS256 signature against the configured tenant's JWKS.
pub fn validate_id_claims(
    claims: &Value,
    transaction: &Transaction,
    access_token: &str,
    now: i64,
) -> Result<(), String> {
    let aud = &claims["aud"];
    let audience_matches = aud.as_str() == Some(transaction.client_id.as_str())
        || aud.as_array().is_some_and(|values| {
            values
                .iter()
                .any(|value| value.as_str() == Some(transaction.client_id.as_str()))
        });
    let azp = claims.get("azp").and_then(Value::as_str);
    if claims["iss"].as_str() != Some(transaction.issuer.as_str())
        || !audience_matches
        || claims["sub"]
            .as_str()
            .is_none_or(|subject| subject.trim().is_empty())
        || claims["nonce"].as_str() != Some(transaction.nonce.as_str())
        || claims["exp"].as_i64().is_none_or(|expires| expires <= now)
        || claims["iat"]
            .as_i64()
            .is_none_or(|issued| issued > now + 30 || issued >= claims["exp"].as_i64().unwrap_or(0))
        || claims.get("azp").is_some() && azp != Some(transaction.client_id.as_str())
        || claims
            .get("nbf")
            .is_some_and(|value| value.as_i64().is_none_or(|not_before| not_before > now))
        || aud.as_array().is_some_and(|values| values.len() > 1)
            && azp != Some(transaction.client_id.as_str())
    {
        return Err("The signed identity token did not match this sign-in transaction.".into());
    }
    if let Some(hash) = claims.get("at_hash") {
        let digest = Sha256::digest(access_token.as_bytes());
        if hash.as_str() != Some(URL_SAFE_NO_PAD.encode(&digest[..16]).as_str()) {
            return Err("The identity token did not match the access token.".into());
        }
    }
    Ok(())
}

#[derive(Deserialize)]
pub struct TokenResponse {
    pub access_token: String,
    pub token_type: String,
    pub expires_in: i64,
    pub id_token: String,
}

impl TokenResponse {
    pub fn expires_at(&self, config: &AuthConfig, now: i64) -> Result<i64, String> {
        if !self.token_type.eq_ignore_ascii_case("Bearer") || self.expires_in <= 0 {
            return Err("Auth0 did not return a usable access token.".into());
        }
        let (_, claims, _, _) = jwt_parts(&self.access_token)?;
        let audience = &claims["aud"];
        let expected = audience.as_str() == Some(config.audience.as_str())
            || audience.as_array().is_some_and(|values| {
                values
                    .iter()
                    .any(|value| value.as_str() == Some(config.audience.as_str()))
            });
        if claims["iss"].as_str() != Some(config.issuer.as_str()) || !expected {
            return Err("Auth0 did not return an access token for this Kram API.".into());
        }
        let expiration = claims["exp"]
            .as_i64()
            .ok_or("Access token expiration is missing")?;
        // The API still verifies the access token cryptographically on every request.
        // The client never retains a token beyond its JWT expiry, expires_in, or 24 hours.
        let expires = expiration.min(now.saturating_add(self.expires_in.min(86_400)));
        if expires <= now {
            return Err("Auth0 returned an expired access token.".into());
        }
        Ok(expires)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn config() -> AuthConfig {
        AuthConfig {
            enabled: true,
            issuer: "https://tenant.auth0.com/".into(),
            client_id: "spa".into(),
            desktop_client_id: "native".into(),
            audience: "kram-api".into(),
            scopes: "openid workflow:read".into(),
            authorization_endpoint: "https://tenant.auth0.com/authorize".into(),
            token_endpoint: "https://tenant.auth0.com/oauth/token".into(),
            logout_endpoint: "https://tenant.auth0.com/v2/logout".into(),
        }
    }
    fn transaction() -> Transaction {
        Transaction::new(
            &config(),
            "https://kram.example/console/".into(),
            encode_random(&[1; 32]),
            encode_random(&[2; 32]),
            encode_random(&[3; 32]),
            1000,
        )
        .unwrap()
    }
    #[test]
    fn pkce_matches_rfc7636_vector() {
        assert_eq!(
            challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"),
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        );
        let auth = Url::parse(&transaction().authorization_url(&config()).unwrap()).unwrap();
        assert!(
            auth.query_pairs()
                .any(|(key, value)| key == "code_challenge_method" && value == "S256")
        );
        assert!(!auth.as_str().contains("client_secret"));
        assert!(!transaction().token_body("code").contains("nonce"));
    }
    #[test]
    fn rejects_expired_mismatched_duplicate_and_foreign_callbacks() {
        let transaction = transaction();
        let good = format!(
            "{}?code=approved&state={}",
            transaction.redirect_uri, transaction.state
        );
        assert_eq!(
            transaction
                .callback_code(&good, &config(), &transaction.redirect_uri, 1100)
                .unwrap(),
            "approved"
        );
        for callback in [
            good.replace("approved", ""),
            good.replace(&transaction.state, "wrong"),
            format!("{good}&state={}", transaction.state),
            good.replace("kram.example", "evil.example"),
            format!("{good}&iss=https%3A%2F%2Fevil.example%2F"),
            format!("{good}&error=access_denied"),
        ] {
            assert!(
                transaction
                    .callback_code(&callback, &config(), &transaction.redirect_uri, 1100)
                    .is_err()
            );
        }
        assert!(
            transaction
                .callback_code(&good, &config(), &transaction.redirect_uri, 1601)
                .is_err()
        );
        assert!(
            transaction
                .callback_code(&good, &config(), &transaction.redirect_uri, 999)
                .is_err()
        );
        let mut changed = config();
        changed.client_id = "replacement".into();
        assert!(
            transaction
                .callback_code(&good, &changed, &transaction.redirect_uri, 1100)
                .is_err()
        );
    }
    #[test]
    fn rejects_token_endpoint_redirection_and_insecure_configuration() {
        for endpoint in [
            "https://evil.example/token",
            "http://tenant.auth0.com/oauth/token",
            "https://tenant.auth0.com/oauth/token?redirect=evil",
        ] {
            let mut config = config();
            config.token_endpoint = endpoint.into();
            assert!(config.validate().is_err());
        }
        let mut offline = config();
        offline.scopes.push_str(" offline_access");
        assert!(offline.validate().is_err());
        assert!(validate_redirect("http://kram.example/console/").is_err());
        assert!(validate_redirect("https://user@kram.example/console/").is_err());
        assert!(validate_redirect("http://127.0.0.1:8443/console/").is_ok());
    }
    #[test]
    fn identity_checks_bind_issuer_audience_nonce_expiry_and_access_token() {
        let tx = transaction();
        let access = "opaque-test-token";
        let claims = serde_json::json!({"iss":tx.issuer,"aud":tx.client_id,"sub":"auth0|operator","nonce":tx.nonce,"iat":1000,"exp":1500,"at_hash":URL_SAFE_NO_PAD.encode(&Sha256::digest(access.as_bytes())[..16])});
        assert!(validate_id_claims(&claims, &tx, access, 1100).is_ok());
        for (field, value) in [
            ("iss", serde_json::json!("https://evil.example/")),
            ("aud", serde_json::json!("other-client")),
            ("nonce", serde_json::json!("wrong")),
            ("exp", serde_json::json!(1099)),
            ("iat", serde_json::json!(1200)),
            ("azp", serde_json::json!("other-client")),
        ] {
            let mut invalid = claims.clone();
            invalid[field] = value;
            assert!(validate_id_claims(&invalid, &tx, access, 1100).is_err());
        }
        assert!(validate_id_claims(&claims, &tx, "another-access-token", 1100).is_err());
    }
    #[test]
    fn transaction_storage_contains_no_access_token_or_client_secret() {
        let json = serde_json::to_string(&transaction()).unwrap();
        assert!(!json.contains("access_token"));
        assert!(!json.contains("client_secret"));
        assert!(!json.contains("refresh_token"));
    }
}
