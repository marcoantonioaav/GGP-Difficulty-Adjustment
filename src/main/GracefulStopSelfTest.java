package main;
import java.util.ArrayList;
import java.util.List;

import game.Game;
import other.AI;

/**
 * Checks the graceful stop of {@link MatchPlayer} (run by hand, not part of the matrix):
 * <ol>
 * <li>for every matrix game, a Minimax game stopped at a move boundary is
 *     {@link MatchPlayer.End#SUSPENDED} with a resumable state, and resuming it
 *     replays to the same position and plays on to the end, keeping its tallies;</li>
 * <li>with a deterministic agent (its move is picked by the position's state hash),
 *     a game suspended and resumed plays exactly the same moves as an unbroken one.</li>
 * </ol>
 * Usage: java main.GracefulStopSelfTest [seconds per move, default 0.05]
 */
public final class GracefulStopSelfTest
{
    private static final String[] GAMES = {
        "Connect Four.lud", "Reversi.lud", "English Draughts.lud", "International Draughts.lud",
        "Fanorona.lud", "Chess.lud", "Xiangqi.lud", "Shogi.lud", "Go.lud" };
    private static final int STOP_AT_PLY = 12;

    private GracefulStopSelfTest() {}

    public static void main(final String[] args)
    {
        final double seconds = args.length > 0 ? Double.parseDouble(args[0]) : 0.05;
        int failures = 0;
        for (final String name : GAMES)
            failures += checkSuspendAndResume(name, seconds);
        for (final String name : GAMES)
            failures += checkSameMovesAsUnbroken(name);
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    /** Stops after {@link #STOP_AT_PLY} plies, then resumes to the end. */
    private static int checkSuspendAndResume(final String name, final double seconds)
    {
        final Game game = MatchPlayer.loadGame(name);
        final OfficialDrawRules rules = OfficialDrawRules.forGame(name);
        final int[] asked = { 0 };
        final MatchPlayer.Result first = MatchPlayer.play(game, minimax(), minimax(), seconds, 5000, rules, null,
            null, () -> asked[0]++ >= STOP_AT_PLY);
        if (first.end != MatchPlayer.End.SUSPENDED || first.partial == null || first.steps != STOP_AT_PLY)
            return fail(name, "first stretch: end=" + first.end + " partial=" + (first.partial != null) + " steps=" + first.steps);
        final MatchPlayer.Result rest = MatchPlayer.play(game, minimax(), minimax(), seconds, 5000, rules, null,
            first.partial, null);
        if (rest.end == MatchPlayer.End.SUSPENDED || rest.steps <= STOP_AT_PLY || rest.segments != 2
            || rest.startMillis != first.startMillis || rest.timing.moves() < first.timing.moves()
            || first.partial.timing.moves() != first.timing.moves())
            return fail(name, "resumed: end=" + rest.end + " steps=" + rest.steps + " segments=" + rest.segments
                + " timing moves " + first.timing.moves() + " -> " + rest.timing.moves());
        System.out.println("ok   " + name + ": stopped at ply " + first.steps + ", resumed, ended " + rest.end
            + " at ply " + rest.steps + " (" + rest.timing.moves() + " searched moves)");
        return 0;
    }

    /** Deterministic agent: an unbroken game and a suspended+resumed one must match move for move. */
    private static int checkSameMovesAsUnbroken(final String name)
    {
        final Game game = MatchPlayer.loadGame(name);
        final OfficialDrawRules rules = OfficialDrawRules.forGame(name);
        final int plies = 16;
        final MatchPlayer.Result unbroken = MatchPlayer.play(game, deterministicAgent(), deterministicAgent(), 60.0, 5000, rules, null,
            null, stopAfter(plies));
        // Control: two unbroken games must match, or the agent is not deterministic and the check says nothing.
        final MatchPlayer.Result control = MatchPlayer.play(game, deterministicAgent(), deterministicAgent(), 60.0, 5000, rules, null,
            null, stopAfter(plies));
        if (unbroken.partial == null || control.partial == null)
            return fail(name, "a played move could not be identified");
        if (!list(unbroken.partial.moves).equals(list(control.partial.moves)))
            return fail(name, "inconclusive: two unbroken deterministic games differ");
        final int[] asked = { 0 };
        final MatchPlayer.Result firstHalf = MatchPlayer.play(game, deterministicAgent(), deterministicAgent(), 60.0, 5000, rules, null,
            null, () -> asked[0]++ >= plies / 2);
        final MatchPlayer.Result secondHalf = MatchPlayer.play(game, deterministicAgent(), deterministicAgent(), 60.0, 5000, rules, null,
            firstHalf.partial, stopAfter(plies / 2));
        if (unbroken.partial == null || secondHalf.partial == null)
            return fail(name, "no partial state to compare");
        final List<Integer> a = list(unbroken.partial.moves);
        final List<Integer> b = list(secondHalf.partial.moves);
        if (!a.equals(b))
            return fail(name, "moves differ:\n  unbroken " + a + "\n  resumed  " + b);
        System.out.println("ok   " + name + ": " + a.size() + " deterministic-agent moves identical, unbroken vs stopped at ply "
            + (plies / 2) + " and resumed");
        return 0;
    }

    private static java.util.function.BooleanSupplier stopAfter(final int plies)
    {
        final int[] asked = { 0 };
        return () -> asked[0]++ >= plies;
    }

    private static AI minimax()
    {
        return new BetaStochasticMinimax(1000.0f, 1000.0f, false);
    }

    /**
     * Deterministic, but dependent on the whole position: plays the legal move
     * picked by the position's state hash.
     */
    private static AI deterministicAgent()
    {
        return new AI()
        {
            @Override
            public other.move.Move selectAction(final Game game, final other.context.Context context,
                final double maxSeconds, final int maxIterations, final int maxDepth)
            {
                final main.collections.FastArrayList<other.move.Move> legal = game.moves(context).moves();
                return legal.get((int) Math.floorMod(context.state().stateHash(), (long) legal.size()));
            }
        };
    }

    private static List<Integer> list(final int[] values)
    {
        final List<Integer> list = new ArrayList<Integer>();
        for (final int value : values)
            list.add(value);
        return list;
    }

    private static int fail(final String name, final String message)
    {
        System.out.println("FAIL " + name + ": " + message);
        return 1;
    }
}
