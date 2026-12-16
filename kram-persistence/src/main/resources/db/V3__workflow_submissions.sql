CREATE TABLE kram_submissions (
 actor_kind text NOT NULL, actor_id text NOT NULL, request_key text NOT NULL,
 workflow_id uuid NOT NULL REFERENCES kram_workflows(id) DEFERRABLE INITIALLY DEFERRED,
 submitted_revision integer NOT NULL CHECK (submitted_revision > 0),
 PRIMARY KEY (actor_kind, actor_id, request_key)
);
