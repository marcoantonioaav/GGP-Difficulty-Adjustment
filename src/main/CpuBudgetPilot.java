package main;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;

import other.context.Context;

/**
 * Measures how much CPU each move's search really gets under the experiment's
 * conditions (same agents, thinking time, step caps and draw rules), and
 * whether any search was starved (see {@link SearchCpuMeter}).
 *
 * <p>Writes one row per searched move, as it is played, to {@code --moves}
 * (long games may not finish during the pilot), and one row per finished game
 * to {@code --out}. Default cells: the searches still running in the matrix
 * on 2026-11-07. Usage: {@code java main.CpuBudgetPilot [--games-per-cell N]
 * [--threads N] [--out games.csv] [--moves moves.csv] [Agent:Game.lud ...]}</p>
 */
public final class CpuBudgetPilot
{
    private CpuBudgetPilot() {}

    public static void main(final String[] args) throws Exception
    {
        final PilotRunner.Options options =
            new PilotRunner.Options(8, new double[] {5.0}, 0, Paths.get("build", "pilot", "cpu-budget-games.csv"));
        options.threads = 3;
        final List<String> defaultCells = List.of("UCT:Go.lud", "MINIMAX:Go.lud", "UCT:Shogi.lud", "UCT:Fanorona.lud");
        final Path movesCsv = Paths.get(options.parse(args, defaultCells, "--moves")
            .getOrDefault("--moves", "build/pilot/cpu-budget-moves.csv"));
        final double thinking = options.thinkingTimes[0];

        // "games" are Agent:Game cells here; interleaved so every cell gets games early.
        final Random random = new Random(20261107L);
        final List<PilotRunner.Task> tasks = new ArrayList<PilotRunner.Task>();
        for (int i = 0; i < options.gamesPerCell; ++i)
        {
            final List<PilotRunner.Task> round = new ArrayList<PilotRunner.Task>();
            for (final String cell : options.games)
            {
                final String[] parts = cell.split(":", 2);
                round.add(new PilotRunner.Task(-1, parts[1], ResumableDifficultySearch.AgentKind.valueOf(parts[0]),
                    PilotRunner.randomAlpha(random), PilotRunner.randomAlpha(random), thinking));
            }
            Collections.shuffle(round, random);
            tasks.addAll(round);
        }
        for (int i = 0; i < tasks.size(); ++i)
            tasks.set(i, tasks.get(i).withId(i));

        final boolean movesExisted = Files.exists(movesCsv);
        Files.createDirectories(movesCsv.toAbsolutePath().getParent());
        try (PrintWriter moves = new PrintWriter(Files.newBufferedWriter(movesCsv, StandardCharsets.UTF_8,
            StandardOpenOption.CREATE, StandardOpenOption.APPEND), true))
        {
            if (!movesExisted)
                moves.println("task_id,game,agent,step,by_starter,effort,wall_ms,cpu_ms,share,budget_share,starved,epoch_ms");
            PilotRunner.run("CPU-budget pilot", tasks, options,
                "task_id,game,agent,starter_alpha,follower_alpha,thinking_s,max_steps,steps,end,"
                    + "searched_moves,mean_share,min_share,starved_moves",
                (task, game) ->
                {
                    final int cap = ExperimentMatrix.GAMES.get(task.gameName).maxSteps(task.kind);
                    final MatchPlayer.Result result = task.play(game, cap,
                        OfficialDrawRules.forGame(task.gameName), new MoveLog(task, moves));
                    final SearchTiming timing = result.timing;
                    final String line = task.csvPrefix(cap) + "," + result.steps + "," + result.end + ","
                        + timing.moves() + "," + format(timing.meanShare()) + "," + format(timing.minShare()) + ","
                        + timing.starvedMoves();
                    System.out.println(task.gameName + " " + task.kind + " steps=" + result.steps
                        + " mean=" + format(timing.meanShare()) + " min=" + format(timing.minShare())
                        + " starved=" + timing.starvedMoves());
                    return line;
                });
        }
    }

    /** Streams one CSV row per searched move. */
    private static final class MoveLog implements MatchPlayer.PlyObserver
    {
        private final PilotRunner.Task task;
        private final PrintWriter out;

        MoveLog(final PilotRunner.Task task, final PrintWriter out)
        {
            this.task = task;
            this.out = out;
        }

        @Override
        public void start(final Context context) {}

        @Override
        public void afterPly(final Context context, final int steps) {}

        @Override
        public void afterSearch(
            final int steps, final boolean byStarter, final int effort, final long wallNanos, final long cpuNanos,
            final boolean starved)
        {
            final double share = cpuNanos < 0L || wallNanos <= 0L ? Double.NaN : (double) cpuNanos / wallNanos;
            final double budgetShare = cpuNanos < 0L ? Double.NaN : cpuNanos / (task.thinking * 1e9);
            final String row = String.format(Locale.ROOT, "%d,%s,%s,%d,%b,%d,%.1f,%.1f,%s,%s,%b,%d",
                task.id, task.gameName, task.kind, steps, byStarter, effort,
                wallNanos / 1e6, cpuNanos / 1e6, format(share), format(budgetShare), starved,
                System.currentTimeMillis());
            synchronized (out)
            {
                out.println(row);
            }
        }
    }

    private static String format(final double value)
    {
        return Double.isNaN(value) ? "" : String.format(Locale.ROOT, "%.4f", value);
    }
}
