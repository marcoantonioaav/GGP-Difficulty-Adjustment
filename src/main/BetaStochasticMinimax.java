package main;
import java.util.ArrayList;

import org.apache.commons.math3.distribution.BetaDistribution;

import game.Game;
import other.context.Context;
import other.move.Move;
import search.minimax.AlphaBetaSearch;

public class BetaStochasticMinimax extends AlphaBetaSearch implements SearchEffortReporting
{
    /** Depth of the last completed iterative-deepening search, parsed from Ludii's report. */
    private int lastCompletedDepth = 0;

    private float alpha = 0.5f;
    private float beta = 0.5f;
    private boolean minMaxNormalize = false;

    public static final float MAX = 1;
    public static final float MIN = -MAX;
    public static final float NEUTRAL = (MIN + MAX) / 2;

    /**
     * Ludii's AlphaBetaSearch.scoreToValueEst maps proven wins/losses to +1/-1
     * but squeezes every heuristic (non-terminal) evaluation into
     * [-LUDII_HEURISTIC_BOUND, +LUDII_HEURISTIC_BOUND].
     */
    private static final float LUDII_HEURISTIC_BOUND = 0.8f;

    public BetaStochasticMinimax(final float alpha, final float beta)
    {
        super();

        this.alpha = alpha;
        this.beta = beta;
        this.minMaxNormalize = false;

        this.friendlyName = "AlphaBeta alpha:" + alpha + " beta:" + beta;
    }

    public BetaStochasticMinimax
    (
        final float alpha,
        final float beta,
        final boolean minMaxNormalize
    )
    {
        super();

        this.alpha = alpha;
        this.beta = beta;
        this.minMaxNormalize = minMaxNormalize;

        this.friendlyName = "AlphaBeta alpha:" + alpha + " beta:" + beta;
    }

    public BetaStochasticMinimax
    (
        final float alpha,
        final float beta,
        final boolean minMaxNormalize,
        final boolean allowTranspositionTable
    )
    {
        super(allowTranspositionTable);

        this.alpha = alpha;
        this.beta = beta;
        this.minMaxNormalize = minMaxNormalize;

        this.friendlyName = "AlphaBeta alpha:" + alpha + " beta:" + beta;
    }

    @Override
    public Move selectAction
    (
        final Game game,
        final Context context,
        final double maxSeconds,
        final int maxIterations,
        final int maxDepth
    )
    {
        /*
         * Let Ludii's AlphaBetaSearch do the actual minimax / alpha-beta search.
         *
         * This fills the protected fields:
         *   - currentRootMoves
         *   - rootValueEstimates
         *
         * rootValueEstimates contains +1/-1 for proven wins/losses and
         * heuristic evaluations squeezed into [-0.8, 0.8]; see
         * rescaleLudiiValue.
         */
        final Move fallbackMove =
            super.selectAction(game, context, maxSeconds, maxIterations, maxDepth);
        lastCompletedDepth = parseDepth(analysisReport);

        if
        (
            currentRootMoves == null ||
            rootValueEstimates == null ||
            currentRootMoves.isEmpty()
        )
        {
            return fallbackMove;
        }

        return selectMoveByAlphaBetaRootValues(fallbackMove);
    }

    private Move selectMoveByAlphaBetaRootValues(final Move fallbackMove)
    {
        final int numMoves = currentRootMoves.size();

        if (numMoves == 0)
            return fallbackMove;

        if (numMoves == 1)
            return currentRootMoves.get(0);

        final ArrayList<Move> moves = new ArrayList<>();
        final ArrayList<Float> ratedValues = new ArrayList<>();

        for (int i = 0; i < numMoves; ++i)
        {
            final Move move = currentRootMoves.get(i);

            float score = rootValueEstimates.get(i);

            if (Float.isNaN(score) || Float.isInfinite(score))
                score = NEUTRAL;
            else
                score = rescaleLudiiValue(score);

            moves.add(move);
            ratedValues.add(Float.valueOf(normalizeTo0To1(score)));
        }

        if (this.minMaxNormalize && moves.size() > 1)
        {
            float min = Float.POSITIVE_INFINITY;
            float max = Float.NEGATIVE_INFINITY;

            for (int i = 0; i < ratedValues.size(); ++i)
            {
                final float score = ratedValues.get(i).floatValue();

                if (score < min)
                    min = score;

                if (score > max)
                    max = score;
            }

            if
            (
                min != max &&
                min != Float.POSITIVE_INFINITY &&
                max != Float.NEGATIVE_INFINITY
            )
            {
                for (int i = 0; i < ratedValues.size(); ++i)
                {
                    final float score = ratedValues.get(i).floatValue();
                    ratedValues.set(i, Float.valueOf((score - min) / (max - min)));
                }
            }
        }

        final float moveQuality = getRandomOnBeta(alpha, beta);

        Move selectedMove = null;
        float selectedQualityDifference = Float.POSITIVE_INFINITY;

        for (int i = 0; i < moves.size(); ++i)
        {
            final Move move = moves.get(i);
            final float score = ratedValues.get(i).floatValue();

            final float qualityDifference = Math.abs(score - moveQuality);

            if (qualityDifference < selectedQualityDifference)
            {
                selectedMove = move;
                selectedQualityDifference = qualityDifference;
            }
        }

        if (selectedMove == null)
            return fallbackMove;

        lastReturnedMove = selectedMove;
        return selectedMove;
    }

    /**
     * Undoes Ludii's squeeze so heuristic evaluations use the full [-1, 1]
     * range, the same scale the MCTS selector gets; proven wins/losses stay
     * at +1/-1.
     */
    static float rescaleLudiiValue(final float score)
    {
        if (score >= MAX || score <= MIN)
            return score >= MAX ? MAX : MIN;
        final float rescaled = score / LUDII_HEURISTIC_BOUND;
        return Math.max(MIN, Math.min(MAX, rescaled));
    }

    private float normalizeTo0To1(final float score)
    {
        float normalised = (score - MIN) / (MAX - MIN);

        if (normalised < 0.f)
            normalised = 0.f;
        else if (normalised > 1.f)
            normalised = 1.f;

        return normalised;
    }

    private float getRandomOnBeta(final float alpha, final float beta)
    {
        final BetaDistribution betaDist = new BetaDistribution(alpha, beta);
        final double random = Math.random();
        final double betaRandom = betaDist.inverseCumulativeProbability(random);

        return (float) betaRandom;
    }

    public float getAlpha()
    {
        return alpha;
    }

    public float getBeta()
    {
        return beta;
    }

    /**
     * Ludii's AlphaBetaSearch reports e.g. "... completed search of depth 4."
     * or "... found a proven win at depth 3."; returns 0 if there is no depth.
     */
    private static int parseDepth(final String report)
    {
        if (report == null)
            return 0;
        final int at = report.lastIndexOf("depth ");
        if (at < 0)
            return 0;
        int i = at + "depth ".length();
        int depth = 0;
        while (i < report.length() && Character.isDigit(report.charAt(i)))
            depth = depth * 10 + (report.charAt(i++) - '0');
        return depth;
    }

    @Override
    public int lastSearchEffort()
    {
        return lastCompletedDepth;
    }

    @Override
    public String searchEffortUnit()
    {
        return "alpha-beta depth/move";
    }

    public boolean getMinMaxNormalize()
    {
        return minMaxNormalize;
    }
}