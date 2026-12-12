use crate::api::ApiClient;
use crate::model::{Definition, Draft, DurationValue, Point, Task, Validation};
use leptos::prelude::*;
use wasm_bindgen::JsCast;
use wasm_bindgen_futures::{JsFuture, spawn_local};

const DRAFT_KEY: &str = "kram.console.draft.v1";
const DIAMOND: &str = include_str!("../../examples/diamond.json");

#[derive(Clone)]
struct Published {
    source: Definition,
    canonical: Definition,
}

fn storage() -> Result<web_sys::Storage, String> {
    web_sys::window()
        .and_then(|window| window.local_storage().ok().flatten())
        .ok_or_else(|| "Local storage is unavailable in this browser.".into())
}

fn export(definition: &Definition) -> Result<(), String> {
    let document = web_sys::window().unwrap().document().unwrap();
    let anchor: web_sys::HtmlAnchorElement = document.create_element("a").unwrap().unchecked_into();
    let data = serde_json::to_string_pretty(definition).map_err(|error| error.to_string())?;
    let values = js_sys::Array::new();
    values.push(&data.into());
    let blob = web_sys::Blob::new_with_str_sequence(&values)
        .map_err(|_| "Could not create export.".to_owned())?;
    let url = web_sys::Url::create_object_url_with_blob(&blob)
        .map_err(|_| "Could not create export URL.".to_owned())?;
    anchor.set_href(&url);
    anchor.set_download(&format!("{}.json", definition.name));
    anchor.click();
    web_sys::Url::revoke_object_url(&url).ok();
    Ok(())
}

#[component]
pub fn App() -> impl IntoView {
    let draft = RwSignal::new(Draft::new(Definition::import(DIAMOND).unwrap()));
    let selected = RwSignal::new(Some(0usize));
    let pending = RwSignal::new(false);
    let token = RwSignal::new(String::new());
    let busy = RwSignal::new(false);
    let notice =
        RwSignal::new("Start with the diamond example, or import your own workflow.".to_owned());
    let validation = RwSignal::new(Validation::default());
    let validation_source = RwSignal::new(None::<Definition>);
    let validated = RwSignal::new(None::<Definition>);
    let published = RwSignal::new(None::<Published>);
    let json_text = RwSignal::new(String::new());
    let last_run = RwSignal::new(None::<String>);

    let import = move |text: String| match Definition::import(&text) {
        Ok(definition) => {
            selected.set(None);
            draft.set(Draft::new(definition));
            validated.set(None);
            validation.set(Validation::default());
            published.set(None);
            last_run.set(None);
            pending.set(false);
            notice.set(
                "Imported. Select a task to edit its properties, then validate on the server."
                    .into(),
            );
        }
        Err(error) => notice.set(error),
    };

    let validate = move |_| {
        let candidate = draft.get_untracked().definition;
        let client = ApiClient::new(token.get_untracked());
        busy.set(true);
        validated.set(None);
        notice.set("Validating with Kram…".into());
        spawn_local(async move {
            match client.validate(&candidate).await {
                Ok(result) if draft.get_untracked().definition == candidate => {
                    validation_source.set(Some(candidate.clone()));
                    if result.valid {
                        validated.set(Some(candidate));
                        notice
                            .set("Validation passed. This definition is ready to publish.".into());
                    } else {
                        notice.set(
                            "Resolve the validation issues below, then validate again.".into(),
                        );
                    }
                    validation.set(result);
                }
                Ok(_) => notice.set(
                    "The draft changed during validation. Validate the current draft again.".into(),
                ),
                Err(error) => notice.set(error),
            }
            busy.set(false);
        });
    };

    let publish = move |_| {
        let candidate = draft.get_untracked().definition;
        let client = ApiClient::new(token.get_untracked());
        busy.set(true);
        notice.set("Publishing revision 1…".into());
        spawn_local(async move {
            match client.publish(&candidate).await {
                Ok(canonical) => {
                    published.set(Some(Published {
                        source: candidate,
                        canonical,
                    }));
                    notice.set(
                        "Revision 1 published. No run has started. Use Run when you are ready."
                            .into(),
                    );
                }
                Err(error) => notice.set(error),
            }
            busy.set(false);
        });
    };

    let run = move |_| {
        let Some(release) = published.get_untracked() else {
            return;
        };
        let client = ApiClient::new(token.get_untracked());
        busy.set(true);
        notice.set("Starting a run of the published definition…".into());
        spawn_local(async move {
            match client.run(&release.canonical).await {
                Ok(result) => {
                    let id = result
                        .get("id")
                        .and_then(|value| value.as_str())
                        .unwrap_or("created")
                        .to_owned();
                    last_run.set(Some(id));
                    notice.set("Run started using the exact published definition.".into());
                }
                Err(error) => notice.set(error),
            }
            busy.set(false);
        });
    };

    view! {
        <header class="topbar">
            <a class="brand" href="/console/" aria-label="Kram designer"><span class="brand-mark">"k"</span>"kram"<span class="brand-divider">"/"</span><span class="brand-sub">"workflow designer"</span></a>
            <span class="local-badge"><span class="status-dot"></span>"Local draft"</span>
            <a class="docs-link" href="/swagger-ui/" target="_blank" rel="noopener">"API docs ↗"</a>
        </header>
        <main>
            <section class="heading">
                <div><p class="eyebrow">"DESIGN / VALIDATE / PUBLISH"</p><h1>"Give your work a flow."</h1><p class="subheading">"Connect tasks, shape their behavior, and release when you’re ready."</p></div>
                <details class="session"><summary>"Operator session"<span class="session-state">{move || if token.get().trim().is_empty() { "Not connected" } else { "Token set" }}</span></summary>
                    <label>"Bearer JWT"<input type="password" autocomplete="off" spellcheck="false" prop:value=move || token.get() on:input=move |event| token.set(event_target_value(&event)) placeholder="Paste operator token"/></label>
                    <p>"Kept in memory until this page closes. Validation and publication need definition:write; runs need workflow:write."</p>
                    <button class="text-button" on:click=move |_| token.set(String::new())>"Clear token"</button>
                </details>
            </section>

            <section class="workflow-bar" aria-label="Workflow settings">
                <label class="workflow-name">"Workflow name"<input aria-label="Workflow name" disabled=move || busy.get() prop:value=move || draft.get().definition.name on:input=move |event| { draft.update(|draft| draft.definition.name = event_target_value(&event)); validated.set(None); }/></label>
                <label class="concurrency">"Concurrency"<input type="number" min="1" aria-label="Concurrency limit" disabled=move || busy.get() prop:value=move || draft.get().definition.concurrency_limit on:input=move |event| { draft.update(|draft| draft.definition.concurrency_limit = event_target_value(&event).parse().unwrap_or(0)); validated.set(None); }/></label>
                <div class="revision"><span>"Revision"</span><strong>{move || format!("v{}", draft.get().definition.revision)}</strong></div>
                <div class="publish-actions">
                    <button class="secondary" disabled=move || busy.get() || pending.get() || token.get().trim().is_empty() on:click=validate>"1  Validate"</button>
                    <button class="primary" disabled=move || busy.get() || pending.get() || token.get().trim().is_empty() || draft.get().definition.revision != 1 || validated.get().as_ref() != Some(&draft.get().definition) || published.get().is_some() on:click=publish>"2  Publish"</button>
                    <button class="run-button" disabled=move || busy.get() || pending.get() || token.get().trim().is_empty() || !published.get().is_some_and(|release| release.source == draft.get().definition) on:click=run>"▷  Run"</button>
                </div>
            </section>

            <div class="editor-shell">
                <section class="canvas-panel" aria-label="Workflow graph">
                    <div class="canvas-toolbar"><div><span class="panel-title">"Workflow canvas"</span><span class="count">{move || format!("{} tasks", draft.get().definition.tasks.len())}</span></div>
                        <div class="toolbar-actions">
                            <button class="small-button" disabled=move || busy.get() || pending.get() on:click=move |_| {
                                let mut next = draft.get_untracked();
                                let mut number = next.definition.tasks.len() + 1;
                                while next.definition.tasks.iter().any(|task| task.id == format!("task-{number}")) { number += 1; }
                                let id = format!("task-{number}");
                                next.positions.insert(id.clone(), Point { x: 60.0, y: 60.0 });
                                next.definition.tasks.push(Task::new(id));
                                let index = next.definition.tasks.len() - 1;
                                draft.set(next); selected.set(Some(index)); validated.set(None);
                            }>"＋ Add task"</button>
                            <button class="small-button" on:click=move |_| draft.update(Draft::arrange)>"Arrange"</button>
                        </div>
                    </div>
                    <Graph draft selected pending busy/>
                    <div class="canvas-footer"><span>"Select a task to edit · Drag to arrange"</span><div class="zoom-tools">
                        <button aria-label="Pan left" on:click=move |_| draft.update(|draft| draft.pan.x += 80.0)>"←"</button>
                        <button aria-label="Pan right" on:click=move |_| draft.update(|draft| draft.pan.x -= 80.0)>"→"</button>
                        <button aria-label="Pan up" on:click=move |_| draft.update(|draft| draft.pan.y += 80.0)>"↑"</button>
                        <button aria-label="Pan down" on:click=move |_| draft.update(|draft| draft.pan.y -= 80.0)>"↓"</button>
                        <button aria-label="Zoom out" on:click=move |_| draft.update(|draft| draft.zoom = (draft.zoom - 0.1).max(0.3))>"−"</button>
                        <span>{move || format!("{}%", (draft.get().zoom * 100.0).round())}</span>
                        <button aria-label="Zoom in" on:click=move |_| draft.update(|draft| draft.zoom = (draft.zoom + 0.1).min(2.0))>"＋"</button>
                    </div></div>
                </section>
                <aside class="properties-panel" aria-label="Task properties">
                    <div class="properties-heading"><p class="eyebrow">"TASK PROPERTIES"</p><span class="edit-badge">{move || if pending.get() { "Unsaved changes" } else { "Editor" }}</span></div>
                    {move || selected.get().map(|index| view! { <TaskEditor draft index selected pending validated notice busy/> })}
                    <Show when=move || selected.get().is_none()><div class="empty-state"><span>"◇"</span><h2>"Select a task"</h2><p>"Choose a node on the canvas to edit its inputs, dependencies, and execution settings."</p></div></Show>
                </aside>
            </div>

            <section class="feedback" aria-live="polite" aria-busy=move || busy.get()>
                <span class="feedback-icon">{move || if busy.get() { "◌" } else if validated.get().is_some() || published.get().is_some() { "✓" } else { "i" }}</span>
                <div><p>{move || notice.get()}</p><Show when=move || pending.get()><p class="hint">"Apply or discard task changes before selecting another task, importing, saving, or publishing."</p></Show>
                <Show when=move || published.get().is_some_and(|release| release.source != draft.get().definition)><p class="hint">"This draft differs from its published revision. Restore the published draft to run it, or import a new definition to publish another workflow."</p><button class="text-button" disabled=move || busy.get() on:click=move |_| { if let Some(release) = published.get_untracked() { selected.set(None); pending.set(false); draft.set(Draft::new(release.source)); validated.set(None); } }>"Restore published draft"</button></Show>
                {move || if validation_source.get().as_ref() == Some(&draft.get().definition) { validation.get().issues } else { vec![] }.into_iter().map(|issue| view! { <p class="issue"><strong>{issue.task_id.unwrap_or_else(|| "Workflow".into())}</strong>" · "{issue.path}" — "{issue.message}</p> }).collect_view()}
                {move || last_run.get().map(|id| view! { <p class="run-receipt">"Latest run: "<code>{id}</code>" · Each click on Run starts a new instance."</p> })}
                </div>
            </section>

            <section class="file-bar" aria-label="Draft and JSON tools">
                <div class="file-actions"><button class="small-button" disabled=move || pending.get() || busy.get() on:click=move |_| {
                    let result = storage().and_then(|storage| storage.set_item(DRAFT_KEY, &serde_json::to_string(&draft.get_untracked()).unwrap()).map_err(|_| "Could not save the draft. Local storage may be full.".to_owned()));
                    notice.set(result.map_or_else(|error| error, |_| "Draft saved in this browser, including layout. Operator credentials are never saved.".into()));
                }>"Save local draft"</button>
                <button class="small-button" disabled=move || pending.get() || busy.get() on:click=move |_| {
                    let result = storage().and_then(|storage| storage.get_item(DRAFT_KEY).map_err(|_| "Could not read local storage.".to_owned())).and_then(|value| value.ok_or_else(|| "No saved draft in this browser yet.".to_owned())).and_then(|value| serde_json::from_str::<Draft>(&value).map_err(|_| "The saved draft could not be read.".to_owned()));
                    match result { Ok(saved) if saved.definition.graph.is_none() && saved.zoom.is_finite() && saved.zoom > 0.0 => { selected.set(None); draft.set(saved); validated.set(None); published.set(None); validation.set(Validation::default()); last_run.set(None); notice.set("Local draft loaded. Validate before publishing.".into()); }, Ok(_) => notice.set("The saved draft uses an unsupported graph or viewport.".into()), Err(error) => notice.set(error) }
                }>"Load local draft"</button>
                <button class="small-button" disabled=move || pending.get() on:click=move |_| { if let Err(error) = export(&draft.get_untracked().definition) { notice.set(error); } }>"Export JSON ↓"</button></div>
                <span>"Layout stays in your draft. Published definitions contain only workflow behavior."</span>
            </section>

            <details class="json-panel"><summary>"Import workflow JSON"<span>"Paste a definition or choose a file"</span></summary>
                <div class="json-content"><label>"Definition JSON"<textarea rows="8" spellcheck="false" prop:value=move || json_text.get() on:input=move |event| json_text.set(event_target_value(&event)) placeholder="{ \"name\": \"my-workflow\", \"tasks\": [...] }"></textarea></label>
                <div class="import-actions"><button class="secondary" disabled=move || pending.get() || busy.get() || json_text.get().trim().is_empty() on:click=move |_| import(json_text.get_untracked())>"Import JSON"</button>
                    <label class="file-input">"Choose JSON file"<input type="file" accept=".json,application/json" disabled=move || pending.get() || busy.get() on:change=move |event| {
                        let input: web_sys::HtmlInputElement = event_target(&event);
                        if let Some(file) = input.files().and_then(|files| files.get(0)) {
                            if file.size() > 2_000_000.0 { notice.set("Import a JSON file smaller than 2 MB.".into()); return; }
                            busy.set(true);
                            spawn_local(async move { match JsFuture::from(file.text()).await { Ok(text) => import(text.as_string().unwrap_or_default()), Err(_) => notice.set("Could not read the selected file.".into()) } busy.set(false); });
                        }
                        input.set_value("");
                    }/></label>
                    <button class="text-button" disabled=move || pending.get() || busy.get() on:click=move |_| import(DIAMOND.into())>"Load diamond example"</button>
                </div></div>
            </details>
            <footer>"Kram workflow designer"<span>"Dependency DAGs · First-revision publication"</span></footer>
        </main>
    }
}

#[component]
fn Graph(
    draft: RwSignal<Draft>,
    selected: RwSignal<Option<usize>>,
    pending: RwSignal<bool>,
    busy: RwSignal<bool>,
) -> impl IntoView {
    let drag = RwSignal::new(None::<(String, f64, f64, Point)>);
    view! {
        <svg class="graph" viewBox="0 0 950 480" role="img" aria-label="Workflow dependency graph" on:mouseup=move |_| drag.set(None) on:mouseleave=move |_| drag.set(None) on:mousemove=move |event| {
            if let Some((id, start_x, start_y, point)) = drag.get_untracked() {
                let element: web_sys::Element = event.current_target().unwrap().unchecked_into();
                let rect = element.get_bounding_client_rect();
                let factor = (950.0 / rect.width()).max(480.0 / rect.height()) / draft.get_untracked().zoom;
                draft.update(|draft| { draft.positions.insert(id, Point { x: point.x + (event.client_x() as f64 - start_x) * factor, y: point.y + (event.client_y() as f64 - start_y) * factor }); });
            }
        }>
            <defs><pattern id="grid" width="24" height="24" patternUnits="userSpaceOnUse"><circle cx="1" cy="1" r="1" fill="#d9ded6"/></pattern><marker id="arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse"><path d="M 0 0 L 10 5 L 0 10 z" fill="#8a9c91"/></marker></defs>
            <rect width="100%" height="100%" fill="url(#grid)"/>
            <g transform=move || { let state = draft.get(); format!("translate({} {}) scale({})", state.pan.x, state.pan.y, state.zoom) }>
                {move || {
                    let state = draft.get();
                    state.definition.tasks.iter().flat_map(|task| task.dependencies.iter().filter_map(|dependency| {
                        let from = state.positions.get(dependency)?;
                        let to = state.positions.get(&task.id)?;
                        Some(view! { <path class="edge" d=format!("M {} {} C {} {}, {} {}, {} {}", from.x + 182.0, from.y + 39.0, from.x + 215.0, from.y + 39.0, to.x - 33.0, to.y + 39.0, to.x - 4.0, to.y + 39.0) marker-end="url(#arrow)"/> })
                    })).collect_view()
                }}
                <For each={move || draft.get().definition.tasks.iter().enumerate().map(|(index, task)| (index, task.id.clone())).collect::<Vec<_>>()} key=|(index, id)| (*index, id.clone()) children=move |(index, id)| {
                    let position_id = id.clone(); let click_id = id.clone();
                    view! {
                        <g class="task-node" class:selected=move || selected.get() == Some(index) transform=move || { let point = draft.get().positions.get(&position_id).copied().unwrap_or(Point { x: 52.0, y: 100.0 }); format!("translate({} {})", point.x, point.y) } role="button" tabindex="0" aria-label=format!("Edit task {id}")
                            on:keydown=move |event| { if (event.key() == "Enter" || event.key() == " ") && !pending.get_untracked() && !busy.get_untracked() { event.prevent_default(); selected.set(Some(index)); } }
                            on:mousedown=move |event| {
                                if !pending.get_untracked() && !busy.get_untracked() { selected.set(Some(index)); }
                                if event.button() == 0 { if let Some(point) = draft.get_untracked().positions.get(&click_id).copied() { event.prevent_default(); drag.set(Some((click_id.clone(), event.client_x() as f64, event.client_y() as f64, point))); } }
                            }>
                            <rect class="node-shadow" x="0" y="3" width="182" height="78" rx="12"/>
                            <rect class="node-body" width="182" height="78" rx="12"/>
                            <rect class="node-icon" x="14" y="17" width="28" height="28" rx="8"/>
                            <text class="node-symbol" x="28" y="36" text-anchor="middle">"◇"</text>
                            <text class="node-title" x="52" y="31">{if id.chars().count() > 16 { format!("{}…", id.chars().take(15).collect::<String>()) } else { id.clone() }}</text>
                            <text class="node-kind" x="52" y="50">{move || draft.get().definition.tasks.get(index).map(|task| { let text = format!("{} · {}", task.kind, task.handler); if text.chars().count() > 23 { format!("{}…", text.chars().take(22).collect::<String>()) } else { text } }).unwrap_or_default()}</text>
                            <circle class="node-port" cx="0" cy="39" r="4"/><circle class="node-port" cx="182" cy="39" r="4"/>
                        </g>
                    }
                }/>
            </g>
        </svg>
    }
}

#[component]
fn Property(
    label: &'static str,
    value: RwSignal<String>,
    pending: RwSignal<bool>,
    #[prop(default = "text")] kind: &'static str,
) -> impl IntoView {
    view! { <label>{label}<input type=kind prop:value=move || value.get() on:input=move |event| { value.set(event_target_value(&event)); pending.set(true); }/></label> }
}

#[component]
fn TaskEditor(
    draft: RwSignal<Draft>,
    index: usize,
    selected: RwSignal<Option<usize>>,
    pending: RwSignal<bool>,
    validated: RwSignal<Option<Definition>>,
    notice: RwSignal<String>,
    busy: RwSignal<bool>,
) -> impl IntoView {
    let original = draft.get_untracked().definition.tasks[index].clone();
    let id = RwSignal::new(original.id.clone());
    let handler = RwSignal::new(original.handler.clone());
    let kind = RwSignal::new(original.kind.clone());
    let timeout = RwSignal::new(original.timeout.text());
    let priority = RwSignal::new(original.priority.to_string());
    let compensation = RwSignal::new(original.compensation_type.clone().unwrap_or_default());
    let attempts = RwSignal::new(original.retry_policy.max_attempts.to_string());
    let delay = RwSignal::new(original.retry_policy.initial_delay.text());
    let multiplier = RwSignal::new(original.retry_policy.multiplier.to_string());
    let max_delay = RwSignal::new(original.retry_policy.max_delay.text());
    let inputs = RwSignal::new(serde_json::to_string_pretty(&original.input).unwrap());
    let dependencies = RwSignal::new(original.dependencies.clone());
    let error = RwSignal::new(String::new());
    let candidates = draft
        .get_untracked()
        .definition
        .tasks
        .iter()
        .enumerate()
        .filter(|(i, _)| *i != index)
        .map(|(_, task)| task.id.clone())
        .collect::<Vec<_>>();
    let apply = move |_| {
        let result = (|| -> Result<(), String> {
            let mut task = original.clone();
            task.id = id.get_untracked().trim().into();
            task.handler = handler.get_untracked().trim().into();
            task.kind = kind.get_untracked().trim().into();
            task.timeout = DurationValue::from_text(&timeout.get_untracked());
            task.priority = priority
                .get_untracked()
                .parse()
                .map_err(|_| "Priority must be a whole number.".to_owned())?;
            task.compensation_type = if compensation.get_untracked().trim().is_empty() {
                None
            } else {
                Some(compensation.get_untracked().trim().into())
            };
            task.retry_policy.max_attempts = attempts
                .get_untracked()
                .parse()
                .map_err(|_| "Attempts must be a whole number.".to_owned())?;
            task.retry_policy.initial_delay = DurationValue::from_text(&delay.get_untracked());
            task.retry_policy.max_delay = DurationValue::from_text(&max_delay.get_untracked());
            task.retry_policy.multiplier = serde_json::from_str(&multiplier.get_untracked())
                .map_err(|_| "Multiplier must be a finite number.".to_owned())?;
            task.input = serde_json::from_str(&inputs.get_untracked())
                .map_err(|_| "Inputs must be a JSON object with string values.".to_owned())?;
            task.dependencies = dependencies.get_untracked();
            let mut next = draft.get_untracked();
            let previous_id = next.definition.tasks[index].id.clone();
            let new_id = task.id.clone();
            next.definition.rename_task(index, task)?;
            if let Some(point) = next.positions.remove(&previous_id) {
                next.positions.insert(new_id, point);
            }
            draft.set(next);
            pending.set(false);
            validated.set(None);
            error.set(String::new());
            notice.set(
                "Task changes applied. Validate the updated workflow before publishing.".into(),
            );
            Ok(())
        })();
        if let Err(message) = result {
            error.set(message);
        }
    };
    view! {
        <fieldset class="task-form" disabled=move || busy.get()>
            <h2>{move || id.get()}</h2><p class="form-description">"Define what this task does and when it can start."</p>
            <Property label="Task ID" value=id pending/>
            <div class="form-row"><Property label="Kind" value=kind pending/><Property label="Handler type" value=handler pending/></div>
            <label>"Dependencies"<span class="field-hint">"This task waits for all selected tasks."</span></label>
            <div class="dependencies">{candidates.into_iter().map(|candidate| { let check = candidate.clone(); let change = candidate.clone(); view! {
                <label class="checkbox-label"><input type="checkbox" prop:checked=move || dependencies.get().contains(&check) on:change=move |event| { let checked = event_target_checked(&event); dependencies.update(|values| { values.retain(|value| value != &change); if checked { values.push(change.clone()); } }); pending.set(true); }/>{candidate}</label>
            } }).collect_view()}</div>
            <label>"Inputs"<span class="field-hint">"JSON object with string values"</span><textarea rows="4" spellcheck="false" prop:value=move || inputs.get() on:input=move |event| { inputs.set(event_target_value(&event)); pending.set(true); }></textarea></label>
            <div class="form-row"><Property label="Timeout" value=timeout pending/><Property label="Priority" value=priority pending kind="number"/></div>
            <p class="field-hint">"Durations accept ISO 8601 (PT1M) or numeric seconds (60)."</p>
            <details class="advanced"><summary>"Retries & compensation"</summary><div class="form-row"><Property label="Max attempts" value=attempts pending kind="number"/><Property label="Multiplier" value=multiplier pending kind="number"/></div><div class="form-row"><Property label="Initial delay" value=delay pending/><Property label="Max delay" value=max_delay pending/></div><Property label="Compensation handler (optional)" value=compensation pending/></details>
            <Show when=move || !error.get().is_empty()><p class="issue" role="alert">{move || error.get()}</p></Show>
            <div class="task-actions"><button class="primary" disabled=move || !pending.get() on:click=apply>"Apply changes"</button><button class="text-button" disabled=move || !pending.get() on:click=move |_| { pending.set(false); selected.set(None); }>"Discard"</button></div>
            <button class="delete-button" on:click=move |_| { draft.update(|draft| { let id = draft.definition.tasks[index].id.clone(); draft.definition.remove_task(index); draft.positions.remove(&id); }); selected.set(None); pending.set(false); validated.set(None); notice.set("Task removed and its dependencies disconnected.".into()); }>"Remove task"</button>
        </fieldset>
    }
}
