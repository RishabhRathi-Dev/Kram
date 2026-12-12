use crate::api::{ApiClient, segment};
use crate::app::EditorContext;
use crate::evolution::MigrationImpactView;
use crate::evolution_model::{MigrationPreview, parse_mapping};
use crate::operations_model::*;
use leptos::prelude::*;
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::sync::{
    Arc,
    atomic::{AtomicBool, Ordering},
};
use std::time::Duration;
use wasm_bindgen_futures::spawn_local;

fn lifetime() -> Arc<AtomicBool> {
    let alive = Arc::new(AtomicBool::new(true));
    let cleanup = alive.clone();
    on_cleanup(move || cleanup.store(false, Ordering::Relaxed));
    alive
}
fn current(alive: &AtomicBool, editor: EditorContext, epoch: u64) -> bool {
    alive.load(Ordering::Relaxed) && editor.epoch.try_get_untracked() == Some(epoch)
}
fn polling(auto: RwSignal<bool>, refresh: Callback<()>) {
    if let Ok(handle) = leptos::leptos_dom::helpers::set_interval_with_handle(
        move || {
            if auto.try_get_untracked() == Some(true) {
                refresh.run(());
            }
        },
        Duration::from_secs(5),
    ) {
        on_cleanup(move || handle.clear());
    }
}

#[component]
pub fn OperationsPanel() -> impl IntoView {
    view! { <RunMonitor/><WorkersPanel/><SchedulesPanel/> }
}

#[component]
fn RunMonitor() -> impl IntoView {
    let editor = use_context::<EditorContext>().expect("editor context");
    let runs = RwSignal::new(Vec::<WorkflowSummary>::new());
    let selected = RwSignal::new(String::new());
    let definition = RwSignal::new(String::new());
    let status = RwSignal::new(String::new());
    let loading = RwSignal::new(false);
    let auto = RwSignal::new(false);
    let error = RwSignal::new(String::new());
    let more = RwSignal::new(false);
    let alive = lifetime();
    let refresh = Callback::new(move |append: bool| {
        if loading.get_untracked()
            || editor.busy.get_untracked()
            || !ApiClient::available(&editor.token.get_untracked())
        {
            return;
        }
        let epoch = editor.epoch.get_untracked();
        let after = if append {
            runs.get_untracked().last().map(|run| run.id.clone())
        } else {
            None
        };
        let mut path = "/workflows?includeTerminal=true&limit=50".to_owned();
        if !definition.get_untracked().trim().is_empty() {
            path.push_str(&format!(
                "&definition={}",
                segment(definition.get_untracked().trim())
            ));
        }
        if !status.get_untracked().is_empty() {
            path.push_str(&format!("&status={}", segment(&status.get_untracked())));
        }
        if let Some(after) = after {
            path.push_str(&format!("&after={}", segment(&after)));
        }
        let filter = (definition.get_untracked(), status.get_untracked());
        let client = ApiClient::new(editor.token.get_untracked());
        let alive = alive.clone();
        loading.set(true);
        error.set(String::new());
        spawn_local(async move {
            let response = client
                .request::<Vec<WorkflowSummary>>("GET", &path, None)
                .await;
            if !current(&alive, editor, epoch) {
                return;
            }
            if filter != (definition.get_untracked(), status.get_untracked()) {
                loading.set(false);
                return;
            }
            match response {
                Ok(page) => {
                    more.set(page.len() == 50);
                    if append {
                        runs.update(|runs| {
                            for run in page {
                                if let Some(old) = runs.iter_mut().find(|old| old.id == run.id) {
                                    *old = run;
                                } else {
                                    runs.push(run);
                                }
                            }
                        });
                    } else {
                        runs.set(page);
                    }
                }
                Err(message) => {
                    error.set(message);
                    auto.set(false);
                }
            }
            loading.set(false);
        });
    });
    polling(auto, Callback::new(move |()| refresh.run(false)));
    Effect::new(move |_| {
        let _ = editor.epoch.get();
        runs.set(vec![]);
        selected.set(String::new());
        error.set(String::new());
        loading.set(false);
        auto.set(false);
    });
    view! {
        <details class="json-panel operations-panel"><summary>"Runs & human tasks"<span>"State, audit history, and reviewed migrations"</span></summary><div class="json-content">
            <div class="form-row"><label>"Definition filter"<input prop:value=move || definition.get() on:input=move |event| definition.set(event_target_value(&event)) placeholder="All definitions"/></label><label>"Status filter"<select prop:value=move || status.get() on:change=move |event| status.set(event_target_value(&event))><option value="">"All states"</option>{["CREATED","RUNNING","COMPLETED","FAILED","CANCELLED","COMPENSATING","COMPENSATED","COMPENSATION_FAILED"].into_iter().map(|status| view! { <option value=status>{status}</option> }).collect_view()}</select></label></div>
            <div class="toolbar-actions"><button class="secondary" disabled=move || loading.get() || editor.busy.get() || !ApiClient::available(&editor.token.get()) on:click=move |_| refresh.run(false)>"Refresh runs"</button><label class="checkbox-label"><input type="checkbox" prop:checked=move || auto.get() on:change=move |event| { auto.set(event_target_checked(&event)); if auto.get_untracked() { refresh.run(false); } }/>"Refresh every 5 seconds"</label></div>
            <p class="issue" role="status">{move || error.get()}</p>
            <div class="table-scroll"><table><thead><tr><th>"Run"</th><th>"Definition"</th><th>"Revision"</th><th>"State"</th><th>"Tasks"</th><th>"Inspect"</th></tr></thead><tbody>{move || runs.get().into_iter().map(|run| {
                let id = run.id.clone();
                view! { <tr><td><code>{run.id}</code></td><td>{run.name}</td><td>{run.definition_version}</td><td>{run.status}</td><td>{run.task_statuses.len()}</td><td><button class="small-button" disabled=move || editor.busy.get() on:click=move |_| selected.set(id.clone())>"Open run"</button></td></tr> }
            }).collect_view()}</tbody></table></div>
            <Show when=move || more.get()><button class="small-button" disabled=move || loading.get() on:click=move |_| { auto.set(false); refresh.run(true); }>"Load more runs"</button></Show>
            <label>"Open run by UUID"<input disabled=move || editor.busy.get() prop:value=move || selected.get() on:change=move |event| selected.set(event_target_value(&event).trim().into()) placeholder="Run ID"/></label>
            <button class="text-button" disabled=move || editor.busy.get() || editor.last_run.get().is_none() on:click=move |_| { if let Some(id) = editor.last_run.get_untracked() { selected.set(id); } }>"Open latest run started here"</button>
            <RunInspector selected auto/>
        </div></details>
    }
}

#[component]
fn RunInspector(selected: RwSignal<String>, auto: RwSignal<bool>) -> impl IntoView {
    let editor = use_context::<EditorContext>().expect("editor context");
    let detail = RwSignal::new(None::<WorkflowSummary>);
    let loading = RwSignal::new(false);
    let error = RwSignal::new(String::new());
    let confirm = RwSignal::new(false);
    let generation = RwSignal::new(0u64);
    let completed_generation = RwSignal::new(0u64);
    let alive = lifetime();
    let refresh = Callback::new(move |()| {
        let id = selected.get_untracked();
        if id.is_empty() || loading.get_untracked() || editor.busy.get_untracked() {
            return;
        }
        let epoch = editor.epoch.get_untracked();
        generation.update(|value| *value = value.wrapping_add(1));
        let request_generation = generation.get_untracked();
        let client = ApiClient::new(editor.token.get_untracked());
        let alive = alive.clone();
        loading.set(true);
        spawn_local(async move {
            let response = client
                .request::<WorkflowSummary>("GET", &format!("/workflows/{}", segment(&id)), None)
                .await;
            if !current(&alive, editor, epoch) {
                return;
            }
            if generation.get_untracked() != request_generation {
                return;
            }
            if selected.get_untracked() != id {
                loading.set(false);
                return;
            }
            match response {
                Ok(value) => {
                    detail.set(Some(value));
                    completed_generation.set(request_generation);
                    error.set(String::new());
                }
                Err(message) => {
                    error.set(message);
                    auto.set(false);
                }
            }
            loading.set(false);
        });
    });
    Effect::new(move |_| {
        let _ = editor.epoch.get();
        let id = selected.get();
        generation.update(|value| *value = value.wrapping_add(1));
        completed_generation.set(0);
        detail.set(None);
        loading.set(false);
        error.set(String::new());
        confirm.set(false);
        if !id.is_empty() {
            refresh.run(());
        }
    });
    polling(auto, refresh);
    let refresh_after_command = Callback::new(move |()| {
        // A command result must be followed by a read started after that command.
        // Discard any older polling response instead of letting it revive a lease.
        generation.update(|value| *value = value.wrapping_add(1));
        loading.set(false);
        refresh.run(());
    });
    let mutate = Callback::new(move |action: &'static str| {
        if !confirm.get_untracked() {
            return;
        }
        let id = selected.get_untracked();
        let epoch = editor.epoch.get_untracked();
        let client = ApiClient::new(editor.token.get_untracked());
        editor.busy.set(true);
        confirm.set(false);
        spawn_local(async move {
            let response = client
                .request::<WorkflowSummary>(
                    "POST",
                    &format!("/workflows/{}/{action}", segment(&id)),
                    Some(&json!({})),
                )
                .await;
            if editor.epoch.try_get_untracked() != Some(epoch) {
                return;
            }
            if selected.get_untracked() != id {
                editor.busy.set(false);
                return;
            }
            match response {
                Ok(value) => {
                    generation.update(|value| *value = value.wrapping_add(1));
                    completed_generation.set(generation.get_untracked());
                    loading.set(false);
                    if action == "replay" {
                        editor.last_run.set(Some(value.id.clone()));
                        selected.set(value.id.clone());
                    }
                    detail.set(Some(value));
                    error.set(String::new());
                    editor.notice.set(
                        if action == "replay" {
                            "Replay started as a new instance on the latest definition."
                        } else {
                            "Run cancelled."
                        }
                        .into(),
                    );
                }
                Err(message) => error.set(message),
            }
            editor.busy.set(false);
        });
    });
    view! {
        <Show when=move || !selected.get().is_empty()>
            <section class="run-detail"><h3>"Selected run"</h3><button class="small-button" disabled=move || loading.get() || editor.busy.get() on:click=move |_| refresh.run(())>"Refresh selected run"</button><p class="issue">{move || error.get()}</p>
                {move || detail.get().map(|run| view! { <p><strong>{run.name}</strong>" · "{format!("v{} · {}", run.definition_version, run.status)}<br/><code>{run.id}</code></p><div class="table-scroll"><table><thead><tr><th>"Task"</th><th>"State"</th></tr></thead><tbody>{run.task_statuses.into_iter().map(|(task, status)| view! { <tr><td>{task}</td><td>{status}</td></tr> }).collect_view()}</tbody></table></div> })}
                <label class="checkbox-label"><input type="checkbox" disabled=move || editor.busy.get() prop:checked=move || confirm.get() on:change=move |event| confirm.set(event_target_checked(&event))/>"I intend to cancel this active run or create a new replay of this terminal run."</label>
                <div class="toolbar-actions"><button class="secondary" disabled=move || editor.busy.get() || !confirm.get() || !detail.get().is_some_and(|run| !run.terminal()) on:click=move |_| mutate.run("cancel")>"Cancel run"</button><button class="secondary" disabled=move || editor.busy.get() || !confirm.get() || !detail.get().is_some_and(|run| run.terminal()) on:click=move |_| mutate.run("replay")>"Replay as a new run"</button></div>
                <InstanceMigration selected refresh=refresh_after_command/>
                <HumanTaskPanel selected refresh=refresh_after_command detail generation completed_generation/>
                <AuditPanel selected/>
            </section>
        </Show>
    }
}

#[component]
fn AuditPanel(selected: RwSignal<String>) -> impl IntoView {
    let editor = use_context::<EditorContext>().expect("editor context");
    let events = RwSignal::new(Vec::<AuditEvent>::new());
    let loading = RwSignal::new(false);
    let error = RwSignal::new(String::new());
    let more = RwSignal::new(false);
    let generation = RwSignal::new(0u64);
    let alive = lifetime();
    let load = Callback::new(move |append: bool| {
        if loading.get_untracked() {
            return;
        }
        let id = selected.get_untracked();
        let epoch = editor.epoch.get_untracked();
        generation.update(|value| *value = value.wrapping_add(1));
        let request_generation = generation.get_untracked();
        let after = if append {
            events
                .get_untracked()
                .last()
                .map_or(0, |event| event.sequence)
        } else {
            0
        };
        let client = ApiClient::new(editor.token.get_untracked());
        let alive = alive.clone();
        loading.set(true);
        spawn_local(async move {
            let response = client
                .request::<Vec<AuditEvent>>(
                    "GET",
                    &format!("/workflows/{}/audit?after={after}&limit=50", segment(&id)),
                    None,
                )
                .await;
            if !current(&alive, editor, epoch) {
                return;
            }
            if generation.get_untracked() != request_generation {
                return;
            }
            if selected.get_untracked() != id {
                loading.set(false);
                return;
            }
            match response {
                Ok(page) => {
                    more.set(page.len() == 50);
                    if append {
                        events.update(|events| events.extend(page));
                    } else {
                        events.set(page);
                    }
                    error.set(String::new());
                }
                Err(message) => error.set(message),
            }
            loading.set(false);
        });
    });
    Effect::new(move |_| {
        let _ = selected.get();
        let _ = editor.epoch.get();
        generation.update(|value| *value = value.wrapping_add(1));
        events.set(vec![]);
        loading.set(false);
        more.set(false);
        error.set(String::new());
    });
    view! { <details class="advanced"><summary>"Audit history"</summary><p class="field-hint">"Requires audit:read. Events are displayed in sequence order; loading history does not change the run."</p><button class="small-button" disabled=move || loading.get() on:click=move |_| load.run(false)>"Load / refresh audit"</button><p class="issue">{move || error.get()}</p><div class="table-scroll"><table><thead><tr><th>"Sequence / time"</th><th>"Actor"</th><th>"Action"</th><th>"Task / revision"</th><th>"Details"</th></tr></thead><tbody>{move || events.get().into_iter().map(|event| view! { <tr><td>{event.sequence}<br/>{event.at}</td><td>{format!("{} / {}", event.actor.kind, event.actor.id)}</td><td>{event.action}</td><td>{event.task_id.unwrap_or_else(|| "—".into())}<br/>{format!("v{}", event.definition_version)}</td><td><details><summary>{format!("{} fields", event.details.len())}</summary><dl>{event.details.into_iter().map(|(key, value)| view! { <dt>{key}</dt><dd>{value}</dd> }).collect_view()}</dl></details></td></tr> }).collect_view()}</tbody></table></div><Show when=move || more.get()><button class="small-button" disabled=move || loading.get() on:click=move |_| load.run(true)>"Load next 50 events"</button></Show></details> }
}

#[component]
fn InstanceMigration(selected: RwSignal<String>, refresh: Callback<()>) -> impl IntoView {
    let editor = use_context::<EditorContext>().expect("editor context");
    let target = RwSignal::new("0".to_owned());
    let mapping = RwSignal::new(String::new());
    let review = RwSignal::new(None::<ReviewedInstance>);
    let acknowledged = RwSignal::new(false);
    let error = RwSignal::new(String::new());
    Effect::new(move |_| {
        let _ = selected.get();
        let _ = editor.epoch.get();
        target.set("0".into());
        mapping.set(String::new());
        review.set(None);
        acknowledged.set(false);
        error.set(String::new());
    });
    let preview = Callback::new(move |()| {
        let target_input = match target.get_untracked().parse::<i32>() {
            Ok(value) if value >= 0 => value,
            _ => {
                error.set(
                    "Target revision must be zero (latest) or a positive whole number.".into(),
                );
                return;
            }
        };
        let requested_mapping = match parse_mapping(&mapping.get_untracked()) {
            Ok(value) => value,
            Err(message) => {
                error.set(message);
                return;
            }
        };
        let id = selected.get_untracked();
        let epoch = editor.epoch.get_untracked();
        let client = ApiClient::new(editor.token.get_untracked());
        editor.busy.set(true);
        review.set(None);
        acknowledged.set(false);
        error.set(String::new());
        spawn_local(async move {
            let result = client
                .request::<MigrationPreview>(
                    "POST",
                    &format!("/workflows/{}/migration/preview", segment(&id)),
                    Some(&json!({"targetRevision":target_input,"migration":requested_mapping})),
                )
                .await;
            if editor.epoch.try_get_untracked() != Some(epoch) {
                return;
            }
            if selected.get_untracked() != id {
                editor.busy.set(false);
                return;
            }
            match result {
                Ok(result) => review.set(Some(ReviewedInstance {
                    epoch,
                    workflow_id: id,
                    target_input,
                    mapping: requested_mapping,
                    preview: result,
                })),
                Err(message) => error.set(message),
            }
            editor.busy.set(false);
        });
    });
    let apply = move |_| {
        let Some(snapshot) = review.get_untracked() else {
            return;
        };
        let input = target.get_untracked().parse().unwrap_or(-1);
        let requested_mapping = match parse_mapping(&mapping.get_untracked()) {
            Ok(value) => value,
            Err(message) => {
                error.set(message);
                return;
            }
        };
        if !acknowledged.get_untracked()
            || !snapshot.can_apply(
                &selected.get_untracked(),
                input,
                &requested_mapping,
                editor.epoch.get_untracked(),
            )
        {
            return;
        }
        let client = ApiClient::new(editor.token.get_untracked());
        let body = snapshot.body();
        editor.busy.set(true);
        review.set(None);
        acknowledged.set(false);
        spawn_local(async move {
            let result = client
                .request::<WorkflowSummary>(
                    "POST",
                    &format!("/workflows/{}/migrate", segment(&snapshot.workflow_id)),
                    Some(&body),
                )
                .await;
            if editor.epoch.try_get_untracked() != Some(snapshot.epoch) {
                return;
            }
            if selected.get_untracked() != snapshot.workflow_id {
                editor.busy.set(false);
                return;
            }
            editor.busy.set(false);
            match result {
                Ok(_) => {
                    error.set(String::new());
                    editor.notice.set("Instance migration applied using the reviewed target and concurrency version.".into());
                    refresh.run(());
                }
                Err(message) if message.starts_with("HTTP 409") => {
                    target.set(snapshot.preview.to_revision.to_string());
                    editor.notice.set("The instance changed after preview. The old review was cleared; refreshed state and a new preview are loading. Review the new impacts before applying.".into());
                    refresh.run(());
                    preview.run(());
                }
                Err(message) => {
                    error.set(message);
                    refresh.run(());
                }
            }
        });
    };
    view! { <details class="advanced"><summary>"Migrate this instance"</summary><fieldset class="task-form" disabled=move || editor.busy.get()><label>"Target revision (0 = latest)"<input type="number" min="0" prop:value=move || target.get() on:input=move |event| { target.set(event_target_value(&event)); acknowledged.set(false); }/></label><label>"Direct migration mapping (optional JSON)"<textarea rows="4" prop:value=move || mapping.get() on:input=move |event| { mapping.set(event_target_value(&event)); acknowledged.set(false); } placeholder="Leave blank to use saved revision mappings"></textarea></label><button class="secondary" on:click=move |_| preview.run(())>"Preview instance migration"</button></fieldset><p class="issue" role="status">{move || error.get()}</p>{move || review.get().map(|snapshot| { let check = snapshot.clone(); view! { <MigrationImpactView preview=snapshot.preview/><label class="checkbox-label"><input type="checkbox" disabled=move || editor.busy.get() prop:checked=move || acknowledged.get() on:change=move |event| acknowledged.set(event_target_checked(&event))/>"I reviewed this instance’s target revision, task changes, and lease revocations."</label><button class="primary" disabled=move || editor.busy.get() || !acknowledged.get() || !parse_mapping(&mapping.get()).is_ok_and(|value| check.can_apply(&selected.get(), target.get().parse().unwrap_or(-1), &value, editor.epoch.get())) on:click=apply>"Apply reviewed migration"</button> } })}</details> }
}

#[component]
fn HumanTaskPanel(
    selected: RwSignal<String>,
    refresh: Callback<()>,
    detail: RwSignal<Option<WorkflowSummary>>,
    generation: RwSignal<u64>,
    completed_generation: RwSignal<u64>,
) -> impl IntoView {
    let editor = use_context::<EditorContext>().expect("editor context");
    let assignment = RwSignal::new(None::<Assignment>);
    let observation = RwSignal::new(None::<ClaimObservation>);
    let lease = RwSignal::new("300".to_owned());
    let outcome = RwSignal::new("default".to_owned());
    let output = RwSignal::new("{}".to_owned());
    let failure = RwSignal::new(String::new());
    let status = RwSignal::new(String::new());
    let started = RwSignal::new(false);
    Effect::new(move |_| {
        let _ = selected.get();
        let _ = editor.epoch.get();
        assignment.set(None);
        observation.set(None);
        started.set(false);
        status.set(String::new());
        output.set("{}".into());
        outcome.set("default".into());
    });
    Effect::new(move |_| {
        let summary = detail.get();
        let completed = completed_generation.get();
        if assignment.get_untracked().is_none() {
            return;
        }
        if let (Some(summary), Some(receipt)) = (summary, observation.get_untracked()) {
            if receipt.invalidated_by(&summary, completed) {
                assignment.set(None);
                observation.set(None);
                started.set(false);
                status.set("The run changed and this task claim is no longer current. Claim the next available human task before acting again.".into());
            } else if completed >= receipt.minimum_generation && receipt.revision.is_none() {
                observation.update(|receipt| {
                    if let Some(receipt) = receipt {
                        receipt.revision = Some(summary.definition_version);
                    }
                });
            }
        }
    });
    let claim = move |_| {
        let duration = match lease.get_untracked().parse::<u64>() {
            Ok(value) if (1..=604800).contains(&value) => value,
            _ => {
                status.set("Lease duration must be 1–604800 seconds.".into());
                return;
            }
        };
        let id = selected.get_untracked();
        let epoch = editor.epoch.get_untracked();
        let client = ApiClient::new(editor.token.get_untracked());
        editor.busy.set(true);
        spawn_local(async move {
            let result = client
                .request::<Option<Assignment>>(
                    "POST",
                    &format!("/workflows/{}/claim", segment(&id)),
                    Some(&json!({"leaseSeconds":duration})),
                )
                .await;
            if editor.epoch.try_get_untracked() != Some(epoch) {
                return;
            }
            if selected.get_untracked() != id {
                editor.busy.set(false);
                return;
            }
            match result {
                Ok(Some(value)) => {
                    observation.set(Some(ClaimObservation {
                        workflow_id: value.workflow_id.clone(),
                        task_id: value.task.id.clone(),
                        revision: detail
                            .get_untracked()
                            .filter(|summary| summary.id == value.workflow_id)
                            .map(|summary| summary.definition_version),
                        minimum_generation: generation.get_untracked().saturating_add(1),
                    }));
                    assignment.set(Some(value));
                    started.set(false);
                    status.set("Task claimed. Start it, keep the lease alive, and report its explicit outcome.".into());
                }
                Ok(None) => status.set("No eligible human task is ready for this identity.".into()),
                Err(message) => status.set(message),
            }
            editor.busy.set(false);
            refresh.run(());
        });
    };
    let action = Callback::new(move |action: &'static str| {
        let Some(claim) = assignment.get_untracked() else {
            return;
        };
        let values = match serde_json::from_str::<BTreeMap<String, String>>(&output.get_untracked())
        {
            Ok(value) => value,
            Err(_) if action == "complete" => {
                status.set("Output must be a JSON object with string values.".into());
                return;
            }
            Err(_) => BTreeMap::new(),
        };
        let duration = lease.get_untracked().parse::<u64>().unwrap_or(0);
        if action == "heartbeat" && !(1..=604800).contains(&duration) {
            status.set("Lease duration must be 1–604800 seconds.".into());
            return;
        }
        if action == "complete" && outcome.get_untracked().trim().is_empty() {
            status.set("Choose an explicit outcome before completing the task.".into());
            return;
        }
        if action == "fail" && failure.get_untracked().trim().is_empty() {
            status.set("Enter a failure reason.".into());
            return;
        }
        let epoch = editor.epoch.get_untracked();
        let client = ApiClient::new(editor.token.get_untracked());
        let body = json!({"token":claim.lease.token,"leaseSeconds":duration,"outcome":outcome.get_untracked(),"output":values,"error":failure.get_untracked()});
        editor.busy.set(true);
        spawn_local(async move {
            let result = client
                .request::<Value>(
                    "POST",
                    &format!(
                        "/workflows/{}/tasks/{}/{action}",
                        segment(&claim.workflow_id),
                        segment(&claim.task.id)
                    ),
                    Some(&body),
                )
                .await;
            if editor.epoch.try_get_untracked() != Some(epoch) {
                return;
            }
            if selected.get_untracked() != claim.workflow_id {
                editor.busy.set(false);
                return;
            }
            match result {
                Ok(_) => {
                    if action == "start" {
                        started.set(true);
                    }
                    if action == "complete" || action == "fail" {
                        assignment.set(None);
                        started.set(false);
                    }
                    status.set(format!("Task {action} accepted."));
                }
                Err(message) => {
                    if message.starts_with("HTTP 409") {
                        assignment.set(None);
                        started.set(false);
                    }
                    status.set(message);
                }
            }
            editor.busy.set(false);
            refresh.run(());
        });
    });
    view! { <details class="advanced"><summary>"Human task inbox"</summary><p class="field-hint">"Use a human identity with task:claim and task:act. Claim credentials stay in memory and are cleared when you switch runs or environments."</p><fieldset class="task-form" disabled=move || editor.busy.get()><label>"Lease duration (seconds)"<input type="number" min="1" max="604800" prop:value=move || lease.get() on:input=move |event| lease.set(event_target_value(&event))/></label><button class="secondary" disabled=move || assignment.get().is_some() on:click=claim>"Claim next human task"</button>{move || assignment.get().map(|claim| view! { <p><strong>{claim.task.id}</strong>" · "{format!("attempt {} · owner {}", claim.attempt, claim.lease.worker_id)}<br/>"Claimed lease expires at "{claim.lease.expires_at}<br/><small>"Execution key: "{claim.execution_key}</small></p><dl>{claim.task.input.into_iter().map(|(key,value)| view! { <dt>{key}</dt><dd>{value}</dd> }).collect_view()}</dl> })}<Show when=move || assignment.get().is_some()><div class="toolbar-actions"><button class="secondary" disabled=move || started.get() on:click=move |_| action.run("start")>"Start task"</button><button class="secondary" on:click=move |_| action.run("heartbeat")>"Renew lease"</button></div><label>"Outcome"<input prop:value=move || outcome.get() on:input=move |event| outcome.set(event_target_value(&event)) placeholder="default, approve, again…"/></label><label>"Output JSON"<textarea rows="4" prop:value=move || output.get() on:input=move |event| output.set(event_target_value(&event))></textarea></label><button class="primary" disabled=move || !started.get() on:click=move |_| action.run("complete")>"Complete with outcome"</button><label>"Failure reason"<input prop:value=move || failure.get() on:input=move |event| failure.set(event_target_value(&event))/></label><button class="secondary" disabled=move || !started.get() on:click=move |_| action.run("fail")>"Report task failure"</button></Show></fieldset><p role="status">{move || status.get()}</p></details> }
}

#[component]
fn WorkersPanel() -> impl IntoView {
    let editor = use_context::<EditorContext>().expect("editor context");
    let workers = RwSignal::new(Vec::<Worker>::new());
    let loading = RwSignal::new(false);
    let error = RwSignal::new(String::new());
    let auto = RwSignal::new(false);
    let alive = lifetime();
    let refresh = Callback::new(move |()| {
        if loading.get_untracked()
            || editor.busy.get_untracked()
            || !ApiClient::available(&editor.token.get_untracked())
        {
            return;
        }
        let epoch = editor.epoch.get_untracked();
        let client = ApiClient::new(editor.token.get_untracked());
        let alive = alive.clone();
        loading.set(true);
        spawn_local(async move {
            let result = client.request::<Vec<Worker>>("GET", "/workers", None).await;
            if !current(&alive, editor, epoch) {
                return;
            }
            match result {
                Ok(value) => {
                    workers.set(value);
                    error.set(String::new());
                }
                Err(message) => {
                    error.set(message);
                    auto.set(false);
                }
            }
            loading.set(false);
        });
    });
    polling(auto, refresh);
    Effect::new(move |_| {
        let _ = editor.epoch.get();
        workers.set(vec![]);
        loading.set(false);
        error.set(String::new());
        auto.set(false);
    });
    view! { <details class="json-panel"><summary>"Workers"<span>"Membership and registered capabilities"</span></summary><div class="json-content"><div class="toolbar-actions"><button class="secondary" disabled=move || loading.get() || editor.busy.get() on:click=move |_| refresh.run(())>"Refresh workers"</button><label class="checkbox-label"><input type="checkbox" prop:checked=move || auto.get() on:change=move |event| { auto.set(event_target_checked(&event)); if auto.get_untracked() { refresh.run(()); } }/>"Refresh every 5 seconds"</label></div><p class="issue">{move || error.get()}</p><div class="table-scroll"><table><thead><tr><th>"Worker"</th><th>"Kinds"</th><th>"Handlers"</th><th>"Generation"</th><th>"Membership expires"</th></tr></thead><tbody>{move || workers.get().into_iter().map(|worker| view! { <tr><td>{worker.id}</td><td>{worker.kinds.join(", ")}</td><td>{if worker.types.is_empty() { "All handlers within registered kinds".into() } else { worker.types.join(", ") }}</td><td>{worker.generation}</td><td>{worker.expires_at}</td></tr> }).collect_view()}</tbody></table></div></div></details> }
}

#[component]
fn SchedulesPanel() -> impl IntoView {
    let editor = use_context::<EditorContext>().expect("editor context");
    let schedules = RwSignal::new(Vec::<Schedule>::new());
    let selected = RwSignal::new(None::<Schedule>);
    let loading = RwSignal::new(false);
    let error = RwSignal::new(String::new());
    let more = RwSignal::new(false);
    let stale = RwSignal::new(false);
    let alive = lifetime();
    let name = RwSignal::new(String::new());
    let cron = RwSignal::new(String::new());
    let zone = RwSignal::new("UTC".to_owned());
    let at = RwSignal::new(String::new());
    let enabled = RwSignal::new(true);
    let refresh = Callback::new(move |append: bool| {
        if loading.get_untracked() {
            return;
        }
        let epoch = editor.epoch.get_untracked();
        let after = if append {
            schedules
                .get_untracked()
                .last()
                .map(|schedule| schedule.id.clone())
        } else {
            None
        };
        let path = format!(
            "/schedules?limit=50{}",
            after
                .map(|id| format!("&after={}", segment(&id)))
                .unwrap_or_default()
        );
        let client = ApiClient::new(editor.token.get_untracked());
        let alive = alive.clone();
        loading.set(true);
        spawn_local(async move {
            let result = client.request::<Vec<Schedule>>("GET", &path, None).await;
            if !current(&alive, editor, epoch) {
                return;
            }
            match result {
                Ok(page) => {
                    more.set(page.len() == 50);
                    if append {
                        schedules.update(|items| items.extend(page));
                    } else {
                        schedules.set(page);
                    }
                }
                Err(message) => error.set(message),
            }
            loading.set(false);
        });
    });
    let select = Callback::new(move |schedule: Schedule| {
        stale.set(false);
        name.set(schedule.definition_name.clone());
        cron.set(schedule.cron.clone().unwrap_or_default());
        zone.set(schedule.zone.clone());
        at.set(schedule.next_at.clone());
        enabled.set(schedule.enabled);
        selected.set(Some(schedule));
    });
    Effect::new(move |_| {
        let _ = editor.epoch.get();
        schedules.set(vec![]);
        selected.set(None);
        stale.set(false);
        name.set(String::new());
        cron.set(String::new());
        at.set(String::new());
        zone.set("UTC".into());
        enabled.set(true);
        loading.set(false);
        error.set(String::new());
    });
    let save = move |_| {
        if stale.get_untracked() {
            return;
        }
        let current_schedule = selected.get_untracked();
        let epoch = editor.epoch.get_untracked();
        let client = ApiClient::new(editor.token.get_untracked());
        let cron_value = (!cron.get_untracked().trim().is_empty())
            .then(|| cron.get_untracked().trim().to_owned());
        let at_value =
            (!at.get_untracked().trim().is_empty()).then(|| at.get_untracked().trim().to_owned());
        if cron_value.is_none() && at_value.is_none() {
            error.set("One-shot schedules require a firing time with an explicit timezone offset, such as 2026-12-13T09:00:00+05:30.".into());
            return;
        }
        let body = if let Some(schedule) = &current_schedule {
            json!({"expectedVersion":schedule.version,"cron":cron_value,"zone":zone.get_untracked(),"at":at_value,"enabled":enabled.get_untracked()})
        } else {
            json!({"definitionName":name.get_untracked(),"cron":cron_value,"zone":zone.get_untracked(),"at":at_value})
        };
        let path = current_schedule
            .as_ref()
            .map(|schedule| format!("/schedules/{}", segment(&schedule.id)))
            .unwrap_or_else(|| "/schedules".into());
        let method = if current_schedule.is_some() {
            "PUT"
        } else {
            "POST"
        };
        editor.busy.set(true);
        error.set(String::new());
        spawn_local(async move {
            let result = client.request::<Schedule>(method, &path, Some(&body)).await;
            if editor.epoch.try_get_untracked() != Some(epoch) {
                return;
            }
            match result {
                Ok(schedule) => {
                    select.run(schedule);
                    editor.notice.set(
                        "Schedule saved. New firings use the latest published definition.".into(),
                    );
                }
                Err(message) => {
                    if message.starts_with("HTTP 409") {
                        stale.set(true);
                        if let Some(schedule) = current_schedule {
                            let reloaded = client
                                .request::<Schedule>(
                                    "GET",
                                    &format!("/schedules/{}", segment(&schedule.id)),
                                    None,
                                )
                                .await;
                            if editor.epoch.try_get_untracked() != Some(epoch) {
                                return;
                            }
                            match reloaded {
                                Ok(latest) => { select.run(latest); error.set(format!("{message} The latest schedule has been reloaded; review it before saving again.")); },
                                Err(reload_error) => error.set(format!("{message} Reload failed: {reload_error}. Refresh the list and reopen this schedule before retrying.")),
                            }
                        } else {
                            error.set(message);
                        }
                    } else {
                        error.set(message);
                    }
                }
            }
            editor.busy.set(false);
            refresh.run(false);
        });
    };
    let disable = move |_| {
        if stale.get_untracked() {
            return;
        }
        let Some(schedule) = selected.get_untracked() else {
            return;
        };
        let epoch = editor.epoch.get_untracked();
        let client = ApiClient::new(editor.token.get_untracked());
        editor.busy.set(true);
        spawn_local(async move {
            let result = client
                .request::<Schedule>(
                    "DELETE",
                    &format!("/schedules/{}", segment(&schedule.id)),
                    Some(&json!({"version":schedule.version})),
                )
                .await;
            if editor.epoch.try_get_untracked() != Some(epoch) {
                return;
            }
            match result {
                Ok(schedule) => {
                    select.run(schedule);
                    editor.notice.set("Schedule disabled.".into());
                    error.set(String::new());
                }
                Err(message) if message.starts_with("HTTP 409") => {
                    stale.set(true);
                    let reloaded = client
                        .request::<Schedule>(
                            "GET",
                            &format!("/schedules/{}", segment(&schedule.id)),
                            None,
                        )
                        .await;
                    if editor.epoch.try_get_untracked() != Some(epoch) {
                        return;
                    }
                    match reloaded {
                        Ok(latest) => { select.run(latest); error.set(format!("{message} Review the refreshed schedule before disabling it again.")); },
                        Err(reload_error) => error.set(format!("{message} Reload failed: {reload_error}. Refresh the list and reopen this schedule before retrying.")),
                    }
                }
                Err(message) => error.set(message),
            }
            editor.busy.set(false);
            refresh.run(false);
        });
    };
    view! { <details class="json-panel"><summary>"Schedules"<span>"One-shot and timezone-aware cron runs"</span></summary><div class="json-content"><button class="secondary" disabled=move || loading.get() || editor.busy.get() on:click=move |_| refresh.run(false)>"Refresh schedules"</button><div class="table-scroll"><table><thead><tr><th>"Definition"</th><th>"Schedule"</th><th>"Zone / next firing"</th><th>"State / version"</th><th>"Edit"</th></tr></thead><tbody>{move || schedules.get().into_iter().map(|schedule| { let edit=schedule.clone(); view! { <tr><td>{schedule.definition_name}</td><td>{schedule.cron.unwrap_or_else(||"One-shot".into())}</td><td>{schedule.zone}<br/>{schedule.next_at}</td><td>{if schedule.enabled {"Enabled"} else {"Disabled"}}" · "{schedule.version}</td><td><button class="small-button" disabled=move || editor.busy.get() on:click=move |_| select.run(edit.clone())>"Edit schedule"</button></td></tr> } }).collect_view()}</tbody></table></div><Show when=move || more.get()><button class="small-button" disabled=move || loading.get() on:click=move |_| refresh.run(true)>"Load more schedules"</button></Show>
    <h3>{move || if selected.get().is_some(){"Edit schedule"}else{"Create schedule"}}</h3>{move || selected.get().map(|schedule| view! { <p class="field-hint">{format!("Schedule {} · concurrency version {}", schedule.id, schedule.version)}</p> })}<button class="text-button" disabled=move || editor.busy.get() on:click=move |_| { selected.set(None);stale.set(false);name.set(editor.draft.get_untracked().definition.name);cron.set(String::new());at.set(String::new());enabled.set(true); }>"New schedule for current definition"</button><fieldset class="task-form" disabled=move || editor.busy.get()><label>"Published definition name"<input disabled=move || selected.get().is_some() prop:value=move || name.get() on:input=move |event|name.set(event_target_value(&event))/></label><div class="form-row"><label>"UNIX cron (blank for one-shot)"<input prop:value=move || cron.get() on:input=move |event|cron.set(event_target_value(&event)) placeholder="0 9 * * 1-5"/></label><label>"IANA timezone"<input prop:value=move || zone.get() on:input=move |event|zone.set(event_target_value(&event)) placeholder="Asia/Kolkata"/></label></div><label>"First / next firing (ISO timestamp with offset)"<input prop:value=move || at.get() on:input=move |event|at.set(event_target_value(&event)) placeholder="2026-12-13T09:00:00+05:30"/></label><p class="field-hint">"Leave firing time blank for cron to calculate its next occurrence. Saving an existing schedule uses the displayed concurrency version. Past times may trigger catch-up runs."</p><Show when=move || selected.get().is_some()><label class="checkbox-label"><input type="checkbox" prop:checked=move || enabled.get() on:change=move |event| enabled.set(event_target_checked(&event))/>"Enabled"</label></Show><div class="toolbar-actions"><button class="primary" disabled=move || stale.get() on:click=save>"Save schedule"</button><button class="secondary" disabled=move || stale.get() || !selected.get().is_some_and(|schedule|schedule.enabled) on:click=disable>"Disable schedule"</button></div></fieldset><p class="issue" role="status">{move || error.get()}</p></div></details> }
}
