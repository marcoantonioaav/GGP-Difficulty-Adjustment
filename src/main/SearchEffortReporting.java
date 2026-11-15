package main;

/**
 * Agents that report how much search their last move used, and whether it got
 * its full CPU budget (thinking time is CPU time on the search thread; see
 * {@link SearchCpuMeter}).
 */
public interface SearchEffortReporting
{
    /** Search effort of the last selected move (MCTS iterations, or alpha-beta depth). */
    int lastSearchEffort();

    /** Unit of {@link #lastSearchEffort()}, for reports. */
    String searchEffortUnit();

    /** Wall time of the last search, in nanoseconds (see {@link SearchCpuMeter}). */
    long lastSearchWallNanos();

    /** CPU time the last search got, in nanoseconds, or -1 if it could not be measured. */
    long lastSearchCpuNanos();

    /**
     * True if the last search hit its wall-time cap before getting its CPU
     * budget, i.e. it played weaker than intended. (A search that ends early
     * on its own, e.g. a proven win, is not starved.)
     */
    boolean lastSearchStarved();
}
