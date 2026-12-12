use crate::api::ApiClient;
use crate::app::{EditorContext, Published};
use crate::evolution_model::{
    MigrationPreview, PublicationMode, ReviewedPublication, parse_mapping,
};
use crate::model::Definition;
use leptos::prelude::*;
use serde_json::Value;
use wasm_bindgen_futures::spawn_local;

#[component]
pub fn EvolutionPanel() -> impl IntoView {
    let editor = use_context::<EditorContext>().expect("editor context");
    let mode = RwSignal::new(PublicationMode::KeepExisting);
    let mapping = RwSignal::new(String::new());
    let review = RwSignal::new(None::<ReviewedPublication>);
    let acknowledged = RwSignal::new(false);

    let load_baseline = move |_| {
        let candidate = editor.draft.get_untracked().definition;
        let epoch = editor.epoch.get_untracked();
        let client = ApiClient::new(editor.token.get_untracked());
        editor.busy.set(true);
        review.set(None);
        acknowledged.set(false);
        spawn_local(async move {
            let result = client
                .request::<Definition>(
                    "GET",
                    &format!("/definitions/{}", crate::api::segment(&candidate.name)),
                    None,
                )
                .await;
            if editor.epoch.try_get_untracked() != Some(epoch) {
                return;
            }
            if editor.draft.get_untracked().definition != candidate {
                editor.notice.set("The candidate changed while loading its published baseline. Load the baseline again for this draft.".into());
                editor.busy.set(false);
                return;
            }
            match result {
                Ok(baseline) if baseline.name != candidate.name => editor.notice.set("The server returned a different definition family. The candidate was retained; no baseline was attached.".into()),
                Ok(baseline) if baseline.revision.checked_add(1) != Some(candidate.revision) => editor.notice.set(format!("The current published revision is v{}, but this draft is v{}. Its definition and layout were retained. Reconcile the draft with the current release, explicitly adapt the revision to v{} in exported/imported JSON, then load the published baseline again. No migration or publication was attempted.", baseline.revision, candidate.revision, baseline.revision.saturating_add(1))),
                Ok(baseline) => {
                    editor.published.set(Some(Published { source: baseline.clone(), canonical: baseline }));
                    editor.validated.set(None);
                    mapping.set(String::new()); mode.set(PublicationMode::KeepExisting);
                    editor.notice.set("Published baseline loaded. The candidate and layout are unchanged. Preview its revision mapping and impacts before publishing.".into());
                },
                Err(error) => editor.notice.set(format!("{error} The candidate and layout were retained.")),
            }
            editor.busy.set(false);
        });
    };

    let preview = move |_| {
        let candidate = editor.draft.get_untracked().definition;
        let epoch = editor.epoch.get_untracked();
        let chosen_mode = mode.get_untracked();
        let override_mapping = match parse_mapping(&mapping.get_untracked()) {
            Ok(value) => value,
            Err(error) => {
                editor.notice.set(error);
                return;
            }
        };
        let body = serde_json::json!({"definition": candidate, "migration": override_mapping, "mode": chosen_mode});
        let path = format!(
            "/definitions/{}/versions/preview",
            js_sys::encode_uri_component(&candidate.name)
        );
        let client = ApiClient::new(editor.token.get_untracked());
        editor.busy.set(true);
        review.set(None);
        acknowledged.set(false);
        editor
            .notice
            .set("Calculating revision mapping and instance impacts…".into());
        spawn_local(async move {
            let response = client
                .request::<MigrationPreview>("POST", &path, Some(&body))
                .await;
            if editor.epoch.try_get_untracked() != Some(epoch) {
                return;
            }
            match response {
                Ok(result) => {
                    let current = editor.epoch.get_untracked() == epoch
                        && editor.draft.get_untracked().definition == candidate
                        && mode.get_untracked() == chosen_mode
                        && parse_mapping(&mapping.get_untracked()).ok().as_ref()
                            == Some(&override_mapping);
                    if current {
                        editor.notice.set(if result.migratable { "Preview ready. Review the mapping and impacts before publishing." } else { "Publication is blocked. Resolve the listed issues and preview again." }.into());
                        review.set(Some(ReviewedPublication {
                            epoch,
                            definition: candidate,
                            mode: chosen_mode,
                            requested_mapping: override_mapping,
                            preview: result,
                        }));
                    } else {
                        editor.notice.set("The draft changed while previewing. Preview the current revision again.".into());
                    }
                }
                Err(error) => editor.notice.set(format!(
                    "{error} Refresh the published definition if another revision was released."
                )),
            }
            editor.busy.set(false);
        });
    };

    let publish = move |_| {
        let Some(snapshot) = review.get_untracked() else {
            return;
        };
        let override_mapping = match parse_mapping(&mapping.get_untracked()) {
            Ok(value) => value,
            Err(error) => {
                editor.notice.set(error);
                return;
            }
        };
        if !acknowledged.get_untracked()
            || !snapshot.can_publish(
                &editor.draft.get_untracked().definition,
                mode.get_untracked(),
                &override_mapping,
                editor.epoch.get_untracked(),
            )
        {
            return;
        }
        let client = ApiClient::new(editor.token.get_untracked());
        let path = format!(
            "/definitions/{}/versions",
            js_sys::encode_uri_component(&snapshot.definition.name)
        );
        let body = snapshot.body();
        editor.busy.set(true);
        editor
            .notice
            .set("Publishing the reviewed revision…".into());
        spawn_local(async move {
            let response = client
                .request::<Definition>("POST", &path, Some(&body))
                .await;
            if editor.epoch.try_get_untracked() != Some(snapshot.epoch) {
                return;
            }
            match response {
                Ok(canonical) => {
                    let revision = canonical.revision;
                    editor.published.set(Some(Published { source: snapshot.definition.clone(), canonical }));
                    editor.validated.set(Some(snapshot.definition));
                    editor.notice.set(match snapshot.mode {
                        PublicationMode::KeepExisting => format!("Revision {revision} published. Existing instances keep their revisions; Run starts a new instance on this release."),
                        PublicationMode::MigrateAll => format!("Revision {revision} published and existing instances migrated atomically. Run starts a separate new instance."),
                    });
                    mapping.set(String::new());
                    mode.set(PublicationMode::KeepExisting);
                }
                Err(error) => editor.notice.set(format!("{error} Nothing was confirmed as published. Refresh state and preview again before retrying.")),
            }
            review.set(None);
            acknowledged.set(false);
            editor.busy.set(false);
        });
    };

    view! {
        <Show when={move || editor.published.get().is_some() || editor.draft.get().definition.revision > 1}>
            <section class="json-panel evolution-panel" aria-label="Revision publication">
                <div class="json-content">
                    <h2>"Release a new revision"</h2>
                    <Show when=move || editor.published.get().is_none()><p class="form-description">"A shared or imported revision draft needs its current published baseline. Load it here to retain this candidate and its layout, then preview the next revision."</p><button class="secondary" disabled=move || editor.busy.get() || editor.pending.get() || !ApiClient::available(&editor.token.get()) on:click=load_baseline>"Load published baseline"</button></Show>
                    <Show when=move || editor.published.get().is_some()>
                        <p class="form-description">{move || editor.published.get().map(|release| format!("Published: {} v{}. New runs use the current release; existing instances can keep their own revision.", release.canonical.name, release.canonical.revision)).unwrap_or_default()}</p>
                        <button class="secondary" disabled=move || editor.busy.get() || editor.pending.get() || !editor.published.get().is_some_and(|release| editor.draft.get().definition.name == release.canonical.name && editor.draft.get().definition.revision == release.canonical.revision) on:click=move |_| {
                            if let Some(release) = editor.published.get_untracked() {
                                if let Some(next_revision) = release.canonical.revision.checked_add(1) {
                                    editor.selected.set(None);
                                    editor.draft.update(|draft| { draft.definition.name = release.canonical.name; draft.definition.revision = next_revision; });
                                    editor.validated.set(None); review.set(None); acknowledged.set(false); mapping.set(String::new()); mode.set(PublicationMode::KeepExisting);
                                    editor.notice.set("Editing the next revision. Existing instances stay unchanged until a reviewed publication explicitly requests migration.".into());
                                } else { editor.notice.set("The revision number cannot be incremented.".into()); }
                            }
                        }>"Edit next revision"</button>
                        <Show when=move || editor.published.get().is_some_and(|release| release.canonical.name == editor.draft.get().definition.name && release.canonical.revision.checked_add(1) == Some(editor.draft.get().definition.revision))>
                            <fieldset class="task-form" disabled=move || editor.busy.get() || editor.pending.get()>
                                <label>"Existing instances"<select prop:value=move || mode.get().value() on:change=move |event| { mode.set(if event_target_value(&event) == "MIGRATE_ALL" { PublicationMode::MigrateAll } else { PublicationMode::KeepExisting }); acknowledged.set(false); }>
                                    <option value="KEEP_EXISTING">"Keep existing instances on their current revisions"</option>
                                    <option value="MIGRATE_ALL">"Migrate every existing instance when publishing"</option>
                                </select></label>
                                <p class="field-hint">{move || if mode.get() == PublicationMode::KeepExisting { "KEEP_EXISTING is sent explicitly. The release only changes the definition used for new runs." } else { "MIGRATE_ALL may revoke leases, reset results, remove tasks, and change waiting work. Review every reported impact before publishing." }}</p>
                                <details class="advanced"><summary>"Migration mapping override"</summary><p class="field-hint">"Leave blank for a server-suggested mapping. An override must cover every previous task. Use an empty target to remove a task, reset:true to rerun it, and resumeAt when converting a DAG to routed execution."</p>
                                    <label>"Mapping JSON (optional)"<textarea rows="7" spellcheck="false" prop:value=move || mapping.get() on:input=move |event| { mapping.set(event_target_value(&event)); acknowledged.set(false); } placeholder="{\"nodes\":{\"old-task\":{\"target\":\"new-task\",\"reset\":false}},\"resumeAt\":null}"></textarea></label>
                                </details>
                                <button class="secondary" disabled=move || !ApiClient::available(&editor.token.get()) on:click=preview>"Preview revision impact"</button>
                            </fieldset>
                            {move || review.get().map(|snapshot| {
                                let snapshot_for_current = snapshot.clone();
                                let snapshot_for_publish = snapshot.clone();
                                let migration_json = serde_json::to_string_pretty(&snapshot.preview.migration).unwrap_or_default();
                                view! {
                                    <div class="revision-review">
                                        <Show when=move || !parse_mapping(&mapping.get()).is_ok_and(|value| snapshot_for_current.matches(&editor.draft.get().definition, mode.get(), &value, editor.epoch.get()))><p class="issue">"This preview is stale because the definition, environment, mode, or mapping changed. Preview again."</p></Show>
                                        <MigrationImpactView preview=snapshot.preview/>
                                        <details class="advanced"><summary>"Reviewed migration mapping"</summary><pre class="json-output">{migration_json.clone()}</pre><button class="text-button" disabled=move || editor.busy.get() || editor.pending.get() on:click=move |_| { mapping.set(migration_json.clone()); acknowledged.set(false); }>"Use this mapping as an editable override"</button></details>
                                        <label class="checkbox-label"><input type="checkbox" disabled=move || editor.busy.get() || editor.pending.get() prop:checked=move || acknowledged.get() on:change=move |event| acknowledged.set(event_target_checked(&event))/>{move || if mode.get() == PublicationMode::MigrateAll { "I reviewed the mapping and impacts, including changes to every existing instance." } else { "I reviewed the mapping and will keep existing instances on their current revisions." }}</label>
                                        <button class="primary" disabled=move || editor.busy.get() || editor.pending.get() || !acknowledged.get() || !ApiClient::available(&editor.token.get()) || !parse_mapping(&mapping.get()).is_ok_and(|value| snapshot_for_publish.can_publish(&editor.draft.get().definition, mode.get(), &value, editor.epoch.get())) on:click=publish>"Publish reviewed revision"</button>
                                    </div>
                                }
                            })}
                        </Show>
                    </Show>
                </div>
            </section>
        </Show>
    }
}

#[component]
pub fn MigrationImpactView(preview: MigrationPreview) -> impl IntoView {
    let mapping_rows = preview
        .migration
        .as_ref()
        .and_then(|mapping| mapping.get("nodes"))
        .and_then(Value::as_object)
        .map(|nodes| {
            nodes
                .iter()
                .map(|(source, mapping)| {
                    let target = mapping.get("target").and_then(Value::as_str).unwrap_or("");
                    let action = if target.is_empty() {
                        "Remove"
                    } else if mapping
                        .get("reset")
                        .and_then(Value::as_bool)
                        .unwrap_or(false)
                    {
                        "Reset"
                    } else {
                        "Preserve"
                    };
                    (
                        source.clone(),
                        if target.is_empty() {
                            "—".into()
                        } else {
                            target.to_owned()
                        },
                        action.to_owned(),
                    )
                })
                .collect::<Vec<_>>()
        })
        .unwrap_or_default();
    view! {
        <h3>{format!("{} · v{} → v{}", preview.definition_name, preview.from_revision, preview.to_revision)}</h3>
        <p class="form-description">{format!("{} instances checked. {}", preview.instance_count, if preview.migratable { "No migration blockers were reported." } else { "Publication or migration is blocked." })}</p>
        {preview.blockers.into_iter().map(|blocker| view! { <p class="issue">{blocker}</p> }).collect_view()}
        <div class="table-scroll"><table><thead><tr><th>"Previous task"</th><th>"Target task"</th><th>"Mapping decision"</th></tr></thead><tbody>{mapping_rows.into_iter().map(|(source, target, action)| view! { <tr><td>{source}</td><td>{target}</td><td>{action}</td></tr> }).collect_view()}</tbody></table></div>
        {preview.instances.into_iter().map(|instance| view! {
            <details class="advanced"><summary>{format!("{} · v{} → v{} · {} → {}", instance.workflow_id, instance.from_revision, instance.to_revision, instance.status, instance.resulting_status.as_deref().unwrap_or("blocked"))}</summary>
                <p class="field-hint">{format!("Instance concurrency version: {}. Applied revisions: {:?}.", instance.version, instance.applied_revisions)}</p>
                {instance.blockers.into_iter().map(|blocker| view! { <p class="issue">{blocker}</p> }).collect_view()}
                <div class="table-scroll"><table><thead><tr><th>"Task"</th><th>"Change"</th><th>"State"</th><th>"Lease"</th></tr></thead><tbody>{instance.tasks.into_iter().map(|task| view! {
                    <tr><td>{format!("{} → {}", task.source.as_deref().unwrap_or("—"), task.target.as_deref().unwrap_or("—"))}</td><td>{task.action}</td><td>{format!("{} → {}", task.before.as_deref().unwrap_or("—"), task.after.as_deref().unwrap_or("—"))}</td><td>{if task.lease_revoked { "Revoked" } else { "Unchanged" }}</td></tr>
                }).collect_view()}</tbody></table></div>
            </details>
        }).collect_view()}
    }
}
