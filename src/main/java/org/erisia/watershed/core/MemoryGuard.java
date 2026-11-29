package org.erisia.watershed.core;

/**
 * /watershed paintall's memory back-off (Baughn: loading chunks sometimes leaks a bit; rate-limit on memory pressure),
 * without the JVM: fed the heap's use right after the last collection (a fraction of its max), it holds new loads back
 * over hold, lets them go again under resume, and calls for a stop once use has stayed over stop for stopMillis.
 */
public final class MemoryGuard {
    public enum Verdict { GO, HOLD, STOP }

    public double hold, resume, stop;
    public long stopMillis;
    private boolean holding;
    private long overSince = -1;

    public MemoryGuard(double hold, double resume, double stop, long stopMillis) {
        set(hold, resume, stop, stopMillis);
    }

    public void set(double hold, double resume, double stop, long stopMillis) {
        if (!(resume <= hold && hold <= stop)) throw new IllegalArgumentException("need resume <= hold <= stop");
        this.hold = hold;
        this.resume = resume;
        this.stop = stop;
        this.stopMillis = stopMillis;
    }

    public boolean holding() {
        return holding;
    }

    /** Forget the past (a new run). */
    public void reset() {
        holding = false;
        overSince = -1;
    }

    /** A reading (used / max after the last GC; NaN: none) at time now (ms). */
    public Verdict update(double used, long now) {
        if (Double.isNaN(used)) return holding ? Verdict.HOLD : Verdict.GO;
        if (used > stop) {
            if (overSince < 0) overSince = now;
        } else overSince = -1;
        if (holding ? used < resume : used > hold) holding = !holding;
        if (overSince >= 0 && now - overSince >= stopMillis) return Verdict.STOP;
        return holding ? Verdict.HOLD : Verdict.GO;
    }
}
