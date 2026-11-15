package main;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs the full experiment matrix (UCT and Minimax on every game, each game
 * with its own max-steps cap) inside a single JVM, with a bounded number of
 * games running at once.
 *
 * <p>Every agent/game pair is an independent, checkpointed search. All
 * unfinished searches run at once and share {@code --workers} game slots (see
 * {@link GameSlots}); each game is single-threaded, so the number of workers is
 * roughly the number of busy CPU threads. When fewer searches than workers are
 * left, each remaining search plays several of its games in parallel.</p>
 *
 * <p>Usage: {@code java main.ExperimentMatrix [--workers N] [--status] [--report]}.
 * By default half of the logical processors are used.</p>
 */
public final class ExperimentMatrix
{
    /** Per-game max steps for each agent. */
    public static final class GameRules
    {
        public final int uctMaxSteps;
        public final int minimaxMaxSteps;

        GameRules(final int uctMaxSteps, final int minimaxMaxSteps)
        {
            this.uctMaxSteps = uctMaxSteps;
            this.minimaxMaxSteps = minimaxMaxSteps;
        }

        int maxSteps(final ResumableDifficultySearch.AgentKind kind)
        {
            return kind == ResumableDifficultySearch.AgentKind.UCT ? uctMaxSteps : minimaxMaxSteps;
        }
    }

    /**
     * Max steps per game and agent: 1.1 x the longest game that ended in the
     * near-best benchmark (both players alpha 984.375, 1 s and 5 s per move;
     * {@link ProgressPilot}, docs/data/benchmark-best.csv), rounded up to 50,
     * at least 100. Where more than 5% of the games that ended in either pilot
     * (that one, or the mixed-alpha {@link GameLengthPilot},
     * docs/data/game-lengths-1s-5s.csv) ended beyond that cap, the cap is
     * 1.1 x the longest ended game across both pilots instead: UCT Go, UCT
     * Xiangqi, UCT and Minimax Chess, UCT International Draughts, Minimax
     * English Draughts, and Minimax Fanorona (6.5% cut early in the run).
     * Full rationale and data: docs/step-caps-and-draw-rules.md.
     *
     * <p>Every game is also played with the official draw rules that Ludii's
     * definitions lack ({@link OfficialDrawRules}): without them, positions the
     * official rules declare drawn are played forever. {@code --report} shows
     * how many games the cap and the draw rules ended.</p>
     */
    public static final Map<String, GameRules> GAMES = games();

    private static Map<String, GameRules> games()
    {
        final Map<String, GameRules> games = new LinkedHashMap<String, GameRules>();
        games.put("Go.lud", new GameRules(1150, 2000));
        games.put("Xiangqi.lud", new GameRules(700, 1950));
        games.put("Shogi.lud", new GameRules(1050, 2200));
        games.put("Chess.lud", new GameRules(1150, 500));
        games.put("International Draughts.lud", new GameRules(1350, 200));
        games.put("English Draughts.lud", new GameRules(2050, 700));
        games.put("Fanorona.lud", new GameRules(550, 200));
        games.put("Reversi.lud", new GameRules(100, 100));
        games.put("Connect Four.lud", new GameRules(100, 100));
        return Collections.unmodifiableMap(games);
    }

    private static final class Job
    {
        final ResumableDifficultySearch.AgentKind agentKind;
        final String gameName;
        final ResumableDifficultySearch.Settings settings;

        Job(
            final ResumableDifficultySearch.AgentKind agentKind,
            final String gameName,
            final ResumableDifficultySearch.Settings settings)
        {
            this.agentKind = agentKind;
            this.gameName = gameName;
            this.settings = settings;
        }

        @Override
        public String toString()
        {
            return agentKind + " / " + gameName + " (" + settings.maxSteps + " steps"
                + (OfficialDrawRules.forGame(gameName) != null ? ", official draw rules" : "")
                + ")";
        }
    }

    private ExperimentMatrix() {}

    public static void main(final String[] args) throws Exception
    {
        int workers = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
        boolean statusOnly = false;
        boolean report = false;

        for (int i = 0; i < args.length; ++i)
        {
            if ("--workers".equals(args[i]) && i + 1 < args.length)
                workers = Integer.parseInt(args[++i]);
            else if ("--status".equals(args[i]))
                statusOnly = true;
            else if ("--report".equals(args[i]))
                report = true;
            else
                throw new IllegalArgumentException("Unknown argument: " + args[i]);
        }
        if (workers < 1)
            throw new IllegalArgumentException("--workers must be >= 1");

        final List<Job> jobs = buildJobs();

        if (statusOnly || report)
        {
            printStatus(jobs);
            if (report)
                printReport(jobs);
            return;
        }

        final List<Job> pending = new ArrayList<Job>();
        for (final Job job : jobs)
        {
            final ExperimentProgress progress =
                ResumableDifficultySearch.peekProgress(job.agentKind, job.gameName, job.settings);
            if (progress == null || !progress.searchComplete())
                pending.add(job);
        }

        System.out.println("Experiment matrix: " + jobs.size() + " searches, "
            + pending.size() + " not finished, " + workers + " workers, "
            + Runtime.getRuntime().availableProcessors() + " logical CPUs, max heap "
            + (Runtime.getRuntime().maxMemory() / (1024 * 1024)) + " MB.");
        printStatus(jobs);

        // One (mostly idle) coordinator thread per search; the games themselves
        // are limited by the shared slots.
        final GameSlots slots = new GameSlots(workers);
        final ExecutorService pool =
            Executors.newFixedThreadPool(Math.max(1, pending.size()), namedThreads());
        final List<Future<?>> futures = new ArrayList<Future<?>>();
        for (final Job job : pending)
        {
            futures.add(pool.submit(() ->
            {
                ResumableDifficultySearch.runOne(job.agentKind, job.gameName, job.settings, slots);
                return null;
            }));
        }
        pool.shutdown();

        final List<String> failures = new ArrayList<String>();
        for (int i = 0; i < futures.size(); ++i)
        {
            try
            {
                futures.get(i).get();
                System.out.println("Finished: " + pending.get(i));
            }
            catch (final java.util.concurrent.ExecutionException e)
            {
                final Throwable cause = e.getCause();
                // An OutOfMemoryError leaves the JVM in an unknown state; let the
                // launcher restart it and resume from the checkpoints.
                if (cause instanceof OutOfMemoryError)
                    throw (OutOfMemoryError) cause;
                System.err.println("FAILED: " + pending.get(i));
                cause.printStackTrace();
                failures.add(pending.get(i) + ": " + cause);
            }
        }
        pool.awaitTermination(1, TimeUnit.MINUTES);

        System.out.println();
        printStatus(jobs);
        if (!failures.isEmpty())
        {
            System.err.println(failures.size() + " search(es) failed:");
            for (final String failure : failures)
                System.err.println("  " + failure);
            System.exit(1);
        }
        System.out.println("All searches finished.");
    }

    private static List<Job> buildJobs()
    {
        final ResumableDifficultySearch.Settings base = ResumableDifficultySearch.Settings.defaults();

        // Interleave UCT and Minimax so both halves of the matrix make progress together.
        final List<Job> jobs = new ArrayList<Job>();
        for (final Map.Entry<String, GameRules> game : GAMES.entrySet())
            for (final ResumableDifficultySearch.AgentKind kind : ResumableDifficultySearch.AgentKind.values())
                jobs.add(new Job(kind, game.getKey(), base
                    .withMaxSteps(game.getValue().maxSteps(kind))
                    .withOfficialDrawRules(true)));
        return jobs;
    }

    private static void printStatus(final List<Job> jobs) throws java.io.IOException
    {
        System.out.println(String.format(Locale.ROOT, "%-9s %-28s %6s %9s %10s  %s",
            "Agent", "Game", "Steps", "DrawRules", "Games", "State"));
        for (final Job job : jobs)
        {
            final ExperimentProgress progress =
                ResumableDifficultySearch.peekProgress(job.agentKind, job.gameName, job.settings);
            final String state;
            final long games;
            if (progress == null)
            {
                final ExperimentProgress legacy =
                    ResumableDifficultySearch.legacyProgress(job.agentKind, job.gameName, job.settings);
                state = legacy == null
                    ? "not started"
                    : "not started (will reuse " + legacy.completedGames() + " v4 games)";
                games = 0;
            }
            else
            {
                games = progress.completedGames();
                if (!ResumableDifficultySearch.matchesSettings(progress, job.agentKind, job.gameName, job.settings))
                    state = "SETTINGS MISMATCH: " + progress.experimentSignature();
                else
                    state = progress.searchComplete() ? "DONE " + progress.finalConfigurations() : "in progress";
            }
            System.out.println(String.format(Locale.ROOT, "%-9s %-28s %6d %9s %10d  %s",
                job.agentKind, job.gameName, job.settings.maxSteps,
                OfficialDrawRules.forGame(job.gameName) != null ? "official" : "-",
                games, state));
        }
    }

    /**
     * Per search: outcome counts from the starter's perspective, split into
     * self-play baselines and cross-play, plus the draw rate. A very high draw
     * rate usually means games hit the max-steps cap.
     */
    private static void printReport(final List<Job> jobs) throws java.io.IOException
    {
        System.out.println();
        System.out.println(String.format(Locale.ROOT, "%-9s %-28s %6s | %-24s | %-24s | %9s | %s",
            "Agent", "Game", "Steps", "self-play W/D/L", "cross-play W/D/L", "draw rate",
            "cut at cap (of games with recorded length) | official-rule draws | length p50/p95/max | search effort per move p5/p50"));
        for (final Job job : jobs)
        {
            final ExperimentProgress progress =
                ResumableDifficultySearch.peekProgress(job.agentKind, job.gameName, job.settings);
            if (progress == null)
                continue;
            final long[] base = new long[3];
            final long[] cross = new long[3];
            for (final String key : progress.keys())
            {
                final long[] target = key.startsWith("BASE|") ? base : cross;
                final ExperimentProgress.OutcomeSeries series = progress.get(key);
                for (int i = 0; i < series.size(); ++i)
                    target[series.get(i)]++;
            }
            final long total = base[0] + base[1] + base[2] + cross[0] + cross[1] + cross[2];
            final double drawRate = total == 0 ? 0.0 : 100.0 * (base[1] + cross[1]) / total;
            final List<Integer> lengths = new ArrayList<Integer>();
            int cut = 0;
            for (final Integer length : progress.gameLengths())
            {
                if (length.intValue() < 0)
                    cut++;
                lengths.add(Integer.valueOf(Math.abs(length.intValue())));
            }
            Collections.sort(lengths);
            final String lengthInfo = lengths.isEmpty()
                ? "no lengths recorded"
                : String.format(Locale.ROOT, "%5.1f%% of %d | %5.1f%% | %d/%d/%d",
                    100.0 * cut / lengths.size(), lengths.size(),
                    100.0 * progress.noProgressDraws() / lengths.size(),
                    lengths.get(lengths.size() / 2),
                    lengths.get(Math.min(lengths.size() - 1, (int) Math.ceil(0.95 * lengths.size()) - 1)),
                    lengths.get(lengths.size() - 1));
            final List<Float> effort = new ArrayList<Float>(progress.gameSearchEffort());
            Collections.sort(effort);
            final String effortInfo = effort.isEmpty()
                ? "no effort recorded"
                : String.format(Locale.ROOT, "%.1f/%.1f %s",
                    effort.get((int) Math.floor(0.05 * (effort.size() - 1))),
                    effort.get(effort.size() / 2),
                    job.agentKind == ResumableDifficultySearch.AgentKind.UCT ? "MCTS iterations" : "alpha-beta depth");
            System.out.println(String.format(Locale.ROOT, "%-9s %-28s %6d | %-24s | %-24s | %8.1f%% | %s | %s",
                job.agentKind, job.gameName, job.settings.maxSteps,
                wdl(base), wdl(cross), drawRate, lengthInfo, effortInfo));
        }
    }

    private static String wdl(final long[] counts)
    {
        return counts[ExperimentProgress.WIN] + "/" + counts[ExperimentProgress.DRAW]
            + "/" + counts[ExperimentProgress.LOSS];
    }

    private static ThreadFactory namedThreads()
    {
        final AtomicInteger counter = new AtomicInteger();
        return runnable ->
        {
            return new Thread(runnable, "search-" + counter.incrementAndGet());
        };
    }
}
