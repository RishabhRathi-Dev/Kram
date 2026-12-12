use crate::api::{ApiClient, segment};
use crate::app::EditorContext;
use crate::model::Definition;
use crate::workspace_model::{ServerDraft, draft_payload};
use leptos::prelude::*;
use serde_json::Value;
use wasm_bindgen_futures::spawn_local;

#[component]
pub fn WorkspacePanel() -> impl IntoView {
    let ctx = expect_context::<EditorContext>();
    let catalog = RwSignal::new(Vec::<Definition>::new());
    let drafts = RwSignal::new(Vec::<ServerDraft>::new());
    let loaded = RwSignal::new(None::<(ServerDraft, u64)>);
    let title = RwSignal::new(String::new());
    let catalog_after = RwSignal::new(String::new());
    let drafts_after = RwSignal::new(String::new());
    let repair = RwSignal::new(String::new());
    let conflict = RwSignal::new(false);
    let list_epoch = RwSignal::new(0u64);
    let confirm_delete = RwSignal::new(false);
    Effect::new(move |_| {
        if list_epoch.get_untracked() != ctx.epoch.get() {
            catalog.set(vec![]);
            drafts.set(vec![]);
            catalog_after.set(String::new());
            drafts_after.set(String::new());
            confirm_delete.set(false);
        }
    });
    let refresh = move |page: u8| {
        let epoch = ctx.epoch.get_untracked();
        let a = if page == 1 {
            catalog_after.get_untracked()
        } else {
            String::new()
        };
        let b = if page == 2 {
            drafts_after.get_untracked()
        } else {
            String::new()
        };
        ctx.busy.set(true);
        spawn_local(async move {
            let api = ApiClient::new(ctx.token.get_untracked());
            let definitions = if page != 2 {
                api.request::<Vec<Definition>>(
                    "GET",
                    &format!("/definitions?limit=50&after={}", segment(&a)),
                    None,
                )
                .await
            } else {
                Ok(catalog.get_untracked())
            };
            let draft_path = if b.is_empty() {
                "/drafts?limit=50".into()
            } else {
                format!("/drafts?limit=50&after={}", segment(&b))
            };
            let saved = if page != 1 {
                api.request::<Vec<ServerDraft>>("GET", &draft_path, None)
                    .await
            } else {
                Ok(drafts.get_untracked())
            };
            if ctx.epoch.get_untracked() == epoch {
                if let Ok(rows) = definitions.as_ref() {
                    catalog_after.set(rows.last().map(|d| d.name.clone()).unwrap_or_default());
                    catalog.set(rows.clone());
                }
                if let Ok(rows) = saved.as_ref() {
                    drafts_after.set(rows.last().map(|d| d.id.clone()).unwrap_or_default());
                    drafts.set(rows.clone());
                }
                list_epoch.set(epoch);
                ctx.notice.set(match (definitions, saved) {
                    (Ok(_), Ok(_)) => "Catalog and shared drafts refreshed.".into(),
                    (Err(error), _) | (_, Err(error)) => error,
                });
                ctx.busy.set(false);
            }
        });
    };
    let open = move |saved: ServerDraft| {
        title.set(saved.name.clone());
        conflict.set(false);
        match saved.to_editor() {
            Ok(draft) => {
                ctx.load_draft(draft);
                repair.set(String::new());
                loaded.set(Some((saved, ctx.epoch.get_untracked())));
                ctx.notice.set(
                    "Shared draft loaded. Saves check its version; publication remains separate."
                        .into(),
                );
            }
            Err(error) => {
                ctx.load_draft(ctx.draft.get_untracked());
                repair.set(serde_json::to_string_pretty(&saved.definition).unwrap_or_default());
                loaded.set(Some((saved, ctx.epoch.get_untracked())));
                ctx.notice.set(error);
            }
        }
    };
    let save = move |copy: bool| {
        let epoch = ctx.epoch.get_untracked();
        let previous = loaded
            .get_untracked()
            .filter(|(_, e)| *e == epoch)
            .map(|(saved, _)| saved);
        let previous = if copy { None } else { previous };
        let name = if title.get_untracked().trim().is_empty() {
            ctx.draft.get_untracked().definition.name
        } else {
            title.get_untracked()
        };
        let body = draft_payload(&ctx.draft.get_untracked(), &name, previous.as_ref());
        let path = previous
            .as_ref()
            .map(|d| format!("/drafts/{}", segment(&d.id)))
            .unwrap_or_else(|| "/drafts".into());
        ctx.busy.set(true);
        spawn_local(async move {
            let result = ApiClient::new(ctx.token.get_untracked())
                .request::<ServerDraft>(
                    if previous.is_some() { "PUT" } else { "POST" },
                    &path,
                    Some(&body),
                )
                .await;
            if ctx.epoch.get_untracked() == epoch {
                match result {
                    Ok(saved) => {
                        title.set(saved.name.clone());
                        loaded.set(Some((saved, epoch)));
                        conflict.set(false);
                        ctx.notice.set("Shared draft saved. No definition was published and no run was started.".into());
                    }
                    Err(error) => {
                        conflict.set(error.starts_with("HTTP 409"));
                        ctx.notice.set(error);
                    }
                }
                ctx.busy.set(false);
            }
        });
    };
    view! {
        <details class="admin-panel" open><summary>"Definitions & shared drafts"</summary>
            <div class="admin-content"><div class="toolbar-actions">
                <button class="small-button" disabled=move||ctx.busy.get()||ctx.pending.get()||!ApiClient::available(&ctx.token.get()) on:click=move |_|refresh(0)>"Refresh catalog"</button>
            </div>
            <div class="admin-columns"><section><h3>"Published definitions"</h3><p class="field-hint">"Open a release to run it or prepare its next revision."</p>
                <button class="small-button" disabled=move||ctx.busy.get()||ctx.pending.get()||catalog.get().len()<50 on:click=move |_|refresh(1)>"Next definitions page"</button>
                <table><thead><tr><th>"Name"</th><th>"Revision"</th><th>"Tasks"</th><th>"Action"</th></tr></thead><tbody>
                    {move||catalog.get().into_iter().map(|definition|{let name=definition.name.clone();let revision=definition.revision;let tasks=definition.tasks.len();view!{<tr><td>{name}</td><td>{revision}</td><td>{tasks}</td><td><button class="small-button" disabled=move||ctx.busy.get()||ctx.pending.get() on:click=move |_|{let name=definition.name.clone();let epoch=ctx.epoch.get_untracked();ctx.busy.set(true);spawn_local(async move{let result=ApiClient::new(ctx.token.get_untracked()).request::<Definition>("GET",&format!("/definitions/{}",segment(&name)),None).await;if ctx.epoch.get_untracked()==epoch{match result{Ok(current)=>{ctx.load_published(current);loaded.set(None);repair.set(String::new());conflict.set(false);ctx.notice.set("Published definition loaded. Run starts a new instance; Edit next revision prepares a separate release.".into());},Err(error)=>ctx.notice.set(error)}ctx.busy.set(false);}});}>"Open release"</button></td></tr>}}).collect_view()}
                </tbody></table></section>
                <section><h3>"Shared drafts"</h3><button class="small-button" disabled=move||ctx.busy.get()||ctx.pending.get()||drafts.get().len()<50 on:click=move |_|refresh(2)>"Next drafts page"</button><table><thead><tr><th>"Name"</th><th>"Version"</th><th>"Updated"</th><th>"Action"</th></tr></thead><tbody>
                    {move||drafts.get().into_iter().map(|saved|{let id=saved.id.clone();view!{<tr><td>{saved.name}</td><td>{saved.version}</td><td>{saved.updated_at}</td><td><button class="small-button" disabled=move||ctx.busy.get()||ctx.pending.get() on:click=move |_|{let id=id.clone();let epoch=ctx.epoch.get_untracked();ctx.busy.set(true);spawn_local(async move{let result=ApiClient::new(ctx.token.get_untracked()).request::<ServerDraft>("GET",&format!("/drafts/{}",segment(&id)),None).await;if ctx.epoch.get_untracked()==epoch{match result{Ok(saved)=>open(saved),Err(error)=>ctx.notice.set(error)}ctx.busy.set(false);}});}>"Open draft"</button></td></tr>}}).collect_view()}
                </tbody></table></section></div>
                <div class="draft-save"><label>"Draft label"<input prop:value=move||title.get() on:input=move|event|title.set(event_target_value(&event)) placeholder="A name for this shared draft"/></label>
                <button class="secondary" disabled=move||ctx.busy.get()||ctx.pending.get()||conflict.get()||!repair.get().is_empty()||!ApiClient::available(&ctx.token.get()) on:click=move |_|save(false)>"Save shared draft"</button>
                <button class="small-button" disabled=move||ctx.busy.get()||ctx.pending.get()||!repair.get().is_empty()||!ApiClient::available(&ctx.token.get()) on:click=move |_|save(true)>"Save as new draft"</button>
                {move||loaded.get().filter(|(_,epoch)|*epoch==ctx.epoch.get()).map(|(saved,_)|view!{<span class="field-hint">{format!("Editing {} · version {}",saved.name,saved.version)}</span>})}
                </div>
                <Show when=move||loaded.get().is_some_and(|(_,e)|e==ctx.epoch.get())>
                    <label class="checkbox-label"><input type="checkbox" prop:checked=move||confirm_delete.get() on:change=move|e|confirm_delete.set(event_target_checked(&e))/>{"Delete this shared draft at the loaded version"}</label>
                    <button class="delete-button" disabled=move||ctx.busy.get()||!confirm_delete.get() on:click=move |_|{
                        let Some((saved,epoch))=loaded.get_untracked() else{return;};
                        if epoch!=ctx.epoch.get_untracked(){return;}
                        ctx.busy.set(true);confirm_delete.set(false);
                        spawn_local(async move{let result=ApiClient::new(ctx.token.get_untracked()).request::<Value>("DELETE",&format!("/drafts/{}?version={}",segment(&saved.id),saved.version),None).await;if ctx.epoch.get_untracked()==epoch{match result{Ok(_)=>{loaded.set(None);repair.set(String::new());drafts.update(|rows|rows.retain(|row|row.id!=saved.id));ctx.notice.set("Shared draft deleted; your local editor remains available.".into());},Err(error)=>{conflict.set(error.starts_with("HTTP 409"));ctx.notice.set(error);}}ctx.busy.set(false);}});
                    }>"Delete shared draft"</button>
                </Show>
                <Show when=move||conflict.get()><p class="issue">"Another author changed this draft. Your local edits are retained. Save as a new draft, or reopen the shared draft to reconcile before saving."</p></Show>
                <Show when=move||!repair.get().is_empty()><label>"Repair draft definition JSON"<textarea rows="8" prop:value=move||repair.get() on:input=move|e|repair.set(event_target_value(&e))/></label><button class="secondary" on:click=move |_|{if let Some((mut saved,epoch))=loaded.get_untracked(){if epoch!=ctx.epoch.get_untracked(){return;}match serde_json::from_str::<Value>(&repair.get_untracked()){Ok(value)=>{saved.definition=value;open(saved);},Err(error)=>ctx.notice.set(error.to_string())}}}>"Apply repaired JSON"</button></Show>
            </div>
        </details>
    }
}
