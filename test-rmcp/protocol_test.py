#!/usr/bin/env python3
"""rmcp 版米家 MCP 协议层端到端测试：拉起 mock_server（真实 rmcp/axum 代码路径 + 夹具后端），
用 HTTP 逐项验证协议行为。用法：python3 protocol_test.py [mock_server 二进制路径]"""
import json, os, socket, subprocess, sys, time, urllib.request, urllib.error, concurrent.futures

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
BIN = sys.argv[1] if len(sys.argv) > 1 else os.path.join(ROOT, "rust/mihome-mcp-rs/target/debug/mock_server")
FIX = os.path.join(ROOT, "rust/mihome-mcp-rs/fixtures")
TOKEN = "testtoken1234567890abcdef"

def free_port():
    s = socket.socket(); s.bind(("127.0.0.1", 0)); p = s.getsockname()[1]; s.close(); return p

PORT = free_port()
proc = subprocess.Popen([BIN, "--port", str(PORT), "--token", TOKEN, "--fixtures", FIX],
                        stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
line = proc.stdout.readline().strip()
if not line.startswith("READY"):
    print("server failed to start:", line, proc.stderr.read()); sys.exit(2)
print("mock_server:", line)
URL = f"http://127.0.0.1:{PORT}/mcp"

passed = failed = 0
def check(name, ok, detail=""):
    global passed, failed
    if ok: passed += 1; print("PASS", name)
    else: failed += 1; print("FAIL", name, "::", str(detail)[:400])

ACCEPT = "application/json, text/event-stream"
def post(body, token=TOKEN, path="/mcp", headers=None, raw=None, method="POST"):
    h = {"Content-Type": "application/json", "Accept": ACCEPT}
    if token is not None: h["Authorization"] = "Bearer " + token
    if headers: h.update(headers)
    data = raw if raw is not None else (json.dumps(body).encode() if body is not None else None)
    req = urllib.request.Request(f"http://127.0.0.1:{PORT}{path}", data=data, headers=h, method=method)
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            b = r.read().decode("utf-8", "replace")
            return r.status, b, dict(r.headers)
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace"), dict(e.headers)

def rpc(method, params=None, ident=1, token=TOKEN, headers=None):
    body = {"jsonrpc": "2.0", "id": ident, "method": method}
    if params is not None: body["params"] = params
    st, b, h = post(body, token=token, headers=headers)
    try: return st, json.loads(b), h
    except Exception: return st, {"_raw": b}, h

try:
    # --- 鉴权 ---
    st, b, _ = post({"jsonrpc":"2.0","id":1,"method":"ping"}, token=None)
    check("no-token-401", st == 401, f"{st} {b[:120]}")
    st, b, _ = post({"jsonrpc":"2.0","id":1,"method":"ping"}, token="wrong")
    check("bad-token-401", st == 401, f"{st} {b[:120]}")

    # --- initialize ---
    st, d, h = rpc("initialize", {"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"t","version":"0"}})
    res = d.get("result", {})
    check("init-200", st == 200 and res, f"{st} {d}")
    check("init-echo-2025-03-26", res.get("protocolVersion") == "2025-03-26", res.get("protocolVersion"))
    si = res.get("serverInfo", {})
    check("init-serverinfo", si.get("name") == "mihome-mcp" and si.get("version") == "1.0.0", si)
    check("init-instructions", "list_devices" in (res.get("instructions") or ""), res.get("instructions"))
    check("init-capabilities-tools", isinstance(res.get("capabilities", {}).get("tools"), dict), res.get("capabilities"))
    ct = next((v for k,v in h.items() if k.lower()=="content-type"), "")
    check("init-content-type-json", "application/json" in ct, ct)

    st, d, _ = rpc("initialize", {"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"t","version":"0"}})
    check("init-echo-2025-06-18", d.get("result",{}).get("protocolVersion") == "2025-06-18", d.get("result",{}).get("protocolVersion"))
    st, d, _ = rpc("initialize", {"protocolVersion":"2099-01-01","capabilities":{},"clientInfo":{"name":"t","version":"0"}})
    check("init-fallback-2025-11-25", d.get("result",{}).get("protocolVersion") == "2025-11-25", d.get("result",{}).get("protocolVersion"))

    # --- 通知 ---
    st, b, _ = post({"jsonrpc":"2.0","method":"notifications/initialized"})
    check("notify-202", st == 202, f"{st} {b[:120]}")

    # --- ping / tools/list ---
    st, d, _ = rpc("ping")
    check("ping-200", st == 200 and "result" in d and not d.get("error"), d)
    st, d, _ = rpc("tools/list", ident=4)
    tools = d.get("result", {}).get("tools", [])
    check("tools-list-8", st == 200 and len(tools) == 8, f"{st} n={len(tools)}")
    fx = json.load(open(os.path.join(FIX, "tools_list.json")))
    check("tools-list-identical-to-java", tools == fx["result"]["tools"],
          "diff: " + str([t.get("name") for t in tools]))

    # --- tools/call：无 initialize、无 session 直接调（无状态） ---
    st, d, _ = rpc("tools/call", {"name":"list_devices","arguments":{"room":"示例房间B"}}, ident=5)
    fx = json.load(open(os.path.join(FIX, "call_list_devices.json")))["result"]
    r = d.get("result", {})
    check("call-list_devices-200", st == 200 and r, f"{st} {d}")
    check("call-list_devices-content", r.get("content") == fx["content"], r.get("content"))
    check("call-list_devices-structured", r.get("structuredContent") == fx["structuredContent"], r.get("structuredContent"))
    check("call-list_devices-not-error", r.get("isError") in (False, None), r.get("isError"))

    st, d, _ = rpc("tools/call", {"name":"control_device","arguments":{"id":"1001","action":"打开"}}, ident=6)
    fx = json.load(open(os.path.join(FIX, "call_control_device.json")))["result"]
    r = d.get("result", {})
    check("call-control_device-structured", r.get("structuredContent") == fx["structuredContent"] and r.get("isError") in (False, None), r)

    # --- 参数错 → 协议错误 -32602 ---
    st, d, _ = rpc("tools/call", {"name":"get_device_state","arguments":{}}, ident=7)
    err = d.get("error", {})
    check("missing-id-32602", err.get("code") == -32602 and "缺少设备 id" in err.get("message",""), d)
    # --- 未知工具 → -32602 ---
    st, d, _ = rpc("tools/call", {"name":"nope","arguments":{}}, ident=8)
    err = d.get("error", {})
    check("unknown-tool-32602", err.get("code") == -32602 and "未知工具" in err.get("message",""), d)
    # --- 能力不支持（业务失败） → isError 工具结果 ---
    st, d, _ = rpc("tools/call", {"name":"list_scenes","arguments":{}}, ident=9)
    r = d.get("result", {})
    check("list_scenes-isError-result", r.get("isError") is True and r.get("structuredContent",{}).get("code") == -32002 and "未接入" in (r.get("content",[{}])[0].get("text","")), d)

    # --- 方法级 ---
    st, d, _ = rpc("nope/method", ident=10)
    check("unknown-method-32601", d.get("error",{}).get("code") == -32601, d)
    st, b, _ = post(body=None, raw=b"not-json", headers={"Content-Type":"application/json"})
    check("bad-json-400", st == 400 and "-32700" in b, f"{st} {b[:160]}")
    st, b, _ = post({"jsonrpc":"2.0","id":1,"method":"ping"}, path="/other")
    check("other-path-404", st == 404, f"{st} {b[:120]}")
    st, b, h = post(body=None, method="GET")
    check("get-405", st == 405, f"{st} {b[:160]} allow={h.get('Allow')}")
    st, b, _ = post(body=None, method="DELETE")
    print("INFO delete status:", st)

    # --- Origin ---
    st, b, _ = post({"jsonrpc":"2.0","id":11,"method":"ping"}, headers={"Origin":"https://evil.example"})
    check("origin-evil-403", st == 403, f"{st} {b[:120]}")
    st, b, _ = post({"jsonrpc":"2.0","id":12,"method":"ping"}, headers={"Origin":"http://localhost:6274"})
    check("origin-localhost-200", st == 200, f"{st} {b[:120]}")

    # --- chunked 请求体 ---
    sk = socket.create_connection(("127.0.0.1", PORT), timeout=10)
    body = json.dumps({"jsonrpc":"2.0","id":13,"method":"ping"}).encode()
    req = (f"POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:{PORT}\r\nAuthorization: Bearer {TOKEN}\r\n"
           f"Content-Type: application/json\r\nAccept: {ACCEPT}\r\nTransfer-Encoding: chunked\r\n\r\n"
           f"{len(body):x}\r\n").encode() + body + b"\r\n0\r\n\r\n"
    sk.sendall(req); resp = b""
    try:
        while True:
            chunk = sk.recv(4096)
            if not chunk: break
            resp += chunk
    except Exception: pass
    sk.close()
    check("chunked-200", b" 200 " in resp.split(b"\r\n")[0] and b'"ok"' in resp or b"result" in resp, resp[:200])

    # --- 并发 ---
    def one(i):
        st, d, _ = rpc("tools/call", {"name":"list_devices","arguments":{}}, ident=100+i)
        return st == 200 and "result" in d
    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as ex:
        results = list(ex.map(one, range(8)))
    check("concurrent-8x", all(results), results)

    print(f"RESULT pass={passed} fail={failed}")
finally:
    proc.terminate()
    try: proc.wait(timeout=5)
    except Exception: proc.kill()
sys.exit(1 if failed else 0)
