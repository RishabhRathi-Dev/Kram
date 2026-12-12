# Kram Admin desktop

Kram Admin runs the [workflow designer and administration
console](../kram-console/README.md) in a native Tauri application. It manages HTTPS Kram
servers and includes Java 25, PostgreSQL, the Kram API, scheduler, and worker for
durable offline execution. Starting an installed application does not download Java,
PostgreSQL, or application dependencies.

Use this guide to build the application, manage local and remote environments, protect
local data, and prepare releases. Workflow authoring, human tasks, run monitoring, and
schedules are covered in the [console guide](../kram-console/README.md).

## Contents

- [Build and verify](#build-and-verify)
- [Local testing ground](#local-testing-ground)
- [Remote servers and sign-in](#remote-servers-and-sign-in)
- [Promotion and portable configuration](#promotion-and-portable-configuration)
- [Backup, restore and upgrades](#backup-restore-and-upgrades)
- [Releases and distribution](#releases-and-distribution)
- [Troubleshooting](#troubleshooting)
- [Validation](#validation)

## Build and verify

Build on the target operating system and architecture. The packaging script supports
Windows x64, macOS x64/ARM64, and glibc Linux x64/ARM64; it does not cross-compile or
verify a different platform.

| Tool | Requirement |
| --- | --- |
| Java | JDK 25, matching the target architecture; set `JAVA_HOME` or pass `--java-home` |
| Maven | The [Java build toolchain](../docs/development.md), available as `mvn` or supplied with `--maven` |
| Python | Use the CI version, Python 3.14, for the packaging and release scripts |
| Rust | Rust 1.88.0 through rustup, with `wasm32-unknown-unknown`; module toolchain files select the version |
| Trunk | Version 0.21.14 with locked dependencies |
| Node.js and npm | Required for the pinned Tauri installer CLI; Windows CI uses Node.js 22 |
| Native build tools | Visual Studio C++ build tools on Windows, Xcode tools on macOS, or WebKitGTK 4.1 and distribution build dependencies on Linux |

Install the platform dependencies described in the [Tauri
prerequisites](https://v2.tauri.app/start/prerequisites/). Linux also needs D-Bus
development libraries and `pkg-config` for credential storage; a running desktop session
needs an unlocked Secret Service.

Run commands from the repository root. In PowerShell, with `JAVA_HOME` set:

```powershell
rustup target add wasm32-unknown-unknown --toolchain 1.88.0
cargo +1.88.0 install trunk --version 0.21.14 --locked
python scripts/package-desktop.py --java-home "$env:JAVA_HOME" --bundle-installer
python scripts/verify-desktop.py --executable kram-desktop/target/distribution/KramAdmin/kram-offline.exe --bundle kram-desktop/target/distribution/KramAdmin/runtime
```

On macOS or Linux, use:

```sh
rustup target add wasm32-unknown-unknown --toolchain 1.88.0
cargo +1.88.0 install trunk --version 0.21.14 --locked
python scripts/package-desktop.py --java-home "$JAVA_HOME" --bundle-installer
python scripts/verify-desktop.py --executable kram-desktop/target/distribution/KramAdmin/kram-offline --bundle kram-desktop/target/distribution/KramAdmin/runtime
```

Use `python3` if that is the Python command on the build host. Pass
`--maven /path/to/mvn` or `--maven C:/path/to/mvn.cmd` when Maven is not on `PATH`. Omit
`--bundle-installer` to build the portable application without an installer.

The packaging script performs a clean server build, compiles the shared console with
relative asset URLs, creates a Java runtime using `jlink`, and downloads the pinned
PostgreSQL native artifact from Maven Central. It verifies the artifact's SHA-512
checksum and records SHA-256 hashes for bundled runtime files. The PostgreSQL artifact
version is defined in [package-desktop.py](../scripts/package-desktop.py). Dependencies
are locked in the Cargo and npm lockfiles. Third-party notices and Java legal files are
retained; machine credentials and runtime data are excluded.

| Output | Repository-relative location |
| --- | --- |
| Portable application | `kram-desktop/target/distribution/KramAdmin/` |
| Windows NSIS installer | `kram-desktop/target/release/bundle/nsis/` |
| macOS DMG | `kram-desktop/target/release/bundle/dmg/` |
| Linux DEB | `kram-desktop/target/release/bundle/deb/` |
| Staged Windows release files | `kram-desktop/target/release-assets/` |

Windows NSIS includes the offline WebView2 installer. The portable Windows application
requires WebView2 already installed. Linux packages declare their system WebKit
dependencies. Signing and notarization require the distributor's own identity and
configuration.

The `--skip-java-build`, `--skip-console-build`, and `--skip-native-build` options reuse
previously built inputs. Use `--skip-java-build` only after a clean Maven build so
obsolete dependency JARs cannot enter the distribution. The installed desktop verifies
runtime file hashes before starting local execution.

## Local testing ground

Choose **Local testing ground**, then **Start local runtime**. Create or import a
workflow, validate it, publish it, and use the separate **Run** action. The local
database persists definitions, drafts, schedules, workflow instances, task results and
audit history between launches. `echo` and `fail` handlers are built in. Routed
workflows, human tasks and the other server execution features use the same Kram engine
as a remote deployment.

### Custom task handlers

Install custom Java worker/provider JARs under the data directory's `plugins/` folder
and restart the runtime. Providers implement
`io.kram.worker.handler.TaskHandlerProvider` and declare their service provider in
`META-INF/services/io.kram.worker.handler.TaskHandlerProvider`. Plugins run with your
user privileges; install only code you trust. Remote deployment publishes workflow
definitions and configuration; it does not install handler binaries or provision server
hosts. Install compatible handlers on the destination server separately.

### Data directory and process lifecycle

The panel displays the durable data directory. Its default comes from the operating
system's local application data directory for `io.kram.admin`; the `offline/` child
contains the database, logs, plugins, and backups. Set `KRAM_DESKTOP_DATA_DIR` to an
absolute private directory to isolate a test environment. Unix directories are mode
`0700`; Windows applies a protected DACL granting only the current user account and
System. The account SID remains valid when PostgreSQL drops administrator group
memberships. Keep this directory on a local disk. An exclusive file lock prevents two
application instances from owning it simultaneously.

The native launcher starts PostgreSQL with SCRAM authentication on a loopback-only
ephemeral port, then starts Java on another loopback-only port. A fresh signing key and
operator token are created for every Java process. The token travels through a private
readiness pipe to Rust; it is neither logged nor exposed to JavaScript. Requests from
the WebView use the narrow native API bridge. Requests from another local process still
require authentication. Closing the app stops Java and PostgreSQL; a later launch
recovers durable workflow state. Logs are `runtime.log` and `postgres.log` inside the
offline directory.

### Command-line diagnostics

The `kram-offline` executable exercises the same lifecycle without a window. Supply
`--runtime BUNDLE_DIRECTORY --data PRIVATE_DATA_DIRECTORY`, send newline-delimited API
JSON on stdin, and send `stop` to shut down. Readiness output contains status and the
loopback origin, never the bearer token. This executable is intended for diagnostics and
automated smoke tests. For example, send this API request as one line:

```json
{"method":"GET","path":"/definitions"}
```

## Remote servers and sign-in

Create a profile using a name and an **HTTPS origin**, such as
`https://kram.example.com:8443`. A profile can additionally reference a PEM CA
certificate and a PEM client certificate/private-key identity. Rust validates TLS using
the OS trust roots plus the optional CA. It does not follow redirects or use ambient
proxies. Only saved profile origins and Kram API paths can receive native requests.

Select the profile under **Remote server profiles and credentials**, then sign in with
Auth0 or save an operator JWT. Each credential is stored in Windows Credential Manager,
macOS Keychain, or Linux Secret Service and bound to both the profile ID and normalized
HTTPS origin. It is never returned to the WebView or included in configuration exports.
Linux requires an unlocked Secret Service session. Sign in again when an access token
expires; refresh tokens are not persisted.

For Auth0, create a **Native** application with token endpoint authentication method
**None**. Set `KRAM_AUTH0_DESKTOP_CLIENT_ID` on the server, alongside the Auth0
issuer/audience configuration described in [Auth0 setup](../docs/auth0.md). Register
this exact callback:

```text
http://127.0.0.1:43821/callback
```

The native app uses the system browser, Authorization Code + S256 PKCE, one-use state
and nonce, and validates the ID token's RS256 signature, issuer, audience, time claims
and nonce before storing the API access token. A server profile's mTLS identity is never
presented to Auth0. Another app using callback port 43821 must be closed before sign-in.
No client secret belongs in the desktop application.

Changing the active environment or identity clears validation, publication and pending
review state while retaining the local draft. The visible active environment controls
catalog, draft, publish, Run and operations actions.

## Promotion and portable configuration

### Publish to another environment

Choose a different remote profile in **Promote the current workflow to another server**.
The desktop loads the destination's current revision, validates the candidate on that
server, and requests its migration preview when a previous revision exists. A fresh
destination requires revision 1; an existing destination requires its next revision.
Revision adaptation is an explicit checkbox and changes only the reviewed destination
candidate, leaving the source draft unchanged.

Review the destination name/origin, exact workflow JSON, revision, task mapping and
instance impacts. Acknowledgment enables **Publish reviewed promotion**. Promotion
explicitly uses `KEEP_EXISTING`; existing instances retain their revisions. It does not
run the workflow. Edits, target changes, credential changes or environment changes
invalidate the review. Concurrent destination revisions are rejected by the server;
refresh and preview again.

### Move configuration between machines

**Move configuration and workflow** prepares portable JSON containing the exact current
workflow and environment names/origins. Credentials and local certificate paths are
excluded. Copy/save that JSON for transfer, or paste a bundle and explicitly import it
on another machine. Import replaces the profile list and editor draft; it does not
publish or execute workflows. Restore any local certificate configuration and sign in
separately on the destination machine.

## Backup, restore and upgrades

### Create an encrypted backup

Create an encrypted offline backup before upgrades and important local experiments.
Backup stops local execution and writes an AES-256 encrypted ZIP in `offline/backups/`,
using a passphrase of at least 12 characters. The archive contains the cold PostgreSQL
data directory, database password and installation metadata. Keep the archive and
passphrase separately. The passphrase is never saved; a lost passphrase cannot be
recovered. Start the local runtime again when ready to resume work.

### Restore local data

Restore requires an explicit file path, passphrase and replacement acknowledgment. It
decrypts into staging, checks integrity and the PostgreSQL major version before
replacing data, and preserves the previous database under `backups/before-restore-*`. A
durable journal recovers an interrupted replacement before the next startup. Use cold
database backups with the same operating system and architecture; use the portable
configuration bundle or PostgreSQL logical export for platform migration. Start the
local runtime after restoring. Wrong passphrases leave active data intact. Trusted
plugin JARs are not included; restore compatible plugins separately.

### Application and database upgrades

When the bundled application/runtime changes within the same PostgreSQL major version,
the launcher creates a private cold `pre-upgrade-*` snapshot before the Kram schema
migrations run. These local snapshots inherit the data directory's access restrictions
and are not encrypted exports. Keep them until the upgraded application and workflows
are verified. There is no automatic retention deletion.

PostgreSQL major upgrades are **explicit**, not automatic. Keep the old
application/runtime and its data, export a verified encrypted backup, then use
PostgreSQL's supported `pg_upgrade` or logical dump/restore procedure with both versions
available. Validate the resulting database and application migrations before switching
production data. The compact bundled PostgreSQL runtime does not include every
administration utility; use a matching full PostgreSQL distribution for a major
migration. The app refuses a mismatched major version and leaves data intact. Never
point a new major directly at an old data directory.

## Releases and distribution

The [CI workflow](../.github/workflows/ci.yml) builds the Windows x64 NSIS installer and
portable distribution from the checked-out commit. It tests the portable bundle's actual
Java/PostgreSQL runtime, then uploads the `kram-admin-windows-x64` Actions artifact for
14 days. Branches, pull requests, and manual CI runs produce downloadable assets without
publishing a GitHub release.

The artifact contains exactly:

- `KramAdmin-<version>-windows-x64-setup.exe`
- `KramAdmin-<version>-windows-x64-portable.zip`, with a `KramAdmin/` top-level folder
- `SHA256SUMS`, covering both downloads
- `release-metadata.json`, recording the source commit, version, platform, sizes,
  and hashes

The installer includes the offline WebView2 installer, Java, PostgreSQL, and Kram. The
portable ZIP requires WebView2 already installed. Both retain third-party notices. These
artifacts are unsigned; distributor signing remains a separate release prerequisite
where required. Linux/macOS installers are not published by this workflow.

### Publish a desktop version

The desktop app's version is independent of the Java engine's Maven version. Before
creating a new version, update and commit matching versions in:

- `kram-desktop/tauri.conf.json`
- `kram-desktop/Cargo.toml` and its `kram-desktop` entry in `Cargo.lock`
- `kram-desktop/package.json`
- `kram-desktop/package-lock.json`, including `packages[""]`

Version checks accept `MAJOR.MINOR.PATCH` and optional SemVer prerelease suffixes, such
as `0.2.0-rc.1`. Build metadata suffixes are not supported for release names.

From the repository root, tag the reviewed commit with its matching desktop version. For
example, for version `0.1.0`:

```sh
git tag -a desktop-v0.1.0 <reviewed-commit> -m "Kram Admin 0.1.0"
git push origin desktop-v0.1.0
```

The tag push runs normal CI. The **Release desktop installer** job waits for both OS
verification jobs, concurrent-worker/recovery tests, and benchmarks. It downloads only
that run's installer artifact, verifies the metadata and hashes, and checks that the
remote tag still points to the tested commit. This release job has `contents: write`;
ordinary branch and pull-request builds cannot publish desktop releases.

Successful tagged builds publish a **Kram Admin <version>** GitHub release with all four
assets. Prerelease versions are marked as prereleases. Desktop releases do not change
the repository's global **Latest** release designation. No custom publishing secret is
needed; the job uses GitHub's scoped workflow token.

Tagged runs are not cancelled by newer runs. An existing release or draft for the same
tag causes publication to stop without replacing assets. If an upload was interrupted,
inspect its draft and resolve it explicitly before rerunning; do not move a published
tag to different source code. Normal build failures can be rerun from the Actions page.

### Prepare and check release assets

After building the installer with `scripts/package-desktop.py --bundle-installer`, stage
its release files from the repository root using the exact build commit and the tag
matching the desktop manifests:

```sh
python scripts/prepare-desktop-release.py --commit <40-character-build-commit> --tag desktop-v0.1.0
python scripts/publish-desktop-release.py --commit <40-character-build-commit> --tag desktop-v0.1.0 --check-only
```

Files are written under `kram-desktop/target/release-assets/` and stay outside Git. The
preparer rejects mismatched versions, unexpected files, symlinks, and altered runtime
manifest entries. `--check-only` verifies the staged assets without contacting GitHub or
publishing.

## Troubleshooting

| Symptom | Action |
| --- | --- |
| Local startup fails | Inspect `offline/runtime.log` and `offline/postgres.log`; check that the data directory is private, writable, and on a local disk. |
| Data directory is already in use | Close the other application instance or choose a separate absolute `KRAM_DESKTOP_DATA_DIR`. |
| A bundle checksum or PostgreSQL major check fails | Use the matching, complete application bundle. Preserve the data directory and follow the upgrade procedure above. |
| Remote TLS validation fails | Check the profile origin, CA trust, and any required PEM client identity against the server configuration. |
| Auth0 cannot open its callback | Ensure port `43821` is available and the Native application's callback matches exactly. |
| Credentials cannot be saved on Linux | Start and unlock the desktop Secret Service session. |
| A promoted workflow cannot execute a handler | Install the handler/provider JARs on the destination worker and check its advertised handler types. |
| Release staging rejects the version | Align every desktop manifest and lockfile version with the `desktop-v<version>` tag. |

## Validation

Run native model and lifecycle tests from `kram-desktop/`:

```powershell
cargo fmt --check
cargo test --no-default-features --locked
```

These checks cover native request boundaries, profile persistence, locking, private
permissions, backups, and restore recovery. The packaged runtime verification command in
[Build and verify](#build-and-verify) exercises the bundled executables, rejects
unauthenticated API requests, completes a workflow, checks encrypted backup/restore and
wrong-passphrase handling, and restarts against durable data. Java `OfflineRuntimeIT`
independently checks API authentication, execution, restart persistence, and token
invalidation.

CI checks native core behavior on Windows/Linux and Windows packaging with bundled
execution. Validate Linux/macOS installers on their matching release hosts. A
deployment's Auth0 tenant settings, GUI sign-in, and distributor signing require
verification with that deployment's configuration.
