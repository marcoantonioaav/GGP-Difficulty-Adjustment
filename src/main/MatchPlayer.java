package main;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;

import game.Game;
import main.collections.FastArrayList;
import other.AI;
import other.GameLoader;
import other.context.Context;
import other.model.Model;
import other.move.Move;
import other.trial.Trial;

/**
 * Plays one two-player game between two agents: the step loop shared by the
 * experiment ({@link ResumableDifficultySearch}) and the pilots, so they all
 * play games the same way.
 */
public final class MatchPlayer
{
    /** Ludii's game compiler is not documented as thread-safe; load games one at a time. */
    private static final Object GAME_LOADER_LOCK = new Object();

    private MatchPlayer() {}

    /** How a game ended. */
    public enum End
    {
        /** By the game's own rules. */
        NATURAL,
        /** Cut at max steps; scored as a draw. */
        STEP_CAP,
        /** Draw by an official rule missing from Ludii (see {@link OfficialDrawRules}). */
        RULE_DRAW,
        /** Not over: stopped at a move boundary by a graceful stop ({@link StopRequest}). */
        SUSPENDED
    }

    /** A saved game could not be replayed to the position it was saved in. */
    public static final class ResumeMismatchException extends RuntimeException
    {
        private static final long serialVersionUID = 1L;

        ResumeMismatchException(final String message)
        {
            super(message);
        }
    }

    /** One finished game: starter-perspective outcome, length, and how it ended. */
    public static final class Result
    {
        public final byte outcome;
        public final int steps;
        public final End end;
        /** Which official draw rule ended the game, for RULE_DRAW; otherwise null. */
        public final OfficialDrawRules.Reason ruleReason;
        /** Mean search effort per searched move, both players (see {@link SearchEffortReporting}). */
        public final float meanEffort;
        /** Wall and CPU time of every searched move. */
        public final SearchTiming timing;
        /** When the game was first started and when it ended or was suspended (epoch ms). */
        public final long startMillis;
        public final long endMillis;
        /**
         * Start of the last stretch of play: equal to {@link #startMillis} unless the
         * game was resumed after a graceful stop, so the machine's load can be looked
         * up for the time actually played.
         */
        public final long segmentStartMillis;
        /** How many stretches the game was played in (1 + number of resumes). */
        public final int segments;
        /** For {@link End#SUSPENDED}: the state to resume from, or null if it cannot be resumed. */
        public final PartialGame partial;

        Result(
            final byte outcome,
            final int steps,
            final End end,
            final OfficialDrawRules.Reason ruleReason,
            final float meanEffort,
            final SearchTiming timing,
            final long startMillis,
            final long segmentStartMillis,
            final int segments,
            final PartialGame partial)
        {
            this.outcome = outcome;
            this.steps = steps;
            this.end = end;
            this.ruleReason = ruleReason;
            this.meanEffort = meanEffort;
            this.timing = timing;
            this.startMillis = startMillis;
            this.endMillis = System.currentTimeMillis();
            this.segmentStartMillis = segmentStartMillis;
            this.segments = segments;
            this.partial = partial;
        }

        /** True if this game continued a saved one. */
        public boolean resumed()
        {
            return segments > 1;
        }
    }

    /** Optional hook into the step loop (used by {@link ProgressPilot}). */
    public interface PlyObserver
    {
        /** Called once with the initial position. */
        void start(Context context);

        /** Called after every ply; {@code steps} plies have been played. */
        void afterPly(Context context, int steps);

        /** Called after every searched move, before {@link #afterPly}. */
        default void afterSearch(int steps, boolean byStarter, int effort, long wallNanos, long cpuNanos, boolean starved) {}
    }

    public static Game loadGame(final String gameName)
    {
        synchronized (GAME_LOADER_LOCK)
        {
            return GameLoader.loadGameFromName(gameName);
        }
    }

    /** {@link #play(Game, AI, AI, double, int, OfficialDrawRules, PlyObserver)} without an observer. */
    public static Result play(
        final Game game,
        final AI starterAgent,
        final AI followerAgent,
        final double thinkingTime,
        final int maxSteps,
        final OfficialDrawRules rules)
    {
        return play(game, starterAgent, followerAgent, thinkingTime, maxSteps, rules, null);
    }

    /** A new game that is never suspended. */
    public static Result play(
        final Game game,
        final AI starterAgent,
        final AI followerAgent,
        final double thinkingTime,
        final int maxSteps,
        final OfficialDrawRules rules,
        final PlyObserver observer)
    {
        return play(game, starterAgent, followerAgent, thinkingTime, maxSteps, rules, observer, null, null);
    }

    /**
     * A fresh context with {@code partial}'s moves replayed (as {@link #play} does
     * when resuming), e.g. to warm up the JIT on the position before resuming.
     *
     * @throws ResumeMismatchException if the moves do not lead to the saved position
     */
    public static Context replay(final Game game, final PartialGame partial)
    {
        final Context context = new Context(game, new Trial(game));
        game.start(context);
        replayMoves(game, context, partial, null);
        return context;
    }

    /**
     * Applies {@code partial}'s moves to a started {@code context}; the rules
     * tracker, if any, sees every ply, as in play.
     */
    private static void replayMoves(
        final Game game, final Context context, final PartialGame partial, final OfficialDrawRules.Tracker tracker)
    {
        for (int ply = 0; ply < partial.moves.length; ++ply)
        {
            final FastArrayList<Move> legal = game.moves(context).moves();
            final int index = partial.moves[ply];
            if (context.trial().over() || index < 0 || index >= legal.size())
                throw new ResumeMismatchException("ply " + (ply + 1) + ": move " + index + " of " + legal.size()
                    + (context.trial().over() ? " after the game ended" : ""));
            game.apply(context, legal.get(index));
            if (tracker != null && !context.trial().over() && tracker.afterPly(context) != null)
                throw new ResumeMismatchException("ply " + (ply + 1) + ": an official draw rule ended the game");
        }
        if (context.state().stateHash() != partial.positionHash || context.state().mover() != partial.mover)
            throw new ResumeMismatchException("the replayed position differs from the saved one");
    }

    /**
     * Index of the legal move of {@code before} that leads to {@code after}'s
     * position, or -1. (The trial's last move is not equal to the legal Move
     * object it came from in most games, so the move is identified by its
     * result: each candidate is applied to a copy of the position, those with
     * the played move's from/to first.) Legal-move order is deterministic, so
     * the index replays the same move in another JVM. Runs between moves,
     * outside the search and its CPU budget.
     */
    private static int playedMoveIndex(
        final Game game, final Context before, final FastArrayList<Move> legal, final Context after)
    {
        final Move last = after.trial().lastMove();
        for (int pass = 0; pass < 2; ++pass)
        {
            for (int i = 0; i < legal.size(); ++i)
            {
                final Move candidate = legal.get(i);
                final boolean sameSquares = last != null && candidate.from() == last.from() && candidate.to() == last.to();
                if (sameSquares != (pass == 0))
                    continue;
                // The legal move regenerated in the copy: Ludii's Move copy constructor drops the
                // move's consequences ("then" effects), so a copied Move does not play the same.
                final Context copy = new Context(before);
                game.apply(copy, game.moves(copy).moves().get(i));
                if (samePosition(copy, after))
                    return i;
            }
        }
        return -1;
    }

    /**
     * Same position: Ludii's state hash (pieces, and the game's per-site data)
     * and the player to move. (The full hash also covers values such as Chess's
     * en-passant "pending" square, but differs between a context and its copy,
     * so it cannot be compared here.)
     */
    private static boolean samePosition(final Context a, final Context b)
    {
        return a.state().stateHash() == b.state().stateHash() && a.state().mover() == b.state().mover()
            && a.trial().over() == b.trial().over();
    }

    /**
     * Plays one game with an explicit starter contract, then closes both agents.
     *
     * <p>{@code starterAgent} is assigned to whichever Ludii player ID is the
     * initial mover after {@code game.start(context)}. This means swapping the
     * agents really swaps who moves first even for a two-player game whose
     * initial mover is Player 2. The returned outcome is always from the
     * starter's perspective.</p>
     *
     * <p>With {@code resumeFrom}, the game continues a suspended one: its moves
     * are replayed first (no search), and its tallies carry over. With
     * {@code stop}, the game is suspended at the first move boundary at which it
     * returns true: the result is {@link End#SUSPENDED}, with the state to resume
     * from (null if a played move could not be found among the legal ones).</p>
     *
     * @param rules official draw rules to apply after every ply, or null
     * @param observer optional hook into the step loop, or null
     * @param resumeFrom a suspended game to continue, or null for a new game
     * @param stop asked before every move whether to suspend the game, or null
     * @throws ResumeMismatchException if {@code resumeFrom} does not replay to its saved position
     */
    public static Result play(
        final Game game,
        final AI starterAgent,
        final AI followerAgent,
        final double thinkingTime,
        final int maxSteps,
        final OfficialDrawRules rules,
        final PlyObserver observer,
        final PartialGame resumeFrom,
        final BooleanSupplier stop)
    {
        final long segmentStart = System.currentTimeMillis();
        final long startMillis = resumeFrom == null ? segmentStart : resumeFrom.firstStartMillis;
        final int segments = resumeFrom == null ? 1 : resumeFrom.segments + 1;
        try
        {
            final Trial trial = new Trial(game);
            final Context context = new Context(game, trial);
            game.start(context);

            final int starterPlayerId = context.state().mover();
            if (starterPlayerId != MatchAccounting.PLAYER_ONE
                && starterPlayerId != MatchAccounting.PLAYER_TWO)
            {
                throw new IllegalStateException(
                    "This experiment requires a two-player sequential game whose initial mover "
                    + "is Player 1 or Player 2. Ludii reported mover=" + starterPlayerId
                    + " for " + game.name()
                );
            }
            final int followerPlayerId = MatchAccounting.otherPlayer(starterPlayerId);

            final List<AI> ais = MatchAccounting.assignTwoPlayerSlots(
                starterAgent,
                followerAgent,
                starterPlayerId
            );

            final OfficialDrawRules.Tracker tracker = rules == null ? null : rules.newTracker(game);
            if (tracker != null)
                tracker.start(context);
            // Moves played, as indices into each position's legal moves (for a later resume).
            final IntArrayList moves = new IntArrayList();
            boolean movesKnown = true;
            if (resumeFrom != null)
            {
                replayMoves(game, context, resumeFrom, tracker);
                moves.addAll(resumeFrom.moves);
            }

            starterAgent.initAI(game, starterPlayerId);
            followerAgent.initAI(game, followerPlayerId);

            int steps = moves.size();
            final Model model = context.model();
            // Search effort of the moves that needed a search (more than one legal move).
            long effortSum = resumeFrom == null ? 0L : resumeFrom.effortSum;
            int effortMoves = resumeFrom == null ? 0 : resumeFrom.effortMoves;
            final SearchTiming timing = resumeFrom == null ? new SearchTiming() : resumeFrom.timing.copy();
            if (observer != null)
                observer.start(context);
            OfficialDrawRules.Reason ruleDraw = null;

            while (!context.trial().over() && steps < maxSteps)
            {
                if (stop != null && stop.getAsBoolean())
                {
                    final PartialGame partial = !movesKnown ? null : new PartialGame(
                        moves.toArray(), context.state().stateHash(), context.state().mover(), effortSum, effortMoves,
                        timing, startMillis, segments);
                    final float meanEffort = effortMoves == 0 ? 0.0f : (float) ((double) effortSum / effortMoves);
                    return new Result(ExperimentProgress.DRAW, steps, End.SUSPENDED, null, meanEffort, timing,
                        startMillis, segmentStart, segments, partial);
                }
                final AI mover = ais.get(context.state().playerToAgent(context.state().mover()));
                final FastArrayList<Move> legal = game.moves(context).moves();
                final boolean realChoice = legal.size() > 1;
                // Only needed to resume after a graceful stop.
                final Context before = stop != null && movesKnown ? new Context(context) : null;
                model.startNewStep(context, ais, thinkingTime);
                steps++;
                if (before != null)
                {
                    final int played = playedMoveIndex(game, before, legal, context);
                    if (played < 0)
                        movesKnown = false;
                    moves.add(played);
                }
                if (realChoice && mover instanceof SearchEffortReporting)
                {
                    final SearchEffortReporting reporting = (SearchEffortReporting) mover;
                    final int effort = reporting.lastSearchEffort();
                    effortSum += effort;
                    effortMoves++;
                    final long wall = reporting.lastSearchWallNanos();
                    final long cpu = reporting.lastSearchCpuNanos();
                    final boolean starved = reporting.lastSearchStarved();
                    timing.add(mover == starterAgent, wall, cpu, starved);
                    if (observer != null)
                        observer.afterSearch(steps, mover == starterAgent, effort, wall, cpu, starved);
                }
                if (observer != null)
                    observer.afterPly(context, steps);
                if (tracker != null && !context.trial().over())
                {
                    ruleDraw = tracker.afterPly(context);
                    if (ruleDraw != null)
                        break;
                }
                MoveBoundaryGc.afterMove();
            }
            final float meanEffort = effortMoves == 0 ? 0.0f : (float) ((double) effortSum / effortMoves);

            if (ruleDraw != null)
                return new Result(ExperimentProgress.DRAW, steps, End.RULE_DRAW, ruleDraw, meanEffort, timing,
                    startMillis, segmentStart, segments, null);
            if (context.trial().status() == null)
                return new Result(ExperimentProgress.DRAW, steps, End.STEP_CAP, null, meanEffort, timing,
                    startMillis, segmentStart, segments, null);

            final double[] ranking = context.trial().ranking();
            final int starterFinalPlayerId = MatchAccounting.playerControlledByAgent(
                starterPlayerId,
                context.state().playerToAgent(MatchAccounting.PLAYER_ONE),
                context.state().playerToAgent(MatchAccounting.PLAYER_TWO)
            );
            return new Result(
                MatchAccounting.outcomeForRanking(ranking, starterFinalPlayerId),
                steps, End.NATURAL, null, meanEffort, timing, startMillis, segmentStart, segments, null);
        }
        finally
        {
            try
            {
                starterAgent.closeAI();
            }
            finally
            {
                followerAgent.closeAI();
            }
        }
    }

    /** A growable int list (the moves of a game). */
    private static final class IntArrayList
    {
        private int[] data = new int[256];
        private int size;

        void add(final int value)
        {
            if (size == data.length)
                data = Arrays.copyOf(data, size * 2);
            data[size++] = value;
        }

        void addAll(final int[] values)
        {
            for (final int value : values)
                add(value);
        }

        int size()
        {
            return size;
        }

        int[] toArray()
        {
            return Arrays.copyOf(data, size);
        }
    }
}
