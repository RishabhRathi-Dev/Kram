# Administration workspace milestones

The administration workspace authors, tests, executes, and promotes workflows.
The browser uses its Kram origin; the desktop app also manages local execution
and explicitly selected remote environments. Publishing and starting a run are
separate actions. Operator credentials never belong in drafts or exported bundles.

## Delivered milestones

1. **Dependency-DAG designer and initial publication.** Leptos editor, local
   drafts, exact JSON round trips, read-only validation, definition-only
   registration, and separately triggered runs. Verified through production
   Wasm/CSP asset tests and a real browser import-to-run flow.
2. **Definition catalog and durable draft APIs.** Current-definition reads,
   keyset-paged catalog and drafts, independent draft versions, and atomic
   PostgreSQL V1-to-V2 upgrades preserving the original schema checksum.
   Memory/PostgreSQL contracts and HTTP tests cover stale writes, attribution,
   incomplete definitions, precise numeric durations, concurrent edits, and
   upgrade rollback. Draft writes create no instances or dispatch events.

## Remaining milestones in progress

- Shared draft/catalog UI, routed graph authoring, revision previews/publication.
- Run/audit/worker monitoring, schedule management, reviewed instance migrations.
- Auth0 Authorization Code + PKCE, public-client configuration, key rotation.
- Desktop environment management, secure credentials, reviewed remote promotion.
- Bundled Java/PostgreSQL execution, lifecycle, backup/restore, upgrade checks.

Offline execution is a durable local server environment, not a different engine.
The desktop native layer owns process and credential management; the Java engine
continues to own validation, scheduling, leases, persistence, and execution.
