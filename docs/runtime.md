# PostgreSQL runtime and API

Build with JDK 25 and Maven 3.9+. Python 3.10+ and JDK `keytool` are needed only
for development certificate provisioning and the TLS integration tests.

```powershell
mvn -pl kram-server -am -DskipTests package
python scripts/provision-dev.py
docker compose up --build -d
```

Provision once per directory. Repeating provisioning refuses to overwrite existing
credentials. Use `--output .runtime/next` for an independent development rotation.
The script accepts `--java` and `--keytool` when JDK binaries are not on PATH.
The distribution is `kram-server/target/kram-server-1.0.0-SNAPSHOT.jar` plus its
adjacent `lib/` directory. Keep them together.

On Linux set `KRAM_SECRETS_GID=$(id -g)` before Compose. Provisioned shared secrets
are group-readable, and the containers join that supplementary group. CA/private
JWT keys and operator tokens remain private and are not mounted in runtime containers.
No certificates are installed in the host's system trust store.

## Persistence and recovery

`KramServerMain` always constructs the PostgreSQL adapter behind engine repository
ports. There is no silent fallback to memory. Startup installs a versioned SQL
schema with migration checksum validation. Data is stored in the Compose
`postgres-data` volume; stopping/restarting containers retains it. Removing the
volume explicitly removes workflow history.

State, audit, and outbox commit together. Default `MIGRATE_ALL` publication migrates
every instance in one transaction, including terminal instances and compensation.
`KEEP_EXISTING` changes the definition for new submissions while existing instances
continue on their revisions. Individual instances can later migrate to any newer
published revision using saved mappings or a direct plan. Worker
lease recovery, retry eligibility, fork/join waits, compensation order, schedule
versions, and worker membership live in the database. Any server can resume recovery.
Capacity-increasing claims are serialized across sessions for cross-workflow limits.

Use a dedicated database/role. The startup role must be able to create tables and
indexes in its configured schema; application tables belong to that schema.
Use PostgreSQL TLS (`sslmode=verify-full` and trusted server certificates in the JDBC
configuration) for remote database connections. Back up the database, not only the
Java process. PostgreSQL replication and backup retention are deployment choices.

## Native configuration

The same executable distribution runs the server and a separate worker:

```powershell
./scripts/run-runtime.ps1 -Role server -SkipBuild
./scripts/run-runtime.ps1 -Role worker -SkipBuild
```

Set these environment variables in the relevant process:

| Variable | Meaning |
| --- | --- |
| `KRAM_DB_URL`, `KRAM_DB_USER` | Server JDBC URL and database role |
| `KRAM_DB_PASSWORD` or `KRAM_DB_PASSWORD_FILE` | Server database credential |
| `KRAM_JWT_JWKS` | Public JWK-set JSON file; reread during verification |
| `KRAM_JWT_ISSUER`, `KRAM_JWT_AUDIENCE` | Required access-token claims |
| `KRAM_JWT_REVOKED` | Optional newline-delimited revoked token IDs |
| `KRAM_TLS_KEYSTORE`, `KRAM_TLS_TRUSTSTORE` | PKCS12 identity/trust stores |
| `KRAM_TLS_KEY_PASSWORD[_FILE]`, `KRAM_TLS_TRUST_PASSWORD[_FILE]` | Store passwords; file form takes precedence |
| `KRAM_MTLS` | Require a certificate SAN matching JWT subject; default false |
| `KRAM_BIND`, `KRAM_PORT` | Server address; TLS defaults to `0.0.0.0:8443` |
| `KRAM_HTTP_INSECURE` | Explicit loopback-only plaintext development mode |
| `KRAM_WORKER_LIMIT` | Maximum active tasks per worker across instances; default 16 |
| `KRAM_TYPE_LIMITS` | Comma-separated `handlerType:limit` pairs, consistent across servers |
| `KRAM_SERVER_URL` | Worker HTTPS API address |
| `KRAM_WORKER_ID` | Unique worker identity, equal to JWT subject and mTLS SAN |
| `KRAM_WORKER_TOKEN[_FILE]` | Access token; file form is reread on every request |
| `KRAM_WORKER_CONCURRENCY` | Worker execution pool size; default 4 |
| `KRAM_BROKER` | `setu` (native default), `kafka`, or explicit `none` |
| `KRAM_SETU_HOST`, `KRAM_SETU_PORT` | Setu endpoint; default `127.0.0.1:9092` |
| `KRAM_BROKER_TLS_*` | Optional Setu PKCS12 configuration using the same suffixes as `KRAM_TLS_*` |
| `KRAM_KAFKA_BOOTSTRAP` | Required Kafka bootstrap list in Kafka mode |
| `KRAM_KAFKA_PROPERTIES` | Optional Kafka client properties, including TLS/SASL |
| `KRAM_TOPIC` | Durable wakeup topic; default `kram-workflows` |
| `KRAM_NODE_ID` | Unique Setu producer-side runtime identity; defaults to random UUID |

The worker renews registration every 10 seconds with a 60-second lifetime and
uses 30-second task leases with automatic heartbeats. Re-registering the same ID
advances its generation and fences the old process. Each concurrent worker needs
its own identity/token; do not share an ID among replicas.

The built-in Java handlers are `echo` and deliberate demonstration `fail`. Extend
that worker by implementing `TaskHandlerProvider` and registering it with Java
ServiceLoader in a worker plugin JAR on its classpath. Workers in other languages
can use the HTTP registration, claim, start, heartbeat, and completion endpoints
directly. The [Python order example](../examples/python/README.md) provides a
working application, worker, and audit/Kafka event consumer without Java client
libraries.
Task `kind` selects an adapter; handler `type` selects code within that adapter.
The provided worker handles machine tasks and advertises only installed types.
Other adapters can register their own kinds through the same engine boundaries.

## HTTP API

### Workflow designer

The browser client is a separate Rust/Leptos application in `kram-console/`.
Install Rust via rustup and Trunk 0.21.14 (`cargo install trunk --version 0.21.14 --locked`).
The checked-in toolchain file selects Rust 1.88.0 and the WebAssembly target.
From the repository root, build and package it with the server:

```powershell
mvn -Pconsole -pl kram-server -am package
```

This runs `trunk build --release --locked` and includes the resulting assets in
the server JAR. The normal Java build remains available without Rust tooling.
Docker's build stages include the designer. Open `/console/` on the running
API origin; the existing HTTPS and optional mTLS requirements also apply here.
The server serves Wasm as `application/wasm`, authorizes the exact generated
loader with CSP hashes, and limits API connections to the same origin plus the
configured Auth0 tenant when sign-in is enabled.

Sign in with [Auth0](auth0.md), or paste a development operator JWT, import
`examples/diamond.json`, edit a task, and select **Validate**, then **Publish**,
then **Run**. Validation and
publication require `definition:write`; Run requires `workflow:write`. JWTs live
only in page memory. Local drafts contain the workflow and editor metadata,
never the JWT. JSON exports contain only the workflow definition. Browser
storage is local to the browser profile and API origin. Shared drafts use their
own server-side concurrency version. Routed graphs support named outcomes,
fork/join pairs, and bounded loops. Open a released definition from the catalog
and choose **Edit next revision** to preview and acknowledge its impact before
publishing. `KEEP_EXISTING` is the explicit default.

The same console includes run inspection, paged audit events, worker monitoring,
human claim/start/heartbeat/complete actions, and one-shot/cron schedules.
Individual migration sends the reviewed target revision and instance version;
HTTP 409 requires a fresh review. See [console usage](../kram-console/README.md).

`POST /definitions/validate` accepts a definition and returns HTTP 200 with
`{"valid":true,"issues":[]}` or the first issue in
`{"valid":false,"issues":[{"path":"/tasks/0/timeout","message":"Timeout must be positive","taskId":"validate"}]}`.
Paths are JSON Pointers and may identify the whole candidate when a more
specific location is unavailable. Malformed JSON returns HTTP 400. Validation
is read-only and does not reserve names or check publication state.

`POST /definitions` accepts the same definition, requires revision 1, and returns
HTTP 201 with its canonical representation. A registered name returns HTTP 409,
even for an identical definition. Publication records the authenticated author
and timestamp without creating instances, audit events, or dispatch notifications.
`POST /workflows` retains its existing behavior: it starts an instance and can
also register revision 1 on first submission. Publication and submission use the
same family lock. Starting a run after publication must submit the exact current
definition; the designer retains the server's published response for that action.

### Catalog and shared drafts

`GET /definitions?after=<name>&limit=100` lists current definitions in name
order; `GET /definitions/{name}` reads the current immutable definition.
These operations require `workflow:read`. Encode names as URL path segments.

Shared drafts require `definition:write` for both reads and writes. Use
`POST /drafts` with `{"name":"Review draft","definition":{...},"editor":{...}}`.
The definition may be incomplete; validation/publication are separate operations.
Editor metadata contains positions and viewport and never changes released data.
The response has `id`, `version` (initially zero), `actor`, and `updatedAt`.
`GET /drafts?after=<uuid>&limit=100` and `GET /drafts/{id}` reload this state.
`PUT /drafts/{id}` accepts the same body plus `expectedVersion` and increments
the version atomically. `DELETE /drafts/{id}?version=<reviewed-version>` deletes
only the reviewed version. Stale updates/deletes return HTTP 409; reload and
reconcile your edits before retrying. Drafts are shared among authorized authors.

Startup verifies every applied migration checksum and atomically applies pending
migrations. V1 remains byte-for-byte unchanged; V2 introduces the draft table.
Unknown schema versions and checksum changes stop startup. Back up the database
before upgrading the deployed runtime.

### Swagger UI

Open `https://localhost:8443/swagger-ui/` (also reachable through
`/swagger-ui.html`) on the running API server. Use your configured host/port;
explicit loopback HTTP development mode serves the same paths over HTTP.
Swagger UI loads the OpenAPI 3.0 document from `GET /openapi.yaml`.
The page and its JavaScript/CSS are bundled with the runtime, so no CDN or internet
connection is needed to use them.

The documentation is public; API requests still enforce their existing scopes.
Choose **Authorize**, paste your JWT without the `Bearer` prefix, and then use
**Try it out** on an operation. Tokens are kept only in page memory and cleared
on refresh. Required scopes, JSON examples, error responses, graph definitions,
and migration schemas are included. Requests execute against this same server
and can create or change real workflow state.

Use a browser that trusts the server certificate. For local development, the
provisioning script does not install its CA into browser/system trust. If
`KRAM_MTLS=true`, configure a matching client certificate in the browser as well;
the TLS handshake still applies to documentation and health endpoints. API calls
also require the certificate identity to match the JWT subject.

Edit the OpenAPI sources in `docs/openapi/` alongside HTTP routes or transport
records. Regenerate the [checked-in YAML](../kram-server/src/main/resources/openapi.yaml)
with:

```powershell
python -m pip install -r scripts/requirements-openapi.txt
python scripts/generate-openapi.py
```

CI builds and tests the YAML. On the default branch, the GitHub App bot
commits changes to the generated file after verification passes.
The publish job uses the repository's `BOT_APP_ID` and `BOT_PRIVATE_KEY` secrets.
The app must be installed on the repository with write access to Contents.

### Endpoints

All stateful endpoints require a bearer JWT, even in loopback HTTP mode. Request
bodies are JSON and bounded to 1 MiB. Task IDs containing `/` must be percent-encoded
as one URL segment. Success reports can be retried using their original token.

| Method and path | Scope | Body/response |
| --- | --- | --- |
| `POST /workflows` | `workflow:write` | WorkflowDefinition -> public summary |
| `GET /workflows?after=UUID&limit=100` | `workflow:read` | Active instance IDs/statuses, keyset pagination |
| `GET /workflows?includeTerminal=true&definition=NAME&status=STATUS` | `workflow:read` | Paged full summaries, including terminal instances; optional exact filters |
| `GET /workflows/{id}` | `workflow:read` | Public summary; no tokens or audit outputs |
| `GET /workflows/{id}/audit?after=0&limit=100` | `audit:read` | Events after the sequence, maximum 1,000 |
| `POST /workflows/{id}/cancel` | `workflow:write` | Fence unfinished work; external effects remain |
| `POST /workflows/{id}/replay` | `workflow:write` | New current-version instance with lineage; terminal originals only |
| `GET /definitions/{name}/versions` | `workflow:read` | Definition and migration history |
| `POST /definitions/{name}/versions/preview` | `definition:write` | `{definition, migration?, mode?}`; read-only impacts and blockers; omitted mapping is suggested |
| `POST /definitions/{name}/versions` | `definition:write` | `{definition, migration, mode?}`; `MIGRATE_ALL` (default) or `KEEP_EXISTING` |
| `POST /workflows/{id}/migration/preview` | `definition:write` | `{targetRevision?, migration?}`; omitted/zero target means latest; omitted mapping uses stored revision plans |
| `POST /workflows/{id}/migrate` | `definition:write` | `{targetRevision, expectedVersion, migration?}`; atomic instance migration to the explicit published target; stale instance version returns 409 |
| `POST /workflows/{id}/claim` | `task:claim` | `{leaseSeconds,generation}` -> assignment or 204 |
| `POST /workflows/{id}/tasks/{task}/start` | `task:act` | `{token,generation}` |
| `POST /workflows/{id}/tasks/{task}/heartbeat` | `task:act` | `{token,generation,leaseSeconds}` |
| `POST /workflows/{id}/tasks/{task}/complete` | `task:act` | `{token,generation,output,outcome}` |
| `POST /workflows/{id}/tasks/{task}/fail` | `task:act` | `{token,generation,error}` |
| `POST /workers/register` | `worker:register` | `{kinds,types,lifetimeSeconds}`; identity comes from JWT |
| `POST /workers/heartbeat` | `worker:register` | `{generation,lifetimeSeconds}` |
| `GET /workers` | `ops:read` | Unexpired membership |
| `POST /schedules` | `schedule:write` | `{definitionName,cron,zone,at}` |
| `GET /schedules?after=UUID&limit=100` | `workflow:read` | Paged enabled and disabled schedules |
| `GET /schedules/{id}` | `workflow:read` | Persisted schedule state |
| `PUT /schedules/{id}` | `schedule:write` | `{expectedVersion,cron,zone,at,enabled}` edits timing with a concurrency check |
| `DELETE /schedules/{id}` | `schedule:write` | `{version}` disables the schedule with a version check |
| `GET /metrics` | `ops:read` | Prometheus text |
| `GET /health/live`, `GET /health/ready` | Public | Process/database status; mTLS still applies at handshake |

`kram:admin` grants all scopes. Actors are `human`, `worker`, or `service`.
A human claim selects only human tasks and needs no worker registration.
Machine/custom claims must use a live registration generation. Subsequent actions
must match the lease token and the authenticated owner's kind and ID. These
checks, membership fencing, and heartbeat bounds run through engine input ports
for every transport. Duplicate completion receipts also require the original
actor identity; they remain valid after membership expires. Worker registration
cannot advertise human tasks. Human actions use the same lease/start/complete
state machine, with an appropriate lease length and task timeout.

Example human claim/completion bodies:

```json
{"leaseSeconds":3600}
```

```json
{"token":"LEASE-UUID","output":{"approved":"yes"},"outcome":"approve"}
```

Call `start` before `complete`. The parallel-loop example uses `again` to repeat
the fork and `approve` to reach its sink. Keep claim tokens private; they are
returned only to the authorized claimant and omitted from summaries/history.

Errors use 400 for malformed requests, 401 for failed authentication, 403 for
scope/ownership denial, 404 for missing resources, 409 for stale/invalid state,
429 for request backpressure, and 503 for database failure.

## One-shot and cron scheduling

Definitions are first registered by submission. Create a one-shot schedule with
`cron: null` and an ISO-8601 `at`. Create recurring schedules with five-field UNIX
cron and an IANA zone, for example:

```json
{"definitionName":"parallel-loop","cron":"0 9 * * 1-5","zone":"Asia/Kolkata"}
```

`at` can select the first recurring firing. A schedule uses the latest definition
when it fires. Missed firings catch up in due-time order through bounded recovery
passes. The firing instance has a deterministic ID derived from schedule ID/version;
its insert and schedule advancement are one database transaction. Disabling a
schedule requires its current version and does not cancel already created instances.

## Compensation, cancellation and replay

Set `compensationType` on a task to register its undo handler. Successful visits
retain original input/output material even when a loop revisits the same node.
On permanent failure, Kram fences remaining tasks and creates undo work in reverse
completion order. Undo input includes `input.*`, `output.*`, and `originalTaskId`.
Compensation uses the original timeout/retry policy and a separate stable execution
identity. Its final status is COMPENSATED or COMPENSATION_FAILED, with full audit.

Explicit cancellation stops orchestration; it does not undo effects automatically.
Replay creates a fresh instance and new idempotency keys, preserving the old
instance as history. An operator must decide whether business-side effects should
be repeated. The saga example uses only demonstration handlers.

## Broker operation

Setu uses its actual public framed protocol, including group join, durable offset
lookup, fetch, nack retry, and next-offset commit. Its standalone server in the
sibling project uses Java 26; Kram remains Java 25. The adapter supports hostname-
verified TLS when a secure Setu endpoint is configured. The development overlay
uses a private plaintext container network and persists Setu data in a volume.

Kafka uses all-acks/idempotent production and manual commits. Configure broker
authentication and trust through `KRAM_KAFKA_PROPERTIES`. A consumer only commits
acknowledged offsets, seeks back on nack, and rejoins after polling/commit errors.

Outbox delivery uses expiring tokens. Publication failure records bounded backoff;
an expired dispatcher can be replaced. A crash after publication but before database
acknowledgment can duplicate a wakeup. Workers still claim through the engine;
periodic durable scanning recovers work after broker loss, delivery duplication,
or a full local execution queue. In explicit `none` mode, a no-op polling transport
acknowledges wakeups while durable scans drive execution; unused notifications do
not accumulate indefinitely. Active workflow state remains available if transport
is enabled later.

## Security provisioning, rotation and revocation

The development CA and signing key are provisioning assets, never application
runtime mounts. Production should use an identity provider and organizational PKI.
The server accepts RS256 signatures from explicit public JWKs with at least 2048-bit
RSA keys, required issuer/audience/expiry/issue time/token ID, not-before validation,
actor kind and scopes. Unsigned tokens, arbitrary algorithms and remote `jku` headers
do not select trust material.

Generate a fresh token using the distribution classpath and `IdentityTool token`.
Pass private-key file, subject, actor kind, quoted scopes and lifetime in seconds
(maximum 86,400). Redirect its output to a protected token file; do not place it
in committed configuration. The provisioning script shows the exact invocation.

For JWT key rotation, add the new public key before distributing newly signed
tokens, then remove the old public key when old tokens should stop working.
Append a token's ID to `KRAM_JWT_REVOKED` to revoke it immediately; the
`IdentityTool revoke <token-file> <revocations-file>` command does this without
printing the token. The server rereads both inputs per request. File-based worker
tokens are reread per request, so an external credential agent can refresh them.

The server reloads PKCS12 stores for new handshakes. Replace leaf certificates
under the existing CA without restarting the server. Remove old trust anchors
to revoke them for new handshakes. Responses close HTTP connections, preventing
indefinite reuse of old TLS sessions. Worker HTTP clients load their TLS context
at startup; roll workers when replacing their TLS identities. For individual
identity revocation, revoke its tokens/issuance rights as well as its PKI credentials.

Never bypass certificate validation in production. Plain HTTP is allowed only
with explicit insecure mode and loopback binding. PostgreSQL/broker certificates
and authentication are separate from the API trust configuration.

## Metrics and readiness

Prometheus output includes workflow submissions/completions/duration, task
completions/duration/start delay, retries, dead letters, lease expirations, command
counts, broker publication failures/duration, outbox backlog/oldest age, active
instances/tasks/workers and queue depth. Counters are process-local; gauges come
from PostgreSQL. Scrape each server with an `ops:read` token. Metrics observer
failure cannot roll back an accepted task result.

Readiness checks database connectivity. Liveness describes the API process.
Broker outages are recoverable and do not make the database-backed runtime lose
work. Alert on outbox age, permanent task/compensation failures and expired worker
membership. Preserve database backups and audit history according to your policy.

## Kubernetes

Build/tag/load `kram:local` into the target development cluster, or replace the
manifest image with your registry tag. Provision credentials with a server SAN
matching `kram-api` (the current development script includes it). Create the
`kram-runtime` Secret from the generated files:

```powershell
kubectl create secret generic kram-runtime --from-file=db-password=.runtime/secrets/db-password --from-file=tls-password=.runtime/secrets/tls-password --from-file=jwks.json=.runtime/secrets/jwks.json --from-file=revocations.txt=.runtime/secrets/revocations.txt --from-file=worker-token=.runtime/secrets/worker-token --from-file=server.p12=.runtime/certs/server.p12 --from-file=local-worker.p12=.runtime/certs/local-worker.p12 --from-file=trust.p12=.runtime/certs/trust.p12
kubectl apply -f deploy/kubernetes/runtime.yaml
```

The manifests include a PostgreSQL PVC, two API/coordinator replicas, one worker,
secret projections, resource bounds, non-root execution and health probes. Each
additional worker needs a unique identity/token/certificate; provision separate
worker deployments or integrate workload identity. Update broker configuration
for a managed Setu/Kafka service. The included PostgreSQL StatefulSet is a single
development database, not a database HA operator or backup system.

## Verification sources

Implementation contracts follow [PostgreSQL transaction locking](https://www.postgresql.org/docs/current/explicit-locking.html),
[Kafka consumer offset ownership](https://kafka.apache.org/41/javadoc/org/apache/kafka/clients/consumer/KafkaConsumer.html),
and [Nimbus JWT verification](https://connect2id.com/products/nimbus-jose-jwt/examples/validating-access-tokens).
Native database tests use [Zonky embedded PostgreSQL](https://github.com/zonkyio/embedded-postgres).
Setu's protocol is checked against the local Setu source and its external broker.
