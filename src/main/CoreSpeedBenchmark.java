package main;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

import game.Game;
import game.rules.play.moves.Moves;
import other.AI;
import other.context.Context;
import other.trial.Trial;

/**
 * Search speed of the experiment's agents on the CPU this JVM is pinned to, to
 * check whether another core is comparable to the matrix's own cores: with a
 * CPU-time budget, a core that searches slower per CPU-second still gives
 * weaker agents (cache, memory bandwidth, interrupts).
 *
 * <p>Run two copies at once, each pinned to one CPU (the candidate core and a
 * reference core); both play the same fixed positions, reached by seeded
 * random moves from the start. Each position is searched by UCT (MCTS
 * iterations per CPU-second) and alpha-beta (nodes per CPU-second), under the
 * experiment's CPU-time budget. Round 0 is JIT warm-up.</p>
 *
 * <p>Usage: {@code java main.CoreSpeedBenchmark --label L --minutes M --out file.csv
 * [--budget seconds] [--seed S]}</p>
 */
public final class CoreSpeedBenchmark
{
    private static final String[] GAMES = {"Go.lud", "Shogi.lud", "Fanorona.lud"};
    /** Random plies from the start: opening to middle game. */
    private static final int[] PLIES = {8, 24, 48, 80};

    private CoreSpeedBenchmark() {}

    /** One fixed position. */
    private static final class Position
    {
        final Game game;
        final int plies;
        final Context context;

        Position(final Game game, final int plies, final Context context)
        {
            this.game = game;
            this.plies = plies;
            this.context = context;
        }
    }

    /** Counts alpha-beta nodes (every call of {@code alphaBeta}). */
    private static final class CountingMinimax extends BetaStochasticMinimax
    {
        long nodes;

        CountingMinimax()
        {
            super(500.0f, 500.0f);
        }

        @Override
        public float alphaBeta(
            final Context context, final int depth, final float inAlpha, final float inBeta,
            final int maximisingPlayer, final long stopTime)
        {
            nodes++;
            return super.alphaBeta(context, depth, inAlpha, inBeta, maximisingPlayer, stopTime);
        }
    }

    public static void main(final String[] args) throws Exception
    {
        String label = null;
        double minutes = 50.0;
        double budget = 2.0;
        long seed = 20261108L;
        Path out = null;
        for (int i = 0; i < args.length; ++i)
        {
            switch (args[i])
            {
                case "--label": label = args[++i]; break;
                case "--minutes": minutes = Double.parseDouble(args[++i]); break;
                case "--budget": budget = Double.parseDouble(args[++i]); break;
                case "--seed": seed = Long.parseLong(args[++i]); break;
                case "--out": out = Paths.get(args[++i]); break;
                default: throw new IllegalArgumentException("Unknown argument: " + args[i]);
            }
        }
        if (label == null || out == null)
            throw new IllegalArgumentException("--label and --out are required");

        final List<Position> positions = positions(seed);
        final boolean existed = Files.exists(out);
        Files.createDirectories(out.toAbsolutePath().getParent());
        final long deadline = System.currentTimeMillis() + (long) (minutes * 60_000);
        try (PrintWriter csv = new PrintWriter(Files.newBufferedWriter(out, StandardCharsets.UTF_8,
            StandardOpenOption.CREATE, StandardOpenOption.APPEND), true))
        {
            if (!existed)
                csv.println("label,round,game,plies,agent,effort,cpu_ms,wall_ms,rate_per_cpu_s,epoch_ms");
            for (int round = 0; System.currentTimeMillis() < deadline; ++round)
            {
                for (final Position position : positions)
                {
                    if (System.currentTimeMillis() >= deadline)
                        break;
                    final BetaStochasticUCT uct = new BetaStochasticUCT(500.0f, 500.0f);
                    search(uct, position, budget);
                    row(csv, label, round, position, "UCT", uct.lastSearchEffort(), uct);

                    final CountingMinimax minimax = new CountingMinimax();
                    search(minimax, position, budget);
                    row(csv, label, round, position, "MINIMAX", minimax.nodes, minimax);
                }
            }
        }
    }

    private static void search(final AI agent, final Position position, final double budget)
    {
        final Context copy = new Context(position.context);
        agent.initAI(position.game, copy.state().mover());
        try
        {
            agent.selectAction(position.game, copy, budget, -1, -1);
        }
        finally
        {
            agent.closeAI();
        }
    }

    private static void row(
        final PrintWriter csv, final String label, final int round, final Position position,
        final String agent, final long effort, final SearchEffortReporting timing)
    {
        final long cpu = timing.lastSearchCpuNanos();
        csv.println(String.format(Locale.ROOT, "%s,%d,%s,%d,%s,%d,%.1f,%.1f,%.1f,%d",
            label, round, position.game.name(), position.plies, agent, effort, cpu / 1e6,
            timing.lastSearchWallNanos() / 1e6, cpu <= 0L ? 0.0 : effort / (cpu / 1e9), System.currentTimeMillis()));
    }

    /** The same positions for the same seed: seeded random legal moves from the start. */
    private static List<Position> positions(final long seed)
    {
        final List<Position> positions = new ArrayList<Position>();
        for (final String name : GAMES)
        {
            final Game game = MatchPlayer.loadGame(name);
            for (final int plies : PLIES)
            {
                final Random random = new Random(seed * 31 + name.hashCode() * 17L + plies);
                final Context context = new Context(game, new Trial(game));
                game.start(context);
                for (int ply = 0; ply < plies && !context.trial().over(); ++ply)
                {
                    final Moves legal = game.moves(context);
                    game.apply(context, legal.moves().get(random.nextInt(legal.moves().size())));
                }
                if (!context.trial().over())
                    positions.add(new Position(game, plies, context));
            }
        }
        return positions;
    }
}
