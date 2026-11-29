package main;

import java.lang.reflect.Field;

import game.Game;
import metadata.ai.heuristics.Heuristics;
import other.AI;
import other.context.Context;
import other.move.Move;
import search.minimax.AlphaBetaSearch;

/**
 * Search work of one agent, for the pilots: MCTS iterations, or alpha-beta
 * heuristic evaluations (its depth, the matrix's effort measure, is too coarse
 * to show a ~1% change in speed).
 */
final class SearchWork
{
    /** Null for agents without counted heuristics (MCTS). */
    private final CountingHeuristics counter;
    private long evaluationsBefore = 0L;

    private SearchWork(final CountingHeuristics counter)
    {
        this.counter = counter;
    }

    /** Work counter for {@code ai}, after its initAI. */
    static SearchWork of(final AI ai, final Game game) throws Exception
    {
        return new SearchWork(countEvaluations(ai, game));
    }

    /** Call before a search. */
    void start()
    {
        evaluationsBefore = counter == null ? 0L : counter.evaluations;
    }

    /** Work of the search since {@link #start()} (or since creation). */
    long sinceStart(final SearchEffortReporting searched)
    {
        return counter == null ? searched.lastSearchEffort() : counter.evaluations - evaluationsBefore;
    }

    /** Heuristics that count their evaluations; delegates everything to the agent's own terms. */
    private static final class CountingHeuristics extends Heuristics
    {
        long evaluations = 0L;

        CountingHeuristics(final Heuristics original)
        {
            super(original.heuristicTerms());
        }

        @Override
        public float computeValue(final Context context, final int player, final float absWeightThreshold)
        {
            ++evaluations;
            return super.computeValue(context, player, absWeightThreshold);
        }
    }

    /**
     * For an alpha-beta agent, replaces its (private) heuristics, built by initAI
     * from the game's metadata, with a counting copy of the same terms; null for
     * other agents.
     */
    private static CountingHeuristics countEvaluations(final AI ai, final Game game) throws Exception
    {
        if (!(ai instanceof AlphaBetaSearch))
            return null;
        final Field field = AlphaBetaSearch.class.getDeclaredField("heuristicValueFunction");
        field.setAccessible(true);
        final Heuristics original = (Heuristics) field.get(ai);
        if (original == null)
            throw new IllegalStateException("alpha-beta agent has no heuristics after initAI");
        final CountingHeuristics counting = new CountingHeuristics(original);
        counting.init(game);
        field.set(ai, counting);
        return counting;
    }

    /**
     * Index of the chosen move among the position's legal moves, by applying
     * each regenerated candidate to a copy and comparing positions (as
     * MatchPlayer does for saved games; Ludii's Move equality and copies are
     * not reliable for this).
     */
    static int indexOf(final Game game, final Context context, final Move chosen)
    {
        final Context target = new Context(context);
        game.apply(target, chosen);
        final int count = game.moves(context).moves().size();
        for (int i = 0; i < count; ++i)
        {
            final Context copy = new Context(context);
            game.apply(copy, game.moves(copy).moves().get(i));
            if (copy.state().stateHash() == target.state().stateHash() && copy.state().mover() == target.state().mover()
                && copy.trial().over() == target.trial().over())
                return i;
        }
        return -1;
    }
}
