package com.elegantgeek.mihomemcp.core.mcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.elegantgeek.egm.EgmTool;
import com.elegantgeek.egm.EgmToolParam;

import org.junit.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** EGM 0.7.0 工具注解与参数契约测试（不依赖 Android 运行时）。 */
public class EgmToolsContractTest {

    private static final Set<String> EXPECTED = new HashSet<>();
    static {
        String[] names = {
                "list_devices", "get_device_state", "control_device", "get_device_capabilities",
                "get_device_properties", "speaker_control", "list_rooms", "list_scenes",
                "run_scene", "refresh_devices", "list_sensors"
        };
        for (String n : names) EXPECTED.add(n);
    }

    private static Map<String, Method> toolMethods() {
        Map<String, Method> out = new HashMap<>();
        for (Method m : EgmTools.class.getDeclaredMethods()) {
            EgmTool t = m.getAnnotation(EgmTool.class);
            if (t != null) out.put(t.name(), m);
        }
        return out;
    }

    @Test
    public void allElevenToolsExposeCompleteAnnotations() {
        Map<String, Method> methods = toolMethods();
        assertEquals(EXPECTED, methods.keySet());
        for (Map.Entry<String, Method> e : methods.entrySet()) {
            String name = e.getKey();
            EgmTool t = e.getValue().getAnnotation(EgmTool.class);
            assertTrue("title missing: " + name, t.title() != null && !t.title().isEmpty());
            assertTrue("description missing: " + name, t.description() != null && !t.description().isEmpty());
            assertFalse("destructive should be explicit false: " + name, t.destructive());
            boolean ro = name.startsWith("list_") || name.startsWith("get_") || "refresh_devices".equals(name);
            assertEquals("readOnly: " + name, ro, t.readOnly());
            assertEquals("idempotent: " + name, ro, t.idempotent());
            boolean world = "control_device".equals(name) || "speaker_control".equals(name) || "run_scene".equals(name);
            assertEquals("openWorld: " + name, world, t.openWorld());
        }
    }

    @Test
    public void integerAndJsonContractParamsAreTyped() {
        Map<String, Method> methods = toolMethods();
        Map<String, Class<?>> control = new HashMap<>();
        for (Parameter p : methods.get("control_device").getParameters()) {
            EgmToolParam ann = p.getAnnotation(EgmToolParam.class);
            if (ann != null) control.put(p.getName(), p.getType());
        }
        assertEquals(Integer.class, control.get("siid"));
        assertEquals(Integer.class, control.get("piid"));
        assertEquals(Integer.class, control.get("aiid"));
        assertEquals(String.class, control.get("argsJson"));
        assertEquals(String.class, control.get("valueText"));

        Map<String, Class<?>> props = new HashMap<>();
        for (Parameter p : methods.get("get_device_properties").getParameters()) {
            EgmToolParam ann = p.getAnnotation(EgmToolParam.class);
            if (ann != null) props.put(p.getName(), p.getType());
        }
        assertEquals(Integer.class, props.get("siid"));
        assertEquals(Integer.class, props.get("piid"));
        assertEquals(Boolean.class, props.get("includeSensitive"));

        Map<String, Class<?>> speaker = new HashMap<>();
        for (Parameter p : methods.get("speaker_control").getParameters()) {
            EgmToolParam ann = p.getAnnotation(EgmToolParam.class);
            if (ann != null) speaker.put(p.getName(), p.getType());
        }
        assertEquals(Integer.class, speaker.get("volume"));
    }

    @Test
    public void requiredParamsFollowAnnotationContract() {
        for (Method m : toolMethods().values()) {
            for (Parameter p : m.getParameters()) {
                EgmToolParam ann = p.getAnnotation(EgmToolParam.class);
                if (ann != null && "id".equals(p.getName())
                        && "get_device_state".equals(m.getAnnotation(EgmTool.class).name())) {
                    assertTrue("id should be required", ann.required());
                }
            }
        }
    }
}
