package main;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.function.Supplier;

/**
 * Measures how much CPU one search actually got: the CPU time of the threads
 * that run it against the wall time it took.
 *
 * <p>The agents' thinking time is a CPU-time budget (see
 * {@link BetaStochasticUCT} and {@link BetaStochasticMinimax}): garbage
 * collection pauses and other time the search thread is not running do not
 * count, so every move gets its full budget. Windows updates thread CPU times
 * once per clock tick (about 15.6 ms), so a 5 s budget is met to about 0.3%.</p>
 */
final class SearchCpuMeter
{
    /**
     * A search may take at most this many times its budget in wall time; one
     * that hits this cap was starved of CPU (see
     * {@link SearchEffortReporting#lastSearchStarved()}).
     */
    static final double MAX_WALL_FACTOR = 10.0;

    /**
     * Ludii's deadlines use {@link System#currentTimeMillis()}, which can tick
     * in steps of about 15.6 ms on Windows; a search ending within this much
     * of its deadline ended at the deadline.
     */
    static final long DEADLINE_SLACK_NANOS = 20_000_000L;

    private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();

    static
    {
        if (THREADS.isThreadCpuTimeSupported() && !THREADS.isThreadCpuTimeEnabled())
            THREADS.setThreadCpuTimeEnabled(true);
    }

    private long wallNanos = -1L;
    private long cpuNanos = -1L;

    /**
     * Runs {@code search}, timing it. {@code threadIds} are every thread that
     * does search work, including the calling thread if it does any.
     */
    <T> T measure(final long[] threadIds, final Supplier<T> search)
    {
        final long cpuBefore = cpuTime(threadIds);
        final long wallBefore = System.nanoTime();
        final T result = search.get();
        wallNanos = System.nanoTime() - wallBefore;
        final long cpuAfter = cpuTime(threadIds);
        cpuNanos = cpuBefore < 0L || cpuAfter < 0L ? -1L : cpuAfter - cpuBefore;
        return result;
    }

    /** Wall time of the last measured search, or -1 if none. */
    long wallNanos()
    {
        return wallNanos;
    }

    /** CPU time of the last measured search, or -1 if it could not be measured. */
    long cpuNanos()
    {
        return cpuNanos;
    }

    /** True while the thread exists (its CPU time can be read). */
    static boolean alive(final long threadId)
    {
        return THREADS.getThreadCpuTime(threadId) >= 0L;
    }

    /** CPU time of one thread, in nanoseconds, or -1 if it has ended. */
    static long cpuTime(final long threadId)
    {
        return THREADS.getThreadCpuTime(threadId);
    }

    /** The CPU budget of a move, in nanoseconds. */
    static long budgetNanos(final double seconds)
    {
        return (long) (seconds * 1e9);
    }

    /** Total CPU time of the threads, or -1 if any of them has ended. */
    private static long cpuTime(final long[] threadIds)
    {
        long total = 0L;
        for (final long id : threadIds)
        {
            final long time = THREADS.getThreadCpuTime(id);
            if (time < 0L)
                return -1L;
            total += time;
        }
        return total;
    }
}
