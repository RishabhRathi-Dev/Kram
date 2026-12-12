#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]
use kram_desktop::{
    Result, auth,
    offline::OfflineRuntime,
    profiles::{self, ApiResponse, Configuration, Profile, ProfileStore},
};
use serde_json::{Value, json};
use std::{
    path::PathBuf,
    sync::{Arc, Mutex},
};
use tauri::Manager;

struct StateData {
    profiles: ProfileStore,
    offline: OfflineRuntime,
}
#[derive(Clone)]
struct AppState(Arc<Mutex<StateData>>);
async fn blocking<T: Send + 'static>(
    state: AppState,
    work: impl FnOnce(&mut StateData) -> Result<T> + Send + 'static,
) -> Result<T> {
    tauri::async_runtime::spawn_blocking(move || {
        work(
            &mut *state
                .0
                .lock()
                .map_err(|_| "Native application state is unavailable".to_owned())?,
        )
    })
    .await
    .map_err(|e| e.to_string())?
}
#[tauri::command]
async fn desktop_status(state: tauri::State<'_, AppState>) -> Result<Value> {
    blocking(state.inner().clone(),|data|{
    let mut profiles=vec![json!({"id":"local","name":"Local testing ground","baseUrl":"offline","kind":"local","hasCredential":data.offline.session.is_some()})];
    for profile in &data.profiles.config.profiles{let mut value=serde_json::to_value(profile).map_err(|e|e.to_string())?;value["kind"]=json!("remote");value["hasCredential"]=json!(profiles::token(profile)?.is_some());profiles.push(value);}
    Ok(json!({"activeProfileId":data.profiles.config.active_profile_id,"profiles":profiles,"offline":data.offline.status()}))
}).await
}
#[tauri::command]
async fn desktop_save_profile(
    state: tauri::State<'_, AppState>,
    profile: Profile,
) -> Result<Profile> {
    blocking(state.inner().clone(), move |data| {
        data.profiles.upsert(profile)
    })
    .await
}
#[tauri::command]
async fn desktop_select_profile(
    state: tauri::State<'_, AppState>,
    profile_id: String,
) -> Result<()> {
    blocking(state.inner().clone(), move |data| {
        data.profiles.select(&profile_id)
    })
    .await
}
#[tauri::command]
async fn desktop_set_token(
    state: tauri::State<'_, AppState>,
    profile_id: String,
    token: String,
) -> Result<()> {
    blocking(state.inner().clone(), move |data| {
        data.profiles.get(&profile_id)?;
        profiles::set_token(data.profiles.get(&profile_id)?, &token)
    })
    .await
}
#[tauri::command]
async fn desktop_clear_token(state: tauri::State<'_, AppState>, profile_id: String) -> Result<()> {
    blocking(state.inner().clone(), move |data| {
        data.profiles.get(&profile_id)?;
        profiles::clear_token(data.profiles.get(&profile_id)?)
    })
    .await
}
#[tauri::command]
async fn desktop_login(state: tauri::State<'_, AppState>, profile_id: String) -> Result<()> {
    blocking(state.inner().clone(), move |data| {
        auth::login(data.profiles.get(&profile_id)?)
    })
    .await
}
#[tauri::command]
async fn desktop_request(
    state: tauri::State<'_, AppState>,
    method: String,
    path: String,
    body: Option<String>,
    profile_id: Option<String>,
) -> Result<ApiResponse> {
    blocking(state.inner().clone(), move |data| {
        let id = profile_id
            .as_deref()
            .unwrap_or(&data.profiles.config.active_profile_id);
        if id == "local" {
            let (origin, token) =
                data.offline.session.as_ref().ok_or_else(|| {
                    "Start the local runtime before using the offline API".to_owned()
                })?;
            profiles::request(
                &profiles::client(None)?,
                origin,
                Some(token),
                &method,
                &path,
                body.as_deref(),
            )
        } else {
            let profile = data.profiles.get(id)?;
            profiles::request(
                &profiles::client(Some(profile))?,
                &profile.base_url,
                profiles::token(profile)?.as_deref(),
                &method,
                &path,
                body.as_deref(),
            )
        }
    })
    .await
}
#[tauri::command]
async fn desktop_start_offline(
    state: tauri::State<'_, AppState>,
) -> Result<kram_desktop::offline::OfflineStatus> {
    blocking(state.inner().clone(), |data| data.offline.start()).await
}
#[tauri::command]
async fn desktop_stop_offline(state: tauri::State<'_, AppState>) -> Result<()> {
    blocking(state.inner().clone(), |data| data.offline.stop()).await
}
#[tauri::command]
async fn desktop_backup(state: tauri::State<'_, AppState>, passphrase: String) -> Result<String> {
    blocking(state.inner().clone(), move |data| {
        data.offline.backup(&passphrase)
    })
    .await
}
#[tauri::command]
async fn desktop_restore(
    state: tauri::State<'_, AppState>,
    path: String,
    passphrase: String,
) -> Result<()> {
    blocking(state.inner().clone(), move |data| {
        data.offline.restore(&PathBuf::from(path), &passphrase)
    })
    .await
}
#[tauri::command]
async fn desktop_export_configuration(state: tauri::State<'_, AppState>) -> Result<Configuration> {
    blocking(state.inner().clone(), |data| Ok(data.profiles.export())).await
}
#[tauri::command]
async fn desktop_import_configuration(
    state: tauri::State<'_, AppState>,
    configuration: Configuration,
) -> Result<()> {
    blocking(state.inner().clone(), move |data| {
        data.profiles.import(configuration)
    })
    .await
}

fn main() {
    let app = tauri::Builder::default()
        .setup(|app| {
            let directory = match std::env::var_os("KRAM_DESKTOP_DATA_DIR") {
                Some(value) => {
                    let path = PathBuf::from(value);
                    if !path.is_absolute() {
                        return Err(
                            "KRAM_DESKTOP_DATA_DIR must be an absolute private directory".into(),
                        );
                    }
                    path
                }
                None => app.path().app_local_data_dir()?,
            };
            let resource = app.path().resource_dir()?.join("runtime");
            let bundle = if resource.join("manifest.json").exists() {
                resource
            } else {
                PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("runtime")
            };
            app.manage(AppState(Arc::new(Mutex::new(StateData {
                profiles: ProfileStore::open(&directory).map_err(std::io::Error::other)?,
                offline: OfflineRuntime::new(directory.join("offline"), bundle),
            }))));
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            desktop_status,
            desktop_save_profile,
            desktop_select_profile,
            desktop_set_token,
            desktop_clear_token,
            desktop_login,
            desktop_request,
            desktop_start_offline,
            desktop_stop_offline,
            desktop_backup,
            desktop_restore,
            desktop_export_configuration,
            desktop_import_configuration
        ])
        .build(tauri::generate_context!())
        .expect("Cannot initialize Kram Admin");
    app.run(|handle, event| {
        if matches!(event, tauri::RunEvent::Exit) {
            let state = handle.state::<AppState>();
            if let Ok(mut data) = state.0.lock() {
                let _ = data.offline.stop();
            }
        }
    });
}
