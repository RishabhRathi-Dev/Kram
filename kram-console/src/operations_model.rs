use crate::evolution_model::MigrationPreview;
use crate::model::Task;
use serde::{Deserialize, Serialize};
use serde_json::Value;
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
