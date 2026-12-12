use crate::app::EditorContext;
use crate::model::{Point, RouteEdge};
use leptos::prelude::*;

fn edit(editor: EditorContext, change: impl FnOnce(&mut crate::model::RoutedGraph)) {
    editor.draft.update(|draft| {
        if let Some(graph) = &mut draft.definition.graph {
            change(graph);
        }
    });
    editor.validated.set(None);
}

#[component]
fn NodeChoice(
    editor: EditorContext,
    label: &'static str,
    value: Signal<String>,
    on_change: Callback<String>,
) -> impl IntoView {
    view! {
        <label>{label}<select prop:value=move || value.get() on:change=move |event| on_change.run(event_target_value(&event))>
            <option value="">"Choose a task"</option>
            {move || editor.draft.get().definition.tasks.into_iter().map(|task| view! { <option value=task.id.clone()>{task.id.clone()}</option> }).collect_view()}
        </select></label>
    }
}

#[component]
pub fn RoutingEditor() -> impl IntoView {
    let editor = use_context::<EditorContext>().expect("editor context");
    view! {
        <details class="json-panel routing-panel">
            <summary>"Graph routing"<span>{move || if editor.draft.get().definition.graph.is_some() { "Named outcomes · forks and joins · bounded loops" } else { "Dependency DAG" }}</span></summary>
            <fieldset class="json-content task-form" disabled=move || editor.busy.get() || editor.pending.get()>
                <Show when=move || editor.draft.get().definition.graph.is_none()>
                    <p class="form-description">"Dependency tasks wait for all prerequisites. Convert to routed execution to add named outcomes and loops. Existing links become default routes; review entry, sink, and matching joins before validation."</p>
                    <button class="secondary" on:click=move |_| {
                        editor.selected.set(None);
                        editor.draft.update(|draft| { draft.definition.enable_routing(); draft.arrange(); });
                        editor.validated.set(None);
                        editor.notice.set("Converted dependency links to default routes. Review the entry, sink, and fork/join pairs, then validate.".into());
                    }>"Convert to routed graph"</button>
                </Show>
                <Show when=move || editor.draft.get().definition.graph.is_some()>
                    <div class="form-row">
                        <NodeChoice editor label="Entry task" value=Signal::derive(move || editor.draft.get().definition.graph.map(|graph| graph.entry).unwrap_or_default()) on_change=Callback::new(move |value| edit(editor, |graph| graph.entry = value))/>
                        <NodeChoice editor label="Sink task" value=Signal::derive(move || editor.draft.get().definition.graph.map(|graph| graph.sink).unwrap_or_default()) on_change=Callback::new(move |value| edit(editor, |graph| graph.sink = value))/>
                    </div>
                    <label>"Maximum successful visits"<input type="number" min="1" prop:value=move || editor.draft.get().definition.graph.map(|graph| graph.max_visits).unwrap_or(10000) on:input=move |event| edit(editor, |graph| graph.max_visits = event_target_value(&event).parse().unwrap_or(0))/></label>
                    <p class="field-hint">"The sink has no outgoing routes. Every task must be reachable from the entry and have a path to the sink. Repeated visits consume this bound."</p>
                    <h3>"Outcome routes"</h3>
                    <For each={move || (0..editor.draft.get().definition.graph.map_or(0, |graph| graph.edges.len())).collect::<Vec<_>>()} key=|index| *index children=move |index| view! { <EdgeRow editor index/> }/>
                    <button class="small-button" on:click=move |_| {
                        let state = editor.draft.get_untracked();
                        let from = state.definition.tasks.first().map(|task| task.id.clone()).unwrap_or_default();
                        let to = state.definition.tasks.get(1).map(|task| task.id.clone()).unwrap_or_else(|| from.clone());
                        edit(editor, |graph| graph.edges.push(RouteEdge::new(from, "default".into(), to)));
                    }>"＋ Add outcome route"</button>
                    <h3>"Fork / join pairs"</h3>
                    <p class="field-hint">"Several destinations for the same task and outcome create a fork. Declare the matching join so every branch returns before the next iteration."</p>
                    <For each={move || (0..editor.draft.get().definition.graph.map_or(0, |graph| graph.fork_joins.len())).collect::<Vec<_>>()} key=|index| *index children=move |index| view! { <JoinRow editor index/> }/>
                    <button class="small-button" on:click=move |_| {
                        let state = editor.draft.get_untracked();
                        if let Some(graph) = state.definition.graph {
                            if let Some(fork) = state.definition.tasks.iter().find(|task| !graph.fork_joins.contains_key(&task.id) && task.id != graph.sink) {
                                let fork = fork.id.clone(); let join = graph.sink;
                                edit(editor, |graph| { graph.fork_joins.insert(fork, join); });
                            } else { editor.notice.set("Add another task before adding a fork/join pair.".into()); }
                        }
                    }>"＋ Add fork / join"</button>
                    <details class="advanced"><summary>"Convert execution model"</summary><p class="form-description">"Only acyclic default routes can become dependency joins. Named outcomes and loops must stay routed."</p><button class="secondary" on:click=move |_| {
                        let mut next = editor.draft.get_untracked();
                        match next.definition.use_dependencies() {
                            Ok(()) => { editor.selected.set(None); next.arrange(); editor.draft.set(next); editor.validated.set(None); editor.notice.set("Converted default routes to dependency joins. Validate the definition before publication.".into()); },
                            Err(error) => editor.notice.set(error),
                        }
                    }>"Convert to dependency DAG"</button></details>
                </Show>
            </fieldset>
        </details>
    }
}

#[component]
fn EdgeRow(editor: EditorContext, index: usize) -> impl IntoView {
    let edge = Signal::derive(move || {
        editor
            .draft
            .get()
            .definition
            .graph
            .and_then(|graph| graph.edges.get(index).cloned())
    });
    view! {
        <div class="route-row">
            <NodeChoice editor label="From task" value=Signal::derive(move || edge.get().map(|edge| edge.from).unwrap_or_default()) on_change=Callback::new(move |value| edit(editor, |graph| { if let Some(edge) = graph.edges.get_mut(index) { edge.from = value; } }))/>
            <label>"Outcome"<input aria-label=format!("Outcome for route {}", index + 1) prop:value=move || edge.get().map(|edge| edge.outcome).unwrap_or_default() on:input=move |event| edit(editor, |graph| { if let Some(edge) = graph.edges.get_mut(index) { edge.outcome = event_target_value(&event); } })/></label>
            <NodeChoice editor label="To task" value=Signal::derive(move || edge.get().map(|edge| edge.to).unwrap_or_default()) on_change=Callback::new(move |value| edit(editor, |graph| { if let Some(edge) = graph.edges.get_mut(index) { edge.to = value; } }))/>
            <button class="delete-button" aria-label=format!("Remove route {}", index + 1) on:click=move |_| edit(editor, |graph| { if index < graph.edges.len() { graph.edges.remove(index); } })>"Remove route"</button>
        </div>
    }
}

#[component]
fn JoinRow(editor: EditorContext, index: usize) -> impl IntoView {
    let pair = Signal::derive(move || {
        editor
            .draft
            .get()
            .definition
            .graph
            .and_then(|graph| graph.fork_joins.into_iter().nth(index))
    });
    view! {
        <div class="route-row join-row">
            <NodeChoice editor label="Fork task" value=Signal::derive(move || pair.get().map(|pair| pair.0).unwrap_or_default()) on_change=Callback::new(move |value: String| {
                if let Some((previous, join)) = pair.get_untracked() {
                    let duplicate = editor.draft.get_untracked().definition.graph.is_some_and(|graph| graph.fork_joins.contains_key(&value) && previous != value);
                    if duplicate { editor.notice.set("That fork already has a matching join. Edit its existing pair.".into()); return; }
                    edit(editor, |graph| { graph.fork_joins.remove(&previous); graph.fork_joins.insert(value, join); });
                }
            })/>
            <NodeChoice editor label="Join task" value=Signal::derive(move || pair.get().map(|pair| pair.1).unwrap_or_default()) on_change=Callback::new(move |value| { if let Some((fork, _)) = pair.get_untracked() { edit(editor, |graph| { graph.fork_joins.insert(fork, value); }); } })/>
            <button class="delete-button" aria-label=format!("Remove fork/join pair {}", index + 1) on:click=move |_| { if let Some((fork, _)) = pair.get_untracked() { edit(editor, |graph| { graph.fork_joins.remove(&fork); }); } }>"Remove pair"</button>
        </div>
    }
}

/// SVG routes leave room for outcome labels and distinguish revisits from forward flow.
pub fn route_geometry(from: Point, to: Point, self_loop: bool, lane: usize) -> (String, Point) {
    let offset = 25.0 + (lane % 4) as f64 * 18.0;
    if self_loop {
        let y = from.y - 48.0 - offset;
        (
            format!(
                "M {} {} C {} {}, {} {}, {} {}",
                from.x + 140.0,
                from.y,
                from.x + 200.0,
                y,
                from.x - 20.0,
                y,
                from.x + 40.0,
                from.y - 4.0
            ),
            Point {
                x: from.x + 91.0,
                y: y + 15.0,
            },
        )
    } else if to.x <= from.x {
        let y = from.y.min(to.y) - offset;
        (
            format!(
                "M {} {} C {} {}, {} {}, {} {}",
                from.x + 91.0,
                from.y,
                from.x + 91.0,
                y,
                to.x + 91.0,
                y,
                to.x + 91.0,
                to.y - 4.0
            ),
            Point {
                x: (from.x + to.x) / 2.0 + 91.0,
                y: y + 5.0,
            },
        )
    } else {
        let start = from.x + 182.0;
        let end = to.x - 4.0;
        let middle = (start + end) / 2.0;
        (
            format!(
                "M {} {} C {} {}, {} {}, {} {}",
                start,
                from.y + 39.0,
                middle,
                from.y + 39.0,
                middle,
                to.y + 39.0,
                end,
                to.y + 39.0
            ),
            Point {
                x: middle,
                y: (from.y + to.y) / 2.0 + 30.0,
            },
        )
    }
}
