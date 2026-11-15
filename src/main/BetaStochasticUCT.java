package main;
import java.lang.reflect.Field;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;

import game.Game;
import other.context.Context;
import other.move.Move;
import search.mcts.MCTS;
import search.mcts.backpropagation.BackpropagationStrategy;
import search.mcts.backpropagation.MonteCarloBackprop;
import search.mcts.finalmoveselection.FinalMoveSelectionStrategy;
import search.mcts.playout.PlayoutStrategy;
import search.mcts.playout.RandomPlayout;
import search.mcts.selection.SelectionStrategy;
import search.mcts.selection.UCB1;

public class BetaStochasticUCT extends MCTS implements SearchEffortReporting {
    private final SearchCpuMeter cpuMeter = new SearchCpuMeter();
    private long searchThreadId = -1L;
    /** MCTS iterations of the last move, over all its search chunks. */
    private int lastIterations;
    private boolean lastStarved;

    public BetaStochasticUCT(float alpha, float beta) {
        super(
            new UCB1(Math.sqrt(2.0)), 
            new RandomPlayout(200), 
            new MonteCarloBackprop(), 
            new BetaStochasticSelection(alpha, beta)
            );
        this.friendlyName = "UCT alpha:" + alpha + " beta:" + beta;
    }

    public BetaStochasticUCT(float alpha, float beta, boolean minMaxNormalize) {
        super(
            new UCB1(Math.sqrt(2.0)), 
            new RandomPlayout(200), 
            new MonteCarloBackprop(), 
            new BetaStochasticSelection(alpha, beta, minMaxNormalize)
            );
        this.friendlyName = "UCT alpha:" + alpha + " beta:" + beta;
    }

    public BetaStochasticUCT(SelectionStrategy selectionStrategy, PlayoutStrategy playoutStrategy,
            BackpropagationStrategy backpropagationStrategy, FinalMoveSelectionStrategy finalMoveSelectionStrategy) {
        super(selectionStrategy, playoutStrategy, backpropagationStrategy, finalMoveSelectionStrategy);
    }

    public float getAlpha() {
        return ((BetaStochasticSelection)finalMoveSelectionStrategy).getAlpha();
    }

    public float getBeta() {
        return ((BetaStochasticSelection)finalMoveSelectionStrategy).getBeta();
    }

    /**
     * Thinking time is a CPU-time budget: {@code maxSeconds} of CPU on the
     * search thread, so garbage-collection pauses and other time the search is
     * not running do not count (see {@link SearchCpuMeter}).
     *
     * <p>Ludii's MCTS searches on its own pool thread (one, by default) while
     * the calling thread waits, and stops at a wall-clock deadline. The same
     * tree is therefore grown in chunks, each an ordinary Ludii search ending
     * at its own deadline, with the root preserved between chunks, until the
     * search thread has had its budget. A final zero-iteration search then
     * selects the move and reuses the tree exactly as a single search would.
     * Assumes no iteration cap (Ludii passes -1).</p>
     */
    @Override
    public Move selectAction(Game game, Context context, double maxSeconds, int maxIterations, int maxDepth) {
        if (searchThreadId < 0L || !SearchCpuMeter.alive(searchThreadId))
            searchThreadId = findSearchThread();
        return cpuMeter.measure(
            new long[] {Thread.currentThread().getId(), searchThreadId},
            () -> searchWithCpuBudget(game, context, maxSeconds, maxIterations, maxDepth));
    }

    private Move searchWithCpuBudget(Game game, Context context, double maxSeconds, int maxIterations, int maxDepth) {
        final long budget = SearchCpuMeter.budgetNanos(maxSeconds);
        final long maxWall = (long) (budget * SearchCpuMeter.MAX_WALL_FACTOR);
        final long cpuStart = SearchCpuMeter.cpuTime(searchThreadId);
        final long wallStart = System.nanoTime();
        lastIterations = 0;
        lastStarved = false;
        preserveRootNode = true;
        try {
            long request = budget;
            while (true) {
                final long chunkStart = System.nanoTime();
                super.selectAction(game, context, request / 1e9, maxIterations, maxDepth);
                lastIterations += getNumMctsIterations();
                final long now = System.nanoTime();
                final long remaining = budget - (SearchCpuMeter.cpuTime(searchThreadId) - cpuStart);
                // A chunk that ended well before its deadline stopped on its own (e.g. one legal move).
                if (now - chunkStart < request - SearchCpuMeter.DEADLINE_SLACK_NANOS
                    || remaining < SearchCpuMeter.DEADLINE_SLACK_NANOS)
                    break;
                if (now - wallStart >= maxWall) {
                    lastStarved = true;
                    break;
                }
                request = Math.min(remaining, maxWall - (now - wallStart));
            }
        } finally {
            preserveRootNode = false;
        }
        return super.selectAction(game, context, maxSeconds, 0, maxDepth);
    }

    @Override
    public void initAI(Game game, int playerID) {
        super.initAI(game, playerID);
        searchThreadId = -1L;  // initAI replaces the thread pool
    }

    /** Id of the pool thread: runs a no-op task on MCTS's private single-thread pool. */
    private long findSearchThread() {
        try {
            final int numThreads = ((Integer) mctsField("numThreads")).intValue();
            if (numThreads != 1)
                throw new IllegalStateException("CPU measurement assumes one MCTS search thread, not " + numThreads);
            final ExecutorService pool = (ExecutorService) mctsField("threadPool");
            return pool.submit(() -> Thread.currentThread().getId()).get().longValue();
        } catch (ReflectiveOperationException | InterruptedException | ExecutionException e) {
            throw new IllegalStateException("Cannot find the MCTS search thread", e);
        }
    }

    private Object mctsField(String name) throws ReflectiveOperationException {
        final Field field = MCTS.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(this);
    }

    @Override
    public int lastSearchEffort() {
        return lastIterations;
    }

    @Override
    public boolean lastSearchStarved() {
        return lastStarved;
    }

    @Override
    public String searchEffortUnit() {
        return "MCTS iterations/move";
    }

    @Override
    public long lastSearchWallNanos() {
        return cpuMeter.wallNanos();
    }

    @Override
    public long lastSearchCpuNanos() {
        return cpuMeter.cpuNanos();
    }
}
