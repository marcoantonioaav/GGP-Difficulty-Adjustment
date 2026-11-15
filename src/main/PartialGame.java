package main;
import java.io.Serializable;

/**
 * A game stopped at a move boundary by a graceful stop ({@link StopRequest}),
 * with everything {@link MatchPlayer} needs to continue it from there: the moves
 * played, as indices into the legal-move list of each position (replayed with
 * Ludii's {@code game.apply}), and the per-game tallies kept so far.
 *
 * <p>Only agents that keep no search state between moves can continue such a
 * game unchanged (Minimax: Ludii's AlphaBetaSearch allocates and frees its
 * transposition table inside every {@code selectAction}). Ludii's UCT reuses
 * its tree from move to move, so a stopped UCT game is replayed from scratch
 * instead (user decision 2026-11-14).</p>
 */
public final class PartialGame implements Serializable
{
    private static final long serialVersionUID = 1L;

    /** Index of every played move among the legal moves of its position, in play order. */
    final int[] moves;
    /** Ludii's state hash after the last move; a replay that ends elsewhere is rejected. */
    final long positionHash;
    /** The player to move after the last move (checked on replay too). */
    final int mover;
    final long effortSum;
    final int effortMoves;
    final SearchTiming timing;
    /** When the game was first started (epoch ms). */
    final long firstStartMillis;
    /** How many times the game has been played so far (1 + number of resumes). */
    final int segments;

    PartialGame(
        final int[] moves,
        final long positionHash,
        final int mover,
        final long effortSum,
        final int effortMoves,
        final SearchTiming timing,
        final long firstStartMillis,
        final int segments)
    {
        this.moves = moves;
        this.positionHash = positionHash;
        this.mover = mover;
        this.effortSum = effortSum;
        this.effortMoves = effortMoves;
        this.timing = timing;
        this.firstStartMillis = firstStartMillis;
        this.segments = segments;
    }

    /** Plies played so far. */
    public int steps()
    {
        return moves.length;
    }

    public int segments()
    {
        return segments;
    }
}
