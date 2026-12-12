# Desktop installers and releases

CI builds the Windows x64 NSIS installer and portable distribution from the
checked-out commit. It tests the portable bundle's actual Java/PostgreSQL runtime,
then uploads the `kram-admin-windows-x64` Actions artifact for 14 days. Branches,
pull requests, and manual CI runs produce downloadable assets without publishing
a GitHub release.

The artifact contains exactly:

- `KramAdmin-<version>-windows-x64-setup.exe`
- `KramAdmin-<version>-windows-x64-portable.zip`, with a `KramAdmin/` top-level folder
- `SHA256SUMS`, covering both downloads
- `release-metadata.json`, recording the source commit, version, platform, sizes,
  and hashes

The installer includes the offline WebView2 installer, Java, PostgreSQL, and Kram.
The portable ZIP requires WebView2 already installed. Both retain third-party
notices. These artifacts are unsigned; distributor signing remains a separate
release prerequisite where required. Linux/macOS installers are not published by
this workflow.

## Publish a desktop version

Use the desktop app's version, currently `0.1.0`, independently of the Java
engine's Maven version. Before creating a new version, update and commit matching
versions in:

- `kram-desktop/tauri.conf.json`
- `kram-desktop/Cargo.toml` and its `kram-desktop` entry in `Cargo.lock`
- `kram-desktop/package.json`
- `kram-desktop/package-lock.json`, including `packages[""]`

Version checks accept `MAJOR.MINOR.PATCH` and optional SemVer prerelease suffixes,
such as `0.2.0-rc.1`. Build metadata suffixes are not supported for release names.

After reviewing the intended commit, create and push its matching tag:

```sh
git tag -a desktop-v0.1.0 <reviewed-commit> -m "Kram Admin 0.1.0"
git push origin desktop-v0.1.0
```

The tag push runs normal CI. The **Release desktop installer** job waits for both
OS verification jobs, concurrent-worker/recovery tests, and benchmarks. It
downloads only that run's installer artifact, verifies the metadata and hashes,
and checks that the remote tag still points to the tested commit. Only this job
has `contents: write`; branch and pull-request builds cannot publish releases.

Successful tagged builds publish a **Kram Admin <version>** GitHub release with
all four assets. Prerelease versions are marked as prereleases. Desktop releases
do not change the repository's global **Latest** release designation. No custom
publishing secret is needed; the job uses GitHub's scoped workflow token.

Tagged runs are not cancelled by newer runs. An existing release or draft for
the same tag causes publication to stop without replacing assets. If an upload
was interrupted, inspect its draft and resolve it explicitly before rerunning;
do not move a published tag to different source code. Normal build failures can
be rerun from the Actions page.

## Prepare and check assets locally

After building the installer with `scripts/package-desktop.py --bundle-installer`,
stage its release files using the exact build commit:

```sh
python scripts/prepare-desktop-release.py --commit <40-character-build-commit> --tag desktop-v0.1.0
python scripts/publish-desktop-release.py --commit <40-character-build-commit> --tag desktop-v0.1.0 --check-only
```

Files are written under `kram-desktop/target/release-assets/` and stay outside Git.
The preparer rejects mismatched versions, unexpected files, symlinks, and altered
runtime manifest entries. `--check-only` verifies the staged assets without
contacting GitHub or publishing. For installation, local execution, backups, and
Auth0 setup, see the [desktop guide](../kram-desktop/README.md).
