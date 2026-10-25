CREATE TABLE IF NOT EXISTS kram_definitions (
 name text PRIMARY KEY, revision integer NOT NULL CHECK(revision > 0), data jsonb NOT NULL
);
CREATE TABLE IF NOT EXISTS kram_definition_revisions (
 name text NOT NULL REFERENCES kram_definitions(name), revision integer NOT NULL,
 data jsonb NOT NULL, PRIMARY KEY(name,revision)
);
CREATE TABLE IF NOT EXISTS kram_workflows (
 id uuid PRIMARY KEY, name text NOT NULL REFERENCES kram_definitions(name),
 revision integer NOT NULL, version bigint NOT NULL CHECK(version >= 0), status text NOT NULL,
 data jsonb NOT NULL
);
CREATE INDEX IF NOT EXISTS kram_workflows_active ON kram_workflows(id)
 WHERE status IN ('CREATED','RUNNING','COMPENSATING');
CREATE TABLE IF NOT EXISTS kram_workflow_events (
 workflow_id uuid NOT NULL REFERENCES kram_workflows(id), sequence bigint NOT NULL,
 at timestamptz NOT NULL, action text NOT NULL, actor_id text NOT NULL, data jsonb NOT NULL,
 canonical_data text NOT NULL, previous_hash text NOT NULL, event_hash text NOT NULL,
 PRIMARY KEY(workflow_id,sequence)
);
CREATE INDEX IF NOT EXISTS kram_events_action ON kram_workflow_events(action,at);
CREATE TABLE IF NOT EXISTS kram_outbox (
 id uuid PRIMARY KEY, workflow_id uuid NOT NULL REFERENCES kram_workflows(id),
 data jsonb NOT NULL, available_at timestamptz NOT NULL, attempts integer NOT NULL DEFAULT 0,
 token uuid, expires_at timestamptz, last_error text
);
CREATE INDEX IF NOT EXISTS kram_outbox_due ON kram_outbox(available_at);
CREATE TABLE IF NOT EXISTS kram_workers (
 id text PRIMARY KEY, generation bigint NOT NULL, expires_at timestamptz NOT NULL, data jsonb NOT NULL
);
CREATE TABLE IF NOT EXISTS kram_schedules (
 id uuid PRIMARY KEY, version bigint NOT NULL, enabled boolean NOT NULL,
 next_at timestamptz NOT NULL, data jsonb NOT NULL
);
CREATE INDEX IF NOT EXISTS kram_schedules_due ON kram_schedules(next_at) WHERE enabled;
