package com.elegantgeek.mihomemcp.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 按米家原生能力树（DeviceController.getServices()）做 on/off 与状态属性的同服务配对。
 *
 * <p>纯 Java、不依赖 Android/org.json，便于单测。规则保持通用，不按型号/品类分支：</p>
 * <ol>
 *   <li>优先同服务的 turn-on / turn-off 动作与开关属性配对；</li>
 *   <li>{@code is-on} 只有在同服务存在电源动作（turn-on 或 turn-off）时才能作为电源属性；</li>
 *   <li>没有可靠电源属性时（例如电视只有 BLE turn-on / Television turn-off，而 is-on 在
 *       speaker-mode 服务），on/off 只能按动作下发，绝不回退写其他服务的属性；</li>
 *   <li>state()/toggle 使用同一解析逻辑，不把全局的 {@code is-on} 当成设备电源。</li>
 * </ol>
 */
public final class PowerCapabilityResolver {

    /** 能力树属性（仅保留配对所需字段）。 */
    public static final class Property {
        public int siid;
        public int piid;
        public String type = "";
        public String nameType = "";
        public String name = "";
        public String description = "";
        public boolean readable = true;
        public boolean writable = true;

        public Property() {}

        public Property(int siid, int piid, String type, String nameType,
                        boolean readable, boolean writable) {
            this.siid = siid;
            this.piid = piid;
            this.type = type == null ? "" : type;
            this.nameType = nameType == null ? "" : nameType;
            this.readable = readable;
            this.writable = writable;
        }

        public String token() {
            return semanticToken(type, nameType, "property");
        }
    }

    /** 能力树动作。 */
    public static final class Action {
        public int siid;
        public int aiid;
        public String type = "";
        public String nameType = "";
        public String name = "";
        public String description = "";

        public Action() {}

        public Action(int siid, int aiid, String type, String nameType) {
            this.siid = siid;
            this.aiid = aiid;
            this.type = type == null ? "" : type;
            this.nameType = nameType == null ? "" : nameType;
        }

        public String token() {
            return semanticToken(type, nameType, "action");
        }
    }

    /** 能力树服务。 */
    public static final class Service {
        public int siid;
        public String type = "";
        public String name = "";
        public String description = "";
        public final List<Property> properties = new ArrayList<>();
        public final List<Action> actions = new ArrayList<>();

        public Service() {}

        public Service(int siid, String type) {
            this.siid = siid;
            this.type = type == null ? "" : type;
        }
    }

    /** 某一目标（开/关）的解析结果：同服务的动作 + 可选可靠属性。 */
    public static final class PowerTarget {
        public final Action action;
        public final Property property;
        public final String actionType;
        public final String reason;

        PowerTarget(Action action, Property property, String actionType, String reason) {
            this.action = action;
            this.property = property;
            this.actionType = actionType == null ? "" : actionType;
            this.reason = reason == null ? "" : reason;
        }

        public boolean hasAction() { return action != null; }
        public boolean hasProperty() { return property != null; }

        public static PowerTarget none() {
            return new PowerTarget(null, null, "", "none");
        }
    }

    private PowerCapabilityResolver() {}

    /** 从完整 type/nameType 提取语义 token（如 turn-on / is-on / switch）。 */
    public static String semanticToken(String type, String nameType, String kind) {
        String nt = nameType == null ? "" : nameType.trim().toLowerCase(Locale.ROOT);
        if (!nt.isEmpty()) return nt;
        String t = type == null ? "" : type.trim().toLowerCase(Locale.ROOT);
        if (t.isEmpty()) return "";
        String marker = ":" + (kind == null ? "" : kind) + ":";
        int idx = t.indexOf(marker);
        if (idx >= 0) {
            String rest = t.substring(idx + marker.length());
            int c = rest.indexOf(':');
            return c >= 0 ? rest.substring(0, c) : rest;
        }
        int colon = t.lastIndexOf(':');
        return colon >= 0 ? t.substring(colon + 1) : t;
    }

    public static boolean isTurnOnAction(Action a) {
        return a != null && "turn-on".equals(a.token());
    }

    public static boolean isTurnOffAction(Action a) {
        return a != null && "turn-off".equals(a.token());
    }

    public static boolean isPowerAction(Action a) {
        return isTurnOnAction(a) || isTurnOffAction(a);
    }

    public static boolean serviceHasPowerAction(Service s) {
        if (s == null) return false;
        for (Action a : s.actions) if (isPowerAction(a)) return true;
        return false;
    }

    /** 强语义开关属性（switch / on / power / on-off / power-state）。 */
    public static boolean isStrongPowerProperty(Property p) {
        if (p == null) return false;
        String tok = p.token();
        return "switch".equals(tok) || "on".equals(tok) || "power".equals(tok)
                || "on-off".equals(tok) || "power-state".equals(tok);
    }

    /** is-on 仅在所属服务存在真实电源动作时可用。 */
    public static boolean isIsOnProperty(Property p) {
        return p != null && "is-on".equals(p.token());
    }

    private static boolean isPowerProperty(Property p, boolean serviceHasPowerAction) {
        return isStrongPowerProperty(p) || (isIsOnProperty(p) && serviceHasPowerAction);
    }

    private static int propertyPriority(Property p) {
        String tok = p.token();
        if ("switch".equals(tok)) return 1;
        if ("on".equals(tok)) return 2;
        if ("on-off".equals(tok)) return 3;
        if ("power".equals(tok)) return 4;
        if ("power-state".equals(tok)) return 5;
        if ("is-on".equals(tok)) return 6;
        return 99;
    }

    /** 在单个服务内选最可靠的电源属性；condition 由调用方给出（写/读/通用）。 */
    private static Property pickInService(Service s, boolean needWritable, boolean needReadable) {
        if (s == null) return null;
        boolean hasPowerAction = serviceHasPowerAction(s);
        Property best = null;
        int bestPri = Integer.MAX_VALUE;
        for (Property p : s.properties) {
            if (!isPowerProperty(p, hasPowerAction)) continue;
            if (needWritable && !p.writable) continue;
            if (needReadable && !p.readable) continue;
            int pri = propertyPriority(p);
            if (pri < bestPri) {
                bestPri = pri;
                best = p;
            }
        }
        return best;
    }

    private static Action findActionInService(Service s, String actionType) {
        if (s == null) return null;
        for (Action a : s.actions) {
            if (actionType.equals(a.token())) return a;
        }
        return null;
    }

    /**
     * 解析 on/off 目标：优先同服务动作+属性配对；动作存在但同服务无可读/可写可靠属性时只返回动作；
     * 完全没有目标动作时才退到强语义属性设备（is-on 仍要求同服务有电源动作）。
     */
    public static PowerTarget resolveTarget(List<Service> services, boolean targetOn) {
        if (services == null || services.isEmpty()) return PowerTarget.none();
        String want = targetOn ? "turn-on" : "turn-off";
        Action bestAction = null;
        Property bestProp = null;
        int bestScore = -1;
        int bestSiid = Integer.MAX_VALUE;
        for (Service s : services) {
            if (s == null) continue;
            Action act = findActionInService(s, want);
            if (act == null) continue;
            Property prop = pickInService(s, false, false);
            int score = prop != null ? 100 : 0;
            if (s.siid < bestSiid) score += 10; // 同分时更靠前的服务更稳定（TV: Television 2 优先于 remote-control 7）
            if (score > bestScore) {
                bestScore = score;
                bestSiid = s.siid;
                bestAction = act;
                bestProp = prop;
            }
        }
        if (bestAction != null) {
            return new PowerTarget(bestAction, bestProp, want,
                    bestProp != null ? "same-service action+property" : "same-service action-only");
        }
        // 无目标动作：只允许可靠属性设备（强语义属性，或同服务有电源动作的 is-on）。
        Property standalone = null;
        int bestPri = Integer.MAX_VALUE;
        int bestPropSiid = Integer.MAX_VALUE;
        for (Service s : services) {
            if (s == null) continue;
            Property p = pickInService(s, true, false);
            if (p == null) continue;
            int pri = propertyPriority(p);
            if (pri < bestPri || (pri == bestPri && s.siid < bestPropSiid)) {
                bestPri = pri;
                bestPropSiid = s.siid;
                standalone = p;
            }
        }
        if (standalone != null) {
            return new PowerTarget(null, standalone, want, "same-service property-only");
        }
        return PowerTarget.none();
    }

    /**
     * 解析用于 state()/toggle 的电源状态属性：
     * 优先有电源动作且同服务带可靠属性的服务；否则只退到强语义属性设备；
     * 不在没有电源动作的服务里使用 is-on。
     */
    public static Property resolveStateProperty(List<Service> services) {
        if (services == null || services.isEmpty()) return null;
        Property best = null;
        int bestScore = Integer.MAX_VALUE;
        int bestSiid = Integer.MAX_VALUE;
        for (Service s : services) {
            if (s == null) continue;
            if (!serviceHasPowerAction(s)) continue;
            Property p = pickInService(s, false, true);
            if (p == null) continue;
            int score = propertyPriority(p) * 10 + (s.siid < 0 ? 50 : 0);
            if (score < bestScore || (score == bestScore && s.siid < bestSiid)) {
                bestScore = score;
                bestSiid = s.siid;
                best = p;
            }
        }
        if (best != null) return best;
        // 没有任何同服务动作的属性设备：只接受强语义属性
        int bestPri = Integer.MAX_VALUE;
        for (Service s : services) {
            if (s == null) continue;
            for (Property p : s.properties) {
                if (!p.readable || !isStrongPowerProperty(p)) continue;
                int pri = propertyPriority(p);
                if (pri < bestPri || (pri == bestPri && s.siid < bestSiid)) {
                    bestPri = pri;
                    bestSiid = s.siid;
                    best = p;
                }
            }
        }
        return best;
    }
}