# Kram workflow designer

A Rust/Leptos client-side application for dependency DAG authoring. Kram serves the
release WebAssembly, JavaScript, and CSS at `/console/` on its API origin. Workflow
validation, publication, and execution remain Java engine responsibilities.

## Build and test

Install [Rust with rustup](https://rustup.rs/). The checked-in toolchain selects Rust
1.88.0 and `wasm32-unknown-unknown`; Cargo.lock pins the application dependencies.
From this directory:

```powershell
cargo install trunk --version 0.21.14 --locked
cargo fmt --check
cargo test --locked
cargo check --target wasm32-unknown-unknown --locked
$env:NO_COLOR = 'true'
trunk build --release
```

Trunk writes the production assets to `dist/`, with asset URLs under `/console/`.
`NO_COLOR=true` works around Trunk rejecting the value `1` used by some shells.
On Unix, use `NO_COLOR=true trunk build --release`.
From the repository root, `mvn -Pconsole -pl kram-server -am package` builds and
packages these assets in the Java server. Open `/console/` on that server's origin.
The distribution's content security policy authorizes its generated loader and
WebAssembly compilation, and serves `.wasm` as `application/wasm`.

## Development server

`trunk serve` opens an authoring preview at `http://127.0.0.1:8080/console/`.
To use live API actions during development, run a **loopback-only** Kram HTTP API
on port 8081, then use the included proxy configuration:

```powershell
$env:NO_COLOR = 'true'
trunk --config Trunk.dev.toml serve
```

Adjust the backend port in `Trunk.dev.toml` to match the development API. The four
proxy entries forward definitions, workflows, Swagger UI, and OpenAPI requests;
the browser still uses one origin. Do not expose this plaintext development server
on the network. For HTTPS or optional mTLS, use the production Kram origin with
the trusted certificate and client identity configured as described in
[the runtime guide](../docs/runtime.md). Trunk's development proxy is not an mTLS
identity provider. See [Trunk's proxy documentation](https://trunk-rs.github.io/trunk/guide/advanced/proxy.html).

## Import, edit, publish, run

1. The diamond example loads initially. Import another definition using a JSON
   file or the paste panel. The initial editor supports dependency DAGs; routed
   graphs are rejected with a message and leave the current draft intact.
2. Select a graph node or add a task. Edit its ID, kind, handler, dependencies,
   inputs, timeout, priority, retries, and compensation handler. **Apply changes**
   updates the draft. Renaming updates references; removing a task disconnects it.
3. Drag nodes, arrange them, pan, or zoom. Layout stays outside the definition.
   **Save local draft** stores definition and layout in this browser; **Load local
   draft** restores them. **Export JSON** exports only workflow behavior.
4. Expand **Operator session** and enter a JWT. It is kept only in memory and is
   never written to local storage or exported files. Validation and publication
   require `definition:write`; Run requires `workflow:write` (or `kram:admin`).
5. **Validate** checks the candidate on the server without persistence. **Publish**
   registers revision 1 without starting work. An existing name returns a conflict.
6. **Run** explicitly starts a new instance using the exact canonical definition
   returned from publication. Edits disable Run until the published draft is
   restored. Each Run click starts a separate instance.

Task inputs are a string-to-string JSON object. Durations accept ISO 8601 strings
or numeric seconds, including nanosecond precision; import/export preserves their
representation. Unknown JSON fields are retained in imports and exports, and the
server remains authoritative about accepted fields and graph semantics.

This first slice publishes new definition families. Catalog browsing, durable
server drafts, routed-graph editing, subsequent revisions, migration previews,
run monitoring, and production sign-in remain later handoff milestones. Local
drafts are not collaborative or encrypted; operator credentials never enter them.

`src/model.rs` contains transport models and draft state. `src/api.rs` isolates
browser HTTP. `src/app.rs` contains the Leptos editor. Model tests cover fixture
round-tripping, numeric precision, reference edits, graph rejection, and the
separation of layout from published definitions.
