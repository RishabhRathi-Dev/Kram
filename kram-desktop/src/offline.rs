use crate::Result;
use fs2::FileExt;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{
    collections::BTreeMap,
    fs::{self, File, OpenOptions},
    io::{BufRead, BufReader, Read, Write},
    net::TcpListener,
    path::{Path, PathBuf},
    process::{Child, Stdio},
    time::{Duration, Instant},
};

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Manifest {
    pub format: u32,
    pub java_major: u32,
    pub postgres_major: u32,
    pub engine_version: String,
    pub files: BTreeMap<String, String>,
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OfflineStatus {
    pub running: bool,
    pub data_directory: String,
    pub api_origin: Option<String>,
    pub postgres_major: Option<u32>,
    pub engine_version: Option<String>,
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Installation {
    format: u32,
    postgres_major: u32,
    bundle_hash: String,
}
#[derive(Deserialize)]
struct Ready {
    port: u16,
    token: String,
}

const RESTORED_COMPONENTS: [&str; 3] = ["database", "db-password", "installation.json"];
const RESTORE_JOURNAL: &str = "restore-journal.json";

#[derive(Clone, Debug, Serialize, Deserialize)]
struct RestoreJournal {
    format: u32,
    staging: String,
    preserved: String,
    originals: Vec<String>,
    committed: bool,
}

pub struct OfflineRuntime {
    pub data: PathBuf,
    pub bundle: PathBuf,
    java: Option<Child>,
    lock: Option<File>,
    pg_started: bool,
    pub session: Option<(String, String)>,
    manifest: Option<Manifest>,
}
impl OfflineRuntime {
    pub fn new(data: PathBuf, bundle: PathBuf) -> Self {
        Self {
            // Tauri's Windows resource_dir can use the verbatim \\?\ prefix.
            // PostgreSQL utilities pass their own paths through cmd.exe, which
            // cannot execute that spelling. Keep the equivalent ordinary path.
            data: dunce::simplified(&data).to_path_buf(),
            bundle: dunce::simplified(&bundle).to_path_buf(),
            java: None,
            lock: None,
            pg_started: false,
            session: None,
            manifest: None,
        }
    }
    pub fn status(&mut self) -> OfflineStatus {
        let running = self
            .java
            .as_mut()
            .is_some_and(|child| child.try_wait().ok().flatten().is_none());
        if !running {
            self.session = None;
        }
        OfflineStatus {
            running,
            data_directory: self.data.display().to_string(),
            api_origin: self.session.as_ref().map(|(url, _)| url.clone()),
            postgres_major: self.manifest.as_ref().map(|m| m.postgres_major),
            engine_version: self.manifest.as_ref().map(|m| m.engine_version.clone()),
        }
    }
    fn executable(&self, family: &str, name: &str) -> PathBuf {
        self.bundle.join(family).join("bin").join(if cfg!(windows) {
            format!("{name}.exe")
        } else {
            name.into()
        })
    }
    fn acquire(&mut self) -> Result<()> {
        if self.lock.is_some() {
            return recover_restore(&self.data);
        }
        crate::private_directory(&self.data)?;
        let file = OpenOptions::new()
            .create(true)
            .truncate(false)
            .read(true)
            .write(true)
            .open(self.data.join("runtime.lock"))
            .map_err(|e| e.to_string())?;
        file.try_lock_exclusive().map_err(|_| {
            "Another Kram Admin process owns this offline data directory".to_owned()
        })?;
        self.lock = Some(file);
        // A process can disappear between component renames. Recover before examining PG_VERSION
        // or invoking initdb, so interrupted restores can never masquerade as a new installation.
        recover_restore(&self.data)
    }
    pub fn start(&mut self) -> Result<OfflineStatus> {
        if self.status().running {
            return Ok(self.status());
        }
        self.acquire()?;
        let result = self.start_locked();
        if let Err(error) = result {
            let _ = self.stop();
            return Err(error);
        }
        Ok(self.status())
    }
    fn start_locked(&mut self) -> Result<()> {
        let manifest = verify_bundle(&self.bundle)?;
        if manifest.java_major != 25 {
            return Err("The bundled runtime must use Java 25".into());
        }
        let manifest_bytes =
            fs::read(self.bundle.join("manifest.json")).map_err(|e| e.to_string())?;
        let bundle_hash = format!("{:x}", Sha256::digest(&manifest_bytes));
        let database = self.data.join("database");
        let installed = self.data.join("installation.json");
        if database.join("PG_VERSION").exists() {
            let version =
                fs::read_to_string(database.join("PG_VERSION")).map_err(|e| e.to_string())?;
            if version.trim() != manifest.postgres_major.to_string() {
                return Err("Stored PostgreSQL data has a different major version; no startup or upgrade was attempted".into());
            }
            self.stop_orphan()?;
        }
        if installed.exists() {
            let previous: Installation =
                serde_json::from_slice(&fs::read(&installed).map_err(|e| e.to_string())?)
                    .map_err(|e| e.to_string())?;
            if previous.format != 1 || previous.postgres_major != manifest.postgres_major {
                return Err("PostgreSQL major version differs. Restore with the matching application version, then perform an explicit database migration; existing data was preserved.".into());
            }
            if previous.bundle_hash != bundle_hash && database.exists() {
                let backup = self
                    .data
                    .join("backups")
                    .join(format!("pre-upgrade-{}", uuid::Uuid::new_v4()));
                crate::private_directory(&backup)?;
                copy_tree(&database, &backup.join("database"))?;
                for name in ["db-password", "installation.json"] {
                    if self.data.join(name).exists() {
                        fs::copy(self.data.join(name), backup.join(name))
                            .map_err(|e| e.to_string())?;
                    }
                }
            }
        }
        if database.join("PG_VERSION").exists() {
            let version =
                fs::read_to_string(database.join("PG_VERSION")).map_err(|e| e.to_string())?;
            if version.trim() != manifest.postgres_major.to_string() {
                return Err("Stored PostgreSQL data has a different major version; no startup or upgrade was attempted".into());
            }
        }
        let password_file = self.data.join("db-password");
        if !password_file.exists() {
            crate::private_write(&password_file, crate::random_secret()?.as_bytes())?;
        }
        // A previous elevated attempt may have left an owner-group-only DACL.
        // Grant the retained account SID before initdb switches to its restricted token.
        crate::protect_private_file(&password_file)?;
        if !database.join("PG_VERSION").exists() {
            initialize_database(
                crate::hidden_command(&self.executable("postgres", "initdb"))
                    .arg("-D")
                    .arg(&database)
                    .args([
                        "-U",
                        "postgres",
                        "--auth-local=scram-sha-256",
                        "--auth-host=scram-sha-256",
                        "--encoding=UTF8",
                        "--locale=C",
                    ])
                    .arg(format!("--pwfile={}", password_file.display())),
            )?;
        }
        // The bootstrap port is selected locally; PostgreSQL validates that it can bind it.
        let port = TcpListener::bind("127.0.0.1:0")
            .map_err(|e| e.to_string())?
            .local_addr()
            .map_err(|e| e.to_string())?
            .port();
        let options = format!(
            "-h 127.0.0.1 -p {port} -c unix_socket_directories= -c password_encryption=scram-sha-256 -c max_connections=40 -c fsync=on -c synchronous_commit=on"
        );
        self.pg_started = true;
        run(
            crate::hidden_command(&self.executable("postgres", "pg_ctl"))
                .arg("start")
                .arg("-D")
                .arg(&database)
                .arg("-l")
                .arg(self.data.join("postgres.log"))
                .arg("-o")
                .arg(options)
                .args(["-w", "-t", "30"]),
        )?;
        let classpath = std::env::join_paths([
            self.bundle.join("kram.jar"),
            self.bundle.join("lib").join("*"),
            self.data.join("plugins").join("*"),
        ])
        .map_err(|e| e.to_string())?;
        crate::private_directory(&self.data.join("plugins"))?;
        let log = OpenOptions::new()
            .create(true)
            .append(true)
            .open(self.data.join("runtime.log"))
            .map_err(|e| e.to_string())?;
        let mut child = crate::hidden_command(&self.executable("java", "java"))
            .arg("-cp")
            .arg(classpath)
            .arg("io.kram.server.KramOfflineMain")
            .env(
                "KRAM_OFFLINE_DB_URL",
                format!("jdbc:postgresql://127.0.0.1:{port}/postgres"),
            )
            .env(
                "KRAM_OFFLINE_DB_PASSWORD",
                fs::read_to_string(&password_file).map_err(|e| e.to_string())?,
            )
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::from(log))
            .spawn()
            .map_err(|e| format!("Cannot start bundled Java: {e}"))?;
        let output = child
            .stdout
            .take()
            .ok_or_else(|| "Runtime readiness pipe missing".to_owned())?;
        let (sender, receiver) = std::sync::mpsc::channel();
        std::thread::spawn(move || {
            let mut reader = BufReader::new(output);
            let result = loop {
                let mut line = String::new();
                match reader.read_line(&mut line) {
                    Ok(0) => break Err("Runtime exited before readiness".into()),
                    Ok(_) => {
                        if let Some(json) = line.strip_prefix("KRAM_READY ") {
                            break Ok(json.to_owned());
                        }
                    }
                    Err(error) => break Err(error.to_string()),
                }
            };
            let _ = sender.send(result);
        });
        self.java = Some(child);
        let line = receiver
            .recv_timeout(Duration::from_secs(60))
            .map_err(|_| {
                "Offline runtime did not become ready; inspect runtime.log".to_owned()
            })??;
        let ready: Ready = serde_json::from_str(&line).map_err(|_| {
            "Offline runtime failed before readiness; inspect runtime.log".to_owned()
        })?;
        if ready.port == 0 || ready.token.is_empty() {
            return Err("Invalid offline readiness response".into());
        }
        self.session = Some((format!("http://127.0.0.1:{}", ready.port), ready.token));
        self.manifest = Some(manifest.clone());
        let installation = Installation {
            format: 1,
            postgres_major: manifest.postgres_major,
            bundle_hash,
        };
        atomic_write(
            &installed,
            &serde_json::to_vec_pretty(&installation).map_err(|e| e.to_string())?,
        )?;
        Ok(())
    }
    pub fn stop(&mut self) -> Result<()> {
        self.session = None;
        let mut errors = vec![];
        if let Some(mut child) = self.java.take() {
            if let Some(mut input) = child.stdin.take() {
                let _ = input.write_all(b"stop\n");
            }
            let deadline = Instant::now() + Duration::from_secs(35);
            while child.try_wait().map_err(|e| e.to_string())?.is_none() {
                if Instant::now() > deadline {
                    let _ = child.kill();
                    let _ = child.wait();
                    errors.push("Java exceeded its shutdown deadline".to_owned());
                    break;
                }
                std::thread::sleep(Duration::from_millis(50));
            }
        }
        if self.pg_started {
            if let Err(error) = self.stop_orphan() {
                errors.push(error);
            }
        }
        if !self.pg_started {
            self.lock = None;
        }
        if errors.is_empty() {
            Ok(())
        } else {
            Err(errors.join("; "))
        }
    }
    pub fn backup(&mut self, password: &str) -> Result<String> {
        if password.len() < 12 {
            return Err("Use a backup passphrase with at least 12 characters".into());
        }
        self.stop()?;
        self.acquire()?;
        self.stop_orphan()?;
        let output = self
            .data
            .join("backups")
            .join(format!("kram-{}.zip", uuid::Uuid::new_v4()));
        crate::private_directory(output.parent().unwrap())?;
        let result = write_backup(&self.data, &output, password);
        self.lock = None;
        if result.is_err() {
            let _ = fs::remove_file(&output);
        }
        result?;
        Ok(output.display().to_string())
    }
    pub fn restore(&mut self, backup: &Path, password: &str) -> Result<()> {
        self.stop()?;
        self.acquire()?;
        self.stop_orphan()?;
        let staging = self.data.join(format!("restore-{}", uuid::Uuid::new_v4()));
        let result = (|| {
            restore_backup(backup, &staging, password)?;
            let installation: Installation = serde_json::from_slice(
                &fs::read(staging.join("installation.json")).map_err(|e| e.to_string())?,
            )
            .map_err(|e| e.to_string())?;
            let manifest = verify_bundle(&self.bundle)?;
            let actual = fs::read_to_string(staging.join("database/PG_VERSION"))
                .map_err(|e| e.to_string())?;
            if installation.format != 1
                || installation.postgres_major != manifest.postgres_major
                || actual.trim() != manifest.postgres_major.to_string()
            {
                return Err(
                    "Backup PostgreSQL major version does not match the bundled runtime".into(),
                );
            }
            let preserved = self
                .data
                .join("backups")
                .join(format!("before-restore-{}", uuid::Uuid::new_v4()));
            crate::private_directory(&preserved)?;
            install_restored(&staging, &self.data, &preserved)?;
            Ok(())
        })();
        if staging.exists() && !self.data.join(RESTORE_JOURNAL).exists() {
            let _ = fs::remove_dir_all(&staging);
        }
        self.lock = None;
        result
    }
    fn stop_orphan(&mut self) -> Result<()> {
        let database = self.data.join("database");
        if !database.join("PG_VERSION").exists() {
            return Ok(());
        }
        let existing = crate::hidden_command(&self.executable("postgres", "pg_ctl"))
            .arg("status")
            .arg("-D")
            .arg(&database)
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status()
            .map_err(|e| e.to_string())?;
        if existing.success() {
            self.pg_started = true;
            run(
                crate::hidden_command(&self.executable("postgres", "pg_ctl"))
                    .args(["stop", "-m", "fast", "-w", "-t", "30"])
                    .arg("-D")
                    .arg(&database),
            )?;
            self.pg_started = false;
        } else if existing.code() != Some(3) {
            return Err(
                "Unable to verify whether the existing PostgreSQL instance is stopped".into(),
            );
        }
        self.pg_started = false;
        Ok(())
    }
}
impl Drop for OfflineRuntime {
    fn drop(&mut self) {
        let _ = self.stop();
    }
}

fn initialize_database(command: &mut std::process::Command) -> Result<()> {
    // initdb exits after its bootstrap child; unlike pg_ctl it does not leave a daemon.
    let output = command.output().map_err(|e| e.to_string())?;
    if output.status.success() {
        Ok(())
    } else {
        Err(format!(
            "PostgreSQL initialization failed: {}",
            String::from_utf8_lossy(&output.stderr)
                .chars()
                .take(3000)
                .collect::<String>()
        ))
    }
}
fn run(command: &mut std::process::Command) -> Result<()> {
    // pg_ctl daemonizes PostgreSQL. Captured pipes can remain open in its child process on
    // Windows, causing Command::output to wait indefinitely after pg_ctl has already exited.
    let status = command
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status()
        .map_err(|e| e.to_string())?;
    if status.success() {
        Ok(())
    } else {
        Err(format!(
            "Native database command failed ({status}); inspect postgres.log if present"
        ))
    }
}
pub fn verify_bundle(directory: &Path) -> Result<Manifest> {
    let manifest:Manifest=serde_json::from_slice(&fs::read(directory.join("manifest.json")).map_err(|_|"Bundled runtime is missing. Run scripts/package-desktop.py before building the desktop app.".to_owned())?).map_err(|e|e.to_string())?;
    if manifest.format != 1 || manifest.files.is_empty() {
        return Err("Unsupported runtime manifest".into());
    }
    for (name, expected) in &manifest.files {
        let relative = Path::new(name);
        if relative.is_absolute()
            || relative
                .components()
                .any(|c| !matches!(c, std::path::Component::Normal(_)))
        {
            return Err("Unsafe bundled manifest path".into());
        }
        let mut file = File::open(directory.join(relative))
            .map_err(|e| format!("Missing bundled file {name}: {e}"))?;
        let mut digest = Sha256::new();
        let mut buffer = [0u8; 65536];
        loop {
            let size = file.read(&mut buffer).map_err(|e| e.to_string())?;
            if size == 0 {
                break;
            }
            digest.update(&buffer[..size]);
        }
        if format!("{:x}", digest.finalize()) != *expected {
            return Err(format!("Bundled file checksum mismatch: {name}"));
        }
    }
    Ok(manifest)
}
fn copy_tree(source: &Path, target: &Path) -> Result<()> {
    crate::private_directory(target)?;
    for entry in fs::read_dir(source).map_err(|e| e.to_string())? {
        let entry = entry.map_err(|e| e.to_string())?;
        let kind = entry.file_type().map_err(|e| e.to_string())?;
        if kind.is_symlink() {
            return Err("Offline data backups cannot follow symbolic links".into());
        }
        if kind.is_dir() {
            copy_tree(&entry.path(), &target.join(entry.file_name()))?;
        } else {
            fs::copy(entry.path(), target.join(entry.file_name())).map_err(|e| e.to_string())?;
        }
    }
    Ok(())
}
fn install_restored(staging: &Path, data: &Path, preserved: &Path) -> Result<()> {
    let mut journal = RestoreJournal {
        format: 1,
        staging: staging
            .file_name()
            .and_then(|s| s.to_str())
            .ok_or("Invalid staging path")?
            .into(),
        preserved: preserved
            .file_name()
            .and_then(|s| s.to_str())
            .ok_or("Invalid preserved path")?
            .into(),
        originals: RESTORED_COMPONENTS
            .iter()
            .filter(|name| data.join(name).exists())
            .map(|s| (*s).into())
            .collect(),
        committed: false,
    };
    validate_journal(&journal)?;
    if staging != data.join(&journal.staging)
        || preserved != data.join("backups").join(&journal.preserved)
    {
        return Err("Restore directories must be inside the offline data directory".into());
    }
    if data.join(RESTORE_JOURNAL).exists() {
        return Err("An interrupted restore must be recovered before starting another".into());
    }
    atomic_write(
        &data.join(RESTORE_JOURNAL),
        &serde_json::to_vec(&journal).map_err(|e| e.to_string())?,
    )?;
    let result = (|| {
        for name in &journal.originals {
            durable_rename(&data.join(name), &preserved.join(name))?;
        }
        for name in RESTORED_COMPONENTS {
            durable_rename(&staging.join(name), &data.join(name))?;
        }
        journal.committed = true;
        atomic_write(
            &data.join(RESTORE_JOURNAL),
            &serde_json::to_vec(&journal).map_err(|e| e.to_string())?,
        )?;
        Ok(())
    })();
    if let Err(error) = result {
        if let Err(recovery) = recover_restore(data) {
            return Err(format!(
                "{error}; restore recovery is pending: {recovery}. Original data remains in {}",
                preserved.display()
            ));
        }
        return Err(error);
    }
    recover_restore(data)
}

fn validate_journal(journal: &RestoreJournal) -> Result<()> {
    let valid_name = |value: &str, prefix: &str| {
        value
            .strip_prefix(prefix)
            .is_some_and(|suffix| uuid::Uuid::parse_str(suffix).is_ok())
    };
    let unique: std::collections::HashSet<_> = journal.originals.iter().collect();
    if journal.format != 1
        || !valid_name(&journal.staging, "restore-")
        || !valid_name(&journal.preserved, "before-restore-")
        || unique.len() != journal.originals.len()
        || journal
            .originals
            .iter()
            .any(|name| !RESTORED_COMPONENTS.contains(&name.as_str()))
    {
        return Err("Invalid restore journal; offline data was preserved".into());
    }
    Ok(())
}

fn recover_restore(data: &Path) -> Result<()> {
    let path = data.join(RESTORE_JOURNAL);
    if !path.exists() {
        return Ok(());
    }
    let journal: RestoreJournal =
        serde_json::from_slice(&fs::read(&path).map_err(|e| e.to_string())?)
            .map_err(|e| format!("Cannot read restore journal; offline data was preserved: {e}"))?;
    validate_journal(&journal)?;
    let staging = data.join(&journal.staging);
    let preserved = data.join("backups").join(&journal.preserved);
    if journal.committed {
        if RESTORED_COMPONENTS
            .iter()
            .any(|name| !data.join(name).exists())
        {
            return Err(
                "Committed restore is incomplete; offline data and its backup were preserved"
                    .into(),
            );
        }
    } else {
        // Each rename is atomic. Presence in preserved identifies an original that moved;
        // absence identifies an original still in place, including a completed rollback step.
        for name in RESTORED_COMPONENTS.into_iter().rev() {
            let current = data.join(name);
            let original = preserved.join(name);
            let was_present = journal.originals.iter().any(|saved| saved == name);
            if original.exists() || !was_present {
                if current.exists() {
                    crate::private_directory(&staging)?;
                    let returned = staging.join(name);
                    if returned.exists() {
                        return Err(format!(
                            "Restore recovery found conflicting {name}; all copies were preserved"
                        ));
                    }
                    durable_rename(&current, &returned)?;
                }
                if was_present {
                    durable_rename(&original, &current)?;
                }
            } else if !current.exists() {
                return Err(format!(
                    "Restore recovery cannot locate original {name}; no new database was initialized"
                ));
            }
        }
    }
    fs::remove_file(&path).map_err(|e| e.to_string())?;
    sync_directory(data)?;
    if staging.exists() {
        fs::remove_dir_all(&staging).map_err(|e| e.to_string())?;
    }
    Ok(())
}

fn atomic_write(path: &Path, value: &[u8]) -> Result<()> {
    let temporary = path.with_extension(format!("{}.new", uuid::Uuid::new_v4()));
    crate::private_write(&temporary, value)?;
    let result = durable_rename(&temporary, path);
    if result.is_err() {
        let _ = fs::remove_file(&temporary);
    }
    result
}

fn durable_rename(source: &Path, target: &Path) -> Result<()> {
    #[cfg(windows)]
    {
        use std::os::windows::ffi::OsStrExt;
        use windows_sys::Win32::Storage::FileSystem::{
            MOVEFILE_REPLACE_EXISTING, MOVEFILE_WRITE_THROUGH, MoveFileExW,
        };
        let source: Vec<u16> = source.as_os_str().encode_wide().chain(Some(0)).collect();
        let target: Vec<u16> = target.as_os_str().encode_wide().chain(Some(0)).collect();
        if unsafe {
            MoveFileExW(
                source.as_ptr(),
                target.as_ptr(),
                MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH,
            )
        } == 0
        {
            return Err(std::io::Error::last_os_error().to_string());
        }
    }
    #[cfg(not(windows))]
    fs::rename(source, target).map_err(|e| e.to_string())?;
    if let Some(parent) = source.parent() {
        sync_directory(parent)?;
    }
    if target.parent() != source.parent() {
        if let Some(parent) = target.parent() {
            sync_directory(parent)?;
        }
    }
    Ok(())
}

fn sync_directory(path: &Path) -> Result<()> {
    #[cfg(unix)]
    File::open(path)
        .and_then(|file| file.sync_all())
        .map_err(|e| e.to_string())?;
    #[cfg(not(unix))]
    let _ = path; // Windows renames use MOVEFILE_WRITE_THROUGH above.
    Ok(())
}
fn write_backup(data: &Path, output: &Path, password: &str) -> Result<()> {
    if !data.join("database/PG_VERSION").exists() {
        return Err("There is no initialized offline database to back up".into());
    }
    let file = OpenOptions::new()
        .create_new(true)
        .write(true)
        .open(output)
        .map_err(|e| e.to_string())?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(output, fs::Permissions::from_mode(0o600))
            .map_err(|e| e.to_string())?;
    }
    let mut archive = zip::ZipWriter::new(file);
    fn add(
        archive: &mut zip::ZipWriter<File>,
        root: &Path,
        path: &Path,
        password: &str,
    ) -> Result<()> {
        if path.is_symlink() {
            return Err("Backup cannot contain symbolic links".into());
        }
        if path.is_dir() {
            let name = path
                .strip_prefix(root)
                .map_err(|e| e.to_string())?
                .to_string_lossy()
                .replace('\\', "/");
            archive
                .add_directory(
                    name,
                    zip::write::SimpleFileOptions::default().unix_permissions(0o700),
                )
                .map_err(|e| e.to_string())?;
            for entry in fs::read_dir(path).map_err(|e| e.to_string())? {
                add(
                    archive,
                    root,
                    &entry.map_err(|e| e.to_string())?.path(),
                    password,
                )?;
            }
        } else {
            let name = path
                .strip_prefix(root)
                .map_err(|e| e.to_string())?
                .to_string_lossy()
                .replace('\\', "/");
            let options = zip::write::SimpleFileOptions::default()
                .compression_method(zip::CompressionMethod::Deflated)
                .with_aes_encryption(zip::AesMode::Aes256, password);
            archive
                .start_file(name, options)
                .map_err(|e| e.to_string())?;
            std::io::copy(&mut File::open(path).map_err(|e| e.to_string())?, archive)
                .map_err(|e| e.to_string())?;
        }
        Ok(())
    }
    for name in ["database", "db-password", "installation.json"] {
        add(&mut archive, data, &data.join(name), password)?;
    }
    archive
        .finish()
        .map_err(|e| e.to_string())?
        .sync_all()
        .map_err(|e| e.to_string())
}
fn restore_backup(backup: &Path, staging: &Path, password: &str) -> Result<()> {
    crate::private_directory(staging)?;
    let mut archive = zip::ZipArchive::new(File::open(backup).map_err(|e| e.to_string())?)
        .map_err(|e| e.to_string())?;
    let mut total = 0u64;
    for index in 0..archive.len() {
        let mut entry = archive
            .by_index_decrypt(index, password.as_bytes())
            .map_err(|_| "Cannot decrypt backup. Check its passphrase and integrity.".to_owned())?;
        let name = entry
            .enclosed_name()
            .ok_or_else(|| "Unsafe backup path".to_owned())?;
        let top = name
            .components()
            .next()
            .and_then(|c| c.as_os_str().to_str())
            .unwrap_or("");
        if !matches!(top, "database" | "db-password" | "installation.json") || entry.is_symlink() {
            return Err("Backup contains an unsupported path".into());
        }
        total = total
            .checked_add(entry.size())
            .ok_or_else(|| "Backup too large".to_owned())?;
        if total > 100_000_000_000 {
            return Err("Backup exceeds 100 GB safety bound".into());
        }
        let path = staging.join(name);
        if entry.is_dir() {
            crate::private_directory(&path)?;
        } else {
            crate::private_directory(path.parent().unwrap())?;
            let mut output = OpenOptions::new()
                .create_new(true)
                .write(true)
                .open(path)
                .map_err(|e| e.to_string())?;
            std::io::copy(&mut entry, &mut output)
                .map_err(|e| format!("Backup integrity check failed: {e}"))?;
            output.sync_all().map_err(|e| e.to_string())?;
        }
    }
    if !staging.join("database/PG_VERSION").exists()
        || !staging.join("db-password").is_file()
        || !staging.join("installation.json").is_file()
    {
        return Err("Backup is incomplete".into());
    }
    sync_restore_directories(staging)?;
    Ok(())
}

fn sync_restore_directories(directory: &Path) -> Result<()> {
    for entry in fs::read_dir(directory).map_err(|e| e.to_string())? {
        let entry = entry.map_err(|e| e.to_string())?;
        if entry.file_type().map_err(|e| e.to_string())?.is_dir() {
            sync_restore_directories(&entry.path())?;
        }
    }
    sync_directory(directory)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn independent_managers_cannot_own_the_same_directory() {
        let dir = tempfile::tempdir().unwrap();
        let mut first = OfflineRuntime::new(dir.path().into(), PathBuf::new());
        let mut second = OfflineRuntime::new(dir.path().into(), PathBuf::new());
        first.acquire().unwrap();
        assert!(second.acquire().is_err());
        drop(first);
        assert!(second.acquire().is_ok());
    }
    #[test]
    fn backups_are_encrypted_and_preserve_database_bytes() {
        let dir = tempfile::tempdir().unwrap();
        fs::create_dir(dir.path().join("database")).unwrap();
        fs::create_dir(dir.path().join("database/pg_tblspc")).unwrap();
        fs::create_dir(dir.path().join("database/pg_twophase")).unwrap();
        fs::write(dir.path().join("database/PG_VERSION"), "18").unwrap();
        fs::write(dir.path().join("database/data"), b"durable workflows").unwrap();
        fs::write(dir.path().join("db-password"), "private-db-password").unwrap();
        fs::write(dir.path().join("installation.json"), "{}").unwrap();
        let archive = dir.path().join("backup.zip");
        write_backup(dir.path(), &archive, "long test passphrase").unwrap();
        assert!(restore_backup(&archive, &dir.path().join("wrong"), "wrong").is_err());
        restore_backup(
            &archive,
            &dir.path().join("restored"),
            "long test passphrase",
        )
        .unwrap();
        assert_eq!(
            fs::read(dir.path().join("restored/database/data")).unwrap(),
            b"durable workflows"
        );
        assert!(dir.path().join("restored/database/pg_tblspc").is_dir());
        assert!(dir.path().join("restored/database/pg_twophase").is_dir());
        assert!(
            !String::from_utf8_lossy(&fs::read(archive).unwrap()).contains("private-db-password")
        );
    }

    fn contents(root: &Path, value: &str) {
        crate::private_directory(&root.join("database")).unwrap();
        fs::write(root.join("database/PG_VERSION"), "18").unwrap();
        fs::write(root.join("database/data"), value).unwrap();
        fs::write(root.join("db-password"), format!("password-{value}")).unwrap();
        fs::write(
            root.join("installation.json"),
            format!("installation-{value}"),
        )
        .unwrap();
    }

    fn journal(data: &Path, original: bool) -> RestoreJournal {
        let journal = RestoreJournal {
            format: 1,
            staging: format!("restore-{}", uuid::Uuid::new_v4()),
            preserved: format!("before-restore-{}", uuid::Uuid::new_v4()),
            originals: if original {
                RESTORED_COMPONENTS
                    .iter()
                    .map(|name| (*name).into())
                    .collect()
            } else {
                vec![]
            },
            committed: false,
        };
        contents(&data.join(&journal.staging), "restored");
        crate::private_directory(&data.join("backups").join(&journal.preserved)).unwrap();
        atomic_write(
            &data.join(RESTORE_JOURNAL),
            &serde_json::to_vec(&journal).unwrap(),
        )
        .unwrap();
        journal
    }

    fn assert_contents(data: &Path, expected: &str) {
        assert_eq!(
            fs::read_to_string(data.join("database/data")).unwrap(),
            expected
        );
        assert_eq!(
            fs::read_to_string(data.join("db-password")).unwrap(),
            format!("password-{expected}")
        );
        assert_eq!(
            fs::read_to_string(data.join("installation.json")).unwrap(),
            format!("installation-{expected}")
        );
    }

    #[test]
    fn interrupted_restore_recovers_every_rename_boundary_before_startup() {
        for completed_steps in 0..=6 {
            let directory = tempfile::tempdir().unwrap();
            let data = directory.path();
            contents(data, "original");
            let journal = journal(data, true);
            let staging = data.join(&journal.staging);
            let preserved = data.join("backups").join(&journal.preserved);
            for (step, name) in RESTORED_COMPONENTS.iter().enumerate() {
                if step < completed_steps {
                    durable_rename(&data.join(name), &preserved.join(name)).unwrap();
                }
                if step + 3 < completed_steps {
                    durable_rename(&staging.join(name), &data.join(name)).unwrap();
                }
            }
            // Acquiring a fresh manager runs recovery before start_locked can invoke initdb.
            let mut runtime = OfflineRuntime::new(data.into(), PathBuf::new());
            runtime.acquire().unwrap();
            assert_contents(data, "original");
            assert!(!data.join(RESTORE_JOURNAL).exists());
            assert!(!staging.exists());
            recover_restore(data).unwrap();
        }
    }

    #[test]
    fn committed_restore_survives_restart_and_retains_previous_database() {
        let directory = tempfile::tempdir().unwrap();
        let data = directory.path();
        contents(data, "original");
        let mut journal = journal(data, true);
        let staging = data.join(&journal.staging);
        let preserved = data.join("backups").join(&journal.preserved);
        for name in RESTORED_COMPONENTS {
            durable_rename(&data.join(name), &preserved.join(name)).unwrap();
        }
        for name in RESTORED_COMPONENTS {
            durable_rename(&staging.join(name), &data.join(name)).unwrap();
        }
        journal.committed = true;
        atomic_write(
            &data.join(RESTORE_JOURNAL),
            &serde_json::to_vec(&journal).unwrap(),
        )
        .unwrap();
        recover_restore(data).unwrap();
        assert_contents(data, "restored");
        assert_contents(&preserved, "original");
        assert!(!data.join(RESTORE_JOURNAL).exists());
    }

    #[test]
    fn interrupted_first_restore_removes_partial_active_installation() {
        let directory = tempfile::tempdir().unwrap();
        let data = directory.path();
        let journal = journal(data, false);
        let staging = data.join(&journal.staging);
        durable_rename(&staging.join("database"), &data.join("database")).unwrap();
        recover_restore(data).unwrap();
        assert!(
            RESTORED_COMPONENTS
                .iter()
                .all(|name| !data.join(name).exists())
        );
        assert!(!data.join(RESTORE_JOURNAL).exists());
    }

    #[test]
    fn invalid_restore_journal_cannot_escape_data_directory() {
        let directory = tempfile::tempdir().unwrap();
        let data = directory.path();
        contents(data, "original");
        let mut journal = journal(data, true);
        journal.staging = "../outside".into();
        atomic_write(
            &data.join(RESTORE_JOURNAL),
            &serde_json::to_vec(&journal).unwrap(),
        )
        .unwrap();
        assert!(recover_restore(data).is_err());
        assert_contents(data, "original");
    }

    #[test]
    fn installation_metadata_is_replaced_atomically() {
        let directory = tempfile::tempdir().unwrap();
        let file = directory.path().join("installation.json");
        atomic_write(&file, b"original").unwrap();
        atomic_write(&file, b"replacement").unwrap();
        assert_eq!(fs::read(&file).unwrap(), b"replacement");
        assert_eq!(fs::read_dir(directory.path()).unwrap().count(), 1);
    }
}
