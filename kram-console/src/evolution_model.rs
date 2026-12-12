use crate::model::Definition;
use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum PublicationMode {
    #[default]
    KeepExisting,
    MigrateAll,
}

impl PublicationMode {
    pub fn value(self) -> &'static str {
        match self {
            Self::KeepExisting => "KEEP_EXISTING",
            Self::MigrateAll => "MIGRATE_ALL",
        }
    }
}

#[derive(Clone, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MigrationPreview {
    pub definition_name: String,
    pub from_revision: i32,
    pub to_revision: i32,
    pub migration: Option<Value>,
    pub instance_count: usize,
    pub migratable: bool,
    pub blockers: Vec<String>,
    pub instances: Vec<InstanceImpact>,
}

#[derive(Clone, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct InstanceImpact {
    pub workflow_id: String,
    pub version: i64,
    pub status: String,
    pub resulting_status: Option<String>,
    pub tasks: Vec<TaskImpact>,
    pub blockers: Vec<String>,
    pub from_revision: i32,
    pub to_revision: i32,
    pub applied_revisions: Vec<i32>,
}

#[derive(Clone, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TaskImpact {
    pub source: Option<String>,
    pub target: Option<String>,
    pub before: Option<String>,
    pub after: Option<String>,
    pub action: String,
    pub lease_revoked: bool,
}

#[derive(Clone, Debug)]
pub struct ReviewedPublication {
    pub epoch: u64,
    pub definition: Definition,
    pub mode: PublicationMode,
    pub requested_mapping: Option<Value>,
    pub preview: MigrationPreview,
}

impl ReviewedPublication {
    pub fn matches(
        &self,
        definition: &Definition,
        mode: PublicationMode,
        mapping: &Option<Value>,
        epoch: u64,
    ) -> bool {
        self.epoch == epoch
            && self.definition == *definition
            && self.mode == mode
            && self.requested_mapping == *mapping
    }

    pub fn can_publish(
        &self,
        definition: &Definition,
        mode: PublicationMode,
        mapping: &Option<Value>,
        epoch: u64,
    ) -> bool {
        self.matches(definition, mode, mapping, epoch)
            && self.preview.definition_name == definition.name
            && self.preview.to_revision == definition.revision
            && self.preview.from_revision.checked_add(1) == Some(definition.revision)
            && self.preview.migratable
            && self.preview.blockers.is_empty()
            && self
                .preview
                .instances
                .iter()
                .all(|instance| instance.blockers.is_empty())
            && self
                .preview
                .migration
                .as_ref()
                .is_some_and(Value::is_object)
    }

    /// Publish exactly the reviewed server mapping, including suggested resets/removals.
    pub fn body(&self) -> Value {
        serde_json::json!({"definition": self.definition, "migration": self.preview.migration, "mode": self.mode})
    }
}

pub fn parse_mapping(text: &str) -> Result<Option<Value>, String> {
    if text.trim().is_empty() {
        return Ok(None);
    }
    let mapping: Value =
        serde_json::from_str(text).map_err(|error| format!("Invalid migration JSON: {error}"))?;
    if !mapping.is_object() {
        return Err(
            "A migration override must be a JSON object with nodes and optional resumeAt.".into(),
        );
    }
    Ok(Some(mapping))
}

#[cfg(test)]
mod tests {
    use super::*;
    fn reviewed() -> ReviewedPublication {
        let mut definition =
            Definition::import(include_str!("../../examples/diamond.json")).unwrap();
        definition.revision = 2;
        let preview = MigrationPreview {
            definition_name: definition.name.clone(),
            from_revision: 1,
            to_revision: 2,
            migration: Some(
                serde_json::json!({"nodes": {"validate": {"target":"validate", "reset": true}}, "resumeAt":null}),
            ),
            instance_count: 0,
            migratable: true,
            blockers: vec![],
            instances: vec![],
        };
        ReviewedPublication {
            epoch: 0,
            definition,
            mode: PublicationMode::default(),
            requested_mapping: None,
            preview,
        }
    }
    #[test]
    fn default_publication_keeps_existing_and_uses_reviewed_mapping() {
        let review = reviewed();
        assert!(review.can_publish(&review.definition, PublicationMode::KeepExisting, &None, 0));
        assert_eq!(review.body()["mode"], "KEEP_EXISTING");
        assert_eq!(
            review.body()["migration"],
            review.preview.migration.clone().unwrap()
        );
    }
    #[test]
    fn edits_mode_changes_and_mapping_changes_require_new_preview() {
        let review = reviewed();
        let mut changed = review.definition.clone();
        changed.tasks[0].priority += 1;
        assert!(!review.can_publish(&changed, review.mode, &None, 0));
        assert!(!review.can_publish(&review.definition, PublicationMode::MigrateAll, &None, 0));
        assert!(!review.can_publish(
            &review.definition,
            review.mode,
            &Some(serde_json::json!({"nodes": {}})),
            0
        ));
        assert!(!review.can_publish(&review.definition, review.mode, &None, 1));
    }
    #[test]
    fn blocked_or_mismatched_preview_cannot_be_published() {
        let mut review = reviewed();
        review.preview.blockers.push("Mapping invalid".into());
        assert!(!review.can_publish(&review.definition, review.mode, &None, 0));
        review.preview.blockers.clear();
        review.preview.from_revision = 2;
        assert!(!review.can_publish(&review.definition, review.mode, &None, 0));
        review.preview.from_revision = 1;
        review.preview.migration = None;
        assert!(!review.can_publish(&review.definition, review.mode, &None, 0));
    }
    #[test]
    fn malformed_or_scalar_override_is_not_a_reviewable_mapping() {
        assert_eq!(parse_mapping(" ").unwrap(), None);
        assert!(parse_mapping("[]").is_err());
        assert!(parse_mapping("null").is_err());
        assert!(parse_mapping("{ broken }").is_err());
    }
}
