package com.elegantgeek.mihomemcp.core.mcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;


import org.junit.Test;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 工具层结果语义单测：dispatched 未确认保留诊断不抛错；get_device_state structured.ok 语义。 */
public class ControlToolResultTest {

    private static class FakeBackend implements McpBackend {
        McpControlResult controlResult;
        McpStateView state;

        @Override public List<McpDeviceView> listDevices(String scope, String room) { return Collections.emptyList(); }
        @Override public McpStateView getState(String id) { return state; }
        @Override public McpControlResult control(String id, String action, Map<String, Object> args) { return controlResult; }
        @Override public List<String> listRooms() { return Collections.emptyList(); }
        @Override public List<McpSceneView> listScenes() { return Collections.emptyList(); }
        @Override public McpControlResult runScene(String idOrName) { return new McpControlResult(); }
        @Override public McpControlResult refreshDevices() { return new McpControlResult(); }
        @Override public List<McpSensorView> listSensors(String room) { return Collections.emptyList(); }
        @Override public Map<String, Object> capabilities(String id) { return new LinkedHashMap<>(); }
        @Override public Map<String, Object> properties(String id, Map<String, Object> args) { return new LinkedHashMap<>(); }
        @Override public McpControlResult speaker(String id, String action, Map<String, Object> args) { return new McpControlResult(); }
    }

    private static McpControlResult dispatchedResult() {
        McpControlResult r = new McpControlResult();
        r.ok = false;
        r.dispatched = true;
        r.confirmed = false;
        r.verified = false;
        r.status = "dispatched";
        r.action = "on";
        r.reply = "已下发但未确认 on 电视";
        r.error = "已下发但未能在 8553ms 内回读确认: 回读值为空";
        r.api = "DeviceController.setSpecProperty";
        r.readback.put("expect", "true");
        r.readback.put("actual", "");
        r.readback.put("readable", false);
        r.readback.put("matched", false);
        r.readback.put("verified", false);
        r.readback.put("attempts", 22);
        r.extra.put("api", "DeviceController.setSpecProperty");
        r.extra.put("pairing", "same-service action-only");
        r.extra.put("readback_readable", false);
        r.extra.put("readback_matched", false);
        return r;
    }

    @Test
    public void dispatchedUnconfirmedReturnsDiagnosticsWithoutThrowing() throws Exception {
        FakeBackend backend = new FakeBackend();
        backend.controlResult = dispatchedResult();
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("id", "100000001");
        args.put("action", "on");

        McpResult res = new ControlDeviceTool().call(backend, args);
        assertFalse("dispatched 未确认不是 isError，不能丢 structured 诊断", res.isError);
        assertEquals(Boolean.FALSE, res.structured.get("ok"));
        assertEquals(Boolean.TRUE, res.structured.get("dispatched"));
        assertEquals(Boolean.FALSE, res.structured.get("confirmed"));
        assertEquals(Boolean.FALSE, res.structured.get("verified"));
        assertEquals("dispatched", res.structured.get("status"));
        assertEquals("DeviceController.setSpecProperty", res.structured.get("api"));
        assertTrue(res.structured.get("error").toString().contains("已下发但未"));
        assertNotNull(res.structured.get("readback"));
        assertNotNull(res.structured.get("extra"));
        @SuppressWarnings("unchecked")
        Map<String, Object> rb = (Map<String, Object>) res.structured.get("readback");
        assertEquals(Boolean.FALSE, rb.get("readable"));
        assertTrue(res.contentText.contains("已下发但未确认"));
        assertTrue(res.contentText.contains("请勿重复重试"));

        // JSON-RPC 层也应作为正常 result 返回（不是顶层 error），保留 structuredContent。
        McpRegistry reg = new McpRegistry();
        reg.register(new ControlDeviceTool());
        String raw = McpJsonRpc.dispatch("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"control_device\",\"arguments\":{\"id\":\"100000001\",\"action\":\"on\"}}}",
                reg, backend);
        Map<String, Object> resp = MiniJson.asMap(MiniJson.parse(raw));
        assertNotNull(resp);
        assertNull("不能退化成 JSON-RPC error 信封", resp.get("error"));
        Map<String, Object> result = MiniJson.asMap(resp.get("result"));
        assertNotNull(result);
        assertEquals(Boolean.FALSE, result.get("isError"));
        Map<String, Object> sc = MiniJson.asMap(result.get("structuredContent"));
        assertEquals(Boolean.TRUE, sc.get("dispatched"));
        assertEquals("dispatched", sc.get("status"));

        // EgmTools 路径复用同一工具结果，不能抛 IllegalStateException 丢信息。
        EgmTools egm = new EgmTools(reg, backend, null);
        Map<String, Object> out = egm.controlDevice("100000001", "on", null, null, null, null, null, null,
                null, null, null, null);
        @SuppressWarnings("unchecked")
        Map<String, Object> content = (Map<String, Object>) out.get("structuredContent");
        assertEquals(Boolean.TRUE, content.get("dispatched"));
        assertEquals("dispatched", content.get("status"));
    }

    @Test
    public void getDeviceStateStructuredOkRequiresOnlineFreshNoError() throws Exception {
        FakeBackend backend = new FakeBackend();
        Map<String, Object> args = Collections.singletonMap("id", "dev");

        McpStateView offline = new McpStateView();
        offline.online = false;
        offline.error = "米家属性读取失败";
        backend.state = offline;
        McpResult r1 = new GetDeviceStateTool().call(backend, args);
        assertFalse(r1.isError);
        assertEquals(Boolean.FALSE, r1.structured.get("ok"));

        McpStateView stale = new McpStateView();
        stale.online = true;
        stale.stale = true;
        stale.error = "";
        backend.state = stale;
        McpResult r2 = new GetDeviceStateTool().call(backend, args);
        assertEquals(Boolean.FALSE, r2.structured.get("ok"));

        McpStateView good = new McpStateView();
        good.online = true;
        good.stale = false;
        good.error = "";
        backend.state = good;
        McpResult r3 = new GetDeviceStateTool().call(backend, args);
        assertEquals(Boolean.TRUE, r3.structured.get("ok"));
    }

    @Test
    public void propertiesRequiresPairedSiidPiid() {
        FakeBackend backend = new FakeBackend();
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("id", "100000001");
        args.put("siid", 2);
        boolean threw = false;
        try {
            new GetDevicePropertiesTool().call(backend, args);
        } catch (McpException e) {
            threw = true;
            assertEquals(McpException.CODE_INVALID_PARAMS, e.code);
        }
        assertTrue("单独传 siid 必须报参数错误，不能静默读取全部属性", threw);
    }

    @Test
    public void speakerPlaybackStateIsExposedThroughStateTool() throws Exception {
        FakeBackend backend = new FakeBackend();
        McpStateView speaker = new McpStateView();
        speaker.online = true;
        speaker.stale = false;
        speaker.error = "";
        speaker.stateKnown = true;
        speaker.onKnown = false;
        speaker.playingState = 1;
        speaker.playingStateName = "正在播放";
        speaker.volume = 42;
        speaker.muteKnown = true;
        speaker.mute = false;
        speaker.summary = "正在播放 · 音量 42% · 未静音";
        speaker.extra.put("firmware", "test");
        backend.state = speaker;
        Map<String, Object> args = Collections.singletonMap("id", "speaker");
        McpResult r = new GetDeviceStateTool().call(backend, args);
        assertEquals(Boolean.TRUE, r.structured.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> st = (Map<String, Object>) r.structured.get("state");
        assertEquals(1, st.get("playingState"));
        assertEquals("正在播放", st.get("playingStateName"));
        assertEquals(42, st.get("volume"));
        assertEquals(Boolean.FALSE, st.get("mute"));
        assertEquals("test", ((Map<?, ?>) st.get("extra")).get("firmware"));
        assertTrue(r.contentText.contains("正在播放"));
    }
}
