//! Public-API integration tests: exercise the SDK the way a host would, using
//! only symbols exported by the crate.

use eglc::{
    collect_stats, export, export_new, query, Config, Core, FsyncPolicy, Level, Order, Query,
    Record,
};
use std::fs;
use std::path::PathBuf;
use std::time::{SystemTime, UNIX_EPOCH};

fn tmp(name: &str) -> PathBuf {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let dir = std::env::temp_dir().join(format!("eglc-sdk-{name}-{}-{nanos}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    dir
}

#[test]
fn sdk_end_to_end_flow() {
    let dir = tmp("flow");
    let core = Core::open(Config {
        dir: dir.clone(),
        app_id: "SdkApp".into(),
        max_file_bytes: 32 * 1024,
        max_files: 8,
        fsync: FsyncPolicy::Never,
        min_level: Level::Trace,
        queue_capacity: 128,
        ..Config::default()
    })
    .unwrap();

    core.info("app", "boot", r#"{"cold":true}"#).unwrap();
    core.debug("checkout.pay", "charging", r#"{"ms":120}"#)
        .unwrap();
    core.warn("net", "retry scheduled", r#"{"attempt":2}"#)
        .unwrap();
    core.error("checkout.pay", "request failed", r#"{"code":"timed_out"}"#)
        .unwrap();
    core.flush().unwrap();

    let health = core.health();
    assert_eq!(health.dropped, 0);
    assert_eq!(health.failed_writes, 0);
    assert_eq!(health.last_failure, "none");

    let checkout = core
        .query(&Query {
            target_prefix: "checkout.".into(),
            order: Order::OldestFirst,
            limit: 100,
            ..Query::default()
        })
        .unwrap();
    assert_eq!(checkout.items.len(), 2);
    assert!(checkout
        .items
        .iter()
        .all(|r| r.target.starts_with("checkout.")));

    let warnings = core
        .query(&Query {
            min_level: Some(Level::Warn),
            limit: 100,
            ..Query::default()
        })
        .unwrap();
    assert_eq!(warnings.items.len(), 2);
    assert!(warnings.items.iter().all(|r| r.level >= Level::Warn));

    // Newest-first cursor paging returns every record exactly once.
    let mut paged = 0usize;
    let mut cursor = None;
    loop {
        let p = core
            .query(&Query {
                order: Order::NewestFirst,
                limit: 2,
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
    let stats = core.stats().unwrap();
    assert_eq!(paged as u64, stats.records);
    assert_eq!(stats.records, 4);
    assert!(stats.oldest_ns > 0 && stats.newest_ns >= stats.oldest_ns);

    // Page JSONL equals the exported file byte for byte.
    let page = core.query(&Query::default()).unwrap();
    let jsonl = page.to_jsonl();
    assert_eq!(jsonl.lines().count(), page.items.len());
    assert_eq!(jsonl.lines().next().unwrap(), page.items[0].to_json_line());
    assert!(page.to_json().contains("\"next_cursor\":"));
    assert!(page.to_json().contains("\"target\":\"app\""));

    let out = dir.join("all.jsonl");
    let count = core.export(&Query::default(), &out).unwrap();
    assert_eq!(count as usize, page.items.len());
    assert_eq!(fs::read_to_string(&out).unwrap(), jsonl);

    // Atomic export refuses to overwrite an existing path.
    let export_dir = dir.join("exports2");
    fs::create_dir_all(&export_dir).unwrap();
    let p1 = export_dir.join("first.jsonl");
    let p2 = export_dir.join("second.jsonl");
    assert_eq!(export_new(&dir, &Query::default(), &p1).unwrap(), 4);
    assert_eq!(export_new(&dir, &Query::default(), &p2).unwrap(), 4);
    assert!(p1.exists() && p2.exists());
    assert!(export_new(&dir, &Query::default(), &p1).is_err());

    drop(core);

    // Read-only entry points: external processes read without a Writer.
    let ro = query(&dir, &Query::default()).unwrap();
    assert_eq!(ro.items.len(), page.items.len());
    let ro_stats = collect_stats(&dir, 0).unwrap();
    assert_eq!(ro_stats.records, stats.records);
    let ro_out = dir.join("readonly.jsonl");
    let n = export(&dir, &Query::default(), &ro_out).unwrap();
    assert_eq!(n, stats.records);
    assert_eq!(fs::read_to_string(&ro_out).unwrap(), ro.to_jsonl());

    // Clear removes every segment, including the active one.
    let core2 = Core::open(Config {
        dir: dir.clone(),
        app_id: "SdkApp".into(),
        ..Config::default()
    })
    .unwrap();
    let removed = core2.clear(0).unwrap();
    assert!(removed >= 1);
    assert_eq!(core2.stats().unwrap().records, 0);
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn record_builder_and_json_shape_are_stable() {
    let rec = Record::new(Level::Warn, "net.retry", "retry scheduled", r#"{"n":2}"#);
    let json = rec.to_json_line();
    assert!(json.starts_with(r#"{"seq":0"#));
    assert!(json.contains(r#""level":"warn""#));
    assert!(json.contains(r#""target":"net.retry""#));
    assert!(json.contains(r#""fields":{"n":2}"#));
}
