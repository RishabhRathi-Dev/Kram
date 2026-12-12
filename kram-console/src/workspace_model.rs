use crate::model::Draft;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ServerDraft {
    pub id: String,
    pub name: String,
    pub definition: Value,
    pub editor: Value,
    pub version: u64,
    pub updated_at: String,
}

impl ServerDraft {
    pub fn to_editor(&self) -> Result<Draft, String> {
        let definition = serde_json::from_value(self.definition.clone()).map_err(|error| {
            format!("This draft needs JSON repair before it can be edited: {error}")
        })?;
        let mut draft = Draft::new(definition);
        if let Some(value) = self.editor.get("positions") {
            draft.positions = serde_json::from_value(value.clone())
                .map_err(|_| "Invalid saved node positions")?;
        }
        if let Some(value) = self.editor.get("pan") {
            draft.pan =
                serde_json::from_value(value.clone()).map_err(|_| "Invalid saved viewport")?;
        }
        if let Some(value) = self.editor.get("zoom") {
            draft.zoom = value.as_f64().ok_or("Invalid saved zoom")?;
        }
        if !draft.zoom.is_finite() || draft.zoom <= 0.0 {
            return Err("Invalid saved zoom".into());
        }
        Ok(draft)
    }
}

pub fn draft_payload(draft: &Draft, name: &str, previous: Option<&ServerDraft>) -> Value {
    let mut editor = previous
        .and_then(|saved| saved.editor.as_object().cloned())
        .unwrap_or_default();
    editor.insert("positions".into(), json!(draft.positions));
    editor.insert("pan".into(), json!(draft.pan));
    editor.insert("zoom".into(), json!(draft.zoom));
    let mut body = json!({"name":name,"definition":draft.definition,"editor":editor});
    if let Some(previous) = previous {
        body["expectedVersion"] = json!(previous.version);
    }
    body
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::model::Definition;
    #[test]
    fn shared_draft_preserves_metadata_and_workflow_but_never_contains_session() {
        let draft = Draft::new(
            Definition::import(include_str!("../../examples/parallel-loop.json")).unwrap(),
        );
        let previous = ServerDraft {
            id: "id".into(),
            name: "review".into(),
            definition: json!(draft.definition),
            editor: json!({"custom":{"retained":true}}),
            version: 7,
            updated_at: "now".into(),
        };
        let payload = draft_payload(&draft, "review", Some(&previous));
        assert_eq!(payload["expectedVersion"], 7);
        assert_eq!(payload["editor"]["custom"]["retained"], true);
        assert!(payload["definition"].get("positions").is_none());
        assert!(payload.get("token").is_none());
        let saved = ServerDraft {
            editor: payload["editor"].clone(),
            ..previous
        };
        assert_eq!(
            serde_json::to_value(saved.to_editor().unwrap()).unwrap(),
            serde_json::to_value(draft).unwrap()
        );
    }
    #[test]
    fn malformed_draft_or_viewport_returns_a_repairable_error() {
        let saved = ServerDraft {
            id: "id".into(),
            name: "draft".into(),
            definition: json!({}),
            editor: json!({}),
            version: 0,
            updated_at: "now".into(),
        };
        assert!(saved.to_editor().is_err());
        let definition = Definition::import(include_str!("../../examples/diamond.json")).unwrap();
        assert!(
            ServerDraft {
                definition: json!(definition),
                editor: json!({"zoom":0}),
                ..saved
            }
            .to_editor()
            .is_err()
        );
    }
}
