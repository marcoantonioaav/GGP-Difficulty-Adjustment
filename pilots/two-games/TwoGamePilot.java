package main;

import java.io.PrintWriter;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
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
import other.AI;
import other.context.Context;
import other.move.Move;
import other.trial.Trial;

/**
 * Does a second game in the same JVM slow a search per CPU-second? (2026-11-29,
 * before letting the main matrix play two games at once.)
 *
 * <p>At each of N positions of a recorded line, one search of the matrix's
 * baseline agent (5 s of CPU) runs four times, in the order A B B A or
 * B A A B (alternating by position): A = alone, B = beside a second game.
 * Comparing a position with itself in one JVM removes the run-to-run noise
 * (about 2%) that limited the GC pilots. Every measured search uses a fresh
 * agent, so all four start equal (no tree carried over); a search's work is
 * MCTS iterations, or alpha-beta heuristic evaluations ({@link SearchWork}).</p>
 *
 * <p>The second game is self-play of the "load" agent in its own thread, with
 * the matrix's move-boundary collections. It is held at a move boundary during
 * A, and is inside a search when B's measurement starts.</p>
 *
 * <p>Usage: {@code java <matrix flags> main.TwoGamePilot --agent UCT --game
 * Chess.lud --load MINIMAX:Go.lud --line line.txt --out rows.csv
 * [--positions 12] [--plies 60] [--thinking 5]}. The line file is written (with
 * short searches) if it does not exist.</p>
 */
public final class TwoGamePilot
{
    private static final float ALPHA = 984.375f;
    private static final float BETA = 15.625f;
    /** Thinking time per move when recording a line: only its positions matter. */
    private static final double LINE_THINKING = 0.2;

    private TwoGamePilot() {}

    public static void main(final String[] args) throws Exception
    {
        String agent = "UCT";
        String gameName = "Go.lud";
        String load = "MINIMAX:Go.lud";
        Path linePath = Paths.get("line.txt");
        Path out = Paths.get("two-games.csv");
        int positions = 12;
        int plies = 60;
        double thinking = 5.0;
        for (int i = 0; i < args.length; i += 2)
        {
            final String value = args[i + 1];
            switch (args[i])
            {
            case "--agent": agent = value; break;
            case "--game": gameName = value; break;
            case "--load": load = value; break;
            case "--line": linePath = Paths.get(value); break;
            case "--out": out = Paths.get(value); break;
            case "--positions": positions = Integer.parseInt(value); break;
            case "--plies": plies = Integer.parseInt(value); break;
            case "--thinking": thinking = Double.parseDouble(value); break;
            default: throw new IllegalArgumentException("unknown argument " + args[i]);
            }
        }

        final Game game = MatchPlayer.loadGame(gameName);
        final List<Integer> line = Files.exists(linePath)
            ? readLine(linePath) : recordLine(agent, game, plies, linePath);
        final boolean existed = Files.exists(out);
        final SecondGame second = new SecondGame(load, thinking);
        second.start();
        try (PrintWriter csv = new PrintWriter(Files.newBufferedWriter(out, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND), true))
        {
            if (!existed)
                csv.println("agent,game,load,position,ply,order,condition,work,effort,search_cpu_ms,search_wall_ms,"
                    + "starved,gc_young_ms,gc_full_count,gc_full_ms,second_searches,epoch_ms");
            // Unmeasured, so the first position does not pay for compiling the code of both games.
            search(agent, game, start(game), thinking);
            second.run();
            search(agent, game, start(game), thinking);
            second.hold();
            for (int p = 0; p < positions; ++p)
            {
                final int ply = (int) ((long) p * line.size() / positions);
                final Context position = replay(game, line, ply);
                if (position.trial().over() || game.moves(position).moves().size() < 2)
                    continue;
                final String order = p % 2 == 0 ? "ABBA" : "BAAB";
                for (int k = 0; k < order.length(); ++k)
                    measure(agent, game, gameName, load, position, p, ply, k, order.charAt(k), thinking, second, csv);
            }
        }
        finally
        {
            second.stop();
        }
    }

    private static void measure(final String agent, final Game game, final String gameName, final String load,
        final Context position, final int p, final int ply, final int k, final char condition, final double thinking,
        final SecondGame second, final PrintWriter csv) throws Exception
    {
        if (condition == 'B')
            second.run();
        else
            second.hold();
        final long[] before = gcState();
        final long searchesBefore = second.searches;
        final Search result = search(agent, game, new Context(position), thinking);
        final long[] after = gcState();
        csv.println(String.format(Locale.ROOT, "%s,%s,%s,%d,%d,%d,%c,%d,%d,%.1f,%.1f,%b,%d,%d,%d,%d,%d",
            agent, gameName, load, p, ply, k, condition, result.work, result.effort,
            result.cpuMs, result.wallMs, result.starved,
            after[0] - before[0], after[1] - before[1], after[2] - before[2],
            second.searches - searchesBefore, System.currentTimeMillis()));
    }

    /** One search by a fresh agent, as at the start of a game. */
    private static Search search(final String agent, final Game game, final Context context, final double thinking)
        throws Exception
    {
        final AI ai = newAgent(agent);
        ai.initAI(game, context.state().playerToAgent(context.state().mover()));
        try
        {
            final SearchWork work = SearchWork.of(ai, game);
            ai.selectAction(game, ai.copyContext(context), thinking, -1, -1);
            final SearchEffortReporting reporting = (SearchEffortReporting) ai;
            return new Search(work.sinceStart(reporting), reporting.lastSearchEffort(),
                reporting.lastSearchCpuNanos() / 1e6, reporting.lastSearchWallNanos() / 1e6,
                reporting.lastSearchStarved());
        }
        finally
        {
            ai.closeAI();
            MoveBoundaryGc.afterMove();
        }
    }

    private static final class Search
    {
        final long work;
        final int effort;
        final double cpuMs;
        final double wallMs;
        final boolean starved;

        Search(final long work, final int effort, final double cpuMs, final double wallMs, final boolean starved)
        {
            this.work = work;
            this.effort = effort;
            this.cpuMs = cpuMs;
            this.wallMs = wallMs;
            this.starved = starved;
        }
    }

    /** Self-play of the load agent in its own thread; stops at move boundaries when held. */
    private static final class SecondGame
    {
        private final String agent;
        private final Game game;
        private final double thinking;
        private final Thread thread;
        private boolean wanted = false;
        private boolean searching = false;
        private boolean stopped = false;
        private volatile Throwable failure;
        /** Searches finished so far. */
        volatile long searches = 0L;

        SecondGame(final String load, final double thinking)
        {
            final String[] parts = load.split(":", 2);
            this.agent = parts[0];
            this.game = MatchPlayer.loadGame(parts[1]);
            this.thinking = thinking;
            this.thread = new Thread(this::play, "second-game");
            this.thread.setDaemon(true);
        }

        void start()
        {
            thread.start();
        }

        /** Lets the game play; returns once it is inside a search. */
        synchronized void run() throws InterruptedException
        {
            wanted = true;
            notifyAll();
            awaitState(true);
        }

        /** Holds the game; returns once it is at a move boundary. */
        synchronized void hold() throws InterruptedException
        {
            wanted = false;
            awaitState(false);
        }

        synchronized void stop()
        {
            stopped = true;
            wanted = false;
            notifyAll();
        }

        private void awaitState(final boolean inSearch) throws InterruptedException
        {
            while (searching != inSearch)
            {
                if (failure != null)
                    throw new IllegalStateException("the second game failed", failure);
                wait(1000L);
            }
            if (failure != null)
                throw new IllegalStateException("the second game failed", failure);
        }

        /** Waits at a move boundary until wanted; false if stopped. */
        private synchronized boolean enterSearch() throws InterruptedException
        {
            while (!wanted && !stopped)
                wait();
            if (stopped)
                return false;
            searching = true;
            notifyAll();
            return true;
        }

        private synchronized void leaveSearch()
        {
            searching = false;
            searches++;
            notifyAll();
        }

        private void play()
        {
            try
            {
                while (!stopped)
                    playOneGame();
            }
            catch (final Throwable t)
            {
                failure = t;
                synchronized (this)
                {
                    searching = false;
                    notifyAll();
                }
            }
        }

        private void playOneGame() throws Exception
        {
            final Context context = TwoGamePilot.start(game);
            final int starterId = context.state().mover();
            final AI starter = newAgent(agent);
            final AI follower = newAgent(agent);
            final List<AI> ais = MatchAccounting.assignTwoPlayerSlots(starter, follower, starterId);
            starter.initAI(game, starterId);
            follower.initAI(game, MatchAccounting.otherPlayer(starterId));
            try
            {
                while (!context.trial().over())
                {
                    if (!enterSearch())
                        return;
                    try
                    {
                        final AI mover = ais.get(context.state().playerToAgent(context.state().mover()));
                        game.apply(context, mover.selectAction(game, mover.copyContext(context), thinking, -1, -1));
                    }
                    finally
                    {
                        leaveSearch();
                    }
                    MoveBoundaryGc.afterMove();
                }
            }
            finally
            {
                starter.closeAI();
                follower.closeAI();
            }
        }
    }

    private static AI newAgent(final String agent)
    {
        return ResumableDifficultySearch.AgentKind.valueOf(agent).createAgent(new BetaConfig(ALPHA, BETA), false);
    }

    private static Context start(final Game game)
    {
        final Context context = new Context(game, new Trial(game));
        game.start(context);
        return context;
    }

    private static Context replay(final Game game, final List<Integer> line, final int ply)
    {
        final Context context = start(game);
        for (int i = 0; i < ply && !context.trial().over(); ++i)
            game.apply(context, game.moves(context).moves().get(line.get(i).intValue()));
        return context;
    }

    private static List<Integer> readLine(final Path path) throws Exception
    {
        final List<Integer> line = new ArrayList<Integer>();
        for (final String s : Files.readAllLines(path, StandardCharsets.UTF_8))
            if (!s.trim().isEmpty())
                line.add(Integer.valueOf(s.trim()));
        return line;
    }

    /** Self-play with short searches; saves the legal-move index of every move played. */
    private static List<Integer> recordLine(final String agent, final Game game, final int plies, final Path path)
        throws Exception
    {
        final List<Integer> line = new ArrayList<Integer>();
        final Context context = start(game);
        while (line.size() < plies && !context.trial().over())
        {
            final AI ai = newAgent(agent);
            ai.initAI(game, context.state().playerToAgent(context.state().mover()));
            final Move chosen = ai.selectAction(game, ai.copyContext(context), LINE_THINKING, -1, -1);
            ai.closeAI();
            final int index = SearchWork.indexOf(game, context, chosen);
            if (index < 0)
                throw new IllegalStateException("could not identify the move at ply " + line.size());
            final FastArrayList<Move> legal = game.moves(context).moves();
            game.apply(context, legal.get(index));
            line.add(Integer.valueOf(index));
        }
        final List<String> text = new ArrayList<String>();
        for (final Integer index : line)
            text.add(index.toString());
        Files.write(path, text, StandardCharsets.UTF_8);
        return line;
    }

    /** Young-collection ms, full-collection count and ms so far. */
    private static long[] gcState()
    {
        final long[] state = new long[3];
        for (final GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans())
        {
            if (bean.getName().contains("Old"))
            {
                state[1] += bean.getCollectionCount();
                state[2] += bean.getCollectionTime();
            }
            else
                state[0] += bean.getCollectionTime();
        }
        return state;
    }
}
