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
3. **Shared authoring and reviewed revisions.** Catalog/draft UI, conflict-aware
   shared saves, routed edges and named outcomes, bounded loops, fork/join pairs,
   and explicit revision impact reviews. A real browser saved/reopened a routed
   draft, validated/published revision 1, started a run, then published revision 2
   with `KEEP_EXISTING`. The existing run retained revision 1. Rust checks cover
   graph edits, lossless JSON, draft metadata, and review invalidation.
4. **Administration runtime APIs and Auth0 verification.** Terminal-inclusive
   run queries, schedule listing/versioned updates, public Auth0 client settings,
   issuer-scoped JWKS rotation, and the offline server composition root. The full
   Java suite with concurrent-worker stress passed, all module coverage gates
   passed, and 40 Python tooling/example checks passed. Offline integration
   exercised authenticated execution and persistence across server restart.
5. **Operations and sign-in console.** Run inspection, audit history, workers,
   schedules, replay/cancel, human-task leases, and reviewed instance migration.
   Browser checks completed a human task, inspected attributed audit events,
   replayed/cancelled runs, created/disabled a cron schedule, and rejected a stale
   migration before requiring a new acknowledgement. Reopened revision drafts
   retain their candidate when loading the published baseline. Revoked claim
   controls clear immediately. Auth0 PKCE models, identity-change fencing, and
   precise reviewed versions are covered by 25 Rust tests and packaged Wasm/CSP
   checks. Live Auth0 tenant settings are supplied by each deployment.

6. **Packaged desktop administration and offline execution.** The shared console
   runs in a production Tauri window with native HTTPS profiles, OS credential
   storage, portable configuration, and reviewed destination publication. The
   Windows GUI started its bundled Java/PostgreSQL runtime, completed a four-task
   workflow, and published the reviewed definition to a separate HTTPS target.
   Closing the window stopped PostgreSQL. The bundled-runtime smoke test covers
   durable restart, encrypted backup/restore, wrong-passphrase preservation,
   Windows resource paths, and execution without a host Java installation.
   Native tests cover trust boundaries, current-user Windows permissions, and
   crash recovery at every restore rename boundary. Windows portable and offline
   NSIS distributions are built by `scripts/package-desktop.py`; binaries stay outside Git.

## Deployment verification

All requested handoff milestones are implemented. Each deployment supplies its
own Auth0 tenant/client identifiers and operator permissions. Live Auth0 tenant
sign-in and distributor code signing require those deployment settings. Windows
packaging and native UI were tested locally; CI checks Windows packaging and
Windows/Linux native core behavior. Linux/macOS installer validation belongs on
their matching release hosts. The normal Java suite skips only the separate live
Setu broker test when no external broker is configured.

Offline execution is a durable local server environment, not a different engine.
The desktop native layer owns process and credential management; the Java engine
continues to own validation, scheduling, leases, persistence, and execution.
