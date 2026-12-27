//! MiHome MCP 宿主侧 EGLC 0.17.0 接入验收测试（对应 eglc skill 第 8 步）。
//!
//! 全部临时目录位于 `std::env::temp_dir()` 子目录，测试结束自行清理，
//! 不污染仓库或其它路径。

use eglc::{export, export_new, Config, Core, FsyncPolicy, Level, Order, Query};
use serde_json::Value;
use std::fs;
use std::path::PathBuf;
use std::time::{SystemTime, UNIX_EPOCH};

fn tmp(name: &str) -> PathBuf {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let dir = std::env::temp_dir().join(format!(
        "mihome-eglc-{name}-{}-{nanos}",
        std::process::id()
    ));
    let _ = fs::remove_dir_all(&dir);
    dir
}

fn open_core(dir: &PathBuf, min_level: Level, queue_capacity: usize) -> Core {
    Core::open(Config {
        dir: dir.clone(),
        app_id: "MiHomeMcp".into(),
        min_level,
        max_file_bytes: 8 * 1024 * 1024,
        max_files: 8,
        max_age_days: 14,
        max_total_bytes: 32 * 1024 * 1024,
        fsync: FsyncPolicy::Never,
        queue_capacity,
        ..Config::default()
    })
    .unwrap()
}

#[test]
fn levels_target_prefix_and_keyword_are_filterable() {
    let dir = tmp("filter");
    let core = open_core(&dir, Level::Trace, 0);

    core.trace("app", "trace detail", r#"{"n":1}"#).unwrap();
    core.debug("app", "debug detail", r#"{"n":2}"#).unwrap();
    core.info("net", "boot summary", r#"{"cold":true}"#).unwrap();
    core.warn("net.retry", "retry scheduled", r#"{"attempt":2}"#).unwrap();
    core.error("storage", "charge failed", r#"{"code":"timed_out"}"#).unwrap();
    core.fatal("storage", "charge unrecoverable", r#"{"code":"crash"}"#).unwrap();

    // 级别下界：Warn 及以上。
    let warn_up = core
        .query(&Query {
            min_level: Some(Level::Warn),
            limit: 100,
            ..Query::default()
        })
        .unwrap();
    assert_eq!(warn_up.items.len(), 3);
    assert!(warn_up.items.iter().all(|r| r.level >= Level::Warn));

    // target 前缀：net. 子系统。
    let net = core
        .query(&Query {
            target_prefix: "net.".into(),
            limit: 100,
            ..Query::default()
        })
        .unwrap();
    assert_eq!(net.items.len(), 1);
    assert_eq!(net.items[0].target, "net.retry");

    // 关键字：不区分大小写，命中 message。
    let charge = core
        .query(&Query {
            keyword: "charge".into(),
            limit: 100,
            ..Query::default()
        })
        .unwrap();
    assert_eq!(charge.items.len(), 2);

    // 全量六条。
    let all = core.query(&Query::default()).unwrap();
    assert_eq!(all.items.len(), 6);

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn page_jsonl_matches_export_byte_for_byte() {
    let dir = tmp("jsonl");
    let core = open_core(&dir, Level::Info, 0);

    for i in 0..5 {
        core.info("app", &format!("record {i}"), r#"{"index":0}"#)
            .unwrap();
    }

    let page = core.query(&Query::default()).unwrap();
    let jsonl = page.to_jsonl();
    assert_eq!(jsonl.lines().count(), page.items.len());

    let out = dir.join("all.jsonl");
    let count = core.export(&Query::default(), &out).unwrap();
    assert_eq!(count as usize, page.items.len());
    assert_eq!(fs::read_to_string(&out).unwrap(), jsonl);

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn exported_records_match_schema_required_fields() {
    let dir = tmp("schema");
    let core = open_core(&dir, Level::Trace, 0);

    core.trace("app", "trace one", "{}").unwrap();
    core.warn("net.retry", "warn one", r#"{"attempt":3}"#).unwrap();
    core.error("storage", "error one", r#"{"code":"e"}"#).unwrap();

    let out = dir.join("schema.jsonl");
    core.export(&Query::default(), &out).unwrap();

    let text = fs::read_to_string(&out).unwrap();
    let required = [
        "seq", "ts_ns", "ts", "level", "target", "message", "fields", "file", "line", "thread",
    ];
    let mut seen = 0;
    for line in text.lines() {
        if line.is_empty() {
            continue;
        }
        let v: Value = serde_json::from_str(line).expect("record line is valid JSON");
        let obj = v.as_object().expect("record is a JSON object");
        for key in required {
            assert!(obj.contains_key(key), "missing required field: {key}");
        }
        let level = obj["level"].as_str().unwrap();
        assert!(matches!(
            level,
            "trace" | "debug" | "info" | "warn" | "error" | "fatal"
        ));
        assert!(obj["seq"].is_u64());
        assert!(obj["ts_ns"].is_u64());
        assert!(obj["fields"].is_object());
        assert!(obj["line"].is_u64());
        assert!(obj["thread"].is_u64());
        assert!(!obj["ts"].as_str().unwrap().is_empty());
        seen += 1;
    }
    assert_eq!(seen, 3);

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn export_returns_count_and_path_and_export_new_refuses_existing() {
    let dir = tmp("export");
    let core = open_core(&dir, Level::Info, 0);

    core.info("app", "boot", "{}").unwrap();
    core.warn("net", "retry", r#"{"attempt":1}"#).unwrap();

    // Core::export 创建/截断，返回条数。
    let out1 = dir.join("first.jsonl");
    let count = core.export(&Query::default(), &out1).unwrap();
    assert_eq!(count, 2);
    assert!(out1.exists());

    // 只读自由函数 export 同样返回条数。
    let out2 = dir.join("readonly.jsonl");
    let n = export(&dir, &Query::default(), &out2).unwrap();
    assert_eq!(n, 2);
    assert_eq!(fs::read_to_string(&out2).unwrap(), fs::read_to_string(&out1).unwrap());

    // export_new 原子占名：目标已存在时报 AlreadyExists。
    let export_dir = dir.join("named");
    fs::create_dir_all(&export_dir).unwrap();
    let p1 = export_dir.join("a.jsonl");
    let p2 = export_dir.join("b.jsonl");
    assert_eq!(export_new(&dir, &Query::default(), &p1).unwrap(), 2);
    assert_eq!(export_new(&dir, &Query::default(), &p2).unwrap(), 2);
    assert!(export_new(&dir, &Query::default(), &p1).is_err());

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn rotation_prunes_old_segments_without_unbounded_growth() {
    let dir = tmp("rotation");
    // 小分段阈值 + 仅保留 2 段，强制轮转并触发保留策略裁剪。
    let core = Core::open(Config {
        dir: dir.clone(),
        app_id: "MiHomeMcp".into(),
        min_level: Level::Info,
        max_file_bytes: 4 * 1024,
        max_files: 2,
        max_age_days: 0,
        max_total_bytes: 0, // 只验证段数保留策略
        fsync: FsyncPolicy::Never,
        queue_capacity: 0,
        ..Config::default()
    })
    .unwrap();

    for i in 0..300 {
        let msg = format!("padding record {i} with enough bytes to rotate the segment");
        core.info("app", &msg, r#"{"pad":true}"#).unwrap();
    }

    let stats = core.stats().unwrap();
    // 保留策略裁剪后旧段/旧记录被删除，剩余记录只分布在保留的段内。
    assert!(stats.records > 0, "no records retained after rotation");
    assert!(stats.records <= 300);

    let seg_count = fs::read_dir(&dir)
        .unwrap()
        .filter_map(|e| e.ok())
        .filter(|e| e.file_name().to_string_lossy().ends_with(".lgc"))
        .count();
    assert!(seg_count <= 2, "segments retained: {seg_count}");

    // 旧段被裁剪后，磁盘上的 .lgc 总量不应无限增长（2 段 × 4KiB 阈值 + 余量）。
    let total: u64 = fs::read_dir(&dir)
        .unwrap()
        .filter_map(|e| e.ok())
        .filter(|e| e.file_name().to_string_lossy().ends_with(".lgc"))
        .filter_map(|e| e.metadata().ok())
        .map(|m| m.len())
        .sum();
    assert!(total < 16 * 1024, "bytes retained: {total}");

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn async_queue_drains_before_query_stats_export_and_queued_is_zero() {
    let dir = tmp("async");
    let core = Core::open(Config {
        dir: dir.clone(),
        app_id: "MiHomeMcp".into(),
        min_level: Level::Info,
        max_file_bytes: 8 * 1024 * 1024,
        max_files: 8,
        max_total_bytes: 32 * 1024 * 1024,
        fsync: FsyncPolicy::Never,
        queue_capacity: 64,
        ..Config::default()
    })
    .unwrap();

    for i in 0..20 {
        core.info("app", &format!("async record {i}"), "{}").unwrap();
    }

    // query / stats / export 自带排空。
    let page = core.query(&Query::default()).unwrap();
    assert_eq!(page.items.len(), 20);
    let stats = core.stats().unwrap();
    assert_eq!(stats.records, 20);
    let out = dir.join("async.jsonl");
    let count = core.export(&Query::default(), &out).unwrap();
    assert_eq!(count, 20);

    let health = core.health();
    assert_eq!(health.queued, 0, "queue not drained: {}", health.queued);
    assert_eq!(health.dropped, 0);
    assert_eq!(health.failed_writes, 0);
    assert_eq!(health.last_failure, "none");

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn newest_first_paging_covers_every_record_once() {
    let dir = tmp("paging");
    let core = open_core(&dir, Level::Info, 0);
    for i in 0..10 {
        core.info("app", &format!("paged {i}"), "{}").unwrap();
    }

    let mut paged = 0usize;
    let mut cursor = None;
    loop {
        let p = core
            .query(&Query {
                order: Order::NewestFirst,
                limit: 3,
                cursor,
                ..Query::default()
            })
            .unwrap();
        paged += p.items.len();
        if !p.has_more {
            break;
        }
        cursor = p.next_cursor;
    }
    assert_eq!(paged, 10);

    let _ = fs::remove_dir_all(&dir);
}
