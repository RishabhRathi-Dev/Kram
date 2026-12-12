use serde::{Deserialize, Serialize};
use serde_json::{Number, Value};
use std::collections::{BTreeMap, BTreeSet, VecDeque};

/// Keep duration representation lossless: the API accepts ISO strings and seconds.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(untagged)]
pub enum DurationValue {
    Iso(String),
    Seconds(Number),
}

impl DurationValue {
    pub fn text(&self) -> String {
        match self {
            Self::Iso(value) => value.clone(),
            Self::Seconds(value) => value.to_string(),
        }
    }

    pub fn from_text(value: &str) -> Self {
        serde_json::from_str::<Number>(value.trim())
            .map(Self::Seconds)
            .unwrap_or_else(|_| Self::Iso(value.trim().into()))
    }
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RetryPolicy {
    pub max_attempts: i32,
    pub initial_delay: DurationValue,
    pub multiplier: Number,
    pub max_delay: DurationValue,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Task {
    pub id: String,
    #[serde(rename = "type")]
    pub handler: String,
    pub dependencies: Vec<String>,
    pub input: BTreeMap<String, String>,
    pub timeout: DurationValue,
    pub retry_policy: RetryPolicy,
    #[serde(default)]
    pub priority: i32,
    pub kind: String,
    pub compensation_type: Option<String>,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

impl Task {
    pub fn new(id: String) -> Self {
        Self {
            id,
            handler: "echo".into(),
            dependencies: vec![],
            input: BTreeMap::new(),
            timeout: DurationValue::Iso("PT1M".into()),
            retry_policy: RetryPolicy {
                max_attempts: 3,
                initial_delay: DurationValue::Iso("PT1S".into()),
                multiplier: Number::from(2),
                max_delay: DurationValue::Iso("PT30S".into()),
                extra: BTreeMap::new(),
            },
            priority: 0,
            kind: "machine".into(),
            compensation_type: None,
            extra: BTreeMap::new(),
        }
    }
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Definition {
    pub name: String,
    pub tasks: Vec<Task>,
    pub concurrency_limit: i32,
    pub revision: i32,
    #[serde(default)]
    pub graph: Option<RoutedGraph>,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

impl Definition {
    pub fn import(json: &str) -> Result<Self, String> {
        let definition: Self = serde_json::from_str(json)
            .map_err(|error| format!("Could not import definition: {error}"))?;
        Ok(definition)
    }

    pub fn rename_task(&mut self, index: usize, mut task: Task) -> Result<(), String> {
        if task.id.trim().is_empty() {
            return Err("Task ID is required.".into());
        }
        if self
            .tasks
            .iter()
            .enumerate()
            .any(|(i, other)| i != index && other.id == task.id)
        {
            return Err("Another task already uses this ID.".into());
        }
        let old = self.tasks[index].id.clone();
        for dependency in &mut task.dependencies {
            if *dependency == old {
                *dependency = task.id.clone();
            }
        }
        for other in &mut self.tasks {
            for dependency in &mut other.dependencies {
                if *dependency == old {
                    *dependency = task.id.clone();
                }
            }
        }
        if let Some(graph) = &mut self.graph {
            graph.rename_node(&old, &task.id);
            task.dependencies.clear();
        }
        self.tasks[index] = task;
        Ok(())
    }

    pub fn remove_task(&mut self, index: usize) {
        let removed = self.tasks.remove(index);
        for task in &mut self.tasks {
            task.dependencies.retain(|id| *id != removed.id);
        }
        if let Some(graph) = &mut self.graph {
            graph.remove_node(&removed.id);
        }
    }

    /// Conversion is explicit: the editor keeps all dependency links as default routes.
    pub fn enable_routing(&mut self) {
        if self.graph.is_some() {
            return;
        }
        let edges = self
            .tasks
            .iter()
            .flat_map(|task| {
                task.dependencies
                    .iter()
                    .map(|from| RouteEdge::new(from.clone(), "default".into(), task.id.clone()))
            })
            .collect::<Vec<_>>();
        let entry = self
            .tasks
            .iter()
            .find(|task| task.dependencies.is_empty())
            .map(|task| task.id.clone())
            .unwrap_or_default();
        let sink = self
            .tasks
            .iter()
            .find(|task| !edges.iter().any(|edge| edge.from == task.id))
            .map(|task| task.id.clone())
            .unwrap_or_default();
        for task in &mut self.tasks {
            task.dependencies.clear();
        }
        self.graph = Some(RoutedGraph {
            entry,
            sink,
            edges,
            fork_joins: BTreeMap::new(),
            max_visits: 10_000,
            extra: BTreeMap::new(),
        });
    }

    /// Named routes or loops cannot be represented by dependency joins without loss.
    pub fn use_dependencies(&mut self) -> Result<(), String> {
        let Some(graph) = &self.graph else {
            return Ok(());
        };
        if graph.edges.iter().any(|edge| edge.outcome != "default") {
            return Err("Named outcomes cannot become dependency joins. Keep routed execution or change the routes explicitly first.".into());
        }
        let mut resolved = BTreeSet::new();
        for _ in 0..self.tasks.len() {
            for task in &self.tasks {
                if graph
                    .edges
                    .iter()
                    .filter(|edge| edge.to == task.id)
                    .all(|edge| resolved.contains(&edge.from))
                {
                    resolved.insert(task.id.clone());
                }
            }
        }
        if resolved.len() != self.tasks.len() {
            return Err("Loops cannot become dependency joins. Remove the loop explicitly before converting.".into());
        }
        for task in &mut self.tasks {
            task.dependencies = graph
                .edges
                .iter()
                .filter(|edge| edge.to == task.id)
                .map(|edge| edge.from.clone())
                .collect::<BTreeSet<_>>()
                .into_iter()
                .collect();
        }
        self.graph = None;
        Ok(())
    }
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct RouteEdge {
    pub from: String,
    pub outcome: String,
    pub to: String,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

impl RouteEdge {
    pub fn new(from: String, outcome: String, to: String) -> Self {
        Self {
            from,
            outcome,
            to,
            extra: BTreeMap::new(),
        }
    }
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RoutedGraph {
    pub entry: String,
    pub sink: String,
    pub edges: Vec<RouteEdge>,
    pub fork_joins: BTreeMap<String, String>,
    pub max_visits: i64,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

impl RoutedGraph {
    fn rename_node(&mut self, old: &str, new: &str) {
        if self.entry == old {
            self.entry = new.into();
        }
        if self.sink == old {
            self.sink = new.into();
        }
        for edge in &mut self.edges {
            if edge.from == old {
                edge.from = new.into();
            }
            if edge.to == old {
                edge.to = new.into();
            }
        }
        if let Some(join) = self.fork_joins.remove(old) {
            self.fork_joins.insert(new.into(), join);
        }
        for join in self.fork_joins.values_mut() {
            if join == old {
                *join = new.into();
            }
        }
    }

    fn remove_node(&mut self, id: &str) {
        if self.entry == id {
            self.entry.clear();
        }
        if self.sink == id {
            self.sink.clear();
        }
        self.edges.retain(|edge| edge.from != id && edge.to != id);
        self.fork_joins
            .retain(|fork, join| fork != id && join != id);
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
pub struct Point {
    pub x: f64,
    pub y: f64,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Draft {
    pub definition: Definition,
    pub positions: BTreeMap<String, Point>,
    pub zoom: f64,
    pub pan: Point,
}

impl Draft {
    pub fn new(definition: Definition) -> Self {
        let mut draft = Self {
            definition,
            positions: BTreeMap::new(),
            zoom: 1.0,
            pan: Point { x: 0.0, y: 0.0 },
        };
        draft.arrange();
        draft
    }

    pub fn arrange(&mut self) {
        let mut levels: BTreeMap<String, usize> = BTreeMap::new();
        if let Some(graph) = &self.definition.graph {
            let mut pending = VecDeque::from([(graph.entry.clone(), 0usize)]);
            while let Some((node, level)) = pending.pop_front() {
                if levels.contains_key(&node) {
                    continue;
                }
                levels.insert(node.clone(), level);
                for edge in graph.edges.iter().filter(|edge| edge.from == node) {
                    pending.push_back((edge.to.clone(), level + 1));
                }
            }
        }
        // Bounded even for a draft containing a cycle; the server validates semantics.
        for _ in 0..if self.definition.graph.is_none() {
            self.definition.tasks.len()
        } else {
            0
        } {
            for task in &self.definition.tasks {
                if !levels.contains_key(&task.id)
                    && task.dependencies.iter().all(|id| levels.contains_key(id))
                {
                    let level = task
                        .dependencies
                        .iter()
                        .filter_map(|id| levels.get(id))
                        .max()
                        .map_or(0, |level| level + 1);
                    levels.insert(task.id.clone(), level);
                }
            }
        }
        self.positions.clear();
        let mut rows: BTreeMap<usize, usize> = BTreeMap::new();
        for task in &self.definition.tasks {
            let level = *levels.get(&task.id).unwrap_or(&0);
            let row = rows.entry(level).or_default();
            self.positions.insert(
                task.id.clone(),
                Point {
                    x: 52.0 + level as f64 * 245.0,
                    y: 100.0 + *row as f64 * 130.0,
                },
            );
            *row += 1;
        }
        self.zoom = 1.0;
        self.pan = Point { x: 0.0, y: 0.0 };
    }
}

#[derive(Clone, Debug, Default, Deserialize)]
pub struct Validation {
    pub valid: bool,
    pub issues: Vec<Issue>,
}

#[derive(Clone, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Issue {
    pub path: String,
    pub message: String,
    pub task_id: Option<String>,
}

#[cfg(test)]
mod tests {
    use super::*;
    const DIAMOND: &str = include_str!("../../examples/diamond.json");

    #[test]
    fn fixture_round_trip_preserves_all_workflow_semantics() {
        let original: Value = serde_json::from_str(DIAMOND).unwrap();
        let definition = Definition::import(DIAMOND).unwrap();
        assert_eq!(serde_json::to_value(definition).unwrap(), original);
    }

    #[test]
    fn numeric_durations_and_unknown_fields_survive_round_trip() {
        let mut value: Value = serde_json::from_str(DIAMOND).unwrap();
        value["tasks"][0]["timeout"] = serde_json::json!(0.125);
        value["tasks"][1]["retryPolicy"]["initialDelay"] = serde_json::json!(2);
        value["futureMetadata"] = serde_json::json!({"retain": true});
        let definition = Definition::import(&value.to_string()).unwrap();
        assert_eq!(serde_json::to_value(definition).unwrap(), value);
    }

    #[test]
    fn fractional_seconds_keep_nanosecond_precision() {
        let json = DIAMOND.replace("\"PT1M\"", "123456789.123456789");
        let definition = Definition::import(&json).unwrap();
        assert_eq!(definition.tasks[0].timeout.text(), "123456789.123456789");
        assert_eq!(
            serde_json::to_value(definition).unwrap(),
            serde_json::from_str::<Value>(&json).unwrap()
        );
    }

    #[test]
    fn omitted_priority_defaults_to_api_zero() {
        let mut value: Value = serde_json::from_str(DIAMOND).unwrap();
        value["tasks"][0]
            .as_object_mut()
            .unwrap()
            .remove("priority");
        assert_eq!(
            Definition::import(&value.to_string()).unwrap().tasks[0].priority,
            0
        );
    }

    #[test]
    fn layout_and_credentials_do_not_enter_definition_exports() {
        let definition = Definition::import(DIAMOND).unwrap();
        let mut draft = Draft::new(definition.clone());
        draft
            .positions
            .insert("a".into(), Point { x: 999.0, y: 888.0 });
        draft.zoom = 2.0;
        assert_eq!(draft.definition, definition);
        let stored = serde_json::to_string(&draft).unwrap();
        assert!(!stored.contains("token"));
        assert!(
            !serde_json::to_string(&draft.definition)
                .unwrap()
                .contains("positions")
        );
    }

    #[test]
    fn rename_updates_dependencies_and_delete_disconnects_them() {
        let mut definition = Definition::import(DIAMOND).unwrap();
        let mut task = definition.tasks[0].clone();
        task.id = "renamed".into();
        definition.rename_task(0, task).unwrap();
        assert_eq!(definition.tasks[1].dependencies, vec!["renamed"]);
        definition.remove_task(0);
        assert!(definition.tasks[0].dependencies.is_empty());
    }

    #[test]
    fn routed_graph_round_trip_preserves_loops_outcomes_and_joins() {
        let input = include_str!("../../examples/parallel-loop.json");
        let definition = Definition::import(input).unwrap();
        assert_eq!(
            serde_json::to_value(&definition).unwrap(),
            serde_json::from_str::<Value>(input).unwrap()
        );
        let draft = Draft::new(definition);
        assert_eq!(draft.positions.len(), 5);
        assert!(draft.positions["finish"].x > draft.positions["fork"].x);
    }

    #[test]
    fn rename_routed_nodes_updates_endpoints_edges_and_join_references() {
        let mut definition =
            Definition::import(include_str!("../../examples/parallel-loop.json")).unwrap();
        let mut task = definition.tasks[0].clone();
        task.id = "begin".into();
        definition.rename_task(0, task).unwrap();
        let graph = definition.graph.as_ref().unwrap();
        assert_eq!(graph.entry, "begin");
        assert_eq!(graph.fork_joins["begin"], "review");
        assert!(
            graph
                .edges
                .iter()
                .all(|edge| edge.from != "fork" && edge.to != "fork")
        );
        let mut task = definition.tasks[3].clone();
        task.id = "decision".into();
        definition.rename_task(3, task).unwrap();
        assert_eq!(
            definition.graph.as_ref().unwrap().fork_joins["begin"],
            "decision"
        );
    }

    #[test]
    fn removing_routed_node_clears_references_without_choosing_new_endpoints() {
        let mut definition =
            Definition::import(include_str!("../../examples/parallel-loop.json")).unwrap();
        definition.remove_task(0);
        let graph = definition.graph.unwrap();
        assert_eq!(graph.entry, "");
        assert!(graph.fork_joins.is_empty());
        assert!(
            graph
                .edges
                .iter()
                .all(|edge| edge.from != "fork" && edge.to != "fork")
        );
    }

    #[test]
    fn dependency_conversion_retains_links_and_refuses_outcome_or_loop_loss() {
        let mut definition = Definition::import(DIAMOND).unwrap();
        let original = definition.clone();
        definition.enable_routing();
        assert!(
            definition
                .tasks
                .iter()
                .all(|task| task.dependencies.is_empty())
        );
        assert_eq!(definition.graph.as_ref().unwrap().edges.len(), 4);
        definition.use_dependencies().unwrap();
        assert_eq!(definition, original);
        let mut routed =
            Definition::import(include_str!("../../examples/parallel-loop.json")).unwrap();
        let original = routed.clone();
        assert!(routed.use_dependencies().is_err());
        assert_eq!(routed, original);
        for edge in &mut routed.graph.as_mut().unwrap().edges {
            edge.outcome = "default".into();
        }
        assert!(routed.use_dependencies().unwrap_err().contains("Loops"));
    }
}
