package main;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import game.Game;
import other.AI;
import other.context.Context;
import other.move.Move;
import other.trial.Trial;
import search.mcts.backpropagation.MonteCarloBackprop;
import search.mcts.finalmoveselection.FinalMoveSelectionStrategy;
import search.mcts.nodes.BaseNode;
import search.mcts.playout.RandomPlayout;
import search.mcts.selection.UCB1;

/**
 * Peak live heap of UCT games under the experiment's conditions (agents, CPU
 * budget, step caps, draw rules), to size the heap for searches whose MCTS
 * trees do not fit in the shared JVM.
 *
 * <p>Live memory is measured once per move, at the moment the tree is
 * largest: when the agent's search is complete and Ludii selects the move,
 * before the tree is pruned for reuse. A wrapper around the agent's own final
 * move selection forces a full GC there and records the heap in use, i.e. the
 * whole current tree plus the opponent's retained subtree. The agent's
 * behaviour is unchanged (the wrapper only delegates); the measurement only
 * adds wall time, which the CPU budget does not count.</p>
 *
 * <p>Usage: {@code java -Xmx<big> main.TreeMemoryPilot --out file.csv [--thinking S]
 * [Game.lud ...]} (default: the deferred UCT games).</p>
 */
public final class TreeMemoryPilot
{
    private TreeMemoryPilot() {}

    /** Measures live heap at the final move selection of each search (the second call with the same root visits). */
    private static final class MeasuringSelection implements FinalMoveSelectionStrategy
    {
        private final BetaStochasticSelection selection = new BetaStochasticSelection(984.375f, 15.625f);
        private int lastVisits = -1;
        long liveMb = -1L;
        int rootVisits;

        @Override
        public Move selectMove(final BaseNode root)
        {
            // The CPU-budget search calls this after every chunk; the final, zero-iteration
            // call sees the same visit count as the last chunk.
            if (root.numVisits() == lastVisits)
            {
                System.gc();
                final Runtime runtime = Runtime.getRuntime();
                liveMb = (runtime.totalMemory() - runtime.freeMemory()) >> 20;
                rootVisits = root.numVisits();
            }
            lastVisits = root.numVisits();
            return selection.selectMove(root);
        }

        @Override
        public void customise(final String[] inputs) {}

        long takeLiveMb()
        {
            final long value = liveMb;
            liveMb = -1L;
            lastVisits = -1;
            return value;
        }
    }

    public static void main(final String[] args) throws Exception
    {
        Path out = Paths.get("build", "pilot", "tree-memory.csv");
        double thinking = 5.0;
        List<String> games = Arrays.asList("Connect Four.lud", "Reversi.lud", "Fanorona.lud", "International Draughts.lud");
        final List<String> named = new java.util.ArrayList<String>();
        for (int i = 0; i < args.length; ++i)
        {
            if ("--out".equals(args[i]))
                out = Paths.get(args[++i]);
            else if ("--thinking".equals(args[i]))
                thinking = Double.parseDouble(args[++i]);
            else
                named.add(args[i]);
        }
        if (!named.isEmpty())
            games = named;

        final boolean existed = Files.exists(out);
        Files.createDirectories(out.toAbsolutePath().getParent());
        try (PrintWriter csv = new PrintWriter(Files.newBufferedWriter(out, StandardCharsets.UTF_8,
            StandardOpenOption.CREATE, StandardOpenOption.APPEND), true))
        {
            if (!existed)
                csv.println("game,ply,mover_is_starter,iterations,root_visits,live_mb,cpu_ms,wall_ms,starved,max_heap_mb,epoch_ms");
            for (final String name : games)
                playOne(name, thinking, csv);
        }
    }

    private static void playOne(final String name, final double thinking, final PrintWriter csv)
    {
        final Game game = MatchPlayer.loadGame(name);
        final int maxSteps = ExperimentMatrix.GAMES.get(name).maxSteps(ResumableDifficultySearch.AgentKind.UCT);
        final OfficialDrawRules rules = OfficialDrawRules.forGame(name);
        final OfficialDrawRules.Tracker tracker = rules == null ? null : rules.newTracker(game);
        final MeasuringSelection starterSelection = new MeasuringSelection();
        final MeasuringSelection followerSelection = new MeasuringSelection();
        final BetaStochasticUCT starter = agent(starterSelection);
        final BetaStochasticUCT follower = agent(followerSelection);
        final Context context = new Context(game, new Trial(game));
        game.start(context);
        final int starterId = context.state().mover();
        final List<AI> ais = MatchAccounting.assignTwoPlayerSlots(starter, follower, starterId);
        starter.initAI(game, starterId);
        follower.initAI(game, MatchAccounting.otherPlayer(starterId));
        if (tracker != null)
            tracker.start(context);
        long peak = 0L;
        int peakPly = 0;
        int ply = 0;
        try
        {
            for (; ply < maxSteps && !context.trial().over(); ++ply)
            {
                final AI moverAi = ais.get(context.state().playerToAgent(context.state().mover()));
                final boolean byStarter = moverAi == starter;
                context.model().startNewStep(context, ais, thinking);
                final BetaStochasticUCT mover = byStarter ? starter : follower;
                final MeasuringSelection selection = byStarter ? starterSelection : followerSelection;
                final long live = selection.takeLiveMb();
                csv.println(String.format(Locale.ROOT, "%s,%d,%b,%d,%d,%d,%.0f,%.0f,%b,%d,%d",
                    name, ply, byStarter, mover.lastSearchEffort(), selection.rootVisits, live,
                    mover.lastSearchCpuNanos() / 1e6, mover.lastSearchWallNanos() / 1e6, mover.lastSearchStarved(),
                    Runtime.getRuntime().maxMemory() >> 20, System.currentTimeMillis()));
                if (live > peak)
                {
                    peak = live;
                    peakPly = ply;
                }
                if (tracker != null && !context.trial().over() && tracker.afterPly(context) != null)
                    break;
            }
        }
        catch (final OutOfMemoryError e)
        {
            System.out.println(name + ": OUT OF MEMORY at ply " + ply + " (max heap "
                + (Runtime.getRuntime().maxMemory() >> 20) + " MB)");
        }
        finally
        {
            starter.closeAI();
            follower.closeAI();
        }
        System.out.println(String.format(Locale.ROOT, "%s: %d plies%s, peak live heap %d MB at ply %d",
            name, ply, context.trial().over() ? " (ended)" : "", peak, peakPly));
    }

    private static BetaStochasticUCT agent(final MeasuringSelection selection)
    {
        return new BetaStochasticUCT(new UCB1(Math.sqrt(2.0)), new RandomPlayout(200), new MonteCarloBackprop(), selection);
    }
}
