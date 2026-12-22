//! Host（非 Android）测试用 mock MCP HTTP 服务：用真实 rmcp/axum 代码路径 + 夹具后端，
//! 供协议一致性测试（curl / python）驱动。
//!
//! 用法：mock_server --port <u16> --token <token> [--bind-all] [--fixtures <dir>]

use mihome_mcp_rs::{start_in_runtime, Backend};
use std::path::PathBuf;
use std::sync::Arc;

struct FixtureBackend {
    dir: PathBuf,
}

impl Backend for FixtureBackend {
    fn call(&self, op: &str, payload: &str) -> Result<String, String> {
        match op {
            "__tools_list" => std::fs::read_to_string(self.dir.join("tools_list.json"))
                .map_err(|e| format!("read tools_list.json: {e}")),
            "__tools_call" => {
                let v: serde_json::Value =
                    serde_json::from_str(payload).map_err(|e| format!("payload: {e}"))?;
                let name = v
                    .pointer("/params/name")
                    .and_then(|n| n.as_str())
                    .unwrap_or("");
                let file = self.dir.join(format!("call_{name}.json"));
                if file.exists() {
                    std::fs::read_to_string(&file).map_err(|e| format!("read fixture: {e}"))
                } else {
                    Ok(serde_json::json!({
                        "jsonrpc": "2.0", "id": 1,
                        "error": { "code": -32002, "message": format!("未知工具: {name}") }
                    })
                    .to_string())
                }
            }
            other => Err(format!("unknown op: {other}")),
        }
    }
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let mut port: u16 = 0;
    let mut token = String::new();
    let mut bind_all = false;
    let mut fixtures = PathBuf::from("fixtures");
    let mut i = 1;
    while i < args.len() {
        match args[i].as_str() {
            "--port" => {
                port = args.get(i + 1).and_then(|v| v.parse().ok()).unwrap_or(0);
                i += 2;
            }
            "--token" => {
                token = args.get(i + 1).cloned().unwrap_or_default();
                i += 2;
            }
            "--fixtures" => {
                fixtures = PathBuf::from(args.get(i + 1).cloned().unwrap_or_default());
                i += 2;
            }
            "--bind-all" => {
                bind_all = true;
                i += 1;
            }
            _ => i += 1,
        }
    }
    if token.is_empty() {
        eprintln!("--token is required");
        std::process::exit(2);
    }
    let rt = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
        .expect("tokio runtime");
    let backend = Arc::new(FixtureBackend { dir: fixtures });
    let host = if bind_all { "0.0.0.0" } else { "127.0.0.1" };
    match start_in_runtime(&rt, host, port, token, backend, bind_all) {
        Ok((addr, _ct)) => {
            println!("READY http://{addr}/mcp");
            // 保持运行直到被杀
            rt.block_on(async {
                loop {
                    tokio::time::sleep(std::time::Duration::from_secs(3600)).await;
                }
            });
        }
        Err(e) => {
            eprintln!("START FAILED: {e}");
            std::process::exit(1);
        }
    }
}