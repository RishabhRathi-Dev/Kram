pub mod auth;
pub mod offline;
pub mod profiles;

pub type Result<T> = std::result::Result<T, String>;

pub fn random_secret() -> Result<String> {
    use base64::Engine;
    let mut bytes = [0u8; 32];
    getrandom::fill(&mut bytes).map_err(|e| e.to_string())?;
    Ok(base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(bytes))
}

pub fn private_directory(path: &std::path::Path) -> Result<()> {
    std::fs::create_dir_all(path).map_err(|e| e.to_string())?;
    #[cfg(windows)]
    private_windows_acl(path)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o700))
            .map_err(|e| e.to_string())?;
    }
    Ok(())
}

pub fn private_write(path: &std::path::Path, value: &[u8]) -> Result<()> {
    use std::io::Write;
    let mut options = std::fs::OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut file = options.open(path).map_err(|e| e.to_string())?;
    #[cfg(windows)]
    private_windows_acl(path)?;
    file.write_all(value)
        .and_then(|_| file.sync_all())
        .map_err(|e| e.to_string())
}

#[cfg(windows)]
fn private_windows_acl(path: &std::path::Path) -> Result<()> {
    use std::os::windows::ffi::OsStrExt;
    use windows_sys::Win32::{
        Foundation::LocalFree,
        Security::{
            Authorization::ConvertStringSecurityDescriptorToSecurityDescriptorW, SetFileSecurityW,
        },
    };
    // Protected DACL: only the object's owner and LocalSystem can access the data.
    // OI/CI propagate this boundary to PostgreSQL files and worker plugin jars.
    let descriptor: Vec<u16> = "D:P(A;OICI;FA;;;SY)(A;OICI;FA;;;OW)\0"
        .encode_utf16()
        .collect();
    let filename: Vec<u16> = path.as_os_str().encode_wide().chain(Some(0)).collect();
    let mut security = std::ptr::null_mut();
    unsafe {
        if ConvertStringSecurityDescriptorToSecurityDescriptorW(
            descriptor.as_ptr(),
            1,
            &mut security,
            std::ptr::null_mut(),
        ) == 0
        {
            return Err(std::io::Error::last_os_error().to_string());
        }
        let result = SetFileSecurityW(filename.as_ptr(), 0x00000004 | 0x80000000, security);
        let error = std::io::Error::last_os_error();
        LocalFree(security);
        if result == 0 {
            return Err(format!(
                "Cannot restrict offline data to its owner: {error}"
            ));
        }
    }
    Ok(())
}

pub fn hidden_command(program: &std::path::Path) -> std::process::Command {
    let mut command = std::process::Command::new(program);
    // A Windows GUI process has no console stdin. Supplying a real null handle
    // also keeps child database utilities from consuming the Java control pipe.
    command.stdin(std::process::Stdio::null());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        command.creation_flags(0x08000000);
    }
    command
}
