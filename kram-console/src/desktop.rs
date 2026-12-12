//! Native-only environment administration. The browser never receives stored credentials.
use crate::{
    api::{self, ApiClient},
    app::EditorContext,
    evolution::MigrationImpactView,
    evolution_model::{MigrationPreview, parse_mapping},
    model::{Definition, Draft, Validation},
};
use leptos::prelude::*;
use serde::Deserialize;
use serde_json::{Value, json};
use wasm_bindgen_futures::spawn_local;

#[derive(Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Environment {
    id: String,
    name: String,
    base_url: String,
    #[serde(default)]
    has_credential: bool,
    ca_certificate_path: Option<String>,
    client_identity_path: Option<String>,
}
#[derive(Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct LocalStatus {
    running: bool,
    data_directory: String,
}
#[derive(Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct DesktopStatus {
    active_profile_id: String,
    profiles: Vec<Environment>,
    offline: LocalStatus,
}
#[derive(Clone)]
struct Promotion {
    epoch: u64,
    source: Definition,
    candidate: Definition,
    target: Environment,
    derive: bool,
    mapping: String,
    preview: Option<MigrationPreview>,
}
impl Promotion {
    fn current(&self, ctx: EditorContext, target: &str, derive: bool, mapping: &str) -> bool {
        self.epoch == ctx.epoch.get()
            && self.source == ctx.draft.get().definition
            && self.target.id == target
            && self.derive == derive
            && self.mapping == mapping
    }
    fn body(&self) -> Value {
        match &self.preview {
            Some(preview) => {
                json!({"definition":self.candidate,"migration":preview.migration,"mode":"KEEP_EXISTING"})
            }
            None => json!(self.candidate),
        }
    }
}
async fn refresh(state: RwSignal<DesktopStatus>) -> Result<(), String> {
    state.set(api::invoke("desktop_status", &json!({})).await?);
    Ok(())
}
fn perform(
    ctx: EditorContext,
    state: RwSignal<DesktopStatus>,
    command: &'static str,
    args: Value,
    invalidate: bool,
    message: &'static str,
) {
    if ctx.busy.get_untracked() || ctx.pending.get_untracked() {
        return;
    }
    ctx.busy.set(true);
    let epoch = ctx.epoch.get_untracked();
    spawn_local(async move {
        let result = api::invoke::<Value>(command, &args).await;
        if ctx.epoch.get_untracked() != epoch {
            return;
        }
        match result {
            Ok(value) => {
                if invalidate {
                    ctx.token.set(String::new());
                    ctx.load_draft(ctx.draft.get_untracked());
                    ctx.busy.set(true);
                }
                ctx.notice.set(if value.is_string() {
                    format!("{message} {}", value.as_str().unwrap_or_default())
                } else {
                    message.into()
                });
            }
            Err(error) => ctx.notice.set(error),
        }
        if let Err(error) = refresh(state).await {
            ctx.notice.set(error);
        }
        ctx.busy.set(false);
    });
}

#[component]
pub fn DesktopPanel() -> impl IntoView {
    let ctx = expect_context::<EditorContext>();
    let state = RwSignal::new(DesktopStatus::default());
    let profile_id = RwSignal::new(String::new());
    let name = RwSignal::new(String::new());
    let url = RwSignal::new(String::new());
    let ca = RwSignal::new(String::new());
    let identity = RwSignal::new(String::new());
    let token = RwSignal::new(String::new());
    let passphrase = RwSignal::new(String::new());
    let restore_path = RwSignal::new(String::new());
    let restore_confirm = RwSignal::new(false);
    let package = RwSignal::new(String::new());
    let target = RwSignal::new(String::new());
    let derive = RwSignal::new(false);
    let mapping = RwSignal::new(String::new());
    let review = RwSignal::new(None::<Promotion>);
    let acknowledged = RwSignal::new(false);
    if api::native() {
        spawn_local(async move {
            if let Err(error) = refresh(state).await {
                ctx.notice.set(error);
            }
        });
    }
    let preview = move |_| {
        let Some(destination) = state
            .get_untracked()
            .profiles
            .into_iter()
            .find(|p| p.id == target.get_untracked() && p.id != "local")
        else {
            ctx.notice
                .set("Choose a remote promotion destination.".into());
            return;
        };
        let source = ctx.draft.get_untracked().definition;
        let epoch = ctx.epoch.get_untracked();
        let adapt = derive.get_untracked();
        let mapping_text = mapping.get_untracked();
        let requested_mapping = match parse_mapping(&mapping_text) {
            Ok(value) => value,
            Err(error) => {
                ctx.notice.set(error);
                return;
            }
        };
        ctx.busy.set(true);
        review.set(None);
        acknowledged.set(false);
        ctx.notice.set(format!(
            "Validating promotion to {} ({})…",
            destination.name, destination.base_url
        ));
        spawn_local(async move {
            let result:Result<Promotion,String>=async {
                let client=ApiClient::new(String::new());let path=format!("/definitions/{}",api::segment(&source.name));
                let current=match client.request_profile::<Definition>(&destination.id,"GET",&path,None).await{Ok(value)=>Some(value),Err(error)if error.starts_with("HTTP 404:")=>None,Err(error)=>return Err(error)};
                if current.as_ref()==Some(&source){return Err("The destination already has this exact workflow revision. Nothing needs publishing.".into());}
                let expected=current.as_ref().map(|d|d.revision.checked_add(1)).unwrap_or(Some(1)).ok_or("The destination revision cannot be incremented")?;
                let mut candidate=source.clone();
                if candidate.revision!=expected {if !adapt{return Err(format!("Destination requires revision {expected}; source is revision {}. Enable explicit destination revision adaptation, then preview again. The source draft stays unchanged.",source.revision));}candidate.revision=expected;}
                let value=json!(candidate);let validation:Validation=client.request_profile(&destination.id,"POST","/definitions/validate",Some(&value)).await?;
                if !validation.valid{return Err(validation.issues.iter().map(|issue|format!("{}: {}",issue.path,issue.message)).collect::<Vec<_>>().join("\n"));}
                let preview=if current.is_some(){
                    let result:MigrationPreview=client.request_profile(&destination.id,"POST",&format!("{path}/versions/preview"),Some(&json!({"definition":candidate,"migration":requested_mapping,"mode":"KEEP_EXISTING"}))).await?;
                    if !result.migratable||!result.blockers.is_empty()||result.migration.is_none(){return Err(format!("Destination blocked publication: {}",result.blockers.join("; ")));}Some(result)
                }else{None};
                Ok(Promotion{epoch,source:source.clone(),candidate,target:destination,derive:adapt,mapping:mapping_text.clone(),preview})
            }.await;
            if ctx.epoch.get_untracked() != epoch {
                return;
            }
            match result {
                Ok(snapshot)
                    if snapshot.current(
                        ctx,
                        &target.get_untracked(),
                        derive.get_untracked(),
                        &mapping.get_untracked(),
                    ) =>
                {
                    review.set(Some(snapshot));
                    ctx.notice.set("Review the exact destination, revision, workflow and mapping before publishing. This action does not run a workflow.".into());
                }
                Ok(_) => ctx
                    .notice
                    .set("Promotion inputs changed. Preview again.".into()),
                Err(error) => ctx.notice.set(error),
            }
            ctx.busy.set(false);
        });
    };
    let publish = move |_| {
        let Some(snapshot) = review.get_untracked() else {
            return;
        };
        if !acknowledged.get_untracked()
            || !snapshot.current(
                ctx,
                &target.get_untracked(),
                derive.get_untracked(),
                &mapping.get_untracked(),
            )
        {
            return;
        }
        ctx.busy.set(true);
        let body = snapshot.body();
        let path = if snapshot.preview.is_some() {
            format!(
                "/definitions/{}/versions",
                api::segment(&snapshot.candidate.name)
            )
        } else {
            "/definitions".into()
        };
        spawn_local(async move {
            let result = ApiClient::new(String::new())
                .request_profile::<Definition>(&snapshot.target.id, "POST", &path, Some(&body))
                .await;
            if ctx.epoch.get_untracked() != snapshot.epoch {
                return;
            }
            match result{Ok(definition)=>ctx.notice.set(format!("Published {} v{} to {} ({}). Existing instances keep their revisions. Select that environment and use Run separately when ready.",definition.name,definition.revision,snapshot.target.name,snapshot.target.base_url)),Err(error)=>ctx.notice.set(format!("{error} Refresh the destination and preview again before retrying."))}
            review.set(None);
            acknowledged.set(false);
            ctx.busy.set(false);
        });
    };
    view! {
        <Show when=api::native>
        <section class="json-panel desktop-panel" aria-label="Desktop environments"><div class="json-content">
            <h2>"Environment and local runtime"</h2>
            <fieldset class="task-form" disabled=move || ctx.busy.get()||ctx.pending.get()>
                <label>"Active environment — all catalog, publish and Run actions use this server"<select prop:value=move || state.get().active_profile_id on:change=move |event|{let id=event_target_value(&event);review.set(None);acknowledged.set(false);perform(ctx,state,"desktop_select_profile",json!({"profileId":id}),true,"Environment selected. The draft was retained; validate it against this environment before publishing.");}>
                    {move || state.get().profiles.into_iter().map(|profile|view!{<option value=profile.id>{format!("{} · {}",profile.name,profile.base_url)}</option>}).collect_view()}
                </select></label>
                <p class="field-hint">{move || format!("Local runtime: {}. Durable data: {}",if state.get().offline.running{"running"}else{"stopped"},state.get().offline.data_directory)}</p>
                <div class="toolbar"><button class="secondary" disabled=move || state.get().offline.running on:click=move |_|perform(ctx,state,"desktop_start_offline",json!({}),true,"Local Java and PostgreSQL runtime started. Built-in echo/fail handlers and installed worker plugins are available.")>"Start local runtime"</button>
                <button class="secondary" disabled=move || !state.get().offline.running on:click=move |_|perform(ctx,state,"desktop_stop_offline",json!({}),true,"Local runtime stopped. Workflows and drafts remain on disk.")>"Stop local runtime"</button></div>
                <details class="advanced"><summary>"Remote server profiles and credentials"</summary>
                    <p class="field-hint">"Remote servers require HTTPS. Credentials stay in the operating system credential store and are sent only to their saved server origin. Auth0 opens your system browser."</p>
                    <label>"Profile to edit"<select prop:value=move || profile_id.get() on:change=move |event|{let id=event_target_value(&event);profile_id.set(id.clone());token.set(String::new());let profile=state.get_untracked().profiles.into_iter().find(|p|p.id==id).unwrap_or_default();name.set(profile.name);url.set(profile.base_url);ca.set(profile.ca_certificate_path.unwrap_or_default());identity.set(profile.client_identity_path.unwrap_or_default());}>
                        <option value="">"Create a new remote profile"</option>{move || state.get().profiles.into_iter().filter(|p|p.id!="local").map(|p|view!{<option value=p.id>{p.name}</option>}).collect_view()}
                    </select></label>
                    <label>"Environment name"<input prop:value=move || name.get() on:input=move |e|name.set(event_target_value(&e))/></label>
                    <label>"HTTPS server origin"<input placeholder="https://kram.example.com:8443" prop:value=move || url.get() on:input=move |e|url.set(event_target_value(&e))/></label>
                    <label>"Additional CA certificate PEM path (optional)"<input prop:value=move || ca.get() on:input=move |e|ca.set(event_target_value(&e))/></label>
                    <label>"Client certificate + private key PEM path (optional)"<input prop:value=move || identity.get() on:input=move |e|identity.set(event_target_value(&e))/></label>
                    <button class="secondary" on:click=move |_| {review.set(None);let optional=|s:String|if s.trim().is_empty(){None}else{Some(s)};perform(ctx,state,"desktop_save_profile",json!({"profile":{"id":profile_id.get_untracked(),"name":name.get_untracked(),"baseUrl":url.get_untracked(),"caCertificatePath":optional(ca.get_untracked()),"clientIdentityPath":optional(identity.get_untracked())}}),true,"Remote profile saved. Select it from the active environment list.");}>"Save server profile"</button>
                    <Show when=move || !profile_id.get().is_empty()>
                        <p class="field-hint">{move || if state.get().profiles.iter().any(|p|p.id==profile_id.get()&&p.has_credential){"A credential is saved for this profile."}else{"No credential is saved for this profile."}}</p>
                        <button class="secondary" on:click=move |_|perform(ctx,state,"desktop_login",json!({"profileId":profile_id.get_untracked()}),true,"Auth0 sign-in complete. Credential saved in the OS store.")>"Sign in with Auth0"</button>
                        <label>"Operator access token (alternative)"<input type="password" autocomplete="off" prop:value=move || token.get() on:input=move |e|token.set(event_target_value(&e))/></label>
                        <button class="secondary" disabled=move || token.get().trim().is_empty() on:click=move |_|{let secret=token.get_untracked();token.set(String::new());perform(ctx,state,"desktop_set_token",json!({"profileId":profile_id.get_untracked(),"token":secret}),true,"Credential saved in the OS store.");}>"Save credential"</button>
                        <button class="secondary" on:click=move |_|perform(ctx,state,"desktop_clear_token",json!({"profileId":profile_id.get_untracked()}),true,"Saved credential removed.")>"Remove credential"</button>
                    </Show>
                </details>
                <details class="advanced"><summary>"Encrypted offline backup and restore"</summary>
                    <p class="field-hint">"Backup and restore stop local execution. Backups include workflow data and database credentials, encrypted with this passphrase. Restore preserves the previous database in the backup directory. Keep the passphrase separately; it is never saved."</p>
                    <label>"Backup passphrase (at least 12 characters)"<input type="password" autocomplete="new-password" prop:value=move || passphrase.get() on:input=move |e|passphrase.set(event_target_value(&e))/></label>
                    <button class="secondary" disabled=move || passphrase.get().len()<12 on:click=move |_|{let secret=passphrase.get_untracked();passphrase.set(String::new());perform(ctx,state,"desktop_backup",json!({"passphrase":secret}),true,"Encrypted backup created:");}>"Stop and create encrypted backup"</button>
                    <label>"Backup ZIP file to restore"<input prop:value=move || restore_path.get() on:input=move |e|{restore_path.set(event_target_value(&e));restore_confirm.set(false);}/></label>
                    <label class="checkbox-label"><input type="checkbox" prop:checked=move || restore_confirm.get() on:change=move |e|restore_confirm.set(event_target_checked(&e))/>"Replace local data with this backup and preserve the current database."</label>
                    <button class="secondary" disabled=move || !restore_confirm.get()||restore_path.get().is_empty()||passphrase.get().is_empty() on:click=move |_|{let secret=passphrase.get_untracked();passphrase.set(String::new());restore_confirm.set(false);perform(ctx,state,"desktop_restore",json!({"path":restore_path.get_untracked(),"passphrase":secret}),true,"Backup restored. Start local runtime to resume.");}>"Restore reviewed backup"</button>
                </details>
                <details class="advanced"><summary>"Move configuration and workflow"</summary>
                    <p class="field-hint">"This portable JSON bundle contains server profile names/origins and the exact current workflow. Credentials and local certificate paths are excluded. Import replaces the profile list and editor draft; it does not publish or execute."</p>
                    <button class="secondary" on:click=move |_|{ctx.busy.set(true);let definition=ctx.draft.get_untracked().definition;spawn_local(async move{match api::invoke::<Value>("desktop_export_configuration",&json!({})).await{Ok(config)=>package.set(serde_json::to_string_pretty(&json!({"format":1,"configuration":config,"definition":definition})).unwrap_or_default()),Err(error)=>ctx.notice.set(error)}ctx.busy.set(false);});}>"Prepare configuration bundle"</button>
                    <label>"Portable bundle JSON"<textarea rows="10" spellcheck="false" prop:value=move || package.get() on:input=move |e|package.set(event_target_value(&e))/></label>
                    <button class="secondary" disabled=move || package.get().trim().is_empty() on:click=move |_|{let parsed=(||->Result<(Value,Definition),String>{let value:Value=serde_json::from_str(&package.get_untracked()).map_err(|e|e.to_string())?;if value["format"]!=1{return Err("Unsupported configuration bundle".into());}let definition=Definition::import(&value["definition"].to_string())?;Ok((value["configuration"].clone(),definition))})();match parsed {Err(error)=>ctx.notice.set(error),Ok((configuration,definition))=>{ctx.busy.set(true);spawn_local(async move {match api::invoke::<Value>("desktop_import_configuration",&json!({"configuration":configuration})).await{Ok(_)=>{ctx.token.set(String::new());ctx.load_draft(Draft::new(definition));ctx.busy.set(true);review.set(None);ctx.notice.set("Configuration and workflow imported. Sign in to each remote profile before using it.".into());},Err(error)=>ctx.notice.set(error)}if let Err(error)=refresh(state).await{ctx.notice.set(error);}ctx.busy.set(false);});}}}>"Import reviewed configuration bundle"</button>
                </details>
            </fieldset>
            <details class="advanced"><summary>"Promote the current workflow to another server"</summary>
                <p class="field-hint">"Validate and review the exact workflow against the destination before publishing. Promotion uses KEEP_EXISTING: running instances retain their revisions. It never starts a workflow."</p>
                <fieldset class="task-form" disabled=move || ctx.busy.get()||ctx.pending.get()>
                    <label>"Promotion destination"<select prop:value=move || target.get() on:change=move |e|{target.set(event_target_value(&e));review.set(None);acknowledged.set(false);}>
                        <option value="">"Choose a remote server"</option>{move || state.get().profiles.into_iter().filter(|p|p.id!="local"&&p.id!=state.get().active_profile_id).map(|p|view!{<option value=p.id>{format!("{} · {}",p.name,p.base_url)}</option>}).collect_view()}
                    </select></label>
                    <label class="checkbox-label"><input type="checkbox" prop:checked=move || derive.get() on:change=move |e|{derive.set(event_target_checked(&e));acknowledged.set(false);}/>"Allow explicit adaptation to the destination's next revision (source draft stays unchanged)."</label>
                    <label>"Optional migration mapping JSON"<textarea rows="4" spellcheck="false" prop:value=move || mapping.get() on:input=move |e|{mapping.set(event_target_value(&e));acknowledged.set(false);}/></label>
                    <button class="secondary" disabled=move || target.get().is_empty() on:click=preview>"Validate and preview promotion"</button>
                </fieldset>
                {move || review.get().map(|snapshot|{let current=snapshot.clone();let allowed=snapshot.clone();let exact=serde_json::to_string_pretty(&snapshot.candidate).unwrap_or_default();view!{<div class="revision-review">
                    <h3>{format!("Destination: {} · {}",snapshot.target.name,snapshot.target.base_url)}</h3><p>{format!("Source revision {} → destination revision {}. Existing destination instances remain unchanged.",snapshot.source.revision,snapshot.candidate.revision)}</p>
                    <Show when=move || !current.current(ctx,&target.get(),derive.get(),&mapping.get())><p class="issue">"This review is stale. Validate and preview again."</p></Show>
                    {snapshot.preview.map(|preview|view!{<MigrationImpactView preview/>})}
                    <details class="advanced"><summary>"Exact workflow to publish"</summary><pre class="json-output">{exact}</pre></details>
                    <label class="checkbox-label"><input type="checkbox" disabled=move || ctx.busy.get()||ctx.pending.get() prop:checked=move || acknowledged.get() on:change=move |e|acknowledged.set(event_target_checked(&e))/>"I reviewed this destination, exact workflow, revision and migration mapping."</label>
                    <button class="primary" disabled=move || ctx.busy.get()||ctx.pending.get()||!acknowledged.get()||!allowed.current(ctx,&target.get(),derive.get(),&mapping.get()) on:click=publish>"Publish reviewed promotion"</button>
                </div>}})}
            </details>
        </div></section>
        </Show>
    }
}
