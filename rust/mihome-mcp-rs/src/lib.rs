//! MiHome MCP EGLC 0.17.0 JNI bridge.
//!
//! 全部记录写入同一个结构化日志流（级别 / target / message / fields /
//! 源位置 / 线程），面板通过同一 Core 句柄查询最近记录。一进程一个 Core；
//! hook 进程的日志由 Provider 另行接入。本宿主不使用 log 宏与 panic hook。
//!
//! 非 Rust 宿主桥红线（对应 eglc skill V0.18.0「非 Rust 宿主」与红线）：
//! - 每个 `extern "system"` JNI 入口都用 `catch_unwind` 包住，panic / 锁
//!   poisoned 时按签名返回兜底值并把错误写入 `LAST_ERR`，绝不把 panic
//!   穿过 FFI 边界带进 Java；
//! - 查询 / 统计 / 导出 / 清理前按需 `core.flush()`，flush 失败只记录错误、
//!   不中断流程；
//! - 重复 `nativeInit` 保留既有 Core，不替换、不泄漏旧实例；
//! - 导出路径由宿主指定绝对路径（父目录已由 Java 侧创建），SDK 不内置命名。

use std::path::PathBuf;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::{Mutex, OnceLock};

use eglc::{Config, Core, Level, Order, Query};

static CORE: OnceLock<Mutex<Option<Core>>> = OnceLock::new();
static LAST_ERR: Mutex<String> = Mutex::new(String::new());

/// 兜底查询页 JSON：与 `Page::to_json()` 字段一致（`has_more` /
/// `next_cursor` / `count` 语义保留），空 items。
const FALLBACK_QUERY_JSON: &str =
    "{\"items\":[],\"has_more\":false,\"next_cursor\":null,\"count\":0}";
const FALLBACK_STATS_JSON: &str = "{}";

fn core_slot() -> &'static Mutex<Option<Core>> {
    CORE.get_or_init(|| Mutex::new(None))
}

fn set_err(msg: impl Into<String>) {
    if let Ok(mut e) = LAST_ERR.lock() {
        *e = msg.into();
    }
}

fn last_err_clone() -> String {
    LAST_ERR
        .lock()
        .map(|e| e.clone())
        .unwrap_or_else(|_| "last_error lock poisoned".to_string())
}

/// 初始化：已打开则保留既有 Core（不泄漏旧实例）；首次打开写入配置。
fn open(dir: &str, app_id: &str, app_version: &str) -> i32 {
    let mut guard = match core_slot().lock() {
        Ok(g) => g,
        Err(_) => {
            set_err("eglc core lock poisoned");
            return -1;
        }
    };

    // 重复初始化：保留既有 Core，直接返回成功，不替换、不 drop 旧句柄。
    if guard.is_some() {
        if let Ok(mut e) = LAST_ERR.lock() {
            e.clear();
        }
        return 0;
    }

    let cfg = Config {
        dir: PathBuf::from(dir),
        app_id: app_id.to_string(),
        min_level: Level::Info,
        max_file_bytes: 8 * 1024 * 1024,
        max_files: 8,
        max_age_days: 14,
        max_total_bytes: 32 * 1024 * 1024,
        queue_capacity: 0,
        ..Config::default()
    };
    match Core::open(cfg) {
        Ok(core) => {
            // 0.17.0 Config 已无 app_version 字段：打开后把版本号记入首条 info 记录。
            let fields = if app_version.trim().is_empty() {
                String::from("{}")
            } else {
                serde_json::json!({ "app_version": app_version }).to_string()
            };
            let _ = core.info("app", "eglc core initialized", &fields);
            *guard = Some(core);
            if let Ok(mut e) = LAST_ERR.lock() {
                e.clear();
            }
            0
        }
        Err(err) => {
            set_err(format!("open eglc failed: {err}"));
            -1
        }
    }
}

/// 读取 Core 前排空缓冲；flush 失败只记录错误，不阻断后续操作。
fn flush_or_note(core: &Core) {
    if let Err(err) = core.flush() {
        set_err(format!("eglc flush failed: {err}"));
    }
}

fn with_core<F, R>(fallback: R, f: F) -> R
where
    F: FnOnce(&Core) -> std::io::Result<R>,
{
    let guard = match core_slot().lock() {
        Ok(g) => g,
        Err(_) => {
            set_err("eglc core lock poisoned");
            return fallback;
        }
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

    /// catch_unwind 兜底：把 panic 摘要记入 LAST_ERR，返回兜底值。
    fn unwind_or<T: Clone>(fallback: T, label: &str, panicked: Box<dyn std::any::Any + Send>) -> T {
        let msg = match panicked.downcast_ref::<&str>() {
            Some(s) => format!("{label} panicked: {s}"),
            None => match panicked.downcast_ref::<String>() {
                Some(s) => format!("{label} panicked: {s}"),
                None => format!("{label} panicked"),
            },
        };
        set_err(msg);
        fallback
    }

    #[no_mangle]
    pub extern "system" fn Java_com_elegantgeek_mihomemcp_core_log_EgLc_nativeInit(
        mut env: JNIEnv,
        _class: JClass,
        dir: JString,
        app_id: JString,
        app_version: JString,
    ) -> jint {
        catch_unwind(AssertUnwindSafe(|| {
            let dir = jstr(&mut env, &dir);
            let app_id = jstr(&mut env, &app_id);
            let app_version = jstr(&mut env, &app_version);
            open(&dir, &app_id, &app_version)
        }))
        .unwrap_or_else(|p| unwind_or(-1, "nativeInit", p))
    }

    #[no_mangle]
    pub extern "system" fn Java_com_elegantgeek_mihomemcp_core_log_EgLc_nativeIsOpen(
        _env: JNIEnv,
        _class: JClass,
    ) -> jint {
        let open = catch_unwind(AssertUnwindSafe(|| {
            core_slot()
                .lock()
                .map(|g| g.is_some())
                .unwrap_or(false)
        }))
        .unwrap_or_else(|p| unwind_or(false, "nativeIsOpen", p));
        if open {
            1
        } else {
            0
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_elegantgeek_mihomemcp_core_log_EgLc_nativeLastError(
        env: JNIEnv,
        _class: JClass,
    ) -> jstring {
        let msg = catch_unwind(AssertUnwindSafe(last_err_clone))
            .unwrap_or_else(|_| "last_error unavailable".to_string());
        new_jstr(&env, &msg)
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
        catch_unwind(AssertUnwindSafe(|| {
            let target = jstr(&mut env, &target);
            let message = jstr(&mut env, &message);
            let fields = jstr(&mut env, &fields);
            let level = Level::from_u8(level.clamp(0, 5) as u8);
            let fields = if fields.trim().is_empty() {
                "{}"
            } else {
                fields.as_str()
            };
            with_core(-1, |core| core.log(level, &target, &message, fields).map(|_| 0))
        }))
        .unwrap_or_else(|p| unwind_or(-1, "nativeDiag", p))
    }

    #[no_mangle]
    pub extern "system" fn Java_com_elegantgeek_mihomemcp_core_log_EgLc_nativeQuery(
        mut env: JNIEnv,
        _class: JClass,
        keyword: JString,
        cursor: JString,
        limit: jint,
        newest: jboolean,
    ) -> jstring {
        let json = catch_unwind(AssertUnwindSafe(|| {
            let keyword = jstr(&mut env, &keyword);
            let cursor = jstr(&mut env, &cursor);
            let q = Query {
                keyword,
                cursor: if cursor.trim().is_empty() {
                    None
                } else {
                    Some(cursor)
                },
                limit: if limit <= 0 { 200 } else { limit as usize },
                order: if newest == 0 {
                    Order::OldestFirst
                } else {
                    Order::NewestFirst
                },
                ..Query::default()
            };
            with_core(FALLBACK_QUERY_JSON.to_string(), |core| {
                flush_or_note(core);
                core.query(&q).map(|page| page.to_json())
            })
        }))
        .unwrap_or_else(|p| unwind_or(FALLBACK_QUERY_JSON.to_string(), "nativeQuery", p));
        new_jstr(&env, &json)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_elegantgeek_mihomemcp_core_log_EgLc_nativeStats(
        env: JNIEnv,
        _class: JClass,
    ) -> jstring {
        let json = catch_unwind(AssertUnwindSafe(|| {
            with_core(FALLBACK_STATS_JSON.to_string(), |core| {
                flush_or_note(core);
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
            })
        }))
        .unwrap_or_else(|p| unwind_or(FALLBACK_STATS_JSON.to_string(), "nativeStats", p));
        new_jstr(&env, &json)
    }

    /// 导出全部记录到宿主持定的绝对路径（创建/截断）；成功返回该路径，失败返回空串。
    #[no_mangle]
    pub extern "system" fn Java_com_elegantgeek_mihomemcp_core_log_EgLc_nativeExport(
        mut env: JNIEnv,
        _class: JClass,
        out_path: JString,
    ) -> jstring {
        let path = catch_unwind(AssertUnwindSafe(|| {
            let out_path = jstr(&mut env, &out_path);
            with_core(String::new(), |core| {
                if out_path.trim().is_empty() {
                    return Ok(String::new());
                }
                flush_or_note(core);
                // 路径由宿主指定、父目录已存在；SDK 不内置文件名。
                core.export(&Query::default(), &PathBuf::from(&out_path))
                    .map(|_| out_path.clone())
            })
        }))
        .unwrap_or_else(|p| unwind_or(String::new(), "nativeExport", p));
        new_jstr(&env, &path)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_elegantgeek_mihomemcp_core_log_EgLc_nativeClear(
        _env: JNIEnv,
        _class: JClass,
    ) -> jlong {
        catch_unwind(AssertUnwindSafe(|| {
            with_core(-1, |core| {
                flush_or_note(core);
                core.clear(0).map(|n| n as jlong)
            })
        }))
        .unwrap_or_else(|p| unwind_or(-1, "nativeClear", p))
    }
}

#[cfg(feature = "jni-bridge")]
pub use jni_bridge::*;
