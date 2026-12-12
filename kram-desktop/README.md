# Kram Admin desktop

Kram Admin embeds the same Leptos workflow designer as `/console/` in a Tauri native application. It manages HTTPS Kram servers and includes Java 25, PostgreSQL 18.7, the Kram API, scheduler, and worker for fully offline local execution. Starting an installed application does not download Java, PostgreSQL, or application dependencies.

## Build and verify

Build on the target operating system and architecture with JDK 25, Maven, Rust 1.88, the `wasm32-unknown-unknown` target, Trunk 0.21.14, and Node.js/npm. Tauri's platform prerequisites are required: Visual Studio C++ build tools on Windows, Xcode tools on macOS, or WebKitGTK 4.1/build dependencies on Linux. See [Tauri prerequisites](https://v2.tauri.app/start/prerequisites/).

```sh
rustup target add wasm32-unknown-unknown --toolchain 1.88.0
python scripts/package-desktop.py --java-home /path/to/jdk-25 --bundle-installer
python scripts/verify-desktop.py --executable kram-desktop/target/release/kram-offline
```

On Windows, use `kram-offline.exe` in the verification command. Pass `--maven /path/to/mvn.cmd` when Maven is not on PATH. The script performs a clean server package build, compiles the shared console with relative URLs, creates a Java runtime using `jlink`, downloads the exact native PostgreSQL artifact from Maven Central and verifies its SHA-512, then records SHA-256 hashes for every bundled runtime file. No machine credentials or data enter the package. Dependency versions are pinned in `Cargo.lock` and `package-lock.json`; third-party notices and Java legal files are retained.

The portable folder is `target/distribution/KramAdmin/`. Platform installers are under `target/release/bundle/`: NSIS on Windows, DMG on macOS, DEB on Linux. Windows NSIS includes the **offline** WebView2 installer; the portable executable requires WebView2 already installed. Linux packages declare their system WebKit dependencies. Building one platform does not cross-compile or verify another. Release signing/notarization uses the distributor's own signing identity and is not embedded in this repository.

CI builds and uploads the Windows installer, portable ZIP, SHA-256 checksums, and
source metadata. Matching `desktop-v<version>` tags publish a GitHub release only
after the full CI suite passes. See [desktop releases](../docs/desktop-releases.md)
for version updates, artifacts, and publication instructions.

`--skip-java-build`, `--skip-console-build`, and `--skip-native-build` reuse already-built inputs. Only use `--skip-java-build` after a clean Maven build so obsolete dependency JARs cannot enter the distribution. The installed desktop verifies bundled file hashes before starting the local runtime. It refuses an incompatible PostgreSQL major version instead of modifying data.

## Local testing ground

Choose **Local testing ground**, then **Start local runtime**. Create or import a workflow, validate it, publish it, and use the separate **Run** action. The local database persists definitions, drafts, schedules, workflow instances, task results and audit history between launches. `echo` and `fail` handlers are built in. Routed workflows, human tasks and the other server execution features use the same Kram engine as a remote deployment.

Install custom Java worker/provider JARs under the data directory's `plugins/` folder and restart the runtime. Providers implement `io.kram.worker.handler.TaskHandlerProvider` and declare their service provider in `META-INF/services/io.kram.worker.handler.TaskHandlerProvider`. Plugins run with your user privileges; install only code you trust. Remote deployment publishes workflow definitions and configuration; it does not install handler binaries or provision server hosts. Install compatible handlers on the destination server separately.

The panel displays the durable data directory. Its default comes from the operating system's local application data directory for `io.kram.admin`; the `offline/` child contains the database, logs, plugins, and backups. Set `KRAM_DESKTOP_DATA_DIR` to an absolute private directory to isolate a test environment. Unix directories are mode `0700`; Windows applies a protected DACL granting only the current user account and System. The account SID remains valid when PostgreSQL drops administrator group memberships. Keep this directory on a local disk. An exclusive file lock prevents two application instances from owning it simultaneously.

The native launcher starts PostgreSQL with SCRAM authentication on a loopback-only ephemeral port, then starts Java on another loopback-only port. A fresh signing key and operator token are created for every Java process. The token travels through a private readiness pipe to Rust; it is neither logged nor exposed to JavaScript. Requests from the WebView use the narrow native API bridge. Requests from another local process still require authentication. Closing the app stops Java, drains work, and stops PostgreSQL; a later launch recovers durable workflow state. Logs are `runtime.log` and `postgres.log` inside the offline directory.

The `kram-offline` executable exercises the same lifecycle without a window. Supply `--runtime BUNDLE_DIRECTORY --data PRIVATE_DATA_DIRECTORY`, send newline-delimited API JSON on stdin, and send `stop` to shut down. Readiness output contains status and the loopback origin, never the bearer token. This executable is intended for diagnostics and automated smoke tests.

## Remote servers and sign-in

Create a profile using a name and an **HTTPS origin**, such as `https://kram.example.com:8443`. A profile can additionally reference a PEM CA certificate and a PEM client certificate/private-key identity. Rust validates TLS using the OS trust roots plus the optional CA. It does not follow redirects or use ambient proxies. Only saved profile origins and Kram API paths can receive native requests.

Select the profile under **Remote server profiles and credentials**, then sign in with Auth0 or save an operator JWT. Each credential is stored in Windows Credential Manager, macOS Keychain, or Linux Secret Service and bound to both the profile ID and normalized HTTPS origin. It is never returned to the WebView or included in configuration exports. Linux requires an unlocked Secret Service session. Sign in again when an access token expires; refresh tokens are not persisted.

For Auth0, create a **Native** application with token endpoint authentication method **None**. Set `KRAM_AUTH0_DESKTOP_CLIENT_ID` on the server, alongside the Auth0 issuer/audience configuration described in [Auth0 setup](../docs/auth0.md). Register this exact callback:

```text
http://127.0.0.1:43821/callback
```

The native app uses the system browser, Authorization Code + S256 PKCE, one-use state and nonce, and validates the ID token's RS256 signature, issuer, audience, time claims and nonce before storing the API access token. A server profile's mTLS identity is never presented to Auth0. Another app using callback port 43821 must be closed before sign-in. No client secret belongs in the desktop application.

Changing the active environment or identity clears validation, publication and pending review state while retaining the local draft. The visible active environment controls catalog, draft, publish, Run and operations actions.

## Promotion and portable configuration

Choose a different remote profile in **Promote the current workflow to another server**. The desktop loads the destination's current revision, validates the candidate on that server, and requests its migration preview when a previous revision exists. A fresh destination requires revision 1; an existing destination requires its next revision. Revision adaptation is an explicit checkbox and changes only the reviewed destination candidate, leaving the source draft unchanged.

Review the destination name/origin, exact workflow JSON, revision, task mapping and instance impacts. Acknowledgment enables **Publish reviewed promotion**. Promotion explicitly uses `KEEP_EXISTING`; existing instances retain their revisions. It does not run the workflow. Edits, target changes, credential changes or environment changes invalidate the review. Concurrent destination revisions are rejected by the server; refresh and preview again.

**Move configuration and workflow** prepares portable JSON containing the exact current workflow and environment names/origins. Credentials and local certificate paths are excluded. Copy/save that JSON for transfer, or paste a bundle and explicitly import it on another machine. Import replaces the profile list and editor draft; it does not publish or execute workflows. Sign in separately on the destination machine.

## Backup, restore and upgrades

Create an encrypted offline backup before upgrades and important local experiments. Backup stops local execution and writes an AES-256 encrypted ZIP in `offline/backups/`, using the passphrase you provide. The archive contains the cold PostgreSQL data directory, database password and installation metadata. Keep the archive and passphrase separately. The passphrase is never saved; a lost passphrase cannot be recovered.

Restore requires an explicit file path, passphrase and replacement acknowledgment. It decrypts into staging, checks integrity and the PostgreSQL major version before replacing data, and preserves the previous database under `backups/before-restore-*`. A durable journal recovers an interrupted replacement before the next startup. Use cold database backups with the same operating system and architecture; use the portable configuration bundle or PostgreSQL logical export for platform migration. Start the local runtime after restoring. Wrong passphrases leave active data intact. Trusted plugin JARs are not included; restore compatible plugins separately.

When the bundled application/runtime changes within the same PostgreSQL major version, the launcher creates a private cold `pre-upgrade-*` snapshot before the Kram schema migrations run. These local snapshots inherit the data directory's access restrictions and are not encrypted exports. Keep them until the upgraded application and workflows are verified. There is no automatic retention deletion.

PostgreSQL major upgrades are **explicit**, not automatic. Keep the old application/runtime and its data, export a verified encrypted backup, then use PostgreSQL's supported `pg_upgrade` or logical dump/restore procedure with both versions available. Validate the resulting database and application migrations before switching production data. The compact bundled PostgreSQL runtime does not include every administration utility; use a matching full PostgreSQL distribution for a major migration. The app refuses a mismatched major version and leaves data intact. Never point a new major directly at an old data directory.

## Validation

`cargo test --manifest-path kram-desktop/Cargo.toml --no-default-features --locked` covers native trust boundaries, profile persistence, locking and backup behavior. `scripts/verify-desktop.py` starts the **bundled** executables, verifies unauthenticated access is rejected, runs a workflow to completion, checks encrypted backup/wrong-passphrase handling/restore, and restarts the process against durable data. Java `OfflineRuntimeIT` independently verifies API authentication, execution, restart persistence and token invalidation. CI exercises Windows packaging and bundled execution plus native core tests on Windows/Linux. macOS packaging is provided but needs validation on a macOS release host. An Auth0 tenant and release-signing credentials remain deployment configuration.
