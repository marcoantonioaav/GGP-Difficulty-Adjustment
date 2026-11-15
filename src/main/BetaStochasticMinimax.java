package main;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import game.Game;
import other.context.Context;
import other.move.Move;
import search.minimax.AlphaBetaSearch;

public class BetaStochasticMinimax extends AlphaBetaSearch implements SearchEffortReporting
{
    /** Depth of the last completed iterative-deepening search, parsed from Ludii's report. */
    private int lastCompletedDepth = 0;

    private final SearchCpuMeter cpuMeter = new SearchCpuMeter();
    private boolean lastStarved = false;

    /** Interrupts searches that have had their CPU budget (shared by all instances). */
    private static final ScheduledExecutorService WATCHDOG = Executors.newSingleThreadScheduledExecutor(runnable ->
    {
        final Thread thread = new Thread(runnable, "alpha-beta-cpu-budget");
        thread.setDaemon(true);
        return thread;
    });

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
        final Move fallbackMove = searchWithCpuBudget(game, context, maxSeconds, maxIterations, maxDepth);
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

    /**
     * Thinking time is a CPU-time budget: {@code maxSeconds} of CPU on the
     * search thread, so garbage-collection pauses and other time the search is
     * not running do not count (see {@link SearchCpuMeter}).
     *
     * <p>Ludii's alpha-beta searches on the calling thread. It gets a long
     * wall-clock deadline (the starvation cap), and a watchdog sets Ludii's
     * interrupt flag once the thread has had its budget; Ludii checks that
     * flag at exactly the points where it checks its deadline, and handles
     * both the same way.</p>
     */
    private Move searchWithCpuBudget
    (
        final Game game,
        final Context context,
        final double maxSeconds,
        final int maxIterations,
        final int maxDepth
    )
    {
        final long thread = Thread.currentThread().getId();
        final long budget = SearchCpuMeter.budgetNanos(maxSeconds);
        final long cpuStart = SearchCpuMeter.cpuTime(thread);
        final AtomicBoolean interrupted = new AtomicBoolean();
        final AtomicBoolean finished = new AtomicBoolean();
        setWantsInterrupt(false);
        final ScheduledFuture<?> watchdog = WATCHDOG.scheduleAtFixedRate(() ->
        {
            if (!finished.get() && !interrupted.get() && SearchCpuMeter.cpuTime(thread) - cpuStart >= budget)
            {
                interrupted.set(true);
                setWantsInterrupt(true);
            }
        }, 1L, 1L, TimeUnit.MILLISECONDS);
        final double maxWallSeconds = maxSeconds * SearchCpuMeter.MAX_WALL_FACTOR;
        try
        {
            return cpuMeter.measure(
                new long[] {thread},
                () -> super.selectAction(game, context, maxWallSeconds, maxIterations, maxDepth));
        }
        finally
        {
            finished.set(true);
            watchdog.cancel(false);
            setWantsInterrupt(false);
            lastStarved = !interrupted.get() && cpuMeter.wallNanos()
                >= SearchCpuMeter.budgetNanos(maxWallSeconds) - SearchCpuMeter.DEADLINE_SLACK_NANOS;
        }
    }

    private Move selectMoveByAlphaBetaRootValues(final Move fallbackMove)
    {
        final int numMoves = currentRootMoves.size();

        if (numMoves == 0)
            return fallbackMove;

        if (numMoves == 1)
            return currentRootMoves.get(0);

        final float[] qualities = new float[numMoves];

        for (int i = 0; i < numMoves; ++i)
        {
            float score = rootValueEstimates.get(i);

            if (Float.isNaN(score) || Float.isInfinite(score))
                score = NEUTRAL;
            else
                score = rescaleLudiiValue(score);

            qualities[i] = normalizeTo0To1(score);
        }

        if (this.minMaxNormalize)
            BetaTargetSelection.minMaxNormalize(qualities);

        final int selected = BetaTargetSelection.closestTo(
            qualities,
            BetaTargetSelection.sampleTargetQuality(alpha, beta)
        );

        if (selected < 0)
            return fallbackMove;

        final Move selectedMove = currentRootMoves.get(selected);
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

    @Override
    public long lastSearchWallNanos()
    {
        return cpuMeter.wallNanos();
    }

    @Override
    public long lastSearchCpuNanos()
    {
        return cpuMeter.cpuNanos();
    }

    @Override
    public boolean lastSearchStarved()
    {
        return lastStarved;
    }

    public boolean getMinMaxNormalize()
    {
        return minMaxNormalize;
    }
}