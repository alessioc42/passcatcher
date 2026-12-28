package dev.alessioc42.passcatcher;

import java.util.Objects;

/**
 * Pure-Java, thread-safe coordinator enforcing single-in-flight barcode calculation,
 * request coalescing, sequence/revision/period-bucket validation, and stale-code eviction
 * on error or rollover.
 */
public final class BarcodeRefreshGuard {
    public enum Decision {
        APPLY,
        IGNORE_STALE,
        CLEAR_AND_SHOW_ERROR
    }

    public static final class RequestToken {
        public final long seq;
        public final String passId;
        public final long passRevision;

        RequestToken(long seq, String passId, long passRevision) {
            this.seq = seq;
            this.passId = passId;
            this.passRevision = passRevision;
        }
    }

    public static final class Completion {
        public final Decision decision;
        public final boolean rerunQueued;

        Completion(Decision decision, boolean rerunQueued) {
            this.decision = decision;
            this.rerunQueued = rerunQueued;
        }
    }

    private String activePassId;
    private long activeRevision;
    private long latestSeq;
    private boolean inFlight;
    private boolean rerunPending;
    private String cachedPassId;
    private long cachedRevision;
    private long cachedPeriodBucket = Long.MIN_VALUE;
    private long displayedValidUntilMillis = Long.MAX_VALUE;
    private String cachedValue;
    private BarcodeSymbology.RenderOutcome cachedOutcome;

    public synchronized void bindPass(String passId, long passRevision) {
        if (!Objects.equals(activePassId, passId) || activeRevision != passRevision) {
            activePassId = passId;
            activeRevision = passRevision;
            latestSeq++;
            inFlight = false;
            rerunPending = false;
            clearCacheLocked();
        }
    }

    public synchronized void invalidate() {
        latestSeq++;
        inFlight = false;
        rerunPending = false;
        clearCacheLocked();
    }

    /**
     * Returns true when a displayed rotating barcode has crossed its validity deadline
     * (or clock moved backwards into a different period) and MUST be cleared immediately.
     */
    public synchronized boolean isDisplayedExpired(RotatingBarcodeSpec spec, long nowMillis) {
        if (spec == null || cachedOutcome == null) return false;
        if (nowMillis >= displayedValidUntilMillis) return true;
        return spec.periodBucket(nowMillis) != cachedPeriodBucket;
    }

    /**
     * Exact delay in ms until the next countdown tick or period rollover boundary (whichever comes first).
     */
    public synchronized long millisUntilNextTick(RotatingBarcodeSpec spec, long nowMillis) {
        if (spec == null) return 1000L;
        long toBoundary = Math.max(1L, spec.periodDeadlineMillis(nowMillis) - nowMillis);
        return Math.min(1000L, toBoundary);
    }

    public synchronized void clearDisplayedForExpiry() {
        clearCacheLocked();
    }

    /**
     * Returns a cached RenderOutcome ONLY if it matches the exact pass ID, revision,
     * and current TOTP period bucket (for non-timestamp patterns) or static pass.
     */
    public synchronized BarcodeSymbology.RenderOutcome getReusableOutcome(
            String passId, long passRevision, RotatingBarcodeSpec spec, long nowMillis) {
        if (cachedOutcome == null || !Objects.equals(cachedPassId, passId) || cachedRevision != passRevision) {
            return null;
        }
        if (spec == null) {
            return cachedOutcome;
        }
        if (spec.usesTimestampPlaceholder()) {
            return null; // Timestamp changes every second
        }
        return spec.periodBucket(nowMillis) == cachedPeriodBucket ? cachedOutcome : null;
    }

    /**
     * Enforces at most one in-flight calculation at a time. If a calculation is already running,
     * coalesces the request by setting rerunPending and returns null.
     */
    public synchronized RequestToken tryBegin(String passId, long passRevision) {
        if (!Objects.equals(activePassId, passId) || activeRevision != passRevision) {
            return null;
        }
        if (inFlight) {
            rerunPending = true;
            return null;
        }
        inFlight = true;
        rerunPending = false;
        long seq = ++latestSeq;
        return new RequestToken(seq, passId, passRevision);
    }

    /**
     * Validates a completed background calculation before updating UI.
     */
    public synchronized Completion complete(RequestToken token, long computedAtMillis, long applyAtMillis,
                                            RotatingBarcodeSpec spec, BarcodeSymbology.RenderOutcome outcome) {
        if (token == null
                || token.seq != latestSeq
                || !Objects.equals(token.passId, activePassId)
                || token.passRevision != activeRevision) {
            return new Completion(Decision.IGNORE_STALE, false);
        }

        inFlight = false;
        boolean shouldRerun = rerunPending;
        rerunPending = false;

        if (outcome == null
                || outcome.state == BarcodeSymbology.RenderOutcome.State.ROTATING_ERROR
                || outcome.state == BarcodeSymbology.RenderOutcome.State.ENCODING_ERROR
                || outcome.state == BarcodeSymbology.RenderOutcome.State.UNSUPPORTED_FORMAT
                || outcome.state == BarcodeSymbology.RenderOutcome.State.MISSING) {
            clearCacheLocked();
            return new Completion(Decision.CLEAR_AND_SHOW_ERROR, shouldRerun);
        }

        if (spec != null) {
            long computedBucket = spec.periodBucket(computedAtMillis);
            long applyBucket = spec.periodBucket(applyAtMillis);
            if (computedBucket != applyBucket) {
                clearCacheLocked();
                return new Completion(Decision.CLEAR_AND_SHOW_ERROR, true);
            }
            if (spec.usesTimestampPlaceholder() && Math.abs(applyAtMillis - computedAtMillis) >= 2000L) {
                clearCacheLocked();
                return new Completion(Decision.CLEAR_AND_SHOW_ERROR, true);
            }
            cachedPeriodBucket = computedBucket;
            displayedValidUntilMillis = spec.periodDeadlineMillis(applyAtMillis);
        } else {
            cachedPeriodBucket = Long.MIN_VALUE;
            displayedValidUntilMillis = Long.MAX_VALUE;
        }

        cachedPassId = token.passId;
        cachedRevision = token.passRevision;
        cachedValue = outcome.renderedValue;
        cachedOutcome = outcome;
        return new Completion(Decision.APPLY, shouldRerun);
    }

    public synchronized String getCachedValue() {
        return cachedValue;
    }

    private void clearCacheLocked() {
        cachedPassId = null;
        cachedRevision = 0L;
        cachedPeriodBucket = Long.MIN_VALUE;
        displayedValidUntilMillis = Long.MAX_VALUE;
        cachedValue = null;
        cachedOutcome = null;
    }
}
