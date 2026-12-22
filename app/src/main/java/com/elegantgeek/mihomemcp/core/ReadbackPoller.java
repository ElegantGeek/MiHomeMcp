package com.elegantgeek.mihomemcp.core;

/**
 * 回读长轮询（纯 Java，不依赖 Android / org.json，便于 JVM 单测）。
 *
 * <p>写入/动作成功后在总超时内反复回读，一旦可读且匹配立即返回；
 * 超时仍不匹配或不可读则返回最后一次结果，由 {@link ControlVerdict} 区分“已下发”和“已确认”。</p>
 */
public final class ReadbackPoller {

    /** 单次回读探针：返回本次实时回读结果。 */
    public interface Probe {
        ProbeSample read();
    }

    public interface Clock {
        long now();
    }

    public interface Sleeper {
        void sleep(long ms) throws InterruptedException;
    }

    /** 单次回读样本。 */
    public static final class ProbeSample {
        public final boolean readable;
        public final Object value;
        public final String error;

        private ProbeSample(boolean readable, Object value, String error) {
            this.readable = readable;
            this.value = value;
            this.error = error == null ? "" : error;
        }

        public static ProbeSample readable(Object value) {
            return new ProbeSample(true, value, "");
        }

        public static ProbeSample unreadable(String error) {
            return new ProbeSample(false, null, error);
        }
    }

    /** 轮询最终结果。 */
    public static final class Outcome {
        public boolean readable;
        public boolean matched;
        public int attempts;
        public long elapsedMs;
        public String expectedText = "";
        public String actualText = "";
        public String raw = "";
        public String reason = "";
        public String error = "";

        /** verified 语义：readable && matched。 */
        public boolean verified() {
            return readable && matched;
        }
    }

    public static final Clock SYSTEM_CLOCK = new Clock() {
        @Override public long now() { return System.currentTimeMillis(); }
    };

    public static final Sleeper SYSTEM_SLEEPER = new Sleeper() {
        @Override public void sleep(long ms) throws InterruptedException { Thread.sleep(ms); }
    };

    private ReadbackPoller() {}

    /**
     * 在 totalTimeoutMs 内轮询回读；首次尝试立即执行，之后每 intervalMs 一次，匹配即提前返回。
     */
    public static Outcome poll(Probe probe, Object expected, double tolerance,
                               long totalTimeoutMs, long intervalMs,
                               Clock clock, Sleeper sleeper) {
        Outcome out = new Outcome();
        long start = clock.now();
        long timeout = Math.max(0, totalTimeoutMs);
        long step = Math.max(1, intervalMs);
        Object lastActual = null;
        boolean readOk = false;
        String readErr = "";
        boolean interrupted = false;

        while (true) {
            out.attempts++;
            ProbeSample s = null;
            try {
                s = probe == null ? null : probe.read();
            } catch (Throwable t) {
                readErr = t.getMessage() == null ? t.toString() : t.getMessage();
            }
            if (s != null && s.readable) {
                readOk = true;
                lastActual = s.value;
                readErr = "";
                ReadbackCheck.Result cr = ReadbackCheck.compare(expected, s.value, tolerance);
                out.readable = true;
                out.matched = cr.match;
                out.expectedText = cr.expectedText;
                out.actualText = cr.actualText;
                out.raw = ReadbackCheck.describe(s.value);
                out.reason = cr.reason;
                if (out.matched) break;
            } else {
                if (s != null && !s.error.isEmpty()) readErr = s.error;
            }
            long elapsed = clock.now() - start;
            if (elapsed >= timeout) break;
            long remain = timeout - elapsed;
            long wait = Math.min(step, remain);
            try {
                sleeper.sleep(wait);
            } catch (InterruptedException ie) {
                interrupted = true;
                Thread.currentThread().interrupt();
                break;
            }
        }

        out.elapsedMs = clock.now() - start;
        if (interrupted) {
            out.error = "回读被中断";
        } else if (!out.readable) {
            out.readable = false;
            out.matched = false;
            out.error = readErr.isEmpty() ? "回读值为空" : readErr;
            out.actualText = "";
            out.raw = lastActual == null ? "" : ReadbackCheck.describe(lastActual);
            // 若曾经读到过值但最后一次不可读，则保留最后一次可读的文本，避免丢失诊断信息。
            if (lastActual != null) {
                out.actualText = ReadbackCheck.describe(lastActual);
            }
        }
        return out;
    }
}