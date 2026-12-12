//! Browser transport stays separate from editor state for a future native client.
use crate::model::{Definition, Validation};
use gloo_net::http::Request;
use serde::de::DeserializeOwned;
use serde_json::Value;

pub struct ApiClient {
    token: String,
}

impl ApiClient {
    pub fn new(token: String) -> Self {
        Self { token }
    }

    async fn post<T: DeserializeOwned>(
        &self,
        path: &str,
        definition: &Definition,
    ) -> Result<T, String> {
        let response = Request::post(path)
            .header("Authorization", &format!("Bearer {}", self.token.trim()))
            .header("Content-Type", "application/json")
            .body(serde_json::to_string(definition).map_err(|error| error.to_string())?)
            .map_err(|error| error.to_string())?
            .send()
            .await
            .map_err(|_| {
                "Could not reach Kram. Check your connection and trusted TLS certificate."
                    .to_owned()
            })?;
        let status = response.status();
        let text = response.text().await.map_err(|error| error.to_string())?;
        if !(200..300).contains(&status) {
            let message = serde_json::from_str::<Value>(&text)
                .ok()
                .and_then(|value| {
                    value
                        .get("message")
                        .or_else(|| value.get("error"))
                        .and_then(Value::as_str)
                        .map(str::to_owned)
                })
                .unwrap_or_else(|| "The server rejected this request.".into());
            return Err(match status {
                401 => "Session not authorized. Enter a valid operator JWT.".into(),
                403 => "Your token does not have the required scope for this action.".into(),
                409 => format!(
                    "Conflict: {message} A first revision can only be published once; use a new workflow name for a new definition."
                ),
                _ => format!("HTTP {status}: {message}"),
            });
        }
        serde_json::from_str(&text).map_err(|error| format!("Unexpected server response: {error}"))
    }

    pub async fn validate(&self, definition: &Definition) -> Result<Validation, String> {
        self.post("/definitions/validate", definition).await
    }
    pub async fn publish(&self, definition: &Definition) -> Result<Definition, String> {
        self.post("/definitions", definition).await
    }
    pub async fn run(&self, definition: &Definition) -> Result<Value, String> {
        self.post("/workflows", definition).await
    }
}
