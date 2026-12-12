//! Transport shared by the browser and desktop administration workspace.
use crate::model::{Definition, Validation};
use gloo_net::http::Request;
use serde::{Deserialize, de::DeserializeOwned};
use serde_json::Value;
use wasm_bindgen::{JsCast, JsValue};
use wasm_bindgen_futures::JsFuture;

pub fn native() -> bool {
    web_sys::window().is_some_and(|window| {
        js_sys::Reflect::has(&window, &"__TAURI_INTERNALS__".into()).unwrap_or(false)
    })
}
pub async fn invoke<T: DeserializeOwned>(command: &str, args: &Value) -> Result<T, String> {
    let window = web_sys::window().ok_or("Window unavailable")?;
    let tauri = js_sys::Reflect::get(&window, &"__TAURI__".into())
        .map_err(|_| "Desktop bridge unavailable")?;
    let core =
        js_sys::Reflect::get(&tauri, &"core".into()).map_err(|_| "Desktop bridge unavailable")?;
    let function: js_sys::Function = js_sys::Reflect::get(&core, &"invoke".into())
        .map_err(|_| "Desktop bridge unavailable")?
        .dyn_into()
        .map_err(|_| "Desktop bridge unavailable")?;
    let args =
        js_sys::JSON::parse(&args.to_string()).map_err(|_| "Could not encode desktop command")?;
    let promise = function
        .call2(&core, &JsValue::from_str(command), &args)
        .map_err(js_error)?;
    let result = JsFuture::from(js_sys::Promise::from(promise))
        .await
        .map_err(js_error)?;
    let text = js_sys::JSON::stringify(&result)
        .map_err(js_error)?
        .as_string()
        .unwrap_or_else(|| "null".into());
    serde_json::from_str(&text).map_err(|error| format!("Unexpected desktop response: {error}"))
}
fn js_error(error: JsValue) -> String {
    error
        .as_string()
        .unwrap_or_else(|| "Desktop operation failed".into())
}
pub fn segment(value: &str) -> String {
    js_sys::encode_uri_component(value)
        .as_string()
        .unwrap_or_default()
}

#[derive(Deserialize)]
struct NativeResponse {
    status: u16,
    body: String,
}
pub struct ApiClient {
    token: String,
}
impl ApiClient {
    pub fn new(token: String) -> Self {
        Self { token }
    }
    pub fn available(token: &str) -> bool {
        native() || !token.trim().is_empty()
    }
    pub async fn request<T: DeserializeOwned>(
        &self,
        method: &str,
        path: &str,
        body: Option<&Value>,
    ) -> Result<T, String> {
        self.request_on(None, method, path, body).await
    }
    pub async fn request_profile<T: DeserializeOwned>(
        &self,
        profile_id: &str,
        method: &str,
        path: &str,
        body: Option<&Value>,
    ) -> Result<T, String> {
        if !native() {
            return Err(
                "Remote environment selection is available in the desktop admin app.".into(),
            );
        }
        self.request_on(Some(profile_id), method, path, body).await
    }
    async fn request_on<T: DeserializeOwned>(
        &self,
        profile_id: Option<&str>,
        method: &str,
        path: &str,
        body: Option<&Value>,
    ) -> Result<T, String> {
        let (status, text) = if native() {
            let response: NativeResponse = invoke("desktop_request", &serde_json::json!({"method":method,"path":path,"body":body.map(Value::to_string),"profileId":profile_id})).await?;
            (response.status, response.body)
        } else {
            let mut request = match method {
                "GET" => Request::get(path),
                "POST" => Request::post(path),
                "PUT" => Request::put(path),
                "DELETE" => Request::delete(path),
                _ => return Err("Unsupported HTTP method".into()),
            };
            if !self.token.trim().is_empty() {
                request = request.header("Authorization", &format!("Bearer {}", self.token.trim()));
            }
            let request = if let Some(value) = body {
                request
                    .header("Content-Type", "application/json")
                    .body(value.to_string())
                    .map_err(|error| error.to_string())?
            } else {
                request.build().map_err(|error| error.to_string())?
            };
            let response = request.send().await.map_err(|_| {
                "Could not reach Kram. Check the selected server and trusted TLS certificate."
                    .to_owned()
            })?;
            (
                response.status(),
                response.text().await.map_err(|error| error.to_string())?,
            )
        };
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
                401 => "HTTP 401: Sign in or enter a valid operator JWT.".into(),
                403 => "HTTP 403: Your identity lacks the required scope for this action.".into(),
                409 => format!(
                    "HTTP 409: {message}. Refresh and review the current server state before retrying."
                ),
                _ => format!("HTTP {status}: {message}"),
            });
        }
        serde_json::from_str(if status == 204 { "null" } else { &text })
            .map_err(|error| format!("Unexpected server response: {error}"))
    }
    pub async fn validate(&self, definition: &Definition) -> Result<Validation, String> {
        self.request(
            "POST",
            "/definitions/validate",
            Some(&serde_json::to_value(definition).map_err(|e| e.to_string())?),
        )
        .await
    }
    pub async fn publish(&self, definition: &Definition) -> Result<Definition, String> {
        self.request(
            "POST",
            "/definitions",
            Some(&serde_json::to_value(definition).map_err(|e| e.to_string())?),
        )
        .await
    }
    pub async fn run(&self, definition: &Definition) -> Result<Value, String> {
        self.request(
            "POST",
            "/workflows",
            Some(&serde_json::to_value(definition).map_err(|e| e.to_string())?),
        )
        .await
    }
}
