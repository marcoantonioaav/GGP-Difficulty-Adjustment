package main;

/**
 * Two different settings whose games against each other are recorded once and
 * reused by every comparison that needs them. A setting never plays itself.
 */
public final class Pairing
{
    private final BetaConfig higher;
    private final BetaConfig lower;

    private Pairing(final BetaConfig higher, final BetaConfig lower)
    {
        this.higher = higher;
        this.lower = lower;
    }

    /** The same pairing whichever setting is named first. */
    public static Pairing of(final BetaConfig a, final BetaConfig b)
    {
        if (a.alpha() == b.alpha())
            throw new IllegalArgumentException("A setting never plays itself: " + a);
        return a.alpha() > b.alpha() ? new Pairing(a, b) : new Pairing(b, a);
    }

    /** The setting with the larger alpha. */
    public BetaConfig higher()
    {
        return higher;
    }

    public BetaConfig lower()
    {
        return lower;
    }

    /** The key of this pairing's games started by one side, in the checkpoint and the audit log. */
    public String seriesKey(final ResumableDifficultySearch.AgentKind kind, final String gameName, final boolean higherStarts)
    {
        return "PAIR|" + kind + "|" + gameName + "|" + higher.stableKey() + "|" + lower.stableKey()
            + (higherStarts ? "|higher-starts" : "|lower-starts");
    }

    @Override
    public String toString()
    {
        return higher + " vs " + lower;
    }
}
