package main;
import java.io.BufferedWriter;
import java.io.PrintWriter;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryUsage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import game.Game;
import main.collections.FastArrayList;
import metadata.ai.heuristics.Heuristics;
import other.AI;
import other.context.Context;
import other.move.Move;
import other.trial.Trial;
import search.minimax.AlphaBetaSearch;

/**
 * GC overhead of UCT self-play under the matrix's conditions, for choosing the
 * matrix JVM's heap/GC settings (2026-11-15: UCT Go got only ~48% of its wall
 * time as search CPU under the 768 MB heap, the rest going to G1).
 *
 * <p>Both agents are the matrix's baseline UCT (alpha 984.375, beta 15.625)
 * with the 5 s CPU budget, in one JVM, as in the matrix. Every run plays the
 * SAME line: the first run records the moves it plays (as legal-move indices),
 * later runs search every position normally but then play the recorded move,
 * so all JVM configurations search identical positions (tree reuse works as
 * usual: the agents just see a different move played). Per ply it logs the
 * search thread's CPU and wall time, the iterations, and the whole process's
 * CPU during the search (process minus search CPU = GC, JIT and other
 * threads, independent of how busy the machine is).</p>
 *
 * <p>Round 3 (2026-11-17) adds {@code --agent MINIMAX}: the matrix's baseline
 * alpha-beta agent, whose search work per move is counted as heuristic
 * evaluations (the "iterations" column; "effort" keeps the matrix's measure).</p>
 *
 * <p>Usage: {@code java <jvm flags> main.GcPilot --label L --line moves.txt
 * --plies N --out gc-pilot.csv [--agent UCT|MINIMAX] [--game Go.lud]
 * [--thinking 5] [--collect-above F]}; the line file is written if it does not
 * exist, and replayed otherwise.</p>
 */
public final class GcPilot
{
    private GcPilot() {}

    public static void main(final String[] args) throws Exception
    {
        String label = "run";
        String agent = "UCT";
        String gameName = "Go.lud";
        Path linePath = Paths.get("line.txt");
        Path out = Paths.get("gc-pilot.csv");
        int plies = 60;
        double thinking = 5.0;
        double collectAbove = -1.0;
        for (int i = 0; i < args.length; ++i)
        {
            switch (args[i])
            {
            case "--label": label = args[++i]; break;
            case "--agent": agent = args[++i]; break;
            case "--game": gameName = args[++i]; break;
            case "--line": linePath = Paths.get(args[++i]); break;
            case "--out": out = Paths.get(args[++i]); break;
            case "--plies": plies = Integer.parseInt(args[++i]); break;
            case "--thinking": thinking = Double.parseDouble(args[++i]); break;
            case "--collect-above": collectAbove = Double.parseDouble(args[++i]); break;
            default: throw new IllegalArgumentException("unknown argument " + args[i]);
            }
        }
        final List<Integer> recorded = new ArrayList<Integer>();
        final boolean replay = Files.exists(linePath);
        if (replay)
            for (final String s : Files.readAllLines(linePath, StandardCharsets.UTF_8))
                if (!s.trim().isEmpty())
                    recorded.add(Integer.valueOf(s.trim()));

        final boolean existed = Files.exists(out);
        try (PrintWriter csv = new PrintWriter(Files.newBufferedWriter(out, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND), true);
             BufferedWriter line = replay ? null : Files.newBufferedWriter(linePath, StandardCharsets.UTF_8))
        {
            if (!existed)
                csv.println("label,game,ply,iterations,search_cpu_ms,search_wall_ms,process_cpu_ms,starved,"
                    + "old_gen_after_gc_mb,max_heap_mb,epoch_ms,move_gc_cpu_ms,move_gc_wall_ms,agent,effort");
            play(label, agent, gameName, plies, thinking, collectAbove, replay ? recorded : null, line, csv);
        }
    }

    private static void play(final String label, final String agent, final String gameName, final int plies,
        final double thinking, final double collectAbove, final List<Integer> recorded, final BufferedWriter line,
        final PrintWriter csv) throws Exception
    {
        final Game game = MatchPlayer.loadGame(gameName);
        final AI starter = newAgent(agent);
        final AI follower = newAgent(agent);
        final Context context = new Context(game, new Trial(game));
        game.start(context);
        final int starterId = context.state().mover();
        final List<AI> ais = MatchAccounting.assignTwoPlayerSlots(starter, follower, starterId);
        starter.initAI(game, starterId);
        follower.initAI(game, MatchAccounting.otherPlayer(starterId));
        final CountingHeuristics starterCount = countEvaluations(starter, game);
        final CountingHeuristics followerCount = countEvaluations(follower, game);
        final com.sun.management.OperatingSystemMXBean os =
            (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        final int n = recorded == null ? plies : Math.min(plies, recorded.size());
        try
        {
            for (int ply = 0; ply < n && !context.trial().over(); ++ply)
            {
                final AI moverAi = ais.get(context.state().playerToAgent(context.state().mover()));
                final SearchEffortReporting mover = (SearchEffortReporting) moverAi;
                final CountingHeuristics counter = moverAi == starter ? starterCount : followerCount;
                final long evaluationsBefore = counter == null ? 0L : counter.evaluations;
                final long processBefore = os.getProcessCpuTime();
                final Move chosen = moverAi.selectAction(game, moverAi.copyContext(context), thinking, -1, -1);
                final long processCpu = os.getProcessCpuTime() - processBefore;
                // Search work per move: MCTS iterations, or alpha-beta heuristic evaluations (its depth,
                // the matrix's effort measure, is too coarse to show a ~1% change in speed).
                final long work = counter == null ? mover.lastSearchEffort() : counter.evaluations - evaluationsBefore;
                final FastArrayList<Move> legal = game.moves(context).moves();
                // Identified in every run, also when replaying, so that all runs do the same work (and
                // make the same garbage) between searches.
                final int chosenIndex = indexOf(game, context, chosen);
                final int index = recorded != null ? recorded.get(ply).intValue() : chosenIndex;
                if (index < 0)
                    throw new IllegalStateException("could not identify the played move at ply " + ply);
                game.apply(context, legal.get(index));
                if (line != null)
                {
                    line.write(Integer.toString(index));
                    line.newLine();
                    line.flush();
                }
                // Collect at the move boundary, where the subtrees not reused have just become garbage,
                // but only when the old generation holds enough to be worth a collection (its cost
                // depends mostly on the live data, so rarer collections spread it over more moves).
                // Outside the search: costs wall time and non-search CPU, both recorded here.
                double moveGcCpuMs = -1.0;
                double moveGcWallMs = -1.0;
                if (collectAbove > 0.0 && oldGenUsedBytes() > collectAbove * Runtime.getRuntime().maxMemory())
                {
                    final long cpu0 = os.getProcessCpuTime();
                    final long wall0 = System.nanoTime();
                    System.gc();
                    moveGcWallMs = (System.nanoTime() - wall0) / 1e6;
                    moveGcCpuMs = (os.getProcessCpuTime() - cpu0) / 1e6;
                }
                csv.println(String.format(Locale.ROOT, "%s,%s,%d,%d,%.0f,%.0f,%.0f,%b,%d,%d,%d,%.0f,%.0f,%s,%d",
                    label, gameName, ply, work, mover.lastSearchCpuNanos() / 1e6,
                    mover.lastSearchWallNanos() / 1e6, processCpu / 1e6, mover.lastSearchStarved(),
                    oldGenAfterGcMb(), Runtime.getRuntime().maxMemory() >> 20, System.currentTimeMillis(),
                    moveGcCpuMs, moveGcWallMs, agent, mover.lastSearchEffort()));
            }
        }
        finally
        {
            starter.closeAI();
            follower.closeAI();
        }
    }

    /** The matrix's baseline agent (alpha 984.375, beta 15.625) of the given kind. */
    private static AI newAgent(final String agent)
    {
        switch (agent)
        {
        case "UCT": return new BetaStochasticUCT(984.375f, 15.625f);
        case "MINIMAX": return new BetaStochasticMinimax(984.375f, 15.625f);
        default: throw new IllegalArgumentException("unknown agent " + agent + " (UCT or MINIMAX)");
        }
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
    private static int indexOf(final Game game, final Context context, final Move chosen)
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

    /** Old generation in use now, in bytes (0 if the pool is not found). */
    private static long oldGenUsedBytes()
    {
        for (final MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans())
            if (pool.getName().contains("Old Gen"))
                return pool.getUsage().getUsed();
        return 0L;
    }

    /** Old generation in use right after the last collection (MB), or -1. */
    private static long oldGenAfterGcMb()
    {
        for (final MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans())
        {
            if (!pool.getName().contains("Old Gen"))
                continue;
            final MemoryUsage usage = pool.getCollectionUsage();
            return usage == null ? -1L : usage.getUsed() >> 20;
        }
        return -1L;
    }
}
