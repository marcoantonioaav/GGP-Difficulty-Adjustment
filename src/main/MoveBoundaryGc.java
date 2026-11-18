package main;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;

/**
 * An optional full collection at the move boundary, when the old generation
 * holds more than a fraction of the heap (system property
 * {@code matrix.moveBoundaryGc}, e.g. 0.50; absent or not positive = off).
 *
 * <p>Why (GC pilot rounds 1-3, 2026-11-15..17, pilots/gc): MCTS trees live for
 * about one move and are then mostly discarded, which under G1 with a small
 * heap means early promotion and a concurrent mark cycle every ~1.2 s (UCT Go
 * got only ~0.48-0.70 of its wall time as search CPU). With
 * {@code -XX:MaxTenuringThreshold=1} and a fixed IHOP of 80 as G1's fallback,
 * collecting here, where the subtrees not reused have just become garbage,
 * raised the search share of wall time (UCT Go 0.70 to 0.87, Minimax Reversi
 * 0.82 to 0.87, UCT Chess 0.92 to 0.96, Minimax Go unchanged) with no
 * detectable change in search work per CPU-second. The collection runs
 * between searches, so it costs wall time only, never the agents' CPU budget.
 * User decision 2026-11-18; run-matrix.ps1 enables it for the main matrix.</p>
 */
final class MoveBoundaryGc
{
    private static final double THRESHOLD = parseThreshold(System.getProperty("matrix.moveBoundaryGc"));
    private static final MemoryPoolMXBean OLD_GEN = findOldGen();

    private MoveBoundaryGc() {}

    /** Called after every move: collects if enabled and the old generation is above the threshold. */
    static void afterMove()
    {
        if (THRESHOLD <= 0.0 || OLD_GEN == null)
            return;
        if (OLD_GEN.getUsage().getUsed() > THRESHOLD * Runtime.getRuntime().maxMemory())
            System.gc();
    }

    private static double parseThreshold(final String value)
    {
        if (value == null || value.trim().isEmpty())
            return 0.0;
        final double threshold = Double.parseDouble(value.trim());
        if (threshold >= 1.0)
            throw new IllegalArgumentException("matrix.moveBoundaryGc must be a fraction of the heap below 1: " + value);
        return threshold;
    }

    private static MemoryPoolMXBean findOldGen()
    {
        for (final MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans())
            if (pool.getName().contains("Old Gen"))
                return pool;
        return null;
    }
}
