# Development, CI, and benchmarks

Use JDK 25 and Maven 3.9 or newer. Set `JAVA_HOME` to the JDK and put Maven and
`$JAVA_HOME/bin` on your PATH. No running database or broker is required for the
small local demo. The runtime server uses PostgreSQL. Integration tests start
isolated native PostgreSQL and Kafka processes and provision temporary TLS
certificates using Python 3.10+ and JDK keytool. No Docker installation is required
for these tests; Maven downloads the native PostgreSQL binaries on first use.

## Tests

| Command | Checks |
| --- | --- |
| `mvn test` | Domain unit tests, generated DAG cases, broker envelopes/Kafka mocks, JWT verification, memory repository contracts, runtime ownership/membership policy, HTTP input-port isolation, compiled architecture/module boundaries |
| `mvn clean verify` | Everything above plus runtime integration and failure recovery |
| `mvn -Pcoverage clean verify` | The normal suite with HTML/XML coverage reports |
| `mvn -Pstress clean verify` | Normal suite plus concurrent workers with 2, 8, and 16 threads |
| `mvn "-Pcoverage,stress" clean verify` | All correctness checks, stress checks, and coverage together |
| `python scripts/check-coverage.py` | Enforce module floors from the combined report after a coverage build |
| `python -m unittest discover -s scripts/tests -v` | Benchmark summaries, coverage gates, and Setu harness validation (standard library only) |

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
* Runtime/recovery/stress tests: `kram-server/target/failsafe-reports/`
* Per-module coverage: `target/site/jacoco/index.html`
* Combined engine/API/worker/persistence/server coverage:
  `kram-server/target/site/jacoco-aggregate/index.html`

The coverage profile produces reports; CI then runs scripts/check-coverage.py to
enforce config/coverage-gates.json. Run both locally to reproduce that gate.
Per-module coverage contains that module's own tests; the combined runtime report
also includes code exercised through integration tests. A clean build avoids
accumulating data from older runs. Missing modules/counters, empty counters,
malformed reports, and below-floor measurements fail the check. Percentages are
compared before display rounding.

| Module | Minimum lines | Minimum branches |
| --- | ---: | ---: |
| Engine | 90% | 70% |
| Local API | 75% | No branches |
| Worker | 70% | 45% |
| Persistence | 85% | 60% |
| Security | 60% | 45% |
| Broker contracts/codec | 90% | 80% |
| Kafka adapter | 85% | 60% |
| Server | 45% | 40% |

These floors protect the measured baseline with room for platform differences;
they are not coverage targets. Setu has its own live-test gate of 90% lines and
50% branches in config/setu-coverage-gates.json, because the normal suite skips the
external broker. Benchmark harness code is outside correctness coverage gates.

Architecture checks use the JDK Class-File API without adding a runtime library.
They enforce module dependencies, domain/application/port direction, inbound
adapter isolation, and composition-root wiring. Negative fixtures verify detection
of fully qualified field types and generic references, which import-only checks miss.

## Development follow-up

The README's capability list is implemented. Coverage gates and automated live
Setu verification are in place. Remaining deployment verification has the following
explicit boundaries:

* Validate Docker/Compose overlays and Kubernetes manifests in the target runtimes,
  including mounted credentials and remote workers. JVM tests do not validate those deployments.

New orchestration behavior belongs in domain/application code behind engine-owned
ports. Adapters implement infrastructure details; composition roots wire them.

The [Rust workflow designer handoff](workflow-designer.md) records the original
design. The console now covers authoring, revisions, operations, and Auth0;
see [console development](../kram-console/README.md) and the
[desktop administration workspace](../kram-desktop/README.md).
`mvn -Pcoverage,console clean verify` also builds and packages the pinned Rust client
and checks its actual assets, Wasm MIME type, and production content security policy.
Run `cargo test --locked` and `cargo fmt --check` from `kram-console/` for the
browser model and formatting checks. CI runs these checks on Linux and Windows.
The native administration core is checked with `cargo test --locked
--no-default-features` and `cargo fmt --check` from `kram-desktop/` on both hosts.
Linux needs `libdbus-1-dev` and `pkg-config` to compile the credential-store adapter;
core tests do not require a running Secret Service session.

Windows CI additionally packages the desktop with bundled Java/PostgreSQL and
runs `python scripts/verify-desktop.py --executable
kram-desktop/target/release/kram-offline.exe`. This checks authenticated execution,
encrypted backup/restore, wrong-passphrase preservation, and restart durability
using the actual bundled executables. Linux/macOS desktop packaging needs
verification on the corresponding host; core tests alone do not verify installers.

## GitHub Actions

`.github/workflows/ci.yml` runs on pushes, pull requests, and manual dispatch:

1. Linux and Windows run the full normal suite, coverage gates, packaging, and the local demo.
2. After those pass, Linux runs the stress suite and JMH smoke checks in separate jobs.
3. Test, coverage, and benchmark artifacts are uploaded. The benchmark job also writes
   a readable summary and records JVM/OS/CPU details.

Use **Actions -> CI -> Run workflow -> full_benchmarks** for longer JMH runs with
the GC profiler. Smoke checks run otherwise. CI validates that every benchmark
produced a finite positive measurement; it does not gate shared-runner timings.
No deployment or external-service credentials are needed.

The normal verify suite includes native PostgreSQL contract/session/restart tests,
a real single-node Kafka broker in a separate JVM, HTTPS/mTLS/JWT remote execution
against PostgreSQL, cron recovery, outbox retry and saga compensation. Test data
is isolated under temporary or module target directories. Java child processes
are closed by test cleanup. The TLS tests invoke scripts/provision-dev.py.

## Live Setu verification

The independent .github/workflows/setu-live.yml runs on broker/codec/harness changes
and manual dispatch. It checks Linux and Windows in IN_MEMORY and FILE modes. Setu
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

SETU_JAVA_HOME must point to JDK 26 and JAVA_HOME to JDK 25. The harness verifies
those versions; --maven can name a Maven executable when it is not on PATH. It
reads the packaged Setu checkout without changing it, binds a random loopback port,
waits for broker readiness, runs the live adapter test and its coverage gate, and
stops its processes on completion or failure. Data, broker/Maven logs, test XML,
coverage XML/gate results, JDK versions, and broker JAR hash are retained under a
fresh .runtime/setu-live/ directory. CI uploads logs/results and source revision,
excluding broker data. A skipped or empty live test fails verification.

The live test establishes membership with probe messages before publishing the
test message exactly once. It nacks the first delivery and requires the same
envelope to be redelivered and acknowledged. Reaching a later barrier record
verifies that the acknowledgement advanced the subscription.

An already-running external broker can still be used by setting KRAM_TEST_SETU_HOST
and optionally KRAM_TEST_SETU_PORT before mvn verify. Without those inputs, the
normal suite explicitly skips the external test; the dedicated harness supplies them.

A GitHub-hosted run starts after these files are pushed; local verification does
not validate hosted runner behavior or repository branch-protection settings.
Docker/Compose and Kubernetes manifests need their runtimes in the target
environment; JVM integration tests do not prove a container deployment.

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

# Optional, requires Python 3.8+ and no third-party packages.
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
