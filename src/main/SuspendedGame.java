package main;
import java.io.Serializable;

/**
 * A Minimax game of one outcome series suspended by a graceful stop, saved in
 * the search's checkpoint ({@link ExperimentProgress}) until the series is
 * played again: the next game of the series then continues it instead of
 * starting a new one.
 */
public final class SuspendedGame implements Serializable
{
    private static final long serialVersionUID = 1L;

    final String seriesKey;
    final BetaConfig starter;
    final BetaConfig follower;
    final PartialGame game;
    /** SMT-sibling load of the stretches already played (the samples may be gone by the resume). */
    final CoreLoadMonitor.LoadParts load;
    /**
     * Digest of the matrix source the game was played with (run-matrix.ps1 passes it as
     * -Dmatrix.codeDigest); a game is only continued by the same code, or null if unknown.
     */
    final String codeDigest;

    SuspendedGame(
        final String seriesKey,
        final BetaConfig starter,
        final BetaConfig follower,
        final PartialGame game,
        final CoreLoadMonitor.LoadParts load,
        final String codeDigest)
    {
        this.seriesKey = seriesKey;
        this.starter = starter;
        this.follower = follower;
        this.game = game;
        this.load = load;
        this.codeDigest = codeDigest;
    }

    /** True if this game was saved by the code now running (unknown on either side: false). */
    boolean sameCode(final String currentDigest)
    {
        return codeDigest != null && codeDigest.equals(currentDigest);
    }

    /** True if this game belongs to the series {@code key} with these agents. */
    boolean belongsTo(final String key, final BetaConfig starterConfig, final BetaConfig followerConfig)
    {
        return seriesKey.equals(key) && starter.equals(starterConfig) && follower.equals(followerConfig);
    }
}
