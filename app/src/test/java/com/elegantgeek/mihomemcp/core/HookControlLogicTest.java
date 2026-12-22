package com.elegantgeek.mihomemcp.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Hook 控制逻辑单测（纯 JVM，不依赖 Android / 真机）：
 * 未知状态不跳过、回读延迟提前命中、属性不符回退原生动作、verified 语义。
 */
public class HookControlLogicTest {

    // ---------- 1. 未知状态 / 幂等跳过已禁用 ----------

    @Test
    public void unknownStateNeverSkips() {
        // 状态未知（从未读取过）也绝不能跳过
        assertFalse(ControlGate.shouldSkipOnOff(false, false, false));
        assertFalse(ControlGate.shouldSkipOnOff(false, false, true));
        // 即使缓存看起来“新鲜且已是目标状态”，也不再幂等跳过（避免陈旧缓存假成功）
        assertFalse(ControlGate.shouldSkipOnOff(true, true, true));
        assertFalse(ControlGate.shouldSkipOnOff(false, true, false));
        assertFalse(ControlGate.shouldSkipOnOff(true, true, false));
    }

    @Test
    public void onOffPrefersNativeActionThenProperty() {
        assertEquals(OnOffPolicy.Step.ACTION, OnOffPolicy.firstStep(true, true));
        assertEquals(OnOffPolicy.Step.ACTION, OnOffPolicy.firstStep(true, false));
        assertEquals(OnOffPolicy.Step.PROPERTY, OnOffPolicy.firstStep(false, true));
        assertEquals(OnOffPolicy.Step.NONE, OnOffPolicy.firstStep(false, false));
    }

    // ---------- 2. 回读延迟：长轮询提前命中 ----------

    private static final class FakeClock implements ReadbackPoller.Clock, ReadbackPoller.Sleeper {
        long now = 0;
        @Override public long now() { return now; }
        @Override public void sleep(long ms) { now += ms; }
    }

    @Test
    public void readbackDelayReturnsEarlyWhenMatchArrives() {
        final FakeClock clock = new FakeClock();
        final AtomicInteger calls = new AtomicInteger();
        ReadbackPoller.Probe probe = new ReadbackPoller.Probe() {
            @Override public ReadbackPoller.ProbeSample read() {
                int n = calls.incrementAndGet();
                if (n == 1) return ReadbackPoller.ProbeSample.readable(Boolean.FALSE); // 尚未生效
                if (n == 2) return ReadbackPoller.ProbeSample.unreadable("回读超时");   // 短暂读不到
                return ReadbackPoller.ProbeSample.readable(Boolean.TRUE);             // 延迟后生效
            }
        };
        ReadbackPoller.Outcome out = ReadbackPoller.poll(probe, Boolean.TRUE, 0,
                12000, 300, clock, clock);
        assertTrue(out.readable);
        assertTrue(out.matched);
        assertTrue(out.verified());
        assertEquals(3, out.attempts);
        // 第 1 次失败后 sleep 300，第 2 次失败后 sleep 300，第 3 次命中 → 600ms 提前返回，远小于 12s
        assertEquals(600, out.elapsedMs);
        assertTrue(out.elapsedMs < 12000);
    }

    @Test
    public void readbackDelayTimesOutAsDispatchedNotConfirmed() {
        final FakeClock clock = new FakeClock();
        final AtomicInteger calls = new AtomicInteger();
        ReadbackPoller.Probe probe = new ReadbackPoller.Probe() {
            @Override public ReadbackPoller.ProbeSample read() {
                calls.incrementAndGet();
                return ReadbackPoller.ProbeSample.readable(Boolean.FALSE); // 一直不符
            }
        };
        ReadbackPoller.Outcome out = ReadbackPoller.poll(probe, Boolean.TRUE, 0,
                12000, 300, clock, clock);
        assertTrue(out.readable);
        assertFalse(out.matched);
        assertFalse(out.verified());
        assertTrue(out.elapsedMs >= 12000);
        assertTrue(calls.get() > 2); // 明显多于旧实现固定 2 次

        ControlVerdict v = ControlVerdict.withReadback(true, out.readable, out.matched);
        assertTrue(v.dispatched);
        assertFalse(v.confirmed);
        assertFalse(v.verified);
        assertFalse(v.ok);
        assertEquals("dispatched", v.status);
    }

    @Test
    public void unreadableReadbackIsNotVerified() {
        final FakeClock clock = new FakeClock();
        ReadbackPoller.Probe probe = new ReadbackPoller.Probe() {
            @Override public ReadbackPoller.ProbeSample read() {
                return ReadbackPoller.ProbeSample.unreadable("米家回调超时");
            }
        };
        ReadbackPoller.Outcome out = ReadbackPoller.poll(probe, Boolean.TRUE, 0,
                12000, 300, clock, clock);
        assertFalse(out.readable);
        assertFalse(out.matched);
        assertFalse(out.verified());
        assertFalse(out.error.isEmpty());
        ControlVerdict v = ControlVerdict.withReadback(true, out.readable, out.matched);
        assertTrue(v.dispatched);
        assertFalse(v.confirmed);
        assertFalse(v.verified);
        assertEquals("dispatched", v.status);
    }

    // ---------- 3. 属性写入成功但回读不符 → 必须回退原生 turn-on/turn-off ----------

    @Test
    public void propertyMismatchFallsBackToNativeAction() {
        // 属性写入返回成功，但回读不符（可读不匹配）→ 回退动作
        assertTrue(OnOffPolicy.fallbackToAction(true, true, false, true));
        // 属性写入成功，但回读读不到（超时）→ 也必须回退动作
        assertTrue(OnOffPolicy.fallbackToAction(true, false, false, true));
        // 回读已匹配 → 不需要回退
        assertFalse(OnOffPolicy.fallbackToAction(true, true, true, true));
        // 属性写入本身失败 → 由失败路径处理
        assertFalse(OnOffPolicy.fallbackToAction(false, true, false, true));
        // 没有原生动作可回退
        assertFalse(OnOffPolicy.fallbackToAction(true, true, false, false));
    }

    @Test
    public void actionDispatchedButUnconfirmedCanFallbackToProperty() {
        assertTrue(OnOffPolicy.fallbackToProperty(true, true, false, true));
        assertTrue(OnOffPolicy.fallbackToProperty(true, false, false, true));
        assertFalse(OnOffPolicy.fallbackToProperty(true, true, true, true));
        assertFalse(OnOffPolicy.fallbackToProperty(true, true, false, false));
        assertFalse(OnOffPolicy.fallbackToProperty(false, true, false, true));
    }

    // ---------- 4. verified 语义 = readable && matched ----------

    @Test
    public void verifiedMeansReadableAndMatched() {
        assertFalse(ControlVerdict.isVerified(false, false));
        assertFalse(ControlVerdict.isVerified(true, false));   // 读到了但不匹配 → 不是 verified
        assertFalse(ControlVerdict.isVerified(false, true));
        assertTrue(ControlVerdict.isVerified(true, true));

        // 读到了但不匹配：旧语义会 verified=true，新语义必须 false
        ControlVerdict mismatch = ControlVerdict.withReadback(true, true, false);
        assertFalse(mismatch.verified);
        assertFalse(mismatch.confirmed);
        assertFalse(mismatch.ok);
        assertEquals("dispatched", mismatch.status);

        // 可读且匹配：已下发 + 已确认
        ControlVerdict confirmed = ControlVerdict.withReadback(true, true, true);
        assertTrue(confirmed.verified);
        assertTrue(confirmed.confirmed);
        assertTrue(confirmed.ok);
        assertEquals("confirmed", confirmed.status);

        // 纯动作没有回读：只能算已下发，verified 必须 false
        ControlVerdict actionOnly = ControlVerdict.dispatchedOnly(true);
        assertTrue(actionOnly.dispatched);
        assertTrue(actionOnly.ok);
        assertFalse(actionOnly.confirmed);
        assertFalse(actionOnly.verified);
        assertEquals("dispatched", actionOnly.status);

        // 下发失败：既不是已下发也不是已确认
        ControlVerdict failed = ControlVerdict.dispatchedOnly(false);
        assertFalse(failed.ok);
        assertFalse(failed.verified);
        assertFalse(failed.confirmed);
        assertEquals("failed", failed.status);
    }
}