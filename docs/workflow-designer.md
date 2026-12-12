# Rust workflow designer handoff

Implementation status: the handoff has grown into the browser and desktop
administration workspace. See [delivery and verification status](admin-workspace.md),
[console usage](../kram-console/README.md), [Auth0 setup](auth0.md), and
[desktop runtime packaging](../kram-desktop/README.md). The original handoff below
is retained as design history; descriptions of missing APIs refer to the state
at handoff. Offline Java/PostgreSQL execution is now part of the requested scope.

Build Kram’s workflow designer in Rust using Leptos and Trunk. Compile the
client to WebAssembly and serve it under `/console/` on the Kram API origin.
The Java runtime remains responsible for validation, publication, scheduling,
and execution. Keep the browser UI and its API client reusable so a future
desktop admin app can bundle the same UI with a native Rust backend.
See [Leptos client-side rendering](https://book.leptos.dev/getting_started/index.html).

## Kram behavior at handoff

- Workflow definitions are immutable name and revision pairs. Instances have
  UUIDs and a separate concurrency version. Today the first `POST /workflows`
  registers revision 1 and starts an instance in the same operation. Later
  submissions must use the exact current definition.
- `GET /definitions/{name}/versions` reads history for a known definition.
  `GET /workflows` lists active instances. The API has no definition catalog,
  draft storage, or standalone definition validation endpoint. Malformed
  definitions currently surface as a generic HTTP 400.
- The [OpenAPI YAML](../kram-server/src/main/resources/openapi.yaml) describes
  the API. Actual request bodies are JSON. A definition includes `name`,
  `tasks`, `concurrencyLimit`, `revision`, and an optional `graph`. Task settings
  include kind, handler type, string inputs, timeout, retry policy, priority,
  and compensation handler. Accept the documented duration formats on import.
- A dependency DAG uses each task’s `dependencies` and rejects cycles.
  A routed workflow uses named outcome edges, empty task dependencies, an entry
  and sink, explicit joins for forks, and `maxVisits` to bound loops. Fixtures
  for both are [diamond.json](../examples/diamond.json) and
  [parallel-loop.json](../examples/parallel-loop.json).

Read [the HTTP API](runtime.md#http-api) and
[workflow evolution](workflow-evolution.md) before changing either model.

## First implementation

Use the diamond fixture to build one complete path through the editor. A user
should be able to import it, edit a task, validate, publish its first revision,
and then deliberately start a run.

1. **Add definition-only publication and validation.** Start with
   [WorkflowOperations](../kram-engine/src/main/java/io/kram/engine/port/in/WorkflowOperations.java),
   [WorkflowService](../kram-engine/src/main/java/io/kram/engine/application/WorkflowService.java),
   and [WorkflowRepository](../kram-engine/src/main/java/io/kram/engine/port/out/WorkflowRepository.java).
   Add a command through these ports to register revision 1 without creating
   an instance. In PostgreSQL, use the same family lock as submission and
   persist the current definition and attributable revision history together.
   Give the memory adapter equivalent behavior. Keep the existing submission
   contract. Add a read-only validation endpoint with issues tied to a task,
   edge, or field where possible. Candidate routes are `POST /definitions` and
   `POST /definitions/validate`. Review request and error shapes before freezing
   them. Use the existing definition write scope.
2. **Scaffold a browser client.** Create `kram-console/` as a separate Rust
   application using Leptos in client-side mode. Use Serde for the JSON
   boundary and keep API calls behind a small client interface. Use native HTML
   form controls for task properties and start with an SVG graph. Support
   adding tasks, connecting dependencies, and editing task properties.
   Keep node positions and viewport in editor state so adjusting the layout
   never changes a published definition. A local draft and JSON import/export
   are enough for this slice.
3. **Connect and verify the publish flow.** Validate on the server, then
   publish revision 1. The separate **Run** action submits the exact published
   definition to `POST /workflows`. Add tests for validation with zero writes,
   definition-only publication with zero runs or dispatch events, duplicate
   names, concurrent submission and publication, and scope checks. Share
   repository contract cases between the memory and PostgreSQL adapters.
   In the browser, check the full import-to-run flow and confirm a round-trip
   export preserves the workflow semantics.
4. **Build and serve the client.** Add `wasm32-unknown-unknown` to the Rust
   toolchain, install Trunk, and use `trunk serve` after scaffolding. Pin the
   chosen toolchain and commit the application’s `Cargo.lock`. Use
   `trunk build --release` and configure Trunk’s `public_url` as `/console/` for
   the Kram distribution. Package the generated assets via the build. Serve
   Wasm with `application/wasm` and test the production content security policy
   so the loader and Wasm compilation work. The console should call the API
   on the same origin. See [Trunk configuration](https://trunk-rs.github.io/trunk/guide/configuration/),
   [Leptos deployment](https://book.leptos.dev/deployment/csr.html), and the
   [WebAssembly web API](https://www.w3.org/TR/wasm-web-api-2/).

Use an operator JWT in memory for local development with the scopes each
action requires. Choose the production sign-in flow before exposing the
console to operators. Keep credentials out of bundles and draft files.
Follow the existing TLS and optional mTLS requirements described in the
[runtime instructions](runtime.md#security-provisioning-rotation-and-revocation).

## After the first slice

Add a definition catalog and reloadable drafts for routine use. Give drafts
their own concurrency check and store editor metadata separately from released
revisions. The PostgreSQL loader currently verifies the checksum of the original
schema file. Extend the migration loader before adding durable draft tables.
See [the PostgreSQL repository](../kram-persistence/src/main/java/io/kram/persistence/postgres/PostgresWorkflowRepository.java).

Add routed graphs with named outcomes, explicit fork/join pairs, and bounded
loops. Then use the existing revision preview and publish endpoints for edits
to released workflows. Send `KEEP_EXISTING` explicitly as the editor’s default
because the current API defaults to `MIGRATE_ALL`. Show migration impacts and
blockers before a user elects to migrate. For an individual run, send the
reviewed target revision and the instance `version` from the preview. Refresh
and preview again on a stale-version HTTP 409. Add run monitoring, audit
history, and schedule management after authoring works end to end.

When an HTTP operation changes, update [the OpenAPI sources](openapi/) and
regenerate the YAML using [the existing command](runtime.md#swagger-ui).

## Bundling a backend for an admin app

A desktop admin app could wrap the Leptos UI in Tauri and ship native Rust
commands for local files, credential storage, or calling the Kram API.
Keep these capabilities behind narrow commands so the same UI can use browser
HTTP in the web build. A separate native helper can ship as a Tauri sidecar
compiled per target platform. See [Tauri’s Leptos setup](https://v2.tauri.app/start/frontend/leptos/)
and [sidecar packaging](https://v2.tauri.app/develop/sidecar/).

If an admin installation eventually needs **offline workflow execution**, treat
that as a separate deployment design. It needs a Kram runtime, PostgreSQL data,
process lifecycle management, and an upgrade and backup strategy. A native Rust
admin backend can be bundled without porting the Java workflow engine.
