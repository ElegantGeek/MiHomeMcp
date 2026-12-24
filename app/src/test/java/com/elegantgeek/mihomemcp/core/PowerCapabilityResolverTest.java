package com.elegantgeek.mihomemcp.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** 同服务电源配对解析单测：电视型、灯具型、仅属性、同服务 is-on 合法、跨服务 is-on 拒绝。 */
public class PowerCapabilityResolverTest {

    private static PowerCapabilityResolver.Property prop(int siid, int piid, String type, String nameType) {
        return new PowerCapabilityResolver.Property(siid, piid, type, nameType, true, true);
    }

    private static PowerCapabilityResolver.Action act(int siid, int aiid, String type, String nameType) {
        return new PowerCapabilityResolver.Action(siid, aiid, type, nameType);
    }

    private static PowerCapabilityResolver.Service service(int siid, String type) {
        return new PowerCapabilityResolver.Service(siid, type);
    }

    /** 电视型能力树：Television 只有 turn-off；BLE 服务只有 turn-on；speaker-mode 有 is-on 和 turn-mode-*。 */
    private static List<PowerCapabilityResolver.Service> tvTree() {
        PowerCapabilityResolver.Service tv = service(2, "urn:miot-spec-v2:service:television:0000781B:xiaomi-esh1:1");
        tv.properties.add(prop(2, 1, "urn:miot-spec-v2:property:input-control:00000001:xiaomi-esh1:1", "input-control"));
        tv.properties.add(prop(2, 2, "urn:miot-spec-v2:property:sleep-mode:00000002:xiaomi-esh1:1", "sleep-mode"));
        tv.actions.add(act(2, 1, "urn:miot-spec-v2:action:turn-off:00002809:xiaomi-esh1:1", "turn-off"));

        PowerCapabilityResolver.Service ble = service(6, "urn:miot-spec-v2:service:ble-control:0000783C:xiaomi-esh1:1");
        ble.actions.add(act(6, 1, "urn:miot-spec-v2:action:turn-on:00002808:xiaomi-esh1:1", "turn-on"));

        PowerCapabilityResolver.Service remote = service(7, "urn:miot-spec-v2:service:remote-control:00007801:xiaomi-esh1:1");
        remote.actions.add(act(7, 1, "urn:miot-spec-v2:action:turn-off:00002809:xiaomi-esh1:1", "turn-off"));

        PowerCapabilityResolver.Service speaker = service(8, "urn:xiaomi-spec:service:speaker-mode:00007802:xiaomi-esh1:1");
        speaker.properties.add(prop(8, 1, "urn:xiaomi-spec:property:is-on:00000001:xiaomi-esh1:1", "is-on"));
        speaker.actions.add(act(8, 1, "urn:xiaomi-spec:action:turn-mode-on:00002801:xiaomi-esh1:1", "turn-mode-on"));
        speaker.actions.add(act(8, 2, "urn:xiaomi-spec:action:turn-mode-off:00002802:xiaomi-esh1:1", "turn-mode-off"));
        return new ArrayList<>(Arrays.asList(tv, ble, remote, speaker));
    }

    @Test
    public void tvOnUsesOnlyBleTurnOnAndOffUsesTelevisionTurnOff() {
        List<PowerCapabilityResolver.Service> tree = tvTree();
        PowerCapabilityResolver.PowerTarget on = PowerCapabilityResolver.resolveTarget(tree, true);
        assertNotNull(on.action);
        assertEquals(6, on.action.siid);
        assertEquals(1, on.action.aiid);
        assertNull("电视 on 不得配对 speaker-mode 的 8.1 is-on", on.property);
        assertEquals("same-service action-only", on.reason);

        PowerCapabilityResolver.PowerTarget off = PowerCapabilityResolver.resolveTarget(tree, false);
        assertNotNull(off.action);
        assertEquals("off 优先 Television 服务 2.1，而不是 remote-control 7.1", 2, off.action.siid);
        assertEquals(1, off.action.aiid);
        assertNull("电视 off 不得配对 speaker-mode 的 8.1 is-on", off.property);
        assertEquals("same-service action-only", off.reason);
    }

    @Test
    public void tvStatePropertyIsNotSpeakerModeIsOn() {
        assertNull("电视没有可靠电源属性：state() 必须 onKnown=false，而不是把 8.1 is-on 当电源",
                PowerCapabilityResolver.resolveStateProperty(tvTree()));
    }

    @Test
    public void lampPairsSameServiceActionAndSwitchProperty() {
        PowerCapabilityResolver.Service light = service(2, "urn:miot-spec-v2:service:light:00007802:yeelink-lamp:1");
        light.properties.add(prop(2, 1, "urn:miot-spec-v2:property:on:00000006:yeelink-lamp:1", "on"));
        light.properties.add(prop(2, 2, "urn:miot-spec-v2:property:brightness:0000000D:yeelink-lamp:1", "brightness"));
        light.actions.add(act(2, 1, "urn:miot-spec-v2:action:turn-on:00002808:yeelink-lamp:1", "turn-on"));
        light.actions.add(act(2, 2, "urn:miot-spec-v2:action:turn-off:00002809:yeelink-lamp:1", "turn-off"));
        List<PowerCapabilityResolver.Service> tree = new ArrayList<>();
        tree.add(light);

        PowerCapabilityResolver.PowerTarget on = PowerCapabilityResolver.resolveTarget(tree, true);
        assertEquals(1, on.action.aiid);
        assertNotNull(on.property);
        assertEquals(2, on.property.siid);
        assertEquals(1, on.property.piid);
        assertEquals("same-service action+property", on.reason);

        PowerCapabilityResolver.PowerTarget off = PowerCapabilityResolver.resolveTarget(tree, false);
        assertEquals(2, off.action.aiid);
        assertNotNull(off.property);
        assertEquals("same-service action+property", off.reason);

        PowerCapabilityResolver.Property state = PowerCapabilityResolver.resolveStateProperty(tree);
        assertNotNull(state);
        assertEquals(1, state.piid);
    }

    @Test
    public void propertyOnlyDeviceUsesWritableSwitch() {
        PowerCapabilityResolver.Service plug = service(2, "urn:miot-spec-v2:service:switch:00007801:example:1");
        plug.properties.add(prop(2, 1, "urn:miot-spec-v2:property:switch:00000001:example:1", "switch"));
        List<PowerCapabilityResolver.Service> tree = new ArrayList<>();
        tree.add(plug);

        PowerCapabilityResolver.PowerTarget on = PowerCapabilityResolver.resolveTarget(tree, true);
        assertNull(on.action);
        assertNotNull(on.property);
        assertEquals(1, on.property.piid);
        assertEquals("same-service property-only", on.reason);
        assertNotNull(PowerCapabilityResolver.resolveStateProperty(tree));
    }

    @Test
    public void isOnLegalOnlyWhenSameServiceHasPowerAction() {
        PowerCapabilityResolver.Service valid = service(2, "urn:miot-spec-v2:service:switch:00007801:example:1");
        valid.properties.add(prop(2, 1, "urn:miot-spec-v2:property:is-on:00000001:example:1", "is-on"));
        valid.actions.add(act(2, 1, "urn:miot-spec-v2:action:turn-on:00002808:example:1", "turn-on"));
        valid.actions.add(act(2, 2, "urn:miot-spec-v2:action:turn-off:00002809:example:1", "turn-off"));
        List<PowerCapabilityResolver.Service> okTree = new ArrayList<>();
        okTree.add(valid);
        PowerCapabilityResolver.PowerTarget on = PowerCapabilityResolver.resolveTarget(okTree, true);
        assertEquals(1, on.action.aiid);
        assertNotNull(on.property);
        assertEquals(1, on.property.piid);
        assertNotNull(PowerCapabilityResolver.resolveStateProperty(okTree));

        PowerCapabilityResolver.Service invalid = service(3, "urn:example:service:speaker-mode:1");
        invalid.properties.add(prop(3, 1, "urn:example:property:is-on:1", "is-on"));
        invalid.actions.add(act(3, 1, "urn:example:action:turn-mode-on:1", "turn-mode-on"));
        invalid.actions.add(act(3, 2, "urn:example:action:turn-mode-off:1", "turn-mode-off"));
        List<PowerCapabilityResolver.Service> badTree = new ArrayList<>();
        badTree.add(invalid);
        PowerCapabilityResolver.PowerTarget none = PowerCapabilityResolver.resolveTarget(badTree, true);
        assertFalse(none.hasAction());
        assertFalse(none.hasProperty());
        assertNull(PowerCapabilityResolver.resolveStateProperty(badTree));
    }
}
