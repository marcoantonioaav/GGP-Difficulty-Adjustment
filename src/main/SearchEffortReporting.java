package main;

/**
 * Agents that report how much search their last move used. With a fixed time
 * per move, this shows whether the agent actually got its full CPU budget.
 */
public interface SearchEffortReporting
{
    /** Search effort of the last selected move (MCTS iterations, or alpha-beta depth). */
    int lastSearchEffort();

    /** Unit of {@link #lastSearchEffort()}, for reports. */
    String searchEffortUnit();
}
