#![cfg(windows)]

use std::{ffi::c_void, fs, os::windows::ffi::OsStrExt, path::Path, ptr};
use windows_sys::Win32::{
    Foundation::{CloseHandle, HANDLE, LocalFree},
    Security::{
        ACCESS_ALLOWED_ACE, ACE_HEADER, Authorization::*, CONTAINER_INHERIT_ACE,
        CreateRestrictedToken, DACL_SECURITY_INFORMATION, DISABLE_MAX_PRIVILEGE, GetAce,
        GetSecurityDescriptorControl, GetTokenInformation, INHERITED_ACE, ImpersonateLoggedOnUser,
        OBJECT_INHERIT_ACE, PROTECTED_DACL_SECURITY_INFORMATION, RevertToSelf, SE_DACL_PROTECTED,
        SID_AND_ATTRIBUTES, SetFileSecurityW, TOKEN_DUPLICATE, TOKEN_IMPERSONATE, TOKEN_QUERY,
        TOKEN_USER, TokenUser,
    },
    Storage::FileSystem::FILE_ALL_ACCESS,
    System::Threading::{GetCurrentProcess, OpenProcessToken},
};

struct Token(HANDLE);
impl Drop for Token {
    fn drop(&mut self) {
        unsafe { CloseHandle(self.0) };
    }
}

struct LocalAllocation(*mut c_void);
impl Drop for LocalAllocation {
    fn drop(&mut self) {
        unsafe { LocalFree(self.0) };
    }
}

fn check(result: i32) {
    assert_ne!(result, 0, "{}", std::io::Error::last_os_error());
}

fn process_token() -> Token {
    let mut token = ptr::null_mut();
    unsafe {
        check(OpenProcessToken(
            GetCurrentProcess(),
            TOKEN_QUERY | TOKEN_DUPLICATE | TOKEN_IMPERSONATE,
            &mut token,
        ));
    }
    Token(token)
}

fn sid_string(sid: *mut c_void) -> String {
    let mut text = ptr::null_mut();
    unsafe {
        check(ConvertSidToStringSidW(sid, &mut text));
        let _allocation = LocalAllocation(text.cast());
        let mut length = 0;
        while *text.add(length) != 0 {
            length += 1;
        }
        String::from_utf16(std::slice::from_raw_parts(text, length)).unwrap()
    }
}

fn current_user_sid() -> String {
    let token = process_token();
    let mut length = 0;
    unsafe {
        GetTokenInformation(token.0, TokenUser, ptr::null_mut(), 0, &mut length);
        assert!(length as usize >= std::mem::size_of::<TOKEN_USER>());
        // TOKEN_USER contains pointers; use pointer-aligned storage for the API output.
        let mut information = vec![0usize; (length as usize).div_ceil(size_of::<usize>())];
        check(GetTokenInformation(
            token.0,
            TokenUser,
            information.as_mut_ptr().cast(),
            length,
            &mut length,
        ));
        sid_string((*information.as_ptr().cast::<TOKEN_USER>()).User.Sid)
    }
}

#[derive(Debug)]
struct Grant {
    sid: String,
    mask: u32,
    flags: u8,
}

fn grants(path: &Path) -> (bool, Vec<Grant>) {
    let filename: Vec<u16> = path.as_os_str().encode_wide().chain(Some(0)).collect();
    let mut descriptor = ptr::null_mut();
    let mut dacl = ptr::null_mut();
    unsafe {
        let result = GetNamedSecurityInfoW(
            filename.as_ptr(),
            SE_FILE_OBJECT,
            DACL_SECURITY_INFORMATION,
            ptr::null_mut(),
            ptr::null_mut(),
            &mut dacl,
            ptr::null_mut(),
            &mut descriptor,
        );
        assert_eq!(result, 0, "GetNamedSecurityInfoW failed: {result}");
        let _allocation = LocalAllocation(descriptor);
        assert!(!dacl.is_null(), "A null DACL would allow every account");
        let mut control = 0;
        let mut revision = 0;
        check(GetSecurityDescriptorControl(
            descriptor,
            &mut control,
            &mut revision,
        ));
        let mut entries = Vec::new();
        for index in 0..(*dacl).AceCount {
            let mut ace = ptr::null_mut();
            check(GetAce(dacl, u32::from(index), &mut ace));
            let header = &*ace.cast::<ACE_HEADER>();
            // ACCESS_ALLOWED_ACE_TYPE is the documented value 0.
            assert_eq!(header.AceType, 0, "Unexpected ACL entry type");
            let allowed = &*ace.cast::<ACCESS_ALLOWED_ACE>();
            entries.push(Grant {
                sid: sid_string(ptr::addr_of!(allowed.SidStart).cast_mut().cast()),
                mask: allowed.Mask,
                flags: header.AceFlags,
            });
        }
        (control & SE_DACL_PROTECTED != 0, entries)
    }
}

fn assert_private_grants(path: &Path, protected: bool, inherited: bool) {
    let (actual_protected, entries) = grants(path);
    assert_eq!(actual_protected, protected, "{}", path.display());
    let mut actual: Vec<_> = entries.iter().map(|entry| entry.sid.clone()).collect();
    let mut expected = vec!["S-1-5-18".to_owned(), current_user_sid()];
    actual.sort();
    expected.sort();
    assert_eq!(
        actual, expected,
        "Only SYSTEM and TokenUser may receive grants"
    );
    for entry in entries {
        assert_eq!(entry.mask, FILE_ALL_ACCESS);
        assert_eq!(entry.flags & INHERITED_ACE as u8 != 0, inherited);
        if path.is_dir() {
            assert_eq!(
                u32::from(entry.flags) & (OBJECT_INHERIT_ACE | CONTAINER_INHERIT_ACE),
                OBJECT_INHERIT_ACE | CONTAINER_INHERIT_ACE,
                "Directory grants must reach PostgreSQL descendants"
            );
        }
    }
}

fn sid(value: &str) -> LocalAllocation {
    let text: Vec<u16> = value.encode_utf16().chain(Some(0)).collect();
    let mut value = ptr::null_mut();
    unsafe { check(ConvertStringSidToSidW(text.as_ptr(), &mut value)) };
    LocalAllocation(value)
}

struct RestrictedIdentity(Token);
impl RestrictedIdentity {
    fn enter() -> Self {
        let original = process_token();
        let administrators = sid("S-1-5-32-544");
        let power_users = sid("S-1-5-32-547");
        let disabled = [
            SID_AND_ATTRIBUTES {
                Sid: administrators.0,
                Attributes: 0,
            },
            SID_AND_ATTRIBUTES {
                Sid: power_users.0,
                Attributes: 0,
            },
        ];
        let mut restricted = ptr::null_mut();
        unsafe {
            // Match PostgreSQL: group SIDs become deny-only; TokenUser is preserved.
            check(CreateRestrictedToken(
                original.0,
                DISABLE_MAX_PRIVILEGE,
                disabled.len() as u32,
                disabled.as_ptr(),
                0,
                ptr::null(),
                0,
                ptr::null(),
                &mut restricted,
            ));
            let token = Token(restricted);
            check(ImpersonateLoggedOnUser(token.0));
            Self(token)
        }
    }
}
impl Drop for RestrictedIdentity {
    fn drop(&mut self) {
        // Never leave a test worker impersonating after an assertion panic.
        if unsafe { RevertToSelf() } == 0 {
            std::process::abort();
        }
        let _ = self.0.0; // Keep the token open until impersonation has ended.
    }
}

#[test]
fn private_data_has_only_current_user_and_system_inheritable_permissions() {
    let temporary = tempfile::tempdir().unwrap();
    let data = temporary.path().join("private");
    kram_desktop::private_directory(&data).unwrap();
    let password = data.join("db-password");
    kram_desktop::private_write(&password, b"test password").unwrap();
    assert_private_grants(&data, true, false);
    assert_private_grants(&password, true, false);

    let database = data.join("database");
    fs::create_dir(&database).unwrap();
    let child = database.join("PG_VERSION");
    fs::write(&child, b"18").unwrap();
    assert_private_grants(&database, false, true);
    assert_private_grants(&child, false, true);
}

#[test]
fn postgres_restricted_identity_can_read_password_and_create_database_files() {
    let temporary = tempfile::tempdir().unwrap();
    let data = temporary.path().join("private");
    kram_desktop::private_directory(&data).unwrap();
    let password = data.join("db-password");
    kram_desktop::private_write(&password, b"test password").unwrap();
    let child = data.join("database").join("PG_VERSION");
    {
        let _identity = RestrictedIdentity::enter();
        assert_eq!(fs::read(&password).unwrap(), b"test password");
        fs::create_dir(child.parent().unwrap()).unwrap();
        fs::write(&child, b"18").unwrap();
        assert_eq!(fs::read(&child).unwrap(), b"18");
    }
    assert_private_grants(&child, false, true);
}

#[test]
fn existing_owner_rights_password_is_repaired_without_changing_bytes() {
    let temporary = tempfile::tempdir().unwrap();
    let data = temporary.path().join("private");
    kram_desktop::private_directory(&data).unwrap();
    let password = data.join("db-password");
    kram_desktop::private_write(&password, b"preserve existing password").unwrap();
    let legacy: Vec<u16> = "D:P(A;OICI;FA;;;SY)(A;OICI;FA;;;OW)\0"
        .encode_utf16()
        .collect();
    let filename: Vec<u16> = password.as_os_str().encode_wide().chain(Some(0)).collect();
    unsafe {
        let mut descriptor = ptr::null_mut();
        check(ConvertStringSecurityDescriptorToSecurityDescriptorW(
            legacy.as_ptr(),
            1,
            &mut descriptor,
            ptr::null_mut(),
        ));
        let _allocation = LocalAllocation(descriptor);
        check(SetFileSecurityW(
            filename.as_ptr(),
            DACL_SECURITY_INFORMATION | PROTECTED_DACL_SECURITY_INFORMATION,
            descriptor,
        ));
    }
    assert!(
        grants(&password)
            .1
            .iter()
            .any(|entry| entry.sid == "S-1-3-4")
    );
    kram_desktop::protect_private_file(&password).unwrap();
    assert_private_grants(&password, true, false);
    let _identity = RestrictedIdentity::enter();
    assert_eq!(fs::read(&password).unwrap(), b"preserve existing password");
}
