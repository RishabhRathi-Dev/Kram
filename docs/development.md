# Development, CI, and benchmarks

This guide covers local builds, verification, CI, and performance measurement.
Run commands from the repository root unless a different directory is shown.
For server configuration and deployment, see the [runtime guide](runtime.md).

## Contents

- [Prerequisites and first build](#prerequisites-and-first-build)
- [Tests](#tests)
- [Coverage and architecture checks](#coverage-and-architecture-checks)
- [Console and desktop development](#console-and-desktop-development)
- [Maintaining API and schema contracts](#maintaining-api-and-schema-contracts)
- [GitHub Actions](#github-actions)
- [Live Setu verification](#live-setu-verification)
- [JMH benchmarks](#jmh-benchmarks)
- [IntelliJ IDEA](#intellij-idea)

## Prerequisites and first build

| Tool | Requirement |
| --- | --- |
| Java | JDK 25, with `JAVA_HOME` pointing to the JDK and its `bin` directory on `PATH` |
| Maven | 3.9 or newer, available as `mvn` |
| Python | 3.10 or newer for certificate provisioning and verification tooling |
| PowerShell | Required for the included `.ps1` launch scripts |
| Rust and Trunk | Required only for console/desktop work; use the pinned toolchains in their module guides |

The demo needs no running database or broker. Runtime integration tests start
isolated native PostgreSQL and Kafka processes, and provision temporary TLS
certificates using Python and JDK `keytool`. Docker is not required. Maven
downloads dependencies and native PostgreSQL binaries on first use, so a fresh
checkout needs access to the configured artifact repositories.

```powershell
java -version
mvn -version
python --version
mvn clean verify
./scripts/run-demo.ps1 -SkipBuild
```

The demo exits after its workflow completes. For a persistent API and separate
worker, follow the [runtime setup](runtime.md).

## Tests

| Command | Checks |
| --- | --- |
| `mvn test` | Domain unit tests, generated DAG cases, broker envelopes/Kafka mocks, JWT verification, memory repository contracts, runtime ownership/membership policy, HTTP input-port isolation, compiled architecture/module boundaries |
| `mvn clean verify` | Everything above plus runtime integration and failure recovery |
| `mvn -Pcoverage clean verify` | The normal suite with HTML/XML coverage reports |
| `mvn -Pstress clean verify` | Normal suite plus concurrent workers with 2, 8, and 16 threads |
| `mvn "-Pcoverage,stress" clean verify` | All correctness checks, stress checks, and coverage together |
| `python scripts/check-coverage.py` | Enforce module floors from the combined report after a coverage build |
| `python -m unittest discover -s scripts/tests -v` | Benchmark summaries, coverage gates, Setu harness, and desktop release/publishing tooling (standard library only) |
| `python -m unittest discover -s examples/python/tests -v` | Python worker, event consumer, and migration examples |

Surefire runs `*Test`; Failsafe runs `*IT` during `integration-test` and verifies
results during `verify`. Always use `verify` for integration tests. The `stress`
JUnit tag is excluded by default and enabled by the Maven `stress` profile.

The generated DAG tests use fixed seeds, so failures can be reproduced. Repository
contract tests run against both memory and PostgreSQL adapters. Recovery tests
use controlled clocks rather than wall-clock sleeps. Stress tests check uniqueness,
attempt counts, and the actual number of concurrent handlers; they have bounded
deadlines and retry contention explicitly surfaced by the application port.

Reports:

* Unit/architecture/contract tests: each module's `target/surefire-reports/`
* Integration tests: each participating module's `target/failsafe-reports/`
* Runtime/recovery/stress tests: `kram-server/target/failsafe-reports/`
* Per-module coverage: each module's `target/site/jacoco/index.html`
* Combined runtime coverage:
  `kram-server/target/site/jacoco-aggregate/index.html`

## Coverage and architecture checks

The coverage profile produces reports; CI then runs `scripts/check-coverage.py` to
enforce [module coverage floors](../config/coverage-gates.json). Run both locally
to reproduce that gate:

```powershell
mvn -Pcoverage clean verify
python scripts/check-coverage.py
```

Per-module coverage contains that module's own tests; the combined runtime report
also includes code exercised through integration tests. A clean build avoids
accumulating data from older runs. Missing modules/counters, empty counters,
malformed reports, and below-floor measurements fail the check. Percentages are
compared before display rounding.

| Module | Minimum lines | Minimum branches |
| --- | ---: | ---: |
| Engine | 90% | 70% |
| Local API | 75% | Not gated |
| Worker | 70% | 45% |
| Persistence | 85% | 60% |
| Security | 60% | 45% |
| Broker contracts/codec | 90% | 80% |
| Kafka adapter | 85% | 60% |
| Server | 45% | 40% |

These floors protect the measured baseline with room for platform differences;
they are not coverage targets. Setu has its own live-test gate of 90% lines and
50% branches in [its coverage configuration](../config/setu-coverage-gates.json), because the normal suite skips the
external broker. Benchmark harness code is outside correctness coverage gates.

Architecture checks use the JDK Class-File API without adding a runtime library.
They enforce module dependencies, domain/application/port direction, inbound
adapter isolation, and composition-root wiring. Negative fixtures verify detection
of fully qualified field types and generic references, which import-only checks miss.

New orchestration behavior belongs in domain/application code behind engine-owned
ports. Adapters implement infrastructure details; composition roots wire them.

## Console and desktop development

Install the toolchains documented in the [console guide](../kram-console/README.md)
and [desktop guide](../kram-desktop/README.md). The Maven `console` profile builds
and packages the pinned Rust client, then checks the assets, Wasm MIME type, and
production content security policy:

```powershell
mvn "-Pcoverage,console" clean verify
python scripts/check-coverage.py
```

Run browser model and formatting checks from `kram-console/`:

```powershell
cargo fmt --check
cargo test --locked
```

Run native core checks from `kram-desktop/`:

```powershell
cargo fmt --check
cargo test --locked --no-default-features
```

CI runs both sets of Rust checks on Linux and Windows.
Linux needs `libdbus-1-dev` and `pkg-config` to compile the credential-store adapter;
core tests do not require a running Secret Service session.

After packaging the Windows desktop, run the same bundled-runtime verification
as CI from the repository root:

```powershell
python scripts/verify-desktop.py --executable kram-desktop/target/distribution/KramAdmin/kram-offline.exe --bundle kram-desktop/target/distribution/KramAdmin/runtime
```

This checks authenticated execution, encrypted backup/restore, wrong-passphrase
preservation, and restart durability with the distributed Java/PostgreSQL
executables. Installer packaging and release commands are maintained in the
[desktop guide](../kram-desktop/README.md). Validate Linux/macOS packaging on the
corresponding host; native core tests alone do not verify installers.

## Maintaining API and schema contracts

When changing an HTTP operation, update the JSON sources under
[`docs/openapi/`](openapi/) and regenerate the bundled specification:

```powershell
python -m pip install -r scripts/requirements-openapi.txt
python scripts/generate-openapi.py
```

Review the changes to
[`openapi.yaml`](../kram-server/src/main/resources/openapi.yaml) alongside the
server change. The generator validates bundled references and operation IDs;
`SwaggerDocumentationTest` checks the served contract during the Maven suite.

Database schema changes belong in a new versioned SQL migration under
`kram-persistence/src/main/resources/db/`, registered in
`PostgresWorkflowRepository`. Do not rewrite an applied migration: startup checks
its checksum. Extend repository contracts and schema-upgrade tests to cover both
new installations and upgrades from an existing database.

## GitHub Actions

The [CI workflow](../.github/workflows/ci.yml) runs on pushes, pull requests, and
manual dispatch:

1. Generate the OpenAPI YAML and pass that artifact to verification jobs.
2. On Linux and Windows, check the Rust console/native core, run the Java suite
   with coverage and console packaging, enforce coverage floors, run Python
   tooling/example checks, and execute the local demo.
3. On Windows, package and verify the desktop distribution, then upload installer,
   portable ZIP, checksum, and release metadata artifacts.
4. After verification passes, run concurrent-worker stress tests and JMH checks in
   separate Linux jobs. Upload test/coverage reports and benchmark results,
   including a readable summary and JVM/OS/CPU details.
5. For a `desktop-v*` tag push, publish the verified desktop release after
   verification, stress, and benchmark jobs pass.

Use **Actions -> CI -> Run workflow -> full_benchmarks** for longer JMH runs with
the GC profiler. Smoke checks run otherwise. CI validates that every benchmark
produced a finite positive measurement; it does not gate shared-runner timings.
The verification jobs need no deployment or external-service credentials. On the
default branch, a separate job can commit a changed generated OpenAPI contract
using the repository's `BOT_APP_ID` and `BOT_PRIVATE_KEY` GitHub App secrets.
Desktop tag releases use the scoped workflow token. See the
[desktop guide](../kram-desktop/README.md) for release requirements.

The normal verify suite includes native PostgreSQL contract/session/restart tests,
a real single-node Kafka broker in a separate JVM, HTTPS/mTLS/JWT remote execution
against PostgreSQL, cron recovery, outbox retry and saga compensation. Test data
is isolated under temporary or module target directories. Java child processes
are closed by test cleanup. The TLS tests invoke scripts/provision-dev.py.

## Live Setu verification

The independent [Setu workflow](../.github/workflows/setu-live.yml) runs on
broker/codec/harness changes and manual dispatch. It checks Linux and Windows in
`IN_MEMORY` and `FILE` modes. Setu
is checked out at a pinned source revision (overridable on manual dispatch), packaged
using Java 26, and launched as a separate process. Kram remains on Java 25 and has
no Maven dependency on Setu internals.

For local use, first package the separate Setu checkout with Java 26:

```powershell
# Run with Java 26 selected, from the Setu checkout.
mvn -pl setu-server -am -DskipTests package
```

Then run from Kram with both JDK locations supplied:

```powershell
python scripts/verify-setu.py --setu-home ../Setu --setu-java-home "$env:SETU_JAVA_HOME" --kram-java-home "$env:JAVA_HOME"
python scripts/verify-setu.py --storage-mode FILE --setu-home ../Setu --setu-java-home "$env:SETU_JAVA_HOME" --kram-java-home "$env:JAVA_HOME"
```

`SETU_JAVA_HOME` must point to JDK 26 and `JAVA_HOME` to JDK 25. The harness verifies
those versions; `--maven` can name a Maven executable when it is not on `PATH`. It
reads the packaged Setu checkout without changing it, binds a random loopback port,
waits for broker readiness, runs the live adapter test and its coverage gate, and
stops its processes on completion or failure. Data, broker/Maven logs, test XML,
coverage XML/gate results, JDK versions, and broker JAR hash are retained under a
fresh `.runtime/setu-live/` directory. CI uploads logs/results and source revision,
excluding broker data. A skipped or empty live test fails verification.

The live test establishes membership with probe messages before publishing the
test message exactly once. It nacks the first delivery and requires the same
envelope to be redelivered and acknowledged. Reaching a later barrier record
verifies that the acknowledgement advanced the subscription.

An already-running external broker can be used by setting `KRAM_TEST_SETU_HOST`
and optionally `KRAM_TEST_SETU_PORT` before `mvn verify`. Without those inputs, the
normal suite explicitly skips the external test; the dedicated harness supplies them.

Validate Docker/Compose and Kubernetes manifests in the target environment,
including mounted credentials and remote workers. JVM integration tests exercise
runtime behavior but do not start those deployment environments.

## JMH benchmarks

The benchmark module produces a standalone executable jar. Explicit annotation
processing generates the JMH harness on Java 25.

```powershell
mvn -pl kram-benchmark -am -DskipTests package
java -jar kram-benchmark/target/benchmarks.jar -l

# Short check that every benchmark starts and produces measurements.
java -jar kram-benchmark/target/benchmarks.jar 'io.kram.benchmark.*' -p taskCount=16 -wi 1 -i 1 -w 200ms -r 200ms -f 1 -foe true -rf json -rff kram-benchmark/target/results.json

# Full defaults: 16/128 tasks, 3 warmups + 5 measurements of 1 second, 2 JVM forks.
java -jar kram-benchmark/target/benchmarks.jar 'io.kram.benchmark.*' -prof gc -foe true -rf json -rff kram-benchmark/target/results.json

# Summarize and validate the results; no third-party packages are needed.
python scripts/summarize-benchmarks.py kram-benchmark/target/results.json
```

| Benchmark | Measurement boundary |
| --- | --- |
| `scheduleReadyTasks` | Schedule a fresh immutable aggregate of independent tasks |
| `claimTask` | Schedule and claim one task, including UUID generation |
| `recoverExpiredLease` | Advance one expired lease into retry state |
| `executeWorkflow` | Create the repository/service/worker, submit, execute every task sequentially, and check completion |

The first three report microseconds per operation. Workflow throughput reports
completed workflows per second, including construction and submission overhead;
it is not individual-task throughput. Return values are consumed by JMH. Immutable
fixtures are reused without modifying them, and each end-to-end operation uses a
fresh repository to avoid retaining completed workflows throughout the trial.

Each fork uses a 256 MiB heap. Full runs report GC allocation and collection metrics.
Compare results using the same JDK, JVM flags, workload, hardware, and background load.
Short smoke measurements only establish harness health. Current measurements cover
local orchestration; they do not include network transport or PostgreSQL latency.

## IntelliJ IDEA

Open the root `pom.xml` **as a project**, trust it, and load all Maven modules.
Set **File -> Project Structure -> Project SDK** to JDK 25 and language level to
25. Set both **Settings -> Build Tools -> Maven -> Runner -> JRE** and
**Maven -> Importing -> JDK for importer** to the project JDK. Bundled Maven is
sufficient. Reload Maven after changing the POM files.

Shared configurations are checked into `.run/` and use `$PROJECT_DIR$` rather than
developer-specific paths. They should appear in the Run configuration selector:

| Configuration | Behavior |
| --- | --- |
| **Kram Demo** | Build with IntelliJ and run the complete local composition; supports debugging |
| **Kram Run All** | Maven builds/packages all modules and runs correctness, recovery, stress, and coverage checks, then launches the local demo |
| **Kram Build** | Package the entire reactor without running tests |
| **Kram Unit Tests** | Run the quick unit/architecture/contract suite |
| **Kram Verify and Coverage** | Clean build, normal tests, integration checks, and coverage |
| **Kram Stress Tests** | Clean build including competing-worker scenarios |
| **Kram Benchmarks Smoke** | Package the benchmark reactor, then launch the forked smoke suite |
| **Kram Benchmarks Full** | Package the benchmark reactor, then launch full measurements with GC profiling |

Start with **Kram Run All** to check and run the current project. Its Maven step
produces the benchmark jar; use a benchmark configuration separately to measure it.
The demo exits after its DAG completes. Use scripts/run-runtime.ps1 for the separate
server and worker processes. Run JMH configurations normally rather than under
the debugger; use **Kram Demo** for breakpoints. Do not run clean builds concurrently
with benchmarks because they share `target/` output directories.

If configurations do not appear, reload the Maven project and use **Run -> Edit
Configurations**. Configuration names refer to Maven modules `kram-server` and
the root project; retain these module names on import. IntelliJ's annotation
processing configuration is already present; benchmark configurations build through
Maven so JMH's generated harness is available even on a fresh checkout.

References: [Maven Failsafe](https://maven.apache.org/surefire/maven-failsafe-plugin/),
[JMH](https://github.com/openjdk/jmh),
[JaCoCo Java 25 support](https://www.jacoco.org/jacoco/trunk/doc/changes.html),
[IntelliJ run configurations](https://www.jetbrains.com/help/idea/run-debug-configuration.html).
