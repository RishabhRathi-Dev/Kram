use crate::evolution_model::MigrationPreview;
use crate::model::Task;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::collections::BTreeMap;

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WorkflowSummary {
    pub id: String,
    pub status: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub definition_version: i32,
    #[serde(default)]
    pub task_statuses: BTreeMap<String, String>,
}
impl WorkflowSummary {
    pub fn terminal(&self) -> bool {
        matches!(
            self.status.as_str(),
            "COMPLETED" | "FAILED" | "CANCELLED" | "COMPENSATED" | "COMPENSATION_FAILED"
        )
    }
}

pub const RUN_PAGE_SIZE: usize = 50;

#[derive(Default)]
pub struct RunList {
    pub definition: String,
    pub status: String,
    pub rows: Vec<WorkflowSummary>,
    pub next: Option<String>,
    pub generation: u64,
}

impl RunList {
    pub fn set_filters(&mut self, definition: String, status: String) {
        self.definition = definition;
        self.status = status;
        self.rows.clear();
        self.next = None;
        // Editing a filter and then reverting it still invalidates an in-flight page.
        self.generation = self.generation.wrapping_add(1);
    }

    pub fn apply_page(&mut self, page: Vec<WorkflowSummary>, append: bool) {
        self.next = page
            .last()
            .filter(|_| page.len() == RUN_PAGE_SIZE)
            .map(|run| run.id.clone());
        if !append {
            self.rows = page;
            return;
        }
        for run in page {
            if let Some(old) = self.rows.iter_mut().find(|old| old.id == run.id) {
                *old = run;
            } else {
                self.rows.push(run);
            }
        }
    }
}

#[derive(Clone, Debug, Deserialize, Serialize)]
pub struct Actor {
    pub kind: String,
    pub id: String,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AuditEvent {
    pub sequence: i64,
    pub at: String,
    pub actor: Actor,
    pub action: String,
    pub task_id: Option<String>,
    pub definition_version: i32,
    pub details: BTreeMap<String, String>,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Worker {
    pub id: String,
    pub kinds: Vec<String>,
    pub types: Vec<String>,
    pub expires_at: String,
    pub generation: i64,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Schedule {
    pub id: String,
    pub definition_name: String,
    pub cron: Option<String>,
    pub zone: String,
    pub next_at: String,
    pub enabled: bool,
    pub actor: Actor,
    pub version: i64,
}

#[derive(Clone, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Lease {
    pub token: String,
    pub worker_id: String,
    pub expires_at: String,
}
#[derive(Clone, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Assignment {
    pub workflow_id: String,
    pub task: Task,
    pub attempt: i32,
    pub lease: Lease,
    pub execution_key: String,
}

pub fn lease_seconds(input: &str) -> Result<u64, &'static str> {
    input
        .parse::<u64>()
        .ok()
        .filter(|seconds| (1..=604800).contains(seconds))
        .ok_or("Lease duration must be 1–604800 seconds.")
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum HumanAction {
    Start,
    Heartbeat,
    Complete,
    Fail,
}

pub struct HumanResponse {
    pub outcome: String,
    pub output: String,
    pub failure: String,
}

impl Default for HumanResponse {
    fn default() -> Self {
        Self {
            outcome: "default".into(),
            output: "{}".into(),
            failure: String::new(),
        }
    }
}

impl HumanResponse {
    pub fn request(
        &self,
        action: HumanAction,
        token: &str,
        lease: &str,
    ) -> Result<(&'static str, Value), &'static str> {
        match action {
            HumanAction::Start => Ok(("start", json!({"token": token}))),
            HumanAction::Heartbeat => Ok((
                "heartbeat",
                json!({"token": token, "leaseSeconds": lease_seconds(lease)?}),
            )),
            HumanAction::Complete => {
                if self.outcome.trim().is_empty() {
                    return Err("Choose an explicit outcome before completing the task.");
                }
                let output = serde_json::from_str::<BTreeMap<String, String>>(&self.output)
                    .map_err(|_| "Output must be a JSON object with string values.")?;
                Ok((
                    "complete",
                    json!({"token": token, "outcome": self.outcome, "output": output}),
                ))
            }
            HumanAction::Fail => {
                if self.failure.trim().is_empty() {
                    return Err("Enter a failure reason.");
                }
                Ok(("fail", json!({"token": token, "error": self.failure})))
            }
        }
    }
}

/// Only observations requested after a claim may invalidate its local receipt.
#[derive(Clone, Debug)]
pub struct ClaimObservation {
    pub workflow_id: String,
    pub task_id: String,
    pub revision: Option<i32>,
    pub minimum_generation: u64,
}
impl ClaimObservation {
    pub fn invalidated_by(&self, summary: &WorkflowSummary, generation: u64) -> bool {
        generation >= self.minimum_generation
            && (summary.id != self.workflow_id
                || self
                    .revision
                    .is_some_and(|revision| revision != summary.definition_version)
                || !summary
                    .task_statuses
                    .get(&self.task_id)
                    .is_some_and(|status| matches!(status.as_str(), "LEASED" | "RUNNING")))
    }
}

#[derive(Clone, Debug)]
pub struct ReviewedInstance {
    pub epoch: u64,
    pub workflow_id: String,
    pub target_input: i32,
    pub mapping: Option<Value>,
    pub preview: MigrationPreview,
}
impl ReviewedInstance {
    pub fn can_apply(
        &self,
        workflow_id: &str,
        target_input: i32,
        mapping: &Option<Value>,
        epoch: u64,
    ) -> bool {
        self.epoch == epoch
            && self.workflow_id == workflow_id
            && self.target_input == target_input
            && self.mapping == *mapping
            && self.preview.migratable
            && self.preview.to_revision > 0
            && self.preview.blockers.is_empty()
            && self.preview.instances.len() == 1
            && self.preview.instances[0].workflow_id == workflow_id
            && self.preview.instances[0].version >= 0
            && self.preview.instances[0].blockers.is_empty()
    }
    pub fn body(&self) -> Value {
        serde_json::json!({"targetRevision": self.preview.to_revision, "expectedVersion":self.preview.instances[0].version, "migration":self.preview.migration})
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn run(id: usize) -> WorkflowSummary {
        WorkflowSummary {
            id: id.to_string(),
            name: "example".into(),
            status: "RUNNING".into(),
            definition_version: 1,
            task_statuses: BTreeMap::new(),
        }
    }

    #[test]
    fn changing_or_reverting_run_filters_discards_rows_cursor_and_in_flight_pages() {
        let mut list = RunList::default();
        for (definition, status) in [
            ("example", ""),
            ("example", "RUNNING"),
            ("example", ""),
            ("", ""),
        ] {
            list.apply_page((1..=RUN_PAGE_SIZE).map(run).collect(), false);
            assert_eq!(list.next, Some(RUN_PAGE_SIZE.to_string()));
            let previous = list.generation;
            list.set_filters(definition.into(), status.into());
            assert!(list.rows.is_empty());
            assert!(list.next.is_none());
            assert_ne!(previous, list.generation);
        }
        assert_ne!(list.generation, RunList::default().generation);
    }

    #[test]
    fn paging_preserves_distinct_runs_and_refresh_replaces_them() {
        let mut list = RunList::default();
        list.apply_page((1..=RUN_PAGE_SIZE).map(run).collect(), false);
        let mut changed = run(RUN_PAGE_SIZE);
        changed.status = "COMPLETED".into();
        list.apply_page(vec![changed, run(RUN_PAGE_SIZE + 1)], true);
        assert_eq!(list.rows.len(), RUN_PAGE_SIZE + 1);
        assert_eq!(list.rows[RUN_PAGE_SIZE - 1].status, "COMPLETED");
        assert!(list.next.is_none());
        list.apply_page(vec![run(1)], false);
        assert_eq!(list.rows.len(), 1);
    }

    #[test]
    fn each_human_action_sends_only_its_own_fields() {
        let response = HumanResponse {
            outcome: "again".into(),
            output: r#"{"notes":"update case"}"#.into(),
            failure: "draft failure".into(),
        };
        let request = |kind| response.request(kind, "token-1", "300").unwrap();
        assert_eq!(
            request(HumanAction::Start),
            ("start", json!({"token":"token-1"}))
        );
        assert_eq!(
            request(HumanAction::Heartbeat),
            ("heartbeat", json!({"token":"token-1", "leaseSeconds":300}))
        );
        assert_eq!(
            request(HumanAction::Complete),
            (
                "complete",
                json!({"token":"token-1", "outcome":"again", "output":{"notes":"update case"}})
            )
        );
        assert_eq!(
            request(HumanAction::Fail),
            ("fail", json!({"token":"token-1", "error":"draft failure"}))
        );

        let next = HumanResponse::default();
        assert_eq!(
            next.request(HumanAction::Complete, "token-2", "").unwrap(),
            (
                "complete",
                json!({"token":"token-2", "outcome":"default", "output":{}})
            )
        );
        assert!(next.request(HumanAction::Fail, "token-2", "").is_err());
    }

    #[test]
    fn partial_response_allows_lease_renewal_and_validates_only_the_chosen_action() {
        let mut response = HumanResponse {
            output: "{".into(),
            ..HumanResponse::default()
        };
        assert!(response.request(HumanAction::Start, "token", "").is_ok());
        assert!(
            response
                .request(HumanAction::Complete, "token", "30")
                .is_err()
        );
        for seconds in ["1", "604800"] {
            assert!(
                response
                    .request(HumanAction::Heartbeat, "token", seconds)
                    .is_ok()
            );
        }
        for seconds in ["", "0", "604801"] {
            assert!(
                response
                    .request(HumanAction::Heartbeat, "token", seconds)
                    .is_err()
            );
        }
        response.failure = "cannot continue".into();
        assert!(response.request(HumanAction::Fail, "token", "").is_ok());
        response.output = r#"{"count":5}"#.into();
        assert!(
            response
                .request(HumanAction::Complete, "token", "")
                .is_err()
        );
        response.output = "{}".into();
        response.outcome = "   ".into();
        assert!(
            response
                .request(HumanAction::Complete, "token", "")
                .is_err()
        );
    }

    #[test]
    fn human_claim_ignores_old_reads_but_clears_on_migration_or_inactive_task() {
        let receipt = ClaimObservation {
            workflow_id: "run".into(),
            task_id: "review".into(),
            revision: Some(1),
            minimum_generation: 5,
        };
        let mut summary = WorkflowSummary {
            id: "run".into(),
            name: "example".into(),
            status: "RUNNING".into(),
            definition_version: 1,
            task_statuses: BTreeMap::from([("review".into(), "SCHEDULED".into())]),
        };
        assert!(
            !receipt.invalidated_by(&summary, 4),
            "A pre-claim response must not discard the new receipt"
        );
        summary
            .task_statuses
            .insert("review".into(), "LEASED".into());
        assert!(!receipt.invalidated_by(&summary, 5));
        summary
            .task_statuses
            .insert("review".into(), "RUNNING".into());
        assert!(!receipt.invalidated_by(&summary, 6));
        summary.definition_version = 2;
        assert!(
            receipt.invalidated_by(&summary, 7),
            "A migrated revision must invalidate the old receipt even if the node is active again"
        );
        summary.definition_version = 1;
        for status in ["SCHEDULED", "RETRYING", "CANCELLED", "SUCCESS"] {
            summary.task_statuses.insert("review".into(), status.into());
            assert!(receipt.invalidated_by(&summary, 8));
        }
        summary.task_statuses.clear();
        assert!(receipt.invalidated_by(&summary, 9));
    }
    #[test]
    fn migration_sends_reviewed_target_and_instance_version_preserving_saved_route() {
        let preview: MigrationPreview = serde_json::from_value(serde_json::json!({"definitionName":"example","fromRevision":1,"toRevision":3,"migration":null,"instanceCount":1,"migratable":true,"blockers":[],"instances":[{"workflowId":"run","version":7,"status":"RUNNING","resultingStatus":"RUNNING","tasks":[],"blockers":[],"fromRevision":1,"toRevision":3,"appliedRevisions":[2,3]}]})).unwrap();
        let reviewed = ReviewedInstance {
            epoch: 4,
            workflow_id: "run".into(),
            target_input: 0,
            mapping: None,
            preview,
        };
        assert!(reviewed.can_apply("run", 0, &None, 4));
        assert_eq!(
            reviewed.body(),
            serde_json::json!({"targetRevision":3,"expectedVersion":7,"migration":null})
        );
        assert!(!reviewed.can_apply("run", 0, &None, 5));
        assert!(!reviewed.can_apply("other", 0, &None, 4));
        assert!(!reviewed.can_apply("run", 2, &None, 4));
        assert!(!reviewed.can_apply("run", 0, &Some(serde_json::json!({"nodes":{}})), 4));
    }
    #[test]
    fn compensating_run_is_active_and_compensation_failure_is_terminal() {
        let mut summary = WorkflowSummary {
            id: "run".into(),
            status: "COMPENSATING".into(),
            name: "example".into(),
            definition_version: 1,
            task_statuses: BTreeMap::new(),
        };
        assert!(!summary.terminal());
        summary.status = "COMPENSATION_FAILED".into();
        assert!(summary.terminal());
    }

    #[test]
    fn migration_versions_are_not_rounded_through_javascript_numbers() {
        let preview: MigrationPreview = serde_json::from_str(r#"{"definitionName":"example","fromRevision":1,"toRevision":2,"migration":null,"instanceCount":1,"migratable":true,"blockers":[],"instances":[{"workflowId":"run","version":9007199254740993,"status":"RUNNING","resultingStatus":"RUNNING","tasks":[],"blockers":[],"fromRevision":1,"toRevision":2,"appliedRevisions":[2]}]}"#).unwrap();
        let reviewed = ReviewedInstance {
            epoch: 0,
            workflow_id: "run".into(),
            target_input: 2,
            mapping: None,
            preview,
        };
        assert!(reviewed.body().to_string().contains("9007199254740993"));
    }
}
