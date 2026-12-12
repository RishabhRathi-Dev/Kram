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

/// Repair an existing private file's permissions without replacing its contents.
/// In particular, retrying a failed elevated Windows bootstrap must repair the
/// password file before PostgreSQL drops its administrator group memberships.
pub fn protect_private_file(path: &std::path::Path) -> Result<()> {
    if !std::fs::symlink_metadata(path)
        .map_err(|e| e.to_string())?
        .is_file()
    {
        return Err("Expected a regular private file".into());
    }
    #[cfg(windows)]
    private_windows_acl(path)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o600))
            .map_err(|e| e.to_string())?;
    }
    Ok(())
}

#[cfg(windows)]
fn windows_user_sid() -> Result<String> {
    use windows_sys::Win32::{
        Foundation::{CloseHandle, HANDLE, LocalFree},
        Security::{
            Authorization::ConvertSidToStringSidW, GetTokenInformation, TOKEN_QUERY, TOKEN_USER,
            TokenUser,
        },
        System::Threading::{GetCurrentProcess, OpenProcessToken},
    };
    struct Token(HANDLE);
    impl Drop for Token {
        fn drop(&mut self) {
            unsafe {
                CloseHandle(self.0);
            }
        }
    }
    let mut handle = std::ptr::null_mut();
    // TokenUser identifies the account even when TokenOwner is Administrators.
    // PostgreSQL disables that group, but retains the user SID in its child token.
    unsafe {
        if OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &mut handle) == 0 {
            return Err(format!(
                "Cannot query the Windows user token: {}",
                std::io::Error::last_os_error()
            ));
        }
    }
    let token = Token(handle);
    let mut length = 0u32;
    unsafe {
        GetTokenInformation(token.0, TokenUser, std::ptr::null_mut(), 0, &mut length);
    }
    if length < std::mem::size_of::<TOKEN_USER>() as u32 {
        return Err(format!(
            "Cannot size the Windows user token: {}",
            std::io::Error::last_os_error()
        ));
    }
    // Word alignment permits reading TOKEN_USER, followed by its variable-size SID.
    let mut buffer = vec![0usize; (length as usize).div_ceil(std::mem::size_of::<usize>())];
    let mut text = std::ptr::null_mut();
    unsafe {
        if GetTokenInformation(
            token.0,
            TokenUser,
            buffer.as_mut_ptr().cast(),
            length,
            &mut length,
        ) == 0
        {
            return Err(format!(
                "Cannot read the Windows user token: {}",
                std::io::Error::last_os_error()
            ));
        }
        let user = &*buffer.as_ptr().cast::<TOKEN_USER>();
        if ConvertSidToStringSidW(user.User.Sid, &mut text) == 0 {
            return Err(format!(
                "Cannot encode the Windows user SID: {}",
                std::io::Error::last_os_error()
            ));
        }
        let mut size = 0;
        while *text.add(size) != 0 {
            size += 1;
        }
        let sid = String::from_utf16(std::slice::from_raw_parts(text, size));
        LocalFree(text.cast());
        sid.map_err(|e| e.to_string())
    }
}

#[cfg(windows)]
fn private_windows_acl(path: &std::path::Path) -> Result<()> {
    use std::os::windows::ffi::OsStrExt;
    use windows_sys::Win32::{
        Foundation::LocalFree,
        Security::{
            Authorization::ConvertStringSecurityDescriptorToSecurityDescriptorW,
            DACL_SECURITY_INFORMATION, PROTECTED_DACL_SECURITY_INFORMATION, SetFileSecurityW,
        },
    };
    // Protected DACL: only the actual user account and LocalSystem can access data.
    // OI/CI propagate this boundary to PostgreSQL files and worker plugin jars.
    let descriptor: Vec<u16> =
        format!("D:P(A;OICI;FA;;;SY)(A;OICI;FA;;;{})\0", windows_user_sid()?)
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
        let result = SetFileSecurityW(
            filename.as_ptr(),
            DACL_SECURITY_INFORMATION | PROTECTED_DACL_SECURITY_INFORMATION,
            security,
        );
        let error = std::io::Error::last_os_error();
        LocalFree(security);
        if result == 0 {
            return Err(format!(
                "Cannot restrict offline data to the current user: {error}"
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
