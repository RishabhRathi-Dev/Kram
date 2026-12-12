use crate::Result;
use serde::{Deserialize, Serialize};
use std::{
    fs,
    path::{Path, PathBuf},
    time::Duration,
};
use url::Url;

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Profile {
    pub id: String,
    pub name: String,
    pub base_url: String,
    #[serde(default)]
    pub ca_certificate_path: Option<String>,
    #[serde(default)]
    pub client_identity_path: Option<String>,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Configuration {
    pub format: u32,
    pub active_profile_id: String,
    pub profiles: Vec<Profile>,
}

impl Default for Configuration {
    fn default() -> Self {
        Self {
            format: 1,
            active_profile_id: "local".into(),
            profiles: vec![],
        }
    }
}

pub struct ProfileStore {
    pub config: Configuration,
    file: PathBuf,
}

impl ProfileStore {
    pub fn open(directory: &Path) -> Result<Self> {
        crate::private_directory(directory)?;
        let file = directory.join("profiles.json");
        let config = if file.exists() {
            let config: Configuration =
                serde_json::from_slice(&fs::read(&file).map_err(|e| e.to_string())?)
                    .map_err(|e| e.to_string())?;
            validate_config(&config)?;
            config
        } else {
            Configuration::default()
        };
        Ok(Self { config, file })
    }
    pub fn save(&self) -> Result<()> {
        let temporary = self.file.with_extension("json.new");
        if temporary.exists() {
            fs::remove_file(&temporary).map_err(|e| e.to_string())?;
        }
        crate::private_write(
            &temporary,
            &serde_json::to_vec_pretty(&self.config).map_err(|e| e.to_string())?,
        )?;
        fs::rename(temporary, &self.file).map_err(|e| e.to_string())
    }
    pub fn upsert(&mut self, mut profile: Profile) -> Result<Profile> {
        let previous = self.config.clone();
        if profile.id.is_empty() {
            profile.id = uuid::Uuid::new_v4().to_string();
        }
        validate_profile(&profile)?;
        profile.base_url = profile.base_url.trim_end_matches('/').into();
        if let Some(existing) = self.config.profiles.iter_mut().find(|p| p.id == profile.id) {
            if existing.base_url != profile.base_url {
                clear_token(existing)?;
            }
            *existing = profile.clone();
        } else {
            self.config.profiles.push(profile.clone());
        }
        if let Err(error) = self.save() {
            self.config = previous;
            return Err(error);
        }
        Ok(profile)
    }
    pub fn select(&mut self, id: &str) -> Result<()> {
        if id != "local" {
            self.get(id)?;
        }
        let previous = self.config.clone();
        self.config.active_profile_id = id.into();
        if let Err(error) = self.save() {
            self.config = previous;
            return Err(error);
        }
        Ok(())
    }
    pub fn get(&self, id: &str) -> Result<&Profile> {
        self.config
            .profiles
            .iter()
            .find(|p| p.id == id)
            .ok_or_else(|| "Unknown environment profile".into())
    }
    pub fn export(&self) -> Configuration {
        let mut config = self.config.clone();
        // Local certificate paths and identities are machine-specific and are not deployment configuration.
        for profile in &mut config.profiles {
            profile.ca_certificate_path = None;
            profile.client_identity_path = None;
        }
        config
    }
    pub fn import(&mut self, config: Configuration) -> Result<()> {
        let previous = self.config.clone();
        validate_config(&config)?;
        if config
            .profiles
            .iter()
            .any(|p| p.ca_certificate_path.is_some() || p.client_identity_path.is_some())
        {
            return Err("Configuration imports cannot set local certificate paths".into());
        }
        for old in &self.config.profiles {
            if !config
                .profiles
                .iter()
                .any(|new| new.id == old.id && new.base_url == old.base_url)
            {
                clear_token(old)?;
            }
        }
        self.config = config;
        if let Err(error) = self.save() {
            self.config = previous;
            return Err(error);
        }
        Ok(())
    }
}

fn validate_config(config: &Configuration) -> Result<()> {
    if config.format != 1 || config.profiles.len() > 100 {
        return Err("Unsupported environment configuration".into());
    }
    let mut ids = std::collections::HashSet::new();
    for profile in &config.profiles {
        validate_profile(profile)?;
        if !ids.insert(&profile.id) {
            return Err("Duplicate environment ID".into());
        }
    }
    if config.active_profile_id != "local" && !ids.contains(&config.active_profile_id) {
        return Err("Unknown active environment".into());
    }
    Ok(())
}

pub fn validate_profile(profile: &Profile) -> Result<()> {
    uuid::Uuid::parse_str(&profile.id)
        .map_err(|_| "Remote environment IDs must be UUIDs".to_owned())?;
    if profile.name.trim().is_empty() || profile.name.len() > 120 {
        return Err("An environment name of 1..120 characters is required".into());
    }
    let url = Url::parse(&profile.base_url).map_err(|_| "Invalid server URL".to_owned())?;
    if url.scheme() != "https"
        || url.host_str().is_none()
        || !url.username().is_empty()
        || url.password().is_some()
        || url.query().is_some()
        || url.fragment().is_some()
        || !matches!(url.path(), "" | "/")
    {
        return Err("Remote servers require an HTTPS origin without credentials, paths, queries or fragments".into());
    }
    Ok(())
}

fn credential(profile: &Profile) -> Result<keyring::Entry> {
    keyring::Entry::new("io.kram.admin.operator", &credential_account(profile)?)
        .map_err(|e| format!("OS credential store unavailable: {e}"))
}
fn credential_account(profile: &Profile) -> Result<String> {
    use sha2::{Digest, Sha256};
    uuid::Uuid::parse_str(&profile.id)
        .map_err(|_| "Only remote profiles can store credentials".to_owned())?;
    let origin = Url::parse(&profile.base_url)
        .map_err(|e| e.to_string())?
        .origin()
        .ascii_serialization();
    Ok(format!(
        "{}:{:x}",
        profile.id,
        Sha256::digest(origin.as_bytes())
    ))
}
pub fn token(profile: &Profile) -> Result<Option<String>> {
    match credential(profile)?.get_password() {
        Ok(value) => Ok(Some(value)),
        Err(keyring::Error::NoEntry) => Ok(None),
        Err(e) => Err(format!("Cannot read OS credential store: {e}")),
    }
}
pub fn set_token(profile: &Profile, token: &str) -> Result<()> {
    if token.trim().is_empty() || token.len() > 32_768 || token.contains(['\r', '\n']) {
        return Err("Invalid bearer token".into());
    }
    credential(profile)?
        .set_password(token.trim())
        .map_err(|e| format!("Cannot save credential: {e}"))
}
pub fn clear_token(profile: &Profile) -> Result<()> {
    match credential(profile)?.delete_credential() {
        Ok(()) | Err(keyring::Error::NoEntry) => Ok(()),
        Err(e) => Err(e.to_string()),
    }
}

#[derive(Debug, Serialize, Deserialize)]
pub struct ApiResponse {
    pub status: u16,
    pub body: String,
}

pub fn validate_request(method: &str, path: &str, body: Option<&str>) -> Result<()> {
    if !matches!(method, "GET" | "POST" | "PUT" | "DELETE") {
        return Err("Unsupported API method".into());
    }
    if path.len() > 8192
        || !path.starts_with('/')
        || path.starts_with("//")
        || path.contains(['\\', '#', '\r', '\n'])
    {
        return Err("Expected a relative Kram API path".into());
    }
    let route = path.split('?').next().unwrap_or("");
    let lower = route.to_ascii_lowercase();
    if lower.contains("%2e")
        || lower.contains("%5c")
        || route.split('/').any(|s| s == "." || s == "..")
    {
        return Err("Encoded separators and path traversal are not allowed".into());
    }
    let first = route.split('/').nth(1).unwrap_or("");
    if !matches!(
        first,
        "definitions" | "drafts" | "workflows" | "schedules" | "workers" | "metrics" | "health"
    ) && route != "/console/auth/config"
    {
        return Err("This path is outside the Kram API".into());
    }
    if body.is_some_and(|v| v.len() > 2_000_000) {
        return Err("Request exceeds 2 MB".into());
    }
    Ok(())
}

pub fn client(profile: Option<&Profile>) -> Result<reqwest::blocking::Client> {
    let mut builder = reqwest::blocking::Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .timeout(Duration::from_secs(60))
        .connect_timeout(Duration::from_secs(10))
        .no_proxy();
    if let Some(profile) = profile {
        if let Some(path) = &profile.ca_certificate_path {
            let data = fs::read(path).map_err(|e| format!("Cannot read CA certificate: {e}"))?;
            builder = builder.add_root_certificate(
                reqwest::Certificate::from_pem(&data).map_err(|e| e.to_string())?,
            );
        }
        if let Some(path) = &profile.client_identity_path {
            let data = fs::read(path).map_err(|e| format!("Cannot read client identity: {e}"))?;
            builder = builder.identity(reqwest::Identity::from_pem(&data).map_err(|e| {
                format!("Client identity must be PEM certificate and private key: {e}")
            })?);
        }
    }
    builder.build().map_err(|e| e.to_string())
}

pub fn request(
    client: &reqwest::blocking::Client,
    origin: &str,
    token: Option<&str>,
    method: &str,
    path: &str,
    body: Option<&str>,
) -> Result<ApiResponse> {
    validate_request(method, path, body)?;
    let mut request = client.request(
        reqwest::Method::from_bytes(method.as_bytes()).map_err(|e| e.to_string())?,
        format!("{}{path}", origin.trim_end_matches('/')),
    );
    if let Some(token) = token {
        request = request.bearer_auth(token);
    }
    if let Some(body) = body {
        request = request
            .header("Content-Type", "application/json")
            .body(body.to_owned());
    }
    let response = request
        .send()
        .map_err(|e| format!("Kram request failed: {e}"))?;
    let status = response.status().as_u16();
    if response
        .content_length()
        .is_some_and(|length| length > 16_000_000)
    {
        return Err("Response exceeds 16 MB".into());
    }
    use std::io::Read;
    let mut body = String::new();
    response
        .take(16_000_001)
        .read_to_string(&mut body)
        .map_err(|e| e.to_string())?;
    if body.len() > 16_000_000 {
        return Err("Response exceeds 16 MB".into());
    }
    Ok(ApiResponse { status, body })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn credential_accounts_bind_profile_and_normalized_origin() {
        let mut profile = Profile {
            id: uuid::Uuid::new_v4().to_string(),
            name: "Target".into(),
            base_url: "https://kram.example".into(),
            ca_certificate_path: None,
            client_identity_path: None,
        };
        let original = credential_account(&profile).unwrap();
        profile.base_url = "https://kram.example:443/".into();
        assert_eq!(credential_account(&profile).unwrap(), original);
        profile.base_url = "https://different.example".into();
        assert_ne!(credential_account(&profile).unwrap(), original);
    }
    #[test]
    fn failed_profile_persistence_does_not_switch_active_environment() {
        let directory = tempfile::tempdir().unwrap();
        let mut store = ProfileStore::open(directory.path()).unwrap();
        let profile = store
            .upsert(Profile {
                id: uuid::Uuid::new_v4().to_string(),
                name: "Target".into(),
                base_url: "https://kram.example".into(),
                ca_certificate_path: None,
                client_identity_path: None,
            })
            .unwrap();
        store.file = directory.path().join("occupied");
        fs::create_dir(&store.file).unwrap();
        assert!(store.select(&profile.id).is_err());
        assert_eq!(store.config.active_profile_id, "local");
        let before = serde_json::to_value(&store.config).unwrap();
        assert!(
            store
                .upsert(Profile {
                    id: uuid::Uuid::new_v4().to_string(),
                    name: "Second".into(),
                    base_url: "https://second.example".into(),
                    ca_certificate_path: None,
                    client_identity_path: None
                })
                .is_err()
        );
        assert_eq!(serde_json::to_value(&store.config).unwrap(), before);
    }
    #[test]
    fn rejects_remote_plaintext_credentials_and_non_origins() {
        for base_url in [
            "http://localhost:8080",
            "https://user:pass@example.com",
            "https://example.com/api",
            "https://example.com/?secret=x",
        ] {
            assert!(
                validate_profile(&Profile {
                    id: uuid::Uuid::new_v4().to_string(),
                    name: "test".into(),
                    base_url: base_url.into(),
                    ca_certificate_path: None,
                    client_identity_path: None
                })
                .is_err()
            );
        }
    }
    #[test]
    fn request_boundaries_reject_urls_traversal_and_unrelated_routes() {
        for path in [
            "https://evil.test/workflows",
            "//evil.test/workflows",
            "/definitions/../secrets",
            "/definitions/%2e%2e/secrets",
            "/arbitrary",
            "/workflows\\..\\x",
        ] {
            assert!(validate_request("GET", path, None).is_err(), "{path}");
        }
        assert!(validate_request("GET", "/definitions/a%20b?limit=20", None).is_ok());
        assert!(validate_request("GET", "/definitions/order%2Ffulfillment", None).is_ok());
        assert!(validate_request("POST", "/workflows", Some("{}")).is_ok());
    }
    #[test]
    fn configuration_round_trip_excludes_local_identity_paths() {
        let directory = tempfile::tempdir().unwrap();
        let mut store = ProfileStore::open(directory.path()).unwrap();
        store
            .upsert(Profile {
                id: uuid::Uuid::new_v4().to_string(),
                name: "Production".into(),
                base_url: "https://kram.example".into(),
                ca_certificate_path: Some("private-ca.pem".into()),
                client_identity_path: Some("private-identity.pem".into()),
            })
            .unwrap();
        let export = store.export();
        assert!(export.profiles[0].client_identity_path.is_none());
        assert!(!serde_json::to_string(&export).unwrap().contains("token"));
        assert_eq!(
            ProfileStore::open(directory.path())
                .unwrap()
                .config
                .profiles
                .len(),
            1
        );
    }
}
