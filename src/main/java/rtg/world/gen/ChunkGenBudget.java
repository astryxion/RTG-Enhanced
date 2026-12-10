package rtg.world.gen;

/**
 * Tracks how long terrain decoration takes and whether another one fits in the time left this tick.
 * Same approach Hodgepodge uses for chunk generation: an exponential moving average, plus a debt
 * that skips later ticks when one operation ran long.
 */
public class ChunkGenBudget {

    private long populateEmaUs = 150_000;
    private static final double ALPHA = 0.15;
    private long debtNanos = 0;

    public void recordPopulate(long durationNanos) {
        long durationUs = durationNanos / 1000L;
        populateEmaUs = (long) (ALPHA * durationUs + (1.0 - ALPHA) * populateEmaUs);
    }

    public boolean canAffordPopulate(long budgetRemainingNanos) {
        return populateEmaUs * 1000L <= budgetRemainingNanos;
    }

    public void payDown(long amount) {
        debtNanos -= amount;
        if (debtNanos < 0) debtNanos = 0;
    }

    public void recordOverrun(long budgetNanos, long actualNanos) {
        if (actualNanos > budgetNanos) {
            debtNanos = Math.min(actualNanos - budgetNanos, budgetNanos * 40L);
        }
    }

    public boolean hasDebt() {
        return debtNanos > 0;
    }
}
