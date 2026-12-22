//! MiHome MCP EGLC JNI bridge.
//!
//! All module logs are written through EGLC (event + diag streams), and the
//! panel reads the recent diagnostics through the same Core handle. One Core
//! per process (module app process); hook-process logs arrive via Provider.

use std::path::PathBuf;
use std::sync::{Mutex, OnceLock};

use eglc::{Config, Core, Kind, Level, Order, Phase, Query};

static CORE: OnceLock<Mutex<Option<Core>>> = OnceLock::new();
static LAST_ERR: Mutex<String> = Mutex::new(String::new());

fn core_slot() -> &'static Mutex<Option<Core>> {
    CORE.get_or_init(|| Mutex::new(None))
}

fn set_err(msg: impl Into<String>) -> i32 {
    if let Ok(mut e) = LAST_ERR.lock() {
        *e = msg.into();
    }
    -1
}

fn open(dirs: &str, app_id: &str, app_version: &str) -> i32 {
    let cfg = Config {
        dir: PathBuf::from(dirs),
        app_id: app_id.to_string(),
        app_version: app_version.to_string(),
        process_tag: "main".to_string(),
        max_file_bytes: 8 * 1024 * 1024,
        max_files: 8,
        max_age_days: 14,
        max_total_bytes: 32 * 1024 * 1024,
        queue_capacity: 0,
        ..Config::default()
    };
    match Core::open(cfg) {
        Ok(core) => {
            if let Ok(mut slot) = core_slot().lock() {
                *slot = Some(core);
            }
            if let Ok(mut e) = LAST_ERR.lock() {
                e.clear();
            }
            0
        }
        Err(err) => set_err(format!("open eglc failed: {err}")),
    }
}

fn with_core<F, R>(fallback: R, f: F) -> R
where
    F: FnOnce(&Core) -> std::io::Result<R>,
{
    let guard = match core_slot().lock() {
        Ok(g) => g,
        Err(_) => return fallback,
    };
    let Some(core) = guard.as_ref() else {
        set_err("eglc core not initialized");
        return fallback;
    };
    match f(core) {
        Ok(v) => v,
        Err(err) => {
            set_err(format!("eglc io error: {err}"));
            fallback
        }
    }
}

#[cfg(feature = "jni-bridge")]
mod jni_bridge {
    use super::*;
    use jni::objects::{JClass, JString};
    use jni::sys::{jboolean, jint, jlong, jstring};
    use jni::JNIEnv;

    fn jstr(env: &mut JNIEnv, value: &JString) -> String {
        env.get_string(value)
            .map(|s| s.into())
            .unwrap_or_default()
    }

    fn new_jstr(env: &JNIEnv, value: &str) -> jstring {
        env.new_string(value)
            .map(|s| s.into_raw())
            .unwrap_or(std::ptr::null_mut())
    }

    #[no_mangle]
    pub extern "system" fn Java_com_elegantgeek_mihomemcp_core_log_EgLc_nativeInit(
        mut env: JNIEnv,
        _class: JClass,
        dir: JString,
        app_id: JString,
        app_version: JString,
    ) -> jint {
        let dir = jstr(&mut env, &dir);
        let app_id = jstr(&mut env, &app_id);
        let app_version = jstr(&mut env, &app_version);
        open(&dir, &app_id, &app_version)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_elegantgeek_mihomemcp_core_log_EgLc_nativeIsOpen(
        _env: JNIEnv,
        _class: JClass,
    ) -> jint {
        let open = core_slot()
            .lock()
            .map(|g| g.is_some())
            .unwrap_or(false);
        if open { 1 } else { 0 }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_elegantgeek_mihomemcp_core_log_EgLc_nativeLastError(
        mut env: JNIEnv,
        _class: JClass,
    ) -> jstring {
        let msg = LAST_ERR
            .lock()
            .map(|e| e.clone())
            .unwrap_or_else(|_| "last_error lock poisoned".to_string());
        new_jstr(&env, &msg)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_elegantgeek_mihomemcp_core_log_EgLc_nativeEvent(
        mut env: JNIEnv,
        _class: JClass,
        action: JString,
        phase: JString,
        message: JString,
        fields: JString,
    ) -> jint {
        let action = jstr(&mut env, &action);
        let phase_s = jstr(&mut env, &phase);
        let message = jstr(&mut env, &message);
        let fields = jstr(&mut env, &fields);
        let phase = Phase::parse(&phase_s).unwrap_or(Phase::Info);
        let fields = if fields.trim().is_empty() { "{}" } else { fields.as_str() };
        with_core(-1, |core| core.event(&action, phase, &message, fields).map(|_| 0))
    }

    #[no_mangle]
    pub extern "system" fn Java_com_elegantgeek_mihomemcp_core_log_EgLc_nativeDiag(
        mut env: JNIEnv,
        _class: JClass,
        level: jint,
        target: JString,
        message: JString,
        fields: JString,
    ) -> jint {
        let target = jstr(&mut env, &target);
        let message = jstr(&mut env, &message);
        let fields = jstr(&mut env, &fields);
        let level = Level::from_u8(level.clamp(0, 5) as u8);
        let fields = if fields.trim().is_empty() { "{}" } else { fields.as_str() };
        with_core(-1, |core| {
            core.diag(level, &target, &message, fields).map(|_| 0)
        })
    }

    #[no_mangle]
    pub extern "system" fn Java_com_elegantgeek_mihomemcp_core_log_EgLc_nativeQuery(
        mut env: JNIEnv,
        _class: JClass,
        kind: JString,
        keyword: JString,
        cursor: JString,
        limit: jint,
        newest: jboolean,
    ) -> jstring {
        let kind_s = jstr(&mut env, &kind);
        let keyword = jstr(&mut env, &keyword);
        let cursor = jstr(&mut env, &cursor);
        let kind = match kind_s.to_ascii_lowercase().as_str() {
            "event" => Some(Kind::Event),
            "diag" => Some(Kind::Diag),
            _ => None,
        };
        let q = Query {
            kind,
            keyword,
            cursor: if cursor.trim().is_empty() { None } else { Some(cursor) },
            limit: if limit <= 0 { 200 } else { limit as usize },
            order: if newest == 0 { Order::OldestFirst } else { Order::NewestFirst },
            ..Query::default()
        };
        let json = with_core(
            String::from("{\"items\":[],\"has_more\":false,\"count\":0}"),
            |core| core.query(&q).map(|page| page.to_json()),
        );
        new_jstr(&env, &json)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_elegantgeek_mihomemcp_core_log_EgLc_nativeStats(
        mut env: JNIEnv,
        _class: JClass,
    ) -> jstring {
        let json = with_core(
            String::from("{}"),
            |core| {
                core.stats().map(|s| {
                    serde_json::json!({
                        "records": s.records,
                        "bytes": s.bytes,
                        "segments": s.segments,
                        "dropped": s.dropped,
                        "oldest_ns": s.oldest_ns,
                        "newest_ns": s.newest_ns
                    })
                    .to_string()
                })
            },
        );
        new_jstr(&env, &json)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_elegantgeek_mihomemcp_core_log_EgLc_nativeExportDefault(
        mut env: JNIEnv,
        _class: JClass,
    ) -> jstring {
        let path = with_core(String::new(), |core| {
            core.export_default(&Query::default(), "MiHomeMcp")
                .map(|(p, _count)| p.to_string_lossy().into_owned())
        });
        new_jstr(&env, &path)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_elegantgeek_mihomemcp_core_log_EgLc_nativeClear(
        _env: JNIEnv,
        _class: JClass,
    ) -> jlong {
        with_core(-1, |core| core.clear(0).map(|n| n as jlong))
    }
}

pub use jni_bridge::*;
