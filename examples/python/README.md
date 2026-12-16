# Python integration example

Kram's engine runs on Java; applications and task handlers can run in another
language. This example processes an order using Python's standard library and
the same HTTPS/JSON API used by Kram's Java worker. An optional Kafka consumer
shows how an application can react to Kram's broker events.

Run commands from the repository root unless a step says otherwise. For server
configuration and the complete API, see the [runtime guide](../../docs/runtime.md).

## Contents

- [Example flow](#example-flow)
- [Files](#files)
- [Start the API](#start-the-api)
- [Run the order](#run-the-order)
- [Change a workflow and migrate existing instances](#change-a-workflow-and-migrate-existing-instances)
- [React to Kafka events](#react-to-kafka-events)
- [API and delivery details](#api-and-delivery-details)
- [Connection options](#connection-options)
- [Troubleshooting](#troubleshooting)
- [Verify the example](#verify-the-example)

## Example flow

```text
order.placed JSON event
        |
    submit.py -------- POST /workflows --------> Kram + PostgreSQL
                                                    |
    worker.py <------ claim / start / complete ------+
        |                                           |
validate order -> calculate total -> write receipt   |
                                                    |
    events.py <------ workflow audit over HTTPS -----+
        ^                                           |
        +------- optional Kafka workflow.changed ---+
```

The supplied order contains two books at USD 19.90 and one mug at USD 10.00.
Python validates it, calculates **USD 49.80** with `Decimal`, and writes a local
JSON receipt. No payment is charged and no email is sent.

## Files

| File | Role |
| --- | --- |
| [order-placed.json](order-placed.json) | Sample business event from a checkout application |
| [submit.py](submit.py) | Maps the business event to a workflow and submits it over HTTP |
| [worker.py](worker.py) | Registers Python handlers and executes leased tasks through the API |
| [handlers.py](handlers.py) | Validates orders, calculates decimal totals, and writes idempotent local receipts |
| [events.py](events.py) | Reads audit events, optionally reacting to Kafka notifications |
| [client.py](client.py) | Shared HTTPS, bearer-token, and JSON request code |
| [migrate.py](migrate.py) | Preview workflow changes, review mappings, and migrate existing instances atomically |
| [provision-worker.py](provision-worker.py) | Creates a separate development worker identity |
| [compose.kafka-host.yaml](compose.kafka-host.yaml) | Adds a loopback Kafka listener for a Python consumer running on the host |

## Start the API

Setup needs JDK 25 with `java` and `keytool` on `PATH`, Maven 3.9+, Python 3.10+,
and Docker with Compose. Once Kram and credentials are available, the Python
application scripts need only Python; they do not load Java libraries. The
development identity provisioning helper uses Java's `IdentityTool` from the
built server distribution.

```powershell
mvn -pl kram-server -am -DskipTests package
python scripts/provision-dev.py
python examples/python/provision-worker.py --runtime .runtime
docker compose up --build -d
```

If `.runtime` is already provisioned, skip `scripts/provision-dev.py`; it refuses
to overwrite credentials. If the Python worker token already exists, skip its
provisioning step as well, or use `--force` to renew an expired token.
On Linux, run `export KRAM_SECRETS_GID=$(id -g)` before
the Compose command. Wait for the `server` service to become healthy in
`docker compose ps`.

The Python worker gets its own `python-worker` JWT subject. Keep the Compose Java
worker running: the two workers advertise different handler types. Do not reuse
`.runtime/secrets/worker-token` for Python while the Java worker is running;
registering the same identity again fences the earlier process.

## Run the order

In terminal 1, submit the event and copy the printed workflow ID.

PowerShell:

```powershell
$submission = python examples/python/submit.py --event examples/python/order-placed.json | ConvertFrom-Json
$workflow = $submission.id
$workflow
```

POSIX shell:

```sh
workflow=$(python examples/python/submit.py --event examples/python/order-placed.json | python -c 'import json,sys; print(json.load(sys.stdin)["id"])')
printf '%s\n' "$workflow"
```

In terminal 2, start the observer. Replace `WORKFLOW_UUID` with the ID from
terminal 1; shell variables are not shared between terminals.

```sh
python examples/python/events.py --workflow WORKFLOW_UUID
```

In terminal 3, run the Python worker for that workflow:

```sh
python examples/python/worker.py --workflow WORKFLOW_UUID
```

The worker processes `validate/order`, `price/order`, and `receipt/order` in
dependency order. Both processes exit when the workflow reaches a terminal
state. The observer prints JSON audit events, including claims, starts, and
completions attributed to `python-worker`. The resulting receipt is under
`.runtime/python-example/receipts/`; its filename is derived from the task's
idempotency key. The workflow should finish as `COMPLETED`.

To keep a worker available for new orders, omit `--workflow`. It scans all active
workflows with pagination and claims only its registered Python handler types.
Use a separate worker identity for each concurrently running worker process.

### Retry an order submission

For a new order submission that you may need to retry, supply the event ID as
the key **on the first attempt**. Run this example twice with the same operator
token to see the same workflow ID both times.

```sh
python examples/python/submit.py --idempotency-key evt-order-1001
```

The first request creates a workflow (HTTP 201). If the response is lost, repeat
the command with the same event, key, and operator identity. Kram returns the
existing workflow's current summary (HTTP 200), even after completion. Changing
the definition while reusing a key for that identity returns HTTP 409.

Without `--idempotency-key`, each invocation creates a new workflow, even for the
same event ID. Reconcile a lost response before submitting again. Adding a key
later cannot recover an earlier unkeyed submission.

## Change a workflow and migrate existing instances

Save a complete successor definition with the same name and the next revision
number to `next-definition.json`. The operator needs `definition:write`:

```powershell
python examples/python/migrate.py --definition next-definition.json --plan-out migration.json
# Review the task impacts and edit migration.json for renames, resets, or resumeAt.
python examples/python/migrate.py --definition next-definition.json --migration migration.json
python examples/python/migrate.py --definition next-definition.json --migration migration.json --publish
```

The first two commands only preview. A blocked preview exits with code 2 and
includes reasons; no instances change. Publishing requires the explicit reviewed
mapping, checks it again, and atomically migrates the whole definition family.
Existing leases are fenced; preserved work retains its execution idempotency key.
Completed instances stay completed. See [migration semantics](../../docs/workflow-evolution.md#previewing-a-workflow-change)
for graph resume points, changed-task resets, concurrency, and compensation.

For long-running instances, add `--keep-existing` to the definition preview and
publication commands. New instances use the new revision while older ones keep
their state and leases. Release v2 and v3 this way, then migrate an older v1 instance
when ready:

```powershell
python examples/python/migrate.py --definition next-definition.json --migration migration.json --keep-existing --publish
$preview = python examples/python/migrate.py --workflow WORKFLOW_UUID | ConvertFrom-Json
# Review $preview; its route can include several saved revision mappings.
python examples/python/migrate.py --workflow WORKFLOW_UUID --target-revision $preview.toRevision --expected-version $preview.instances[0].version --apply
```

No `--migration` is needed to reuse saved mappings. If a historical step is
incompatible, supply a reviewed direct source-to-target mapping with `--migration`
for both preview and apply. The server checks the explicit target and instance
version. A changed instance requires a new preview; a newly published revision
does not silently change an already reviewed target. Short workflows can finish
on their original revision without migrating at all.

## React to Kafka events

The default example works with `KRAM_BROKER=none` and polls audit events over
HTTP. To see actual broker notifications, enable Kafka and its host listener:

```sh
python -m pip install -r examples/python/requirements-kafka.txt
docker compose -f compose.yaml -f compose.kafka.yaml -f examples/python/compose.kafka-host.yaml up --build -d
```

The additional overlay exposes Kafka on `127.0.0.1:19092` for host Python clients
while keeping `kafka:9092` for the containers. Its plaintext listener is for local
development. Submit a fresh order, then start the observer before its worker:

```sh
python examples/python/events.py --workflow WORKFLOW_UUID --bootstrap localhost:19092 --group python-order-events
```

Wait for the observer to print `Kafka observer ready`, then run the same
`worker.py --workflow WORKFLOW_UUID` command in another terminal.
The worker continues to claim through HTTP; the observer receives
`workflow.changed` messages from `kram-workflows`, decodes Kram's versioned binary
envelope, and fetches the workflow's audit events through HTTP. Notifications are
wakeups containing a workflow ID and version, rather than task assignments or
the full audit history. Publishing an arbitrary `order.placed` message to this
topic does not submit a workflow: `submit.py` demonstrates the application-side
adapter that performs that HTTP submission.

Kafka offsets are committed only after processing succeeds. The observer also
polls HTTP periodically so broker loss cannot hide a workflow's progress. Use a
different `--group` for each independent observer that should receive every
notification; observers sharing a consumer group divide messages between them.
`--kafka-config path/to/config.json` accepts additional Kafka client settings for
an existing authenticated broker; see the
[Confluent Python client documentation](https://docs.confluent.io/platform/current/clients/confluent-kafka-python/html/index.html).
If HTTP recovery observes completion before any matching Kafka notification,
the observer explicitly reports that it finished through polling. Submit a new
order and wait for Kafka readiness before starting its worker to see the broker
path.

## API and delivery details

The worker registers `kind: machine` with types `python.validate-order`,
`python.price-order`, and `python.write-receipt`. It follows
`register -> claim -> start -> complete/fail`, including the registration
generation and lease token in task commands. Task IDs are encoded as single URL
segments, so the `/` in these example IDs is preserved. Task input and output
values use Kram's string-to-string maps; the order's item list is JSON inside a
string value.

Kram provides at-least-once execution and delivery. The example uses
`workflowId/executionKey` to identify a logical execution across retries and
deduplicate receipt creation in its local state directory. That protection
depends on retaining the same directory. A real payment, email, or inventory
service needs an equivalent durable idempotency contract of its own.

`submit.py` sends the optional `--idempotency-key` as the `Idempotency-Key`
header. Keys must match `[A-Za-z0-9._:-]{1,128}`. Kram scopes each key to the
authenticated actor's kind and ID and compares the parsed workflow definition
on retry. Since task inputs are part of that definition, the example derives a
stable family name from the key and order inputs. Unkeyed submissions use a
fresh `python-order-<uuid>` name. A production event adapter should retain the
event, key, and resulting workflow ID together.

Audit polling uses the last processed sequence as its cursor. It is HTTP polling,
not a WebSocket or server-sent event stream. Restarting the observer replays
history; applications that perform side effects when handling audit events
should persist their cursor and deduplicate by `(workflowId, sequence)`.

## Connection options

The submission, worker, observer, and migration scripts accept these options:

| Option | Default / use |
| --- | --- |
| `--url` | `https://localhost:8443` |
| `--ca-file` | `.runtime/certs/ca.crt`; validates the server certificate |
| `--token-file` | `.runtime/secrets/admin-token` for submission, observation, and migration; `.runtime/secrets/python-worker-token` for work |
| `--cert-file`, `--key-file` | Optional PEM client identity when the server requires mTLS |

Token files are reread for each request. Development tokens expire after one day.
Renew the Python token with
`python examples/python/provision-worker.py --runtime .runtime --force`.
For the operator token, use the identity tooling described in the
[runtime guide](../../docs/runtime.md#security-provisioning-rotation-and-revocation).
The default Compose server does not require a client certificate. With mTLS,
the client certificate SAN must match the JWT subject; the provisioning helper
creates a JWT, not a Python client certificate. Keep certificate verification
enabled and supply a trusted CA for your deployment.

The observer accepts `--timeout` to bound its run. The worker's `--timeout`
applies only when `--workflow` is supplied; without it, the worker keeps polling
until stopped. Its `--state-dir` selects where receipt state is retained. Use
`--help` on each script for all options.

## Troubleshooting

| Symptom | What to check |
| --- | --- |
| Connection refused or API unavailable | Run `docker compose ps` and inspect `docker compose logs --tail=100 server`. Wait for server health before submitting. |
| TLS certificate verification fails | Check `--url` and `--ca-file`. For a development stack, use the CA from the same `.runtime` directory that provisioned the server. |
| HTTP 401 or 403 | Check token expiry, issuer, audience, and scopes. The Python worker needs its own token; a server configured for Auth0 does not accept locally signed development tokens. |
| Tasks remain pending | Confirm the Python worker is running and has a unique registered identity. The included Java worker does not advertise the Python handler types. |
| Observer exits before seeing a Kafka notification | Start a fresh order, wait for `Kafka observer ready`, then start the worker. HTTP polling may already have observed completion. |
| Migration exits with code 2 | Read the preview's blockers and revise the plan. The preview does not change instances. |

Restarting an observer replays audit history. Use the existing workflow ID
when investigating an incomplete run.

## Verify the example

From the repository root:

```sh
python -m unittest discover -s examples/python/tests -v
mvn -pl kram-server -am -Dit.test=PythonExamplesIT -Dsurefire.failIfNoSpecifiedTests=false -Dfailsafe.failIfNoSpecifiedTests=false verify
```

The integration test starts the real Java HTTP adapter and launches the Python
programs as separate processes, exercising their JSON and worker contracts.
The ordinary runtime suite separately covers PostgreSQL and HTTPS/mTLS.

See the [HTTP API](../../docs/runtime.md#http-api) for other language clients,
human tasks, cancellation, replay, and scheduling.
