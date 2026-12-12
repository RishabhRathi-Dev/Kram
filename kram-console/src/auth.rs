//! Auth0 public-client sign-in. Credentials remain in memory; only a short-lived
//! PKCE transaction and the credential-free editor state cross the redirect.
use crate::app::{EditorContext, Published};
use crate::auth_model::{self, AuthConfig, TokenResponse, Transaction};
use crate::model::{Definition, Draft};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use gloo_net::http::{Request, RequestBuilder};
use leptos::prelude::*;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use url::Url;
use wasm_bindgen::{JsCast, JsValue};
use wasm_bindgen_futures::{JsFuture, spawn_local};

const TRANSACTION_KEY: &str = "kram.auth0.transaction.v1";
const RESUME_KEY: &str = "kram.auth0.editor.v1";

fn now() -> i64 {
    (js_sys::Date::now() / 1000.0).floor() as i64
}
fn window() -> Result<web_sys::Window, String> {
    web_sys::window().ok_or_else(|| "Browser window unavailable.".into())
}
fn session() -> Result<web_sys::Storage, String> {
    window()?
        .session_storage()
        .map_err(|_| "Session storage is unavailable.")?
        .ok_or_else(|| "Sign-in requires session storage in this browser tab.".into())
}
fn redirect_uri() -> Result<String, String> {
    let uri = format!(
        "{}/console/",
        window()?
            .location()
            .origin()
            .map_err(|_| "Browser origin is unavailable")?
    );
    auth_model::validate_redirect(&uri)?;
    Ok(uri)
}
fn random_secret() -> Result<String, String> {
    let mut bytes = [0u8; 32];
    window()?
        .crypto()
        .map_err(|_| "Secure browser randomness is unavailable")?
        .get_random_values_with_u8_array(&mut bytes)
        .map_err(|_| "Could not generate secure login state")?;
    Ok(auth_model::encode_random(&bytes))
}

#[derive(Serialize, Deserialize)]
struct ResumePublished {
    source: Definition,
    canonical: Definition,
}
#[derive(Serialize, Deserialize)]
struct ResumeEditor {
    draft: Draft,
    published: Option<ResumePublished>,
}
fn save_editor(ctx: EditorContext) -> Result<(), String> {
    let saved = ResumeEditor {
        draft: ctx.draft.get_untracked(),
        published: ctx
            .published
            .get_untracked()
            .map(|release| ResumePublished {
                source: release.source,
                canonical: release.canonical,
            }),
    };
    let json = serde_json::to_string(&saved).map_err(|_| "Could not preserve the current draft")?;
    session()?
        .set_item(RESUME_KEY, &json)
        .map_err(|_| "Session storage is full. Export your draft before signing in.".into())
}
fn restore_editor(ctx: EditorContext) -> Result<(), String> {
    let storage = session()?;
    let saved = storage
        .get_item(RESUME_KEY)
        .map_err(|_| "Could not restore the draft after sign-in")?;
    storage
        .remove_item(RESUME_KEY)
        .map_err(|_| "Could not consume the saved editor state")?;
    if let Some(json) = saved {
        let state: ResumeEditor = serde_json::from_str(&json)
            .map_err(|_| "Saved editor state is invalid; load your saved local draft.")?;
        ctx.load_draft(state.draft);
        if let Some(release) = state.published {
            ctx.published.set(Some(Published {
                source: release.source,
                canonical: release.canonical,
            }));
        }
    }
    Ok(())
}

/// Remove authorization material before any fetch or asynchronous work.
fn consume_callback() -> Result<Option<(String, Transaction)>, String> {
    let current = window()?
        .location()
        .href()
        .map_err(|_| "Could not read the sign-in callback")?;
    let url = Url::parse(&current).map_err(|_| "Invalid browser URL")?;
    if !url
        .query_pairs()
        .any(|(key, _)| key == "code" || key == "error" || key == "state")
    {
        return Ok(None);
    }
    window()?
        .history()
        .map_err(|_| "Browser history is unavailable")?
        .replace_state_with_url(&JsValue::NULL, "", Some("/console/"))
        .map_err(|_| "Could not clear sign-in parameters; close this tab and sign in again.")?;
    let storage = session()?;
    let saved = storage
        .get_item(TRANSACTION_KEY)
        .map_err(|_| "Could not read login state")?;
    storage
        .remove_item(TRANSACTION_KEY)
        .map_err(|_| "Could not consume login state")?;
    let transaction =
        serde_json::from_str(&saved.ok_or("This tab has no pending sign-in. Sign in again.")?)
            .map_err(|_| "The pending sign-in could not be read. Sign in again.")?;
    Ok(Some((current, transaction)))
}

async fn fetch_text(request: RequestBuilder, maximum: usize) -> Result<String, String> {
    let abort =
        web_sys::AbortController::new().map_err(|_| "Request cancellation is unavailable")?;
    let signal = abort.signal();
    let _timeout = gloo_timers::callback::Timeout::new(15_000, move || abort.abort());
    let response = request
        .credentials(web_sys::RequestCredentials::Omit)
        .redirect(web_sys::RequestRedirect::Error)
        .abort_signal(Some(&signal))
        .send()
        .await
        .map_err(|_| "Sign-in service could not be reached. Check the connection and retry.")?;
    if response.status() != 200 {
        return Err(format!(
            "Sign-in service rejected the request (HTTP {}).",
            response.status()
        ));
    }
    if response
        .headers()
        .get("content-length")
        .and_then(|length| length.parse::<usize>().ok())
        .is_some_and(|length| length > maximum)
    {
        return Err("Sign-in response exceeded the size limit.".into());
    }
    let text = response
        .text()
        .await
        .map_err(|_| "Could not read the sign-in response")?;
    if text.len() > maximum {
        return Err("Sign-in response exceeded the size limit.".into());
    }
    Ok(text)
}

async fn exchange(
    config: &AuthConfig,
    transaction: &Transaction,
    callback: &str,
) -> Result<(String, i64), String> {
    let code = transaction.callback_code(callback, config, &redirect_uri()?, now())?;
    let abort =
        web_sys::AbortController::new().map_err(|_| "Request cancellation is unavailable")?;
    let signal = abort.signal();
    let _timeout = gloo_timers::callback::Timeout::new(15_000, move || abort.abort());
    let response = Request::post(&config.token_endpoint)
        .header("Content-Type", "application/x-www-form-urlencoded")
        .credentials(web_sys::RequestCredentials::Omit)
        .redirect(web_sys::RequestRedirect::Error)
        .abort_signal(Some(&signal))
        .body(transaction.token_body(&code))
        .map_err(|_| "Could not prepare token exchange")?
        .send()
        .await
        .map_err(|_| "Token exchange could not reach Auth0. Sign in again.")?;
    if response.status() != 200 {
        return Err("Auth0 rejected or expired the authorization code. Sign in again.".into());
    }
    if response
        .headers()
        .get("content-length")
        .and_then(|length| length.parse::<usize>().ok())
        .is_some_and(|length| length > 65_536)
    {
        return Err("Auth0 token response is too large.".into());
    }
    let text = response
        .text()
        .await
        .map_err(|_| "Could not read Auth0 token response")?;
    if text.len() > 65_536 {
        return Err("Auth0 token response is too large.".into());
    }
    let tokens: TokenResponse =
        serde_json::from_str(&text).map_err(|_| "Auth0 returned an invalid token response.")?;
    let (header, claims, signature, signed) = auth_model::jwt_parts(&tokens.id_token)?;
    if header["alg"].as_str() != Some("RS256") || header.get("crit").is_some() {
        return Err("The identity token uses an unsupported signing algorithm.".into());
    }
    let kid = header["kid"]
        .as_str()
        .filter(|value| !value.is_empty())
        .ok_or("Identity token signing key is missing")?;
    let document = fetch_text(
        Request::get(&format!("{}.well-known/jwks.json", config.issuer)),
        262_144,
    )
    .await?;
    let jwks: Value =
        serde_json::from_str(&document).map_err(|_| "Auth0 signing keys could not be read")?;
    let keys = jwks["keys"]
        .as_array()
        .filter(|keys| keys.len() <= 100)
        .ok_or("Invalid Auth0 signing keys")?;
    let matches: Vec<_> = keys
        .iter()
        .filter(|key| key["kid"].as_str() == Some(kid))
        .collect();
    if matches.len() != 1 {
        return Err("Identity token signing key is unavailable. Sign in again.".into());
    }
    let jwk = matches[0];
    if jwk["kty"].as_str() != Some("RSA")
        || jwk.get("d").is_some()
        || jwk
            .get("use")
            .is_some_and(|value| value.as_str() != Some("sig"))
        || jwk
            .get("alg")
            .is_some_and(|value| value.as_str() != Some("RS256"))
    {
        return Err("Auth0 returned an unsuitable verification key.".into());
    }
    let modulus = URL_SAFE_NO_PAD
        .decode(jwk["n"].as_str().ok_or("Invalid RSA key")?)
        .map_err(|_| "Invalid RSA modulus")?;
    if modulus.is_empty()
        || modulus.len() > 1024
        || modulus.len() * 8 - (modulus[0].leading_zeros() as usize) < 2048
    {
        return Err("Auth0 RSA key has an unsupported size.".into());
    }
    verify_signature(jwk, &signature, &signed).await?;
    auth_model::validate_id_claims(&claims, transaction, &tokens.access_token, now())?;
    let expires = tokens.expires_at(config, now())?;
    Ok((tokens.access_token, expires))
}

async fn verify_signature(jwk: &Value, signature: &[u8], signed: &[u8]) -> Result<(), String> {
    let subtle: JsValue = window()?
        .crypto()
        .map_err(|_| "Web Crypto is unavailable")?
        .subtle()
        .into();
    let public_key = serde_json::json!({"kty":"RSA","n":jwk["n"],"e":jwk["e"],"ext":true});
    let key =
        js_sys::JSON::parse(&public_key.to_string()).map_err(|_| "Invalid verification key")?;
    let algorithm = js_sys::JSON::parse(r#"{"name":"RSASSA-PKCS1-v1_5","hash":"SHA-256"}"#)
        .map_err(|_| "Invalid verification algorithm")?;
    let usages = js_sys::Array::new();
    usages.push(&"verify".into());
    let import_args = js_sys::Array::new();
    import_args.push(&"jwk".into());
    import_args.push(&key);
    import_args.push(&algorithm);
    import_args.push(&JsValue::FALSE);
    import_args.push(&usages);
    let imported = call_crypto(&subtle, "importKey", &import_args).await?;
    let verify_args = js_sys::Array::new();
    verify_args.push(&"RSASSA-PKCS1-v1_5".into());
    verify_args.push(&imported);
    verify_args.push(&js_sys::Uint8Array::from(signature));
    verify_args.push(&js_sys::Uint8Array::from(signed));
    if call_crypto(&subtle, "verify", &verify_args)
        .await?
        .as_bool()
        != Some(true)
    {
        return Err("The identity token signature is invalid.".into());
    }
    Ok(())
}

async fn call_crypto(
    target: &JsValue,
    name: &str,
    arguments: &js_sys::Array,
) -> Result<JsValue, String> {
    let function: js_sys::Function = js_sys::Reflect::get(target, &name.into())
        .map_err(|_| "Web Crypto is unavailable")?
        .dyn_into()
        .map_err(|_| "Web Crypto is unavailable")?;
    let promise = function
        .apply(target, arguments)
        .map_err(|_| "Identity token verification failed")?;
    JsFuture::from(js_sys::Promise::from(promise))
        .await
        .map_err(|_| "Identity token verification failed".into())
}

fn expire_token(ctx: EditorContext, token: String, expires: i64) {
    spawn_local(async move {
        loop {
            if ctx.token.try_get_untracked().as_ref() != Some(&token) {
                break;
            }
            let remaining = expires - now();
            if remaining <= 0 {
                ctx.token.set(String::new());
                ctx.notice
                    .set("Your Auth0 access token expired. Sign in again to continue.".into());
                break;
            }
            gloo_timers::future::TimeoutFuture::new((remaining.min(30) as u32) * 1000).await;
        }
    });
}

#[component]
pub fn AuthControls() -> impl IntoView {
    let ctx = expect_context::<EditorContext>();
    let config = RwSignal::new(None::<AuthConfig>);
    let connecting = RwSignal::new(false);
    if !crate::api::native() {
        let callback = consume_callback();
        if let Err(error) = restore_editor(ctx) {
            ctx.notice.set(error);
        }
        if matches!(callback, Ok(Some(_))) {
            ctx.busy.set(true);
            connecting.set(true);
        }
        spawn_local(async move {
            let result = async {
                let text = fetch_text(Request::get("/console/auth/config"), 16_384).await?;
                let settings: AuthConfig = serde_json::from_str(&text).map_err(|_| "Could not read sign-in configuration")?;
                if !settings.enabled {
                    if callback.as_ref().is_ok_and(|value| value.is_some()) { return Err("Auth0 sign-in is no longer enabled on this server.".into()); }
                    return callback.map(|_| ());
                }
                settings.validate()?; config.set(Some(settings.clone()));
                if let Some((url, transaction)) = callback? {
                    let epoch = ctx.epoch.get_untracked(); let previous_token = ctx.token.get_untracked();
                    let (access, expires) = exchange(&settings, &transaction, &url).await?;
                    if ctx.epoch.get_untracked() != epoch || ctx.token.get_untracked() != previous_token {
                        return Err("The active workspace or credentials changed during sign-in. Sign in again.".into());
                    }
                    ctx.token.set(access.clone()); expire_token(ctx, access, expires);
                    ctx.notice.set("Signed in with Auth0. Your access token stays in memory until expiry or sign-out.".into());
                }
                Ok::<_, String>(())
            }.await;
            if let Err(error) = result {
                ctx.notice.set(error);
            }
            if connecting.get_untracked() {
                ctx.busy.set(false);
                connecting.set(false);
            }
        });
    }
    let login = move |_| {
        let result = (|| -> Result<(), String> {
            let settings = config.get_untracked().ok_or("Auth0 is not configured")?;
            let transaction = Transaction::new(
                &settings,
                redirect_uri()?,
                random_secret()?,
                random_secret()?,
                random_secret()?,
                now(),
            )?;
            let url = transaction.authorization_url(&settings)?;
            save_editor(ctx)?;
            session()?
                .set_item(
                    TRANSACTION_KEY,
                    &serde_json::to_string(&transaction)
                        .map_err(|_| "Could not encode login state")?,
                )
                .map_err(|_| "Could not save login state in this browser tab")?;
            window()?
                .location()
                .assign(&url)
                .map_err(|_| "Could not open Auth0 sign-in")?;
            Ok(())
        })();
        if let Err(error) = result {
            ctx.notice.set(error);
        }
    };
    let logout = move |_| {
        ctx.token.set(String::new());
        let result = (|| -> Result<(), String> {
            let settings = config.get_untracked().ok_or("Auth0 is not configured")?;
            settings.validate()?;
            session()?
                .remove_item(TRANSACTION_KEY)
                .map_err(|_| "Could not clear pending sign-in")?;
            save_editor(ctx)?;
            let mut url =
                Url::parse(&settings.logout_endpoint).map_err(|_| "Invalid logout endpoint")?;
            url.query_pairs_mut().extend_pairs([
                ("client_id", settings.client_id.as_str()),
                ("returnTo", &redirect_uri()?),
            ]);
            window()?
                .location()
                .assign(url.as_str())
                .map_err(|_| "Could not open Auth0 sign-out")?;
            Ok(())
        })();
        ctx.notice.set(result.map_or_else(
            |error| format!("Local token cleared. {error}"),
            |_| "Signing out of Auth0…".into(),
        ));
    };
    view! {
        <Show when=move || config.get().is_some()>
            <div class="auth0-controls">
                <button class="primary" disabled=move || ctx.busy.get() || ctx.pending.get() on:click=login>"Sign in with Auth0"</button>
                <button class="text-button" disabled=move || ctx.busy.get() || ctx.pending.get() on:click=logout>"Sign out"</button>
                <p>"Secure sign-in preserves your applied draft. Access tokens stay in memory; no refresh token is stored."</p>
            </div>
        </Show>
    }
}
