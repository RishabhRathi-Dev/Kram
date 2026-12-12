use serde::{Deserialize, Serialize};
use serde_json::{Number, Value};
use std::collections::BTreeMap;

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
    pub graph: Option<Value>,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

impl Definition {
    pub fn import(json: &str) -> Result<Self, String> {
        let definition: Self = serde_json::from_str(json)
            .map_err(|error| format!("Could not import definition: {error}"))?;
        if definition.graph.is_some() {
            return Err("This editor supports dependency DAGs. Routed graphs with outcomes and loops are not yet editable; your current draft has been kept.".into());
        }
        Ok(definition)
    }

    pub fn rename_task(&mut self, index: usize, task: Task) -> Result<(), String> {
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
        for other in &mut self.tasks {
            for dependency in &mut other.dependencies {
                if *dependency == old {
                    *dependency = task.id.clone();
                }
            }
        }
        self.tasks[index] = task;
        Ok(())
    }

    pub fn remove_task(&mut self, index: usize) {
        let removed = self.tasks.remove(index);
        for task in &mut self.tasks {
            task.dependencies.retain(|id| *id != removed.id);
        }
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
        // Bounded even for a draft containing a cycle; the server validates semantics.
        for _ in 0..self.definition.tasks.len() {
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
    fn routed_graph_is_rejected_without_silent_loss() {
        assert!(
            Definition::import(include_str!("../../examples/parallel-loop.json"))
                .unwrap_err()
                .contains("Routed graphs")
        );
    }
}
