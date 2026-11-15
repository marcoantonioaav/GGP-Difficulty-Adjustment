package main;
import java.io.Serializable;
import java.util.Arrays;

/**
 * Wall and CPU time of every searched move of one game (moves with more than
 * one legal option), in play order, from {@link SearchEffortReporting} agents.
 * Serializable: a game suspended by a graceful stop keeps its timings ({@link PartialGame}).
 */
public final class SearchTiming implements Serializable
{
    private static final long serialVersionUID = 1L;

    private boolean[] byStarter = new boolean[64];
    private long[] wallNanos = new long[64];
    private long[] cpuNanos = new long[64];
    private int size;
    private int starvedMoves;

    void add(final boolean starter, final long wall, final long cpu, final boolean starved)
    {
        if (starved)
            starvedMoves++;
        if (size == wallNanos.length)
        {
            byStarter = Arrays.copyOf(byStarter, size * 2);
            wallNanos = Arrays.copyOf(wallNanos, size * 2);
            cpuNanos = Arrays.copyOf(cpuNanos, size * 2);
        }
        byStarter[size] = starter;
        wallNanos[size] = wall;
        cpuNanos[size] = cpu;
        size++;
    }

    /** An independent copy (a resumed game adds to a copy, never to the saved timings). */
    SearchTiming copy()
    {
        final SearchTiming copy = new SearchTiming();
        copy.byStarter = Arrays.copyOf(byStarter, byStarter.length);
        copy.wallNanos = Arrays.copyOf(wallNanos, wallNanos.length);
        copy.cpuNanos = Arrays.copyOf(cpuNanos, cpuNanos.length);
        copy.size = size;
        copy.starvedMoves = starvedMoves;
        return copy;
    }

    public int moves()
    {
        return size;
    }

    /** Moves whose search was starved: it hit its wall-time cap before getting its CPU budget. */
    public int starvedMoves()
    {
        return starvedMoves;
    }

    public boolean byStarter(final int move)
    {
        return byStarter[move];
    }

    public long wallNanos(final int move)
    {
        return wallNanos[move];
    }

    /** -1 if this move's CPU time could not be measured. */
    public long cpuNanos(final int move)
    {
        return cpuNanos[move];
    }

    /** CPU time / wall time of one move, or NaN if it could not be measured. */
    public double share(final int move)
    {
        return cpuNanos[move] < 0L || wallNanos[move] <= 0L ? Double.NaN : (double) cpuNanos[move] / wallNanos[move];
    }

    /** Total search CPU time over the measured moves, in seconds. */
    public double cpuSeconds()
    {
        long cpu = 0L;
        for (int i = 0; i < size; ++i)
            if (cpuNanos[i] >= 0L)
                cpu += cpuNanos[i];
        return cpu / 1e9;
    }

    /** Total search wall time over all searched moves, in seconds. */
    public double wallSeconds()
    {
        long wall = 0L;
        for (int i = 0; i < size; ++i)
            wall += wallNanos[i];
        return wall / 1e9;
    }

    /** Total CPU time / total wall time over the measured moves, or NaN if none. */
    public double meanShare()
    {
        long cpu = 0L;
        long wall = 0L;
        for (int i = 0; i < size; ++i)
        {
            if (cpuNanos[i] >= 0L)
            {
                cpu += cpuNanos[i];
                wall += wallNanos[i];
            }
        }
        return wall == 0L ? Double.NaN : (double) cpu / wall;
    }

    /** Lowest share of any measured move, or NaN if none. */
    public double minShare()
    {
        double min = Double.NaN;
        for (int i = 0; i < size; ++i)
        {
            final double share = share(i);
            if (!Double.isNaN(share) && !(share >= min))
                min = share;
        }
        return min;
    }
}
