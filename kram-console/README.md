# Workflow designer and administration console

The Rust/Leptos console authors dependency DAGs and routed workflows, manages
shared drafts and revisions, and operates runs, human tasks, workers, and schedules.
Kram serves its WebAssembly, JavaScript, and CSS at `/console/` on the API origin.
The Java engine remains responsible for validation, publication, migration,
scheduling, and execution. Publishing a definition never implicitly starts a run.

The same UI is used by the [native administration app](../kram-desktop/README.md),
which adds server profiles, OS credential storage, local Java/PostgreSQL execution,
encrypted backup/restore, and reviewed promotion between environments.

![Workflow canvas with the diamond example and task properties](../docs/media/workflow-designer.png)

See the [visual tour and recorded walkthrough](../docs/visual-tour.md) for
publication, a completed run, and the routed human-review example.

## Contents

- [Build and verify](#build-and-verify)
- [Development server](#development-server)
- [Operator identity and scopes](#operator-identity-and-scopes)
- [Author and release a workflow](#author-and-release-a-workflow)
- [Catalog and shared drafts](#catalog-and-shared-drafts)
- [Release subsequent revisions](#release-subsequent-revisions)
- [Runs, audit, and human tasks](#runs-audit-and-human-tasks)
- [Workers and schedules](#workers-and-schedules)
- [Native administration](#native-administration)
- [Troubleshooting](#troubleshooting)
- [Manual acceptance flow](#manual-acceptance-flow)

## Build and verify

Install [Rust with rustup](https://rustup.rs/). The checked-in toolchain selects
Rust 1.88.0 and `wasm32-unknown-unknown`; `Cargo.lock` pins application dependencies.
From `kram-console/`:

```powershell
cargo install trunk --version 0.21.14 --locked
cargo fmt --check
cargo test --locked
cargo check --target wasm32-unknown-unknown --locked
$env:NO_COLOR = 'true'
trunk build --release
```

Trunk writes production assets to `dist/`, with URLs under `/console/`.
`NO_COLOR=true` avoids Trunk rejecting the value `1` used by some shells.
On Unix, use `NO_COLOR=true trunk build --release`.
From the repository root, build and package the console with the Java server:

```powershell
mvn -Pconsole -pl kram-server -am verify
```

This requires the [Java development prerequisites](../docs/development.md) and
checks production asset serving. Start the packaged server using the
[runtime guide](../docs/runtime.md), then open `/console/` on its HTTPS origin.
The server's content security policy authorizes the generated loader and
WebAssembly compilation; `.wasm` responses use `application/wasm`. A server built
without the `console` profile does not automatically include browser assets.

Native Rust tests cover JSON precision and round trips, graph reference changes,
draft metadata, publication/migration review gates, exact instance versions, and
PKCE/OIDC checks. Browser and desktop builds share the models and editor; HTTP and
native bridge calls stay behind `src/api.rs`.

## Development server

Run the commands in this section from `kram-console/`. `trunk serve` provides an
authoring preview at `http://127.0.0.1:8080/console/`.
To exercise API actions, run a loopback-only Kram development API on port 8081 and
use the included proxy configuration:

```powershell
$env:NO_COLOR = 'true'
trunk --config Trunk.dev.toml serve
```

Adjust the backend port in `Trunk.dev.toml` to match that API. Its proxies forward
catalog/draft, workflow, worker, schedule, authentication configuration, and API
documentation requests; browser API calls still use one origin. Use a development
JWT for this loopback setup. Auth0 requires the exact callback and origin to be
registered in the tenant. Test production TLS, optional mTLS, and CSP on the Kram
origin, following [the runtime guide](../docs/runtime.md) and
[Auth0 setup](../docs/auth0.md). Trunk's proxy does not supply an operator mTLS
identity. [Trunk proxy reference](https://trunk-rs.github.io/trunk/guide/advanced/proxy.html).

## Operator identity and scopes

Expand **Operator session**. When Auth0 is configured, **Sign in with Auth0** uses
Authorization Code + PKCE. **Sign out** clears the browser token and redirects
through Auth0 logout. Apply or discard pending task edits before signing in or
out; the applied draft is preserved across the redirect. Alternatively, paste a
bearer JWT without its `Bearer` prefix. **Clear token** ends that local session.

Browser access tokens stay in memory and expire; no refresh token is stored.
Drafts, workflow exports, and editor metadata contain no operator credentials.
Changing identity or environment invalidates pending reviews and clears cached
run/claim state. Native server credentials use the OS credential store instead;
see the [desktop guide](../kram-desktop/README.md).

| Action | Required scopes |
| --- | --- |
| Read definitions, runs, and schedules | `workflow:read` |
| Save/delete shared drafts; validate/publish definitions; preview/apply migrations | `definition:write` |
| Start, cancel, or replay runs | `workflow:write` |
| Read audit history | `audit:read` |
| Read worker membership | `ops:read` |
| Create, edit, or disable schedules | `schedule:write` |
| Claim human tasks; start, renew, complete, or fail them | `task:claim`; `task:act` |

`kram:admin` satisfies these checks. Human inbox actions require a human actor;
worker registration belongs to machine workers. Auth0's default console scopes
include `task:claim` and `task:act`; assign these API permissions to the operator's
role when enabling the inbox. If overriding `KRAM_AUTH0_SCOPES`, retain the scopes
needed for that operator's actions. See
[the complete Auth0 configuration](../docs/auth0.md).

## Author and release a workflow

The diamond example loads initially. Under **Import workflow JSON**, paste a
complete definition and select **Import JSON**, choose a JSON file, or use
**Load diamond example** / **Load parallel loop example**. Import changes the
editor draft without publishing anything.

Select a graph node or choose **＋ Add task**. Edit its ID, kind, handler, inputs,
timeout, priority, retry settings, and compensation handler. **Apply changes**
updates the draft; **Discard** abandons pending property edits. Renaming updates
connections. **Remove task** removes its connections and clears affected graph
endpoints so they can be chosen again. Inputs are JSON objects with string values.
Durations accept ISO strings such as `PT1M` or numeric seconds, including
nanosecond precision. Imports and exports retain that representation.

Dependency DAG tasks wait for every selected prerequisite. In **Graph routing**,
edit routed entry/sink tasks, named outcome edges, fork/join pairs, and the visit
bound. Every parallel outcome fork needs a matching join; loops use fresh visits.
**Convert to routed graph** keeps dependency links as default routes, then requires
review of endpoints and joins. Conversion back to a DAG refuses named outcomes
and cycles instead of dropping their meaning. The server validates graph policy.

Drag nodes, choose **Arrange**, or use pan/zoom controls. Positions and viewport
belong to editor metadata, not released definitions. **Export JSON** exports only
workflow behavior. **Save local draft** / **Load local draft** retain the definition
and layout in this browser.

For a new definition family, enter a unique workflow name, then:

1. **1 Validate** checks the candidate on the server without writing state.
2. **2 Publish** registers revision 1 without creating an instance. An existing
   name returns a conflict.
3. **▷ Run** deliberately submits the exact canonical published definition. Each
   click starts a new instance. Later draft edits disable Run until the published
   draft is restored or a new revision is released.

## Catalog and shared drafts

In **Definitions & shared drafts**, **Refresh catalog** loads published definitions
and server drafts. Use the independent next-page buttons for each list.
**Open release** loads the latest immutable definition so it can be run or evolved.
**Open draft** restores its editable definition and layout.

Enter a **Draft label** and select **Save shared draft**. An opened draft is updated
using its last-read version; **Save as new draft** creates an independent copy.
Draft versions are separate from definition revisions and run concurrency versions.
Saving a draft neither publishes nor starts work, and server drafts can retain
incomplete definitions. If the editor cannot load one, use **Repair draft definition
JSON** and **Apply repaired JSON** before saving.

A stale save or delete returns HTTP 409. Local edits remain available, and another
save is blocked until you reopen/reconcile the current shared draft or save a new
copy. No automatic overwrite occurs. **Delete shared draft** requires its current
version and the displayed deletion confirmation.

## Release subsequent revisions

Open a published release, make applied changes, then choose **Edit next revision**.
The current published baseline remains available independently of the candidate.
After reopening a shared or imported revision draft, choose **Load published
baseline** to attach the current release without replacing the candidate or its
layout. Its name must match and its revision must be exactly the current revision
plus one. A stale candidate is retained with instructions to reconcile its content
and explicitly adapt its revision in exported/imported JSON before loading again.
The **Existing instances** choice defaults to `KEEP_EXISTING`, sent explicitly:
existing runs retain their revisions while new runs use the release.

Choose **Preview revision impact**. Inspect the suggested task mapping, resets,
removals, instance states, lease revocations, and blockers. To change the plan,
expand **Migration mapping override**, enter JSON, and preview again. **Use this
mapping as an editable override** copies the reviewed suggestion into that form.
Mappings cover every previous task; DAG-to-routed migration requires `resumeAt`.

To migrate the entire family during publication, explicitly choose the migrate-all
option and preview that mode. A changed definition, mapping, mode, or environment
invalidates its previous review. Acknowledgment plus **Publish reviewed revision**
uses the exact reviewed mapping. Blockers prevent publication. The server rechecks
state atomically; refresh/review again after a concurrent-change rejection.
See [workflow evolution semantics](../docs/workflow-evolution.md).

## Runs, audit, and human tasks

![Completed diamond run with all four tasks in SUCCESS state](../docs/media/completed-run.png)

Expand **Runs & human tasks**. Filter by definition or status and select **Refresh
runs**. Use **Load more runs** to page through terminal and active instances.
Changing either filter clears the list and restarts paging on the next refresh.
The selected run stays open.

Choose **Open run**, **Open run by UUID**, or **Open latest run started here** to
inspect task status. **Refresh selected run** updates it. The optional five-second
refresh polls read-only state and stops on an error. The console ignores responses
from a previous filter, identity, or environment.

Use the displayed acknowledgment before **Cancel run** or **Replay as a new run**.
Cancellation acts on an active instance. Replay creates a new instance from a
terminal run using the latest definition.

Under **Migrate this instance**, choose a positive target revision or `0` for latest.
Leave the mapping blank to follow saved revision mappings, or supply a direct JSON
plan. **Preview instance migration**, review its impacts, acknowledge them, then
**Apply reviewed migration**. The command sends the reviewed target and instance
concurrency version. A stale-version HTTP 409 clears that review, refreshes state,
and obtains a new preview for the same reviewed target. Applying again always
requires a new acknowledgment; the mutation is never automatically resubmitted.

Under **Audit history**, **Load / refresh audit** reads the first 50 events. **Load
next 50 events** follows the last sequence. Actor, action, task, revision, and event
details are rendered separately from the public task summary.

Under **Human task inbox**, set a lease duration and choose **Claim next human task**.
Review its inputs, **Start task**, and **Renew lease** while working. Enter string
output JSON and an explicit outcome such as `approve`, `again`, or `default`, then
**Complete with outcome**. Alternatively, enter a reason and **Report task failure**.
Each claim starts with a fresh response, including repeat visits to the same task.
Starting a task or renewing its lease keeps unfinished responses local. The console
clears the in-memory claim when you switch runs, identities, or environments,
or reload the page. The server remains authoritative about ownership, lease expiry,
retries, and accepted outcomes.

## Workers and schedules

**Workers → Refresh workers** shows identities, task kinds, handler capabilities,
registration generations, and membership expiry. Its optional five-second refresh
is read-only.

In **Schedules**, **Refresh schedules** and **Load more schedules** list durable
schedules. Choose **New schedule for current definition**, or **Edit schedule** on
an existing row. Supply a published definition, IANA timezone, and either a
five-field UNIX cron expression or an explicit one-shot ISO timestamp with offset.
Blank firing time lets cron calculate its next occurrence. Past times may cause
catch-up runs.

**Save schedule** creates or updates using the displayed concurrency version.
**Disable schedule** uses that version too. After HTTP 409, the latest record is
reloaded for review. If that reload fails, saving/disabling remains blocked until
a refreshed schedule is reopened. New firings use the latest published definition.

## Native administration

The native-only **Environment and local runtime** panel selects the server used by
catalog, publication, and Run actions. It provides **Start local runtime**, **Stop
local runtime**, remote HTTPS profiles, Auth0/OS-stored credentials, encrypted
backups, and reviewed restore. Its portable configuration bundle excludes tokens
and local certificate paths; importing it does not publish or execute workflows.

**Validate and preview promotion** checks the current workflow against an explicitly
selected destination. Review the exact definition and any revision adaptation,
acknowledge the destination and mapping, then **Publish reviewed promotion**.
Promotion uses `KEEP_EXISTING` and never starts a run. See the
[desktop build, runtime lifecycle, backup, and promotion guide](../kram-desktop/README.md)
for packaging and operational details.

## Troubleshooting

| Symptom | Action |
| --- | --- |
| `/console/` is unavailable | Build the server with `-Pconsole` and start that distribution. Confirm Trunk produced `kram-console/dist/`. |
| Development API requests fail | Confirm the loopback API is listening on the port in `Trunk.dev.toml`; its default is `8081`. Use a development JWT and check the proxy routes. |
| An action returns HTTP 401 or 403 | Sign in again if the token expired. Check the required scopes above, the actor kind for human tasks, and any server mTLS requirement. |
| A shared draft save returns HTTP 409 | Keep the local edits, reopen and reconcile the server version, or use **Save as new draft**. |
| A revision or instance migration review becomes stale | Refresh server state and preview again. Recheck the target revision and acknowledge the new impacts. |
| **Run** is disabled after editing | Apply and publish the next revision, or restore the exact published definition. Unsaved edits are not executable releases. |
| A human claim disappears after a reload or environment change | The browser clears its in-memory claim state. Check the server's task status and lease expiry before claiming work again. |

See [Auth0 setup](../docs/auth0.md) for callback/origin configuration and token
verification, and [workflow evolution](../docs/workflow-evolution.md) for revision
and migration constraints.

## Manual acceptance flow

Use a disposable development environment and fresh definition names:

1. Import diamond; edit a task; apply, validate, publish, and Run. Confirm publication
   created no instance until Run, and export/import preserves its behavior.
2. Import the parallel loop; rename a fork/join task; inspect its references and
   outcome labels. Save/open a shared draft and verify the layout survives.
3. Open the same shared draft in two tabs. Save in one; confirm the other's stale
   save preserves local edits and offers reconciliation or a new draft.
4. Publish a routed revision 1 and start a run. Prepare revision 2, save/open it as
   a shared draft, and **Load published baseline** without losing its changes.
   Release with `KEEP_EXISTING`; confirm the existing run still reports revision 1.
5. Preview that run's migration, change its state in another session, and apply.
   Confirm the stale review is rejected and a new review is required.
6. With a human identity, claim/start/renew a human task and complete an explicit
   route. Load audit pages and inspect actor attribution and the selected outcome.
7. Create, edit, and disable a future schedule; verify its version changes. Check
   workers and optional polling, then switch identity/environment and confirm
   prior-context results and claims do not reappear.
8. In a configured Auth0 deployment, test sign-in, missing scopes, expiry, and
   sign-out. For native lifecycle/promotion acceptance, follow the desktop guide.
