CREATE TABLE kram_drafts (
 id uuid PRIMARY KEY, version bigint NOT NULL CHECK(version >= 0),
 name text NOT NULL CHECK(length(btrim(name)) > 0), data jsonb NOT NULL
);
CREATE INDEX kram_definitions_catalog ON kram_definitions(name COLLATE "C");
