package main;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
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
 * <p>Usage: {@code java main.ExperimentMatrix [--workers N] [--cpu-mask-file F]
 * [--defer-file F] [--only AGENT:Game.lud ...] [--cpu-load-file F] [--status] [--report]}. By
 * default half of the logical processors are used. With
 * {@code --cpu-mask-file}, the number of game slots follows the CPU mask
 * stored in that file while the matrix runs (see {@link #followCpuMask}).
 * With {@code --only}, only the listed searches run (deferred or not), e.g. a
 * search that needs its own JVM with a larger heap; each search's checkpoint
 * folder is locked, so two JVMs never run the same search.</p>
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

    /**
     * Searches of the main matrix whose MCTS trees are large: at most one of
     * their games runs at a time ({@link GameSlots}), so that two of them never
     * share the 768 MB heap. Live heap after full collections at move boundaries
     * (gc.log, 2026-11-28, one game at a time, about 140 MB of it shared by all
     * games): UCT Go 320 MB, UCT Chess 181 MB, every other search at most 157 MB.
     * (The searches with yet larger trees run in their own instance.)
     */
    private static final Set<String> LARGE_TREE_SEARCHES = Set.of("UCT:Go.lud", "UCT:Chess.lud");

    static boolean hasLargeTree(final ResumableDifficultySearch.AgentKind kind, final String gameName)
    {
        return LARGE_TREE_SEARCHES.contains(kind + ":" + gameName);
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

        /** "AGENT:Game.lud", as listed in the deferred-searches file. */
        String key()
        {
            return agentKind + ":" + gameName;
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

    /** Exit code when only deferred searches are left (not finished). */
    static final int DEFERRED_ONLY_EXIT = 3;

    /**
     * Exit code after a graceful stop ({@link StopRequest}, --stop-file): every
     * search ended at a move boundary with its state checkpointed (Minimax games
     * in progress saved, UCT games in progress dropped and replayed later).
     */
    static final int STOPPED_EXIT = 4;

    /**
     * Searches listed in {@code file} ("AGENT:Game.lud" per line, '#' starts
     * a comment) are not started: e.g. one that needs more memory than the
     * shared JVM has. Deferring changes when a search runs, not how.
     */
    static Set<String> deferredSearches(final Path file) throws IOException
    {
        final Set<String> deferred = new LinkedHashSet<String>();
        if (file == null || !Files.exists(file))
            return deferred;
        for (final String line : Files.readAllLines(file, StandardCharsets.UTF_8))
        {
            final String entry = line.replace("﻿", "").replaceFirst("#.*", "").trim();
            if (!entry.isEmpty())
                deferred.add(entry);
        }
        return deferred;
    }

    /** How often the CPU mask file is re-read. */
    private static final long CPU_MASK_POLL_SECONDS = 30L;

    /**
     * Keeps one game slot per CPU of the mask in {@code file} (one hex mask,
     * e.g. 0x540), re-read every {@link #CPU_MASK_POLL_SECONDS}: the machine's
     * coordinator changes the JVM's CPU affinity live and writes the new mask
     * there. A missing or unreadable file leaves the slots as they are.
     */
    private static void followCpuMask(final Path file, final GameSlots slots)
    {
        final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(runnable ->
        {
            final Thread thread = new Thread(runnable, "cpu-mask-poller");
            thread.setDaemon(true);
            return thread;
        });
        poller.scheduleWithFixedDelay(() ->
        {
            final int cpus = cpusInMask(file);
            if (cpus > 0 && cpus != slots.totalSlots())
            {
                System.out.println(LocalDateTime.now().withNano(0) + " CPU mask in " + file + " has " + cpus
                    + " CPUs: game slots " + slots.totalSlots() + " -> " + cpus + ".");
                slots.resize(cpus);
            }
        }, 0L, CPU_MASK_POLL_SECONDS, TimeUnit.SECONDS);
    }

    /** Number of CPUs in the hex mask stored in {@code file}, or 0 if it cannot be read. */
    static int cpusInMask(final Path file)
    {
        return Long.bitCount(CoreLoadMonitor.readMask(file));
    }

    public static void main(final String[] args) throws Exception
    {
        int workers = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
        boolean statusOnly = false;
        boolean report = false;
        Path cpuMaskFile = null;
        Path cpuLoadFile = Paths.get("build", "logs", "cpu-load.csv");
        Path deferFile = null;
        Path stopFile = null;
        final Set<String> only = new LinkedHashSet<String>();

        for (int i = 0; i < args.length; ++i)
        {
            if ("--workers".equals(args[i]) && i + 1 < args.length)
                workers = Integer.parseInt(args[++i]);
            else if ("--status".equals(args[i]))
                statusOnly = true;
            else if ("--report".equals(args[i]))
                report = true;
            else if ("--cpu-mask-file".equals(args[i]) && i + 1 < args.length)
                cpuMaskFile = Paths.get(args[++i]);
            else if ("--defer-file".equals(args[i]) && i + 1 < args.length)
                deferFile = Paths.get(args[++i]);
            else if ("--only".equals(args[i]) && i + 1 < args.length)
                only.add(args[++i]);
            else if ("--cpu-load-file".equals(args[i]) && i + 1 < args.length)
                cpuLoadFile = Paths.get(args[++i]);
            else if ("--stop-file".equals(args[i]) && i + 1 < args.length)
                stopFile = Paths.get(args[++i]);
            else
                throw new IllegalArgumentException("Unknown argument: " + args[i]);
        }
        if (workers < 1)
            throw new IllegalArgumentException("--workers must be >= 1");

        final List<Job> jobs = buildJobs();
        final Set<String> deferred = deferredSearches(deferFile);
        for (final String key : only)
            if (jobs.stream().noneMatch(job -> job.key().equals(key)))
                throw new IllegalArgumentException("--only " + key + ": no such search (expected AGENT:Game.lud)");

        if (statusOnly || report)
        {
            printStatus(jobs, deferred);
            if (report)
                printReport(jobs);
            return;
        }

        final List<Job> pending = new ArrayList<Job>();
        int deferredUnfinished = 0;
        for (final Job job : jobs)
        {
            final ExperimentProgress progress =
                ResumableDifficultySearch.peekProgress(job.agentKind, job.gameName, job.settings);
            if (progress != null && progress.searchComplete(job.settings.splittingRounds))
                continue;
            if (!only.isEmpty() && !only.contains(job.key()))
                continue;
            if (only.isEmpty() && deferred.contains(job.key()))
                deferredUnfinished++;
            else
                pending.add(job);
        }

        System.out.println("Experiment matrix: " + jobs.size() + " searches, "
            + (pending.size() + deferredUnfinished) + " not finished (" + deferredUnfinished + " deferred), "
            + workers + " workers, " + Runtime.getRuntime().availableProcessors() + " logical CPUs, max heap "
            + (Runtime.getRuntime().maxMemory() / (1024 * 1024)) + " MB.");
        printStatus(jobs, deferred);

        // One (mostly idle) coordinator thread per search; the games themselves
        // are limited by the shared slots.
        final GameSlots slots = new GameSlots(workers);
        if (stopFile != null)
            StopRequest.watch(stopFile);
        if (cpuMaskFile != null)
            followCpuMask(cpuMaskFile, slots);
        // Games whose SMT siblings were busy are replayed (see CoreLoadMonitor).
        final CoreLoadMonitor coreLoad = new CoreLoadMonitor(cpuLoadFile, cpuMaskFile);
        // One audit row per game played, recorded or not (shared by the searches of this JVM).
        // Each instance (run-matrix.ps1 -Name, passed as -Dmatrix.instance) writes its own file, so two
        // JVMs never append to the same one; the main matrix keeps the plain name.
        final String instance = System.getProperty("matrix.instance", "matrix");
        final Path auditFile = ResumableDifficultySearch.defaultAuditLog(ResumableDifficultySearch.Settings.defaults());
        final GameAuditLog auditLog = new GameAuditLog(instance.equals("matrix") ? auditFile : auditFile.resolveSibling(
            auditFile.getFileName().toString().replace(".csv", "-" + instance + ".csv")));
        final ExecutorService pool =
            Executors.newFixedThreadPool(Math.max(1, pending.size()), namedThreads());
        final List<Future<?>> futures = new ArrayList<Future<?>>();
        for (final Job job : pending)
        {
            futures.add(pool.submit(() ->
            {
                ResumableDifficultySearch.runOne(job.agentKind, job.gameName, job.settings, slots, coreLoad, auditLog);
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
            catch (final ExecutionException e)
            {
                final Throwable cause = e.getCause();
                if (cause instanceof ResumableDifficultySearch.SearchStoppedException)
                {
                    System.out.println("Stopped (state saved): " + pending.get(i));
                    continue;
                }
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
        printStatus(jobs, deferred);
        if (!failures.isEmpty())
        {
            System.err.println(failures.size() + " search(es) failed:");
            for (final String failure : failures)
                System.err.println("  " + failure);
            System.exit(1);
        }
        if (StopRequest.requested())
        {
            System.out.println("Stopped on request: every search saved its state.");
            System.exit(STOPPED_EXIT);
        }
        if (deferredUnfinished > 0)
        {
            System.out.println("All searches finished except " + deferredUnfinished + " deferred one(s).");
            System.exit(DEFERRED_ONLY_EXIT);
        }
        System.out.println("All searches finished.");
    }

    private static List<Job> buildJobs()
    {
        // Interleave UCT and Minimax so both halves of the matrix make progress together.
        final List<Job> jobs = new ArrayList<Job>();
        for (final String game : GAMES.keySet())
            for (final ResumableDifficultySearch.AgentKind kind : ResumableDifficultySearch.AgentKind.values())
                jobs.add(new Job(kind, game, settingsFor(kind, game)));
        return jobs;
    }

    /**
     * CPU seconds per move. Minimax: 2.5 since 2026-12-13, which costs it 0.2-0.8 ply against 5 s. UCT: 5,
     * because in Shogi and Xiangqi it already gets few iterations per move. The two agents are not compared
     * with each other (docs/cpu-budget-and-quiet-cores.md).
     */
    static double thinkingTime(final ResumableDifficultySearch.AgentKind kind)
    {
        return kind == ResumableDifficultySearch.AgentKind.MINIMAX ? 2.5 : 5.0;
    }

    /** The matrix's settings for one search: its agent's thinking time, its game's step cap and the official draw rules. */
    static ResumableDifficultySearch.Settings settingsFor(final ResumableDifficultySearch.AgentKind kind, final String game)
    {
        return ResumableDifficultySearch.Settings.defaults()
            .withThinkingTime(thinkingTime(kind))
            .withMaxSteps(GAMES.get(game).maxSteps(kind))
            .withOfficialDrawRules(true);
    }

    private static void printStatus(final List<Job> jobs, final Set<String> deferred) throws IOException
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
                state = "not started";
                games = 0;
            }
            else
            {
                games = progress.completedGames();
                if (!ResumableDifficultySearch.matchesSettings(progress, job.agentKind, job.gameName, job.settings))
                    state = "SETTINGS MISMATCH: " + progress.experimentSignature();
                else
                    state = progress.searchComplete(job.settings.splittingRounds) ? "DONE " + progress.finalConfigurations() : "in progress";
            }
            final String shown = deferred.contains(job.key()) && !state.startsWith("DONE") ? state + " (deferred)" : state;
            System.out.println(String.format(Locale.ROOT, "%-9s %-28s %6d %9s %10d  %s",
                job.agentKind, job.gameName, job.settings.maxSteps,
                OfficialDrawRules.forGame(job.gameName) != null ? "official" : "-",
                games, shown));
        }
    }

    /**
     * Per search: outcome counts from the starter's perspective, plus the draw
     * rate. A very high draw rate usually means games hit the max-steps cap.
     */
    private static void printReport(final List<Job> jobs) throws IOException
    {
        System.out.println();
        System.out.println(String.format(Locale.ROOT, "%-9s %-28s %6s | %-24s | %9s | %s",
            "Agent", "Game", "Steps", "starter W/D/L", "draw rate",
            "cut at cap (of games with recorded length) | official-rule draws | length p50/p95/max | search effort per move p5/p50"));
        for (final Job job : jobs)
        {
            final ExperimentProgress progress =
                ResumableDifficultySearch.peekProgress(job.agentKind, job.gameName, job.settings);
            if (progress == null)
                continue;
            final long[] counts = new long[3];
            for (final String key : progress.keys())
            {
                final ExperimentProgress.OutcomeSeries series = progress.get(key);
                for (int i = 0; i < series.size(); ++i)
                    counts[series.get(i)]++;
            }
            final long total = counts[0] + counts[1] + counts[2];
            final double drawRate = total == 0 ? 0.0 : 100.0 * counts[ExperimentProgress.DRAW] / total;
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
                    100.0 * progress.officialRuleDraws() / lengths.size(),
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
            System.out.println(String.format(Locale.ROOT, "%-9s %-28s %6d | %-24s | %8.1f%% | %s | %s",
                job.agentKind, job.gameName, job.settings.maxSteps,
                wdl(counts), drawRate, lengthInfo, effortInfo));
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
        return runnable -> new Thread(runnable, "search-" + counter.incrementAndGet());
    }
}
