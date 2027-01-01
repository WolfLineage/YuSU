#![allow(non_snake_case)]

use std::ffi::{CStr, CString};
use std::io;
use std::ptr;

use jni::JNIEnv;
use jni::objects::{JClass, JObject, JString, JValue};
use jni::sys::{JNI_FALSE, JNI_TRUE, jboolean, jint, jlong, jobject, jstring};
use ksu_core::profile::{AppProfile, AppProfileConfig, MAX_GROUPS, NonRootProfile, RootProfile};
use ksu_core::{driver, supercall, uapi};

use crate::{jni_guard, jni_guard_void};

const PROFILE_CLASS: &str = "com/vorthas/yusu/Natives$Profile";
const MAX_CAPABILITIES_LIST: usize = 256;

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_getVersion(
    _env: JNIEnv<'_>,
    _thiz: JObject<'_>,
) -> jint {
    let version = supercall::get_version();
    if version > 0 {
        return version;
    }
    driver::legacy_get_info().0
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_getKernelUAPIVersion(
    _env: JNIEnv<'_>,
    _thiz: JObject<'_>,
) -> jint {
    supercall::get_kernel_uapi_version() as jint
}

#[unsafe(no_mangle)]
pub const extern "system" fn Java_com_vorthas_yusu_Natives_getManagerUAPIVersion(
    _env: JNIEnv<'_>,
    _thiz: JObject<'_>,
) -> jint {
    supercall::get_manager_uapi_version() as jint
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_getSuperuserCount(
    _env: JNIEnv<'_>,
    _thiz: JObject<'_>,
) -> jint {
    supercall::get_allow_list_count() as jint
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_isSafeMode(
    _env: JNIEnv<'_>,
    _thiz: JObject<'_>,
) -> jboolean {
    jboolean::from(supercall::is_safe_mode())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_isLkmMode(
    _env: JNIEnv<'_>,
    _thiz: JObject<'_>,
) -> jboolean {
    jboolean::from(supercall::is_lkm_mode())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_isLkmBundled(
    _env: JNIEnv<'_>,
    _thiz: JObject<'_>,
) -> jboolean {
    jboolean::from(supercall::is_lkm_bundled())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_isLateLoadMode(
    _env: JNIEnv<'_>,
    _thiz: JObject<'_>,
) -> jboolean {
    jboolean::from(supercall::is_late_load_mode())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_isManager(
    _env: JNIEnv<'_>,
    _thiz: JObject<'_>,
) -> jboolean {
    jboolean::from(supercall::is_manager())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_isPrBuild(
    _env: JNIEnv<'_>,
    _thiz: JObject<'_>,
) -> jboolean {
    jboolean::from(supercall::is_pr_build())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_uidShouldUmount(
    _env: JNIEnv<'_>,
    _thiz: JObject<'_>,
    uid: jint,
) -> jboolean {
    jboolean::from(supercall::uid_should_umount(uid as u32))
}

fn append_ints_to_list(
    env: &mut JNIEnv<'_>,
    list: &JObject<'_>,
    values: &[i32],
) -> jni::errors::Result<()> {
    if list.is_null() || values.is_empty() {
        return Ok(());
    }
    let integer_cls = env.find_class("java/lang/Integer")?;
    for &val in values {
        env.with_local_frame(8, |env| -> jni::errors::Result<()> {
            let boxed = env.new_object(&integer_cls, "(I)V", &[JValue::Int(val)])?;
            let _ = env.call_method(
                list,
                "add",
                "(Ljava/lang/Object;)Z",
                &[JValue::Object(&boxed)],
            )?;
            Ok(())
        })?;
    }
    Ok(())
}

fn read_int_list(
    env: &mut JNIEnv<'_>,
    list: &JObject<'_>,
    max_len: Option<usize>,
) -> jni::errors::Result<Option<Vec<i32>>> {
    if list.is_null() {
        return Ok(Some(Vec::new()));
    }
    let size = env.call_method(list, "size", "()I", &[])?.i()?;
    if size < 0 {
        return Ok(None);
    }
    let count = size as usize;
    if let Some(limit) = max_len
        && count > limit
    {
        return Ok(None);
    }
    let mut out = Vec::with_capacity(count);
    for i in 0..size {
        let val = env.with_local_frame(8, |env| -> jni::errors::Result<i32> {
            let item = env
                .call_method(list, "get", "(I)Ljava/lang/Object;", &[JValue::Int(i)])?
                .l()?;
            if item.is_null() {
                return Ok(0);
            }
            env.call_method(&item, "intValue", "()I", &[])?.i()
        })?;
        out.push(val);
    }
    Ok(Some(out))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_getAppProfile<'local>(
    mut env: JNIEnv<'local>,
    _thiz: JObject<'local>,
    pkg: JString<'local>,
    uid: jint,
) -> jobject {
    jni_guard("getAppProfile", ptr::null_mut(), || {
        if pkg.is_null() {
            return Ok(ptr::null_mut());
        }
        let key_str: String = env.get_string(&pkg)?.into();
        if key_str.len() >= uapi::KSU_MAX_PACKAGE_NAME as usize || key_str.as_bytes().contains(&0) {
            return Ok(ptr::null_mut());
        }

        let cls = env.find_class(PROFILE_CLASS)?;
        let obj = env.new_object(&cls, "()V", &[])?;

        if let Ok(raw) = supercall::get_app_profile(&key_str, uid) {
            let profile = AppProfile::from_uapi(&raw);
            let name_jstr = env.new_string(&profile.key)?;
            env.set_field(
                &obj,
                "name",
                "Ljava/lang/String;",
                JValue::Object(&name_jstr),
            )?;
            env.set_field(&obj, "currentUid", "I", JValue::Int(profile.current_uid))?;

            match profile.config {
                AppProfileConfig::Root(rp) => {
                    env.set_field(
                        &obj,
                        "rootUseDefault",
                        "Z",
                        JValue::Bool(u8::from(rp.use_default)),
                    )?;
                    if let Some(ref tpl) = rp.template_name {
                        let tpl_jstr = env.new_string(tpl)?;
                        env.set_field(
                            &obj,
                            "rootTemplate",
                            "Ljava/lang/String;",
                            JValue::Object(&tpl_jstr),
                        )?;
                    }
                    env.set_field(&obj, "uid", "I", JValue::Int(rp.uid))?;
                    env.set_field(&obj, "gid", "I", JValue::Int(rp.gid))?;

                    let group_list = env.get_field(&obj, "groups", "Ljava/util/List;")?.l()?;
                    append_ints_to_list(&mut env, &group_list, &rp.groups)?;

                    let cap_list = env
                        .get_field(&obj, "capabilities", "Ljava/util/List;")?
                        .l()?;
                    append_ints_to_list(&mut env, &cap_list, &rp.capabilities)?;

                    let domain_jstr = env.new_string(&rp.selinux_domain)?;
                    env.set_field(
                        &obj,
                        "context",
                        "Ljava/lang/String;",
                        JValue::Object(&domain_jstr),
                    )?;
                    env.set_field(&obj, "namespace", "I", JValue::Int(rp.namespaces))?;
                    env.set_field(&obj, "allowSu", "Z", JValue::Bool(JNI_TRUE))?;
                    env.set_field(&obj, "flags", "J", JValue::Long(rp.flags as jlong))?;
                }
                AppProfileConfig::NonRoot(nrp) => {
                    env.set_field(&obj, "allowSu", "Z", JValue::Bool(JNI_FALSE))?;
                    env.set_field(
                        &obj,
                        "nonRootUseDefault",
                        "Z",
                        JValue::Bool(u8::from(nrp.use_default)),
                    )?;
                    env.set_field(
                        &obj,
                        "umountModules",
                        "Z",
                        JValue::Bool(u8::from(nrp.umount_modules)),
                    )?;
                }
            }
        } else {
            log::debug!("use default profile for: {key_str}, {uid}");
            let name_jstr = env.new_string(&key_str)?;
            env.set_field(
                &obj,
                "name",
                "Ljava/lang/String;",
                JValue::Object(&name_jstr),
            )?;
            env.set_field(&obj, "currentUid", "I", JValue::Int(uid))?;
            env.set_field(&obj, "allowSu", "Z", JValue::Bool(JNI_FALSE))?;
            env.set_field(&obj, "nonRootUseDefault", "Z", JValue::Bool(JNI_TRUE))?;
        }

        Ok(obj.into_raw())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_setAppProfile<'local>(
    mut env: JNIEnv<'local>,
    _thiz: JObject<'local>,
    profile: JObject<'local>,
) -> jboolean {
    jni_guard("setAppProfile", JNI_FALSE, || {
        if profile.is_null() {
            return Ok(JNI_FALSE);
        }

        let key_obj = env.get_field(&profile, "name", "Ljava/lang/String;")?.l()?;
        if key_obj.is_null() {
            return Ok(JNI_FALSE);
        }
        let key_jstr = JString::from(key_obj);
        let key: String = env.get_string(&key_jstr)?.into();

        let current_uid = env.get_field(&profile, "currentUid", "I")?.i()?;
        let allow_su = env.get_field(&profile, "allowSu", "Z")?.z()?;

        let config = if allow_su {
            let use_default = env.get_field(&profile, "rootUseDefault", "Z")?.z()?;
            let tpl_obj = env
                .get_field(&profile, "rootTemplate", "Ljava/lang/String;")?
                .l()?;
            let template_name = if tpl_obj.is_null() {
                None
            } else {
                let tpl_jstr = JString::from(tpl_obj);
                Some(String::from(env.get_string(&tpl_jstr)?))
            };

            let uid = env.get_field(&profile, "uid", "I")?.i()?;
            let gid = env.get_field(&profile, "gid", "I")?.i()?;

            let groups_obj = env.get_field(&profile, "groups", "Ljava/util/List;")?.l()?;
            let Some(groups) = read_int_list(&mut env, &groups_obj, Some(MAX_GROUPS))? else {
                log::warn!("groups count invalid or exceeds {MAX_GROUPS}");
                return Ok(JNI_FALSE);
            };

            let caps_obj = env
                .get_field(&profile, "capabilities", "Ljava/util/List;")?
                .l()?;
            let Some(capabilities) =
                read_int_list(&mut env, &caps_obj, Some(MAX_CAPABILITIES_LIST))?
            else {
                log::warn!("capabilities list invalid or too large");
                return Ok(JNI_FALSE);
            };

            let domain_obj = env
                .get_field(&profile, "context", "Ljava/lang/String;")?
                .l()?;
            let selinux_domain = if domain_obj.is_null() {
                String::new()
            } else {
                let domain_jstr = JString::from(domain_obj);
                String::from(env.get_string(&domain_jstr)?)
            };

            let namespaces = env.get_field(&profile, "namespace", "I")?.i()?;
            let flags = env.get_field(&profile, "flags", "J")?.j()? as u64;

            AppProfileConfig::Root(RootProfile {
                use_default,
                template_name,
                uid,
                gid,
                groups,
                capabilities,
                selinux_domain,
                namespaces,
                flags,
            })
        } else {
            let use_default = env.get_field(&profile, "nonRootUseDefault", "Z")?.z()?;
            let umount_modules = env.get_field(&profile, "umountModules", "Z")?.z()?;
            AppProfileConfig::NonRoot(NonRootProfile {
                use_default,
                umount_modules,
            })
        };

        let app_profile = AppProfile {
            key,
            current_uid,
            config,
        };

        let raw = match app_profile.to_uapi() {
            Ok(raw) => raw,
            Err(err) => {
                log::warn!("invalid app profile: {err}");
                return Ok(JNI_FALSE);
            }
        };

        Ok(jboolean::from(supercall::set_app_profile(&raw).is_ok()))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_isSuEnabled(
    _env: JNIEnv<'_>,
    _thiz: JObject<'_>,
) -> jboolean {
    jboolean::from(supercall::is_su_enabled())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_setSuEnabled(
    _env: JNIEnv<'_>,
    _thiz: JObject<'_>,
    enabled: jboolean,
) -> jboolean {
    jboolean::from(supercall::set_su_enabled(enabled != 0))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_isKernelUmountEnabled(
    _env: JNIEnv<'_>,
    _thiz: JObject<'_>,
) -> jboolean {
    jboolean::from(supercall::is_kernel_umount_enabled())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_setKernelUmountEnabled(
    _env: JNIEnv<'_>,
    _thiz: JObject<'_>,
    enabled: jboolean,
) -> jboolean {
    jboolean::from(supercall::set_kernel_umount_enabled(enabled != 0))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_isSelinuxHideEnabled(
    _env: JNIEnv<'_>,
    _thiz: JObject<'_>,
) -> jboolean {
    jboolean::from(supercall::is_selinux_hide_enabled())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_setSelinuxHideEnabled(
    _env: JNIEnv<'_>,
    _thiz: JObject<'_>,
    enabled: jboolean,
) -> jint {
    supercall::set_selinux_hide_enabled(enabled != 0)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_isModuleListHideEnabled(
    _env: JNIEnv<'_>,
    _thiz: JObject<'_>,
) -> jboolean {
    jboolean::from(supercall::is_module_list_hide_enabled())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_setModuleListHideEnabled(
    _env: JNIEnv<'_>,
    _thiz: JObject<'_>,
    enabled: jboolean,
) -> jboolean {
    jboolean::from(supercall::set_module_list_hide_enabled(enabled != 0))
}

fn lookup_username(uid: libc::uid_t) -> Option<String> {
    let mut buf_size: usize = 1024;
    let mut buf = vec![0u8; buf_size];
    let mut pwd: libc::passwd = unsafe { std::mem::zeroed() };
    let mut result: *mut libc::passwd = ptr::null_mut();

    loop {
        let rc = unsafe {
            libc::getpwuid_r(
                uid,
                &raw mut pwd,
                buf.as_mut_ptr().cast::<libc::c_char>(),
                buf.len(),
                &raw mut result,
            )
        };
        if rc == libc::ERANGE && buf_size < 16384 {
            buf_size *= 2;
            buf.resize(buf_size, 0);
            continue;
        }
        if rc != 0 || result.is_null() || pwd.pw_name.is_null() {
            return None;
        }
        let name = unsafe { CStr::from_ptr(pwd.pw_name) };
        if name.to_bytes().is_empty() {
            return None;
        }
        return Some(name.to_string_lossy().into_owned());
    }
}

#[cfg(feature = "sidecar")]
fn sidecar_jni_key<'local>(
    env: &mut JNIEnv<'local>,
    key_path: &JString<'local>,
) -> Option<[u8; 32]> {
    if !key_path.is_null() {
        let path: String = env.get_string(key_path).ok()?.into();
        if !path.is_empty() {
            return ksu_core::sidecar::load_key(&path).ok();
        }
    }
    ksu_core::sidecar::load_key(ksu_core::sidecar::SIDECAR_KEY_PATH).ok()
}

#[cfg(feature = "sidecar")]
fn sidecar_jni_package<'local>(env: &mut JNIEnv<'local>, package_name: &JString<'local>) -> String {
    if !package_name.is_null()
        && let Ok(value) = env.get_string(package_name)
    {
        let text: String = value.into();
        if !text.is_empty() {
            return text;
        }
    }
    option_env!("KSU_PACKAGE_NAME")
        .unwrap_or("com.vorthas.yusu")
        .to_string()
}

#[cfg(feature = "sidecar")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_sidecarStatus(
    _env: JNIEnv<'_>,
    _thiz: JObject<'_>,
) -> jint {
    jint::from(ksu_core::sidecar::probe_running())
}

#[cfg(feature = "sidecar")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_sidecarBootTrace<'local>(
    mut env: JNIEnv<'local>,
    _thiz: JObject<'local>,
    key_path: JString<'local>,
) -> jstring {
    jni_guard("sidecarBootTrace", ptr::null_mut(), || {
        let trace = sidecar_jni_key(&mut env, &key_path)
            .and_then(|key| ksu_core::sidecar::fetch_boot_trace(&key).ok())
            .map_or_else(String::new, |bytes| {
                ksu_core::sidecar::format_boot_trace(&bytes)
            });
        Ok(env.new_string(trace)?.into_raw())
    })
}

#[cfg(feature = "sidecar")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_sidecarRevive<'local>(
    mut env: JNIEnv<'local>,
    _thiz: JObject<'local>,
    key_path: JString<'local>,
    package_name: JString<'local>,
) -> jboolean {
    let Some(key) = sidecar_jni_key(&mut env, &key_path) else {
        return JNI_FALSE;
    };
    let package = sidecar_jni_package(&mut env, &package_name);
    let Ok(package_c) = CString::new(package) else {
        return JNI_FALSE;
    };
    let path = c"/data/adb/ksud";
    let argv: [*const libc::c_char; 5] = [
        c"ksud".as_ptr(),
        c"late-load".as_ptr(),
        c"--package-name".as_ptr(),
        package_c.as_ptr(),
        ptr::null(),
    ];
    let pid = unsafe { libc::fork() };
    if pid < 0 {
        return JNI_FALSE;
    }
    if pid == 0 {
        // Child: use the already-loaded key for SA elevation, then exec late-load as uid 0.
        if ksu_core::sidecar::elevate_current_process(&key).is_ok() {
            unsafe {
                libc::execv(path.as_ptr(), argv.as_ptr());
            }
        }
        unsafe { libc::_exit(127) };
    }
    let mut status: libc::c_int = 0;
    loop {
        let ret = unsafe { libc::waitpid(pid, &raw mut status, 0) };
        if ret < 0 {
            if io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            return JNI_FALSE;
        }
        break;
    }
    jboolean::from(libc::WIFEXITED(status) && libc::WEXITSTATUS(status) == 0)
}

#[cfg(not(feature = "sidecar"))]
#[unsafe(no_mangle)]
pub const extern "system" fn Java_com_vorthas_yusu_Natives_sidecarStatus(
    _env: JNIEnv<'_>,
    _thiz: JObject<'_>,
) -> jint {
    0
}

#[cfg(not(feature = "sidecar"))]
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_sidecarBootTrace<'local>(
    env: JNIEnv<'local>,
    _thiz: JObject<'local>,
    _key_path: JString<'local>,
) -> jstring {
    jni_guard("sidecarBootTrace", ptr::null_mut(), || {
        Ok(env.new_string("")?.into_raw())
    })
}

#[cfg(not(feature = "sidecar"))]
#[unsafe(no_mangle)]
pub const extern "system" fn Java_com_vorthas_yusu_Natives_sidecarRevive(
    _env: JNIEnv<'_>,
    _thiz: JObject<'_>,
    _key_path: JString<'_>,
    _package_name: JString<'_>,
) -> jboolean {
    JNI_FALSE
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_Natives_getUserName<'local>(
    env: JNIEnv<'local>,
    _thiz: JObject<'local>,
    uid: jint,
) -> jstring {
    jni_guard("getUserName", ptr::null_mut(), || {
        let Some(name) = lookup_username(uid as libc::uid_t) else {
            return Ok(ptr::null_mut());
        };
        Ok(env.new_string(name)?.into_raw())
    })
}

fn fork_dont_care_and_exec_ksud(path: &CStr, pkg: &CStr) {
    // Pre-build the argv array before fork() so the child performs only
    // async-signal-safe syscalls.
    let argv: [*const libc::c_char; 7] = [
        c"yusud".as_ptr(),
        c"late-load".as_ptr(),
        c"--svc".as_ptr(),
        c"5555".as_ptr(),
        c"--package-name".as_ptr(),
        pkg.as_ptr(),
        ptr::null(),
    ];

    let pid = unsafe { libc::fork() };
    if pid < 0 {
        log::error!("fork failed: {}", io::Error::last_os_error());
        return;
    }
    if pid > 0 {
        let mut status: libc::c_int = 0;
        loop {
            let ret = unsafe { libc::waitpid(pid, &raw mut status, 0) };
            if ret < 0 {
                let err = io::Error::last_os_error();
                if err.raw_os_error() == Some(libc::EINTR) {
                    continue;
                }
                log::error!("waitpid failed: {err}");
                return;
            }
            break;
        }
        if !libc::WIFEXITED(status) || libc::WEXITSTATUS(status) != 0 {
            log::error!("svc bootstrap child failed, status={status}");
        }
        return;
    }

    // Child process: async-signal-safe libc calls only.
    unsafe {
        if libc::setuid(0) != 0 {
            libc::_exit(1);
        }
        let pid2 = libc::fork();
        if pid2 < 0 {
            libc::_exit(1);
        }
        if pid2 > 0 {
            libc::_exit(0);
        }
        libc::execv(path.as_ptr(), argv.as_ptr());
        libc::_exit(1);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_svc_AppZygotePreload_spawnPayload<'local>(
    mut env: JNIEnv<'local>,
    _clazz: JClass<'local>,
    ksud_path: JString<'local>,
    pkg_name: JString<'local>,
) {
    jni_guard_void("spawnPayload", || {
        if ksud_path.is_null() || pkg_name.is_null() {
            return Ok(());
        }
        let path_str: String = env.get_string(&ksud_path)?.into();
        let pkg_str: String = env.get_string(&pkg_name)?.into();
        let Ok(c_path) = CString::new(path_str.as_bytes()) else {
            log::error!("spawnPayload: ksud_path contains interior NUL");
            return Ok(());
        };
        let Ok(c_pkg) = CString::new(pkg_str.as_bytes()) else {
            log::error!("spawnPayload: pkg_name contains interior NUL");
            return Ok(());
        };

        log::debug!("executing svc {path_str} (pkg {pkg_str})");
        fork_dont_care_and_exec_ksud(&c_path, &c_pkg);
        Ok(())
    });
}
