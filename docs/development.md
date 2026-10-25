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
| `mvn test` | Domain unit tests, generated DAG cases, broker envelopes/Kafka mocks, JWT verification, memory repository contracts, architecture boundaries |
| `mvn clean verify` | Everything above plus runtime integration and failure recovery |
| `mvn -Pcoverage clean verify` | The normal suite with HTML/XML coverage reports |
| `mvn -Pstress clean verify` | Normal suite plus concurrent workers with 2, 8, and 16 threads |
| `mvn "-Pcoverage,stress" clean verify` | All correctness checks, stress checks, and coverage together |
| `python -m unittest discover -s scripts/tests -v` | Benchmark report validation tooling (Python 3.8+, standard library only) |

Surefire runs `*Test`; Failsafe runs `*IT` during `integration-test` and verifies
results during `verify`. Always use `verify` for integration tests. The `stress`
JUnit tag is excluded by default and enabled by the Maven `stress` profile.

The generated DAG tests use fixed seeds, so failures can be reproduced. Repository
contract tests can be extended for future PostgreSQL implementations. Recovery tests
use controlled clocks rather than wall-clock sleeps. Stress tests check uniqueness,
attempt counts, and the actual number of concurrent handlers; they have bounded
deadlines and retry contention explicitly surfaced by the application port.

Reports:

* Unit/architecture/contract tests: each module's `target/surefire-reports/`
* Runtime/recovery/stress tests: `kram-server/target/failsafe-reports/`
* Per-module coverage: `target/site/jacoco/index.html`
* Combined engine/API/worker/persistence/server coverage:
  `kram-server/target/site/jacoco-aggregate/index.html`

Coverage is reported without a percentage gate yet. Per-module coverage contains
that module's own tests; the combined runtime report also includes code exercised
through integration tests. A clean build avoids accumulating data from older runs.
Empty adapter modules have no coverage until they contain executable code.

## GitHub Actions

`.github/workflows/ci.yml` runs on pushes, pull requests, and manual dispatch:

1. Linux and Windows run the full normal suite, coverage, packaging, and the local demo.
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

To test the external Setu adapter, start a dedicated Setu broker from its separate
repository and set KRAM_TEST_SETU_HOST and optionally KRAM_TEST_SETU_PORT before
running verify. That test is explicitly skipped when no external broker is supplied.
Setu itself requires Java 26; the Kram test client and runtime remain Java 25.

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
The demo exits after its DAG completes. Reserved adapter modules are built, but have
no separate process to launch yet. Run JMH configurations normally rather than under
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
