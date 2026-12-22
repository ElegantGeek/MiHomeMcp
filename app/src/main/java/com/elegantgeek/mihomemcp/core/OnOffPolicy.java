package com.elegantgeek.mihomemcp.core;

/**
 * on/off 统一路由策略（纯 Java，不依赖 Android / org.json，便于 JVM 单测）。
 *
 * <p>不按型号/品类分支，只按米家 DeviceController 能力树里是否存在原生动作/属性决定顺序：
 * <ol>
 *   <li>优先使用原生能力树动作 turn-on / turn-off；</li>
 *   <li>没有动作时才使用 switch / on 属性写入；</li>
 *   <li>属性写入返回成功但回读不符（或读不到）时，必须回退到原生 turn-on / turn-off 动作；</li>
 *   <li>动作已下发但回读未确认且存在可写属性时，允许用属性补发同一目标。</li>
 * </ol>
 */
public final class OnOffPolicy {

    public enum Step { ACTION, PROPERTY, NONE }

    private OnOffPolicy() {}

    /** 首步：有原生动作优先走动作，无动作再用开关属性。 */
    public static Step firstStep(boolean hasAction, boolean hasProperty) {
        if (hasAction) return Step.ACTION;
        if (hasProperty) return Step.PROPERTY;
        return Step.NONE;
    }

    /**
     * 属性写入返回成功但回读未确认时，是否回退到原生 turn-on / turn-off 动作。
     * 回读未确认包括：回读值不符、回读不可读/超时。
     */
    public static boolean fallbackToAction(boolean propWriteOk, boolean readbackReadable, boolean readbackMatched,
                                           boolean hasAction) {
        return propWriteOk && hasAction && !(readbackReadable && readbackMatched);
    }

    /**
     * 动作已下发但回读未确认且存在可写开关属性时，是否用属性补发同一目标（属性 set 为幂等目标值写入）。
     */
    public static boolean fallbackToProperty(boolean actionDispatched, boolean readbackReadable, boolean readbackMatched,
                                             boolean hasProperty) {
        return actionDispatched && hasProperty && !(readbackReadable && readbackMatched);
    }
}