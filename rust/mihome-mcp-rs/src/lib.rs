//! MiHome MCP EGLC 0.17.0 JNI bridge.
//!
//! 全部记录写入同一个结构化日志流（级别 / target / message / fields /
//! 源位置 / 线程），面板通过同一 Core 句柄查询最近记录。一进程一个 Core；
//! hook 进程的日志由 Provider 另行接入。本宿主不使用 log 宏与 panic hook。
//!
//! 非 Rust 宿主桥红线（对应 eglc skill V0.18.2「非 Rust 宿主」与红线）：
//! - 每个 `extern "system"` JNI 入口都用 `catch_unwind` 包住，panic / 锁
//!   poisoned 时按签名返回兜底值并把错误写入 `LAST_ERR`，绝不把 panic
//!   穿过 FFI 边界带进 Java；
//! - 查询 / 统计 / 导出 / 清理前按需 `core.flush()`，flush 失败只记录错误、
//!   不中断流程；
//! - 全局唯一 Core 句柄由 `OnceLock<Mutex<Option<Core>>>` 串行管理：重复
//!   `nativeInit` 保留既有 Core，不替换、不泄漏旧实例；`nativeClose` 取出并
//!   drop，重复关闭幂等，关闭后可重新初始化；
//! - 导出路径由宿主指定绝对路径（父目录已由 Java 侧创建），SDK 不内置命名。

use std::path::PathBuf;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::{Mutex, OnceLock};

use eglc::{Config, Core, Level, Order, Query};
use serde_json::Value;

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
        // 宿主允许显式写入 Trace/Debug 并按级别过滤；不能用 Info 阈值把低级别静默丢弃。
        min_level: Level::Trace,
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

/// 关闭并释放 Core 句柄；幂等，重复关闭返回成功。关闭前尽力 flush。
fn close_core() -> i32 {
    let mut guard = match core_slot().lock() {
        Ok(g) => g,
        Err(_) => {
            set_err("eglc core lock poisoned");
            return -1;
        }
    };
    if let Some(core) = guard.take() {
        if let Err(err) = core.flush() {
            set_err(format!("eglc flush failed: {err}"));
        }
        // Core drop 释放写入器与分段文件句柄。
        drop(core);
    } else if let Ok(mut e) = LAST_ERR.lock() {
        e.clear();
    }
    0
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

fn parse_level(v: Option<&Value>) -> Option<Level> {
    match v {
        Some(Value::Number(n)) => n
            .as_u64()
            .map(|n| Level::from_u8(n.min(5) as u8))
            .or_else(|| n.as_i64().map(|n| Level::from_u8(n.clamp(0, 5) as u8))),
        Some(Value::String(s)) => Level::parse(s.trim()),
        _ => None,
    }
}

fn parse_u64(v: Option<&Value>) -> u64 {
    match v {
        Some(Value::Number(n)) => n
            .as_u64()
            .or_else(|| n.as_i64().and_then(|x| if x > 0 { Some(x as u64) } else { None }))
            .or_else(|| n.as_f64().filter(|x| *x > 0.0).map(|x| x as u64))
            .unwrap_or(0),
        Some(Value::String(s)) => s.trim().parse::<u64>().unwrap_or(0),
        _ => 0,
    }
}

/// 把宿主传入的 JSON 过滤条件映射到 EGLC `Query`。
/// 支持的键：min_level / max_level（0..5 或级别名）、from_ns / to_ns、
/// target_prefix、keyword、cursor、limit、order（oldest/newest；兼容布尔 newest）。
fn parse_query(json: &str) -> Query {
    let mut q = Query::default();
    if json.trim().is_empty() {
        return q;
    }
    let value: Value = match serde_json::from_str(json) {
        Ok(v) => v,
        Err(err) => {
            set_err(format!("eglc query json invalid: {err}"));
            return q;
        }
    };
    if !value.is_object() {
        set_err("eglc query json must be an object");
        return q;
    }
    q.min_level = parse_level(value.get("min_level"));
    q.max_level = parse_level(value.get("max_level"));
    q.from_ns = parse_u64(value.get("from_ns"));
    q.to_ns = parse_u64(value.get("to_ns"));
    q.target_prefix = value
        .get("target_prefix")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();
    q.keyword = value
        .get("keyword")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();
    q.cursor = value
        .get("cursor")
        .and_then(|v| v.as_str())
        .map(|s| s.trim())
        .filter(|s| !s.is_empty())
        .map(|s| s.to_string());
    let limit = parse_u64(value.get("limit"));
    q.limit = if limit == 0 {
        200
    } else {
        (limit as usize).clamp(1, 10_000)
    };
    let order = value
        .get("order")
        .and_then(|v| v.as_str())
        .map(|s| s.trim().to_ascii_lowercase());
    let newest = match order.as_deref() {
        Some("newest") | Some("newest_first") | Some("desc") => true,
        Some("oldest") | Some("oldest_first") | Some("asc") => false,
        _ => value
            .get("newest")
            .and_then(|v| v.as_bool())
            .unwrap_or(false),
    };
    q.order = if newest {
        Order::NewestFirst
    } else {
        Order::OldestFirst
    };
    q
}

#[cfg(feature = "jni-bridge")]
mod jni_bridge {
    use super::*;
    use jni::objects::{JClass, JString};
    use jni::sys::{jint, jlong, jstring};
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

    /// 完整过滤 + 游标分页查询。`query_json` 为 JSON 对象字符串；返回 Page JSON。
    #[no_mangle]
    pub extern "system" fn Java_com_elegantgeek_mihomemcp_core_log_EgLc_nativeQuery(
        mut env: JNIEnv,
        _class: JClass,
        query_json: JString,
    ) -> jstring {
        let json = catch_unwind(AssertUnwindSafe(|| {
            let query_json = jstr(&mut env, &query_json);
            let q = parse_query(&query_json);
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

    /// 按过滤条件导出 JSONL 到宿主持定的绝对路径（创建/截断）；成功返回该路径，失败返回空串。
    /// SDK 的 export 忽略 cursor/limit，按 order 写出全部匹配项。
    #[no_mangle]
    pub extern "system" fn Java_com_elegantgeek_mihomemcp_core_log_EgLc_nativeExport(
        mut env: JNIEnv,
        _class: JClass,
        query_json: JString,
        out_path: JString,
    ) -> jstring {
        let path = catch_unwind(AssertUnwindSafe(|| {
            let query_json = jstr(&mut env, &query_json);
            let out_path = jstr(&mut env, &out_path);
            let q = parse_query(&query_json);
            with_core(String::new(), |core| {
                if out_path.trim().is_empty() {
                    return Ok(String::new());
                }
                flush_or_note(core);
                // 路径由宿主指定、父目录已存在；SDK 不内置文件名。
                core.export(&q, &PathBuf::from(&out_path))
                    .map(|_| out_path.clone())
            })
        }))
        .unwrap_or_else(|p| unwind_or(String::new(), "nativeExport", p));
        new_jstr(&env, &path)
    }

    /// 清理早于 `before_ns` 的整段；0 清空全部（含活跃段）。返回删除分段数，失败 -1。
    #[no_mangle]
    pub extern "system" fn Java_com_elegantgeek_mihomemcp_core_log_EgLc_nativeClear(
        _env: JNIEnv,
        _class: JClass,
        before_ns: jlong,
    ) -> jlong {
        catch_unwind(AssertUnwindSafe(|| {
            let before = if before_ns <= 0 { 0 } else { before_ns as u64 };
            with_core(-1, |core| {
                flush_or_note(core);
                core.clear(before).map(|n| n as jlong)
            })
        }))
        .unwrap_or_else(|p| unwind_or(-1, "nativeClear", p))
    }

    /// 关闭并释放 Core 句柄；幂等。关闭后再次 `nativeInit` 可重新打开。
    #[no_mangle]
    pub extern "system" fn Java_com_elegantgeek_mihomemcp_core_log_EgLc_nativeClose(
        _env: JNIEnv,
        _class: JClass,
    ) -> jint {
        catch_unwind(AssertUnwindSafe(close_core))
            .unwrap_or_else(|p| unwind_or(-1, "nativeClose", p))
    }
}

#[cfg(feature = "jni-bridge")]
pub use jni_bridge::*;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_query_maps_all_filters() {
        let q = parse_query(
            r#"{"min_level":2,"max_level":"error","from_ns":100,"to_ns":200,"target_prefix":"net.","keyword":"Retry","cursor":"abc","limit":50,"order":"newest"}"#,
        );
        assert_eq!(q.min_level, Some(Level::Info));
        assert_eq!(q.max_level, Some(Level::Error));
        assert_eq!(q.from_ns, 100);
        assert_eq!(q.to_ns, 200);
        assert_eq!(q.target_prefix, "net.");
        assert_eq!(q.keyword, "Retry");
        assert_eq!(q.cursor.as_deref(), Some("abc"));
        assert_eq!(q.limit, 50);
        assert_eq!(q.order, Order::NewestFirst);
    }

    #[test]
    fn parse_query_defaults_and_clamps() {
        let q = parse_query("{}");
        assert_eq!(q.limit, 200);
        assert_eq!(q.order, Order::OldestFirst);
        assert!(q.min_level.is_none());
        let q2 = parse_query(r#"{"limit":999999,"newest":true}"#);
        assert_eq!(q2.limit, 10_000);
        assert_eq!(q2.order, Order::NewestFirst);
        let q3 = parse_query("not json");
        assert_eq!(q3.limit, 200);
    }
}
