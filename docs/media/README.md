# Documentation media

The [visual tour](../visual-tour.md) uses these repository-owned captures. They
were recorded from the Rust/Leptos browser console with a fresh PostgreSQL
database, the real Kram engine, and its built-in `echo` worker. No responses or
task states are mocked. The parallel-loop screenshot is an editor view; only
the diamond workflow is executed in the recording.

| Asset | Shows |
| --- | --- |
| `workflow-designer.png` | Diamond graph and selected task properties |
| `completed-run.png` | Actual completed run and four successful tasks; cropped to the run inspector |
| `parallel-loop.png` | Named routes, parallel branches, and a human review task |
| `publish-run-inspect.gif` | Continuous viewport capture of validation, publication, execution, and audit inspection |
| `capture.json` | Browser, viewport, definition revision, and verified task states |

PNG screenshots retain the original browser pixels. The silent GIF samples the
viewport roughly twice per second, preserves elapsed timing, and reduces the
palette to 128 colors. It loops automatically. Use the PNGs for static viewing
and readable task details. The recording includes deliberate reading pauses;
it is not a benchmark.

## Refresh the captures

Run these commands from the repository root. Use Node.js, Python 3.11+, and
locally built Java/PostgreSQL binaries from the
[desktop package](../../kram-desktop/README.md#build-and-verify). The capture
launcher reads that package's `runtime/` directory. Build the current console
into the server so captures match the source:

```powershell
mvn -Pconsole -pl kram-server -am -DskipTests package
```

Install capture-only dependencies in ignored directories:

```powershell
npm install --prefix .runtime/media-tools --no-save playwright@1.62.1
node .runtime/media-tools/node_modules/playwright/cli.js install chromium
python -m venv .runtime/media-venv
.runtime/media-venv/Scripts/python.exe -m pip install Pillow==13.0.0
$env:NODE_PATH = (Resolve-Path .runtime/media-tools/node_modules).Path
```

On Unix, use `.runtime/media-venv/bin/python` and export `NODE_PATH` instead of
using PowerShell environment syntax. The scripts themselves support both OSes.
An existing Chrome executable can be selected with `KRAM_MEDIA_BROWSER`; the
default is Playwright's installed Chromium.

Start a disposable runtime in one terminal. The data directory must not already
exist; choose a fresh path for each session. The helper uses loopback interfaces,
private credentials, and an independent database. It runs the actual offline
server and worker, with no desktop window required.

```powershell
python scripts/media/start-runtime.py --data .runtime/media-refresh
```

When it prints readiness, run this in a second terminal with `NODE_PATH` set:

```powershell
$demo = Get-Content -Raw .runtime/media-refresh/status.json | ConvertFrom-Json
$env:KRAM_MEDIA_ORIGIN = $demo.origin
$env:KRAM_MEDIA_TOKEN_FILE = $demo.tokenFile
node scripts/capture-media.cjs
```

The script publishes `diamond-media-demo` and starts one run. It refuses remote
origins and a previously published name. If retrying within the same runtime,
set `KRAM_MEDIA_WORKFLOW` to a new name. Keep the token file in `.runtime/`;
the script reads it privately, closes the credential panel before recording,
and logs only sanitized failure information.

Capture prints a unique frame directory beneath `.runtime/`. Encode that exact
directory, substituting its printed name below:

```powershell
.runtime/media-venv/Scripts/python.exe scripts/encode-media.py .runtime/media-frames-XXXXXX
```

Screenshots and metadata are staged until capture and GIF encoding succeed.
The encoder then replaces the five assets in this directory. The scripts check
that publication created no run, the worker completed all four tasks, audit
events loaded, and the console reported no JavaScript errors. Inspect all three
PNGs and play the GIF before committing. Check that graph nodes, outcomes,
completion states, and captions remain readable and that no credentials or
private data appear. Keep intermediate frames and runtime files out of Git.

Stop the runtime with Ctrl+C in its terminal, or create its stop file:

```powershell
New-Item -ItemType File .runtime/media-refresh/stop
```

Shutdown stops Java and PostgreSQL and removes the operator token. The helper
also stops after two hours. The isolated database and logs remain in the ignored
data directory for troubleshooting.
