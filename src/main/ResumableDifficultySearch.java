package main;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Future;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import game.Game;
import other.AI;
import other.context.Context;

/**
 * Shared, resumable difficulty search for Beta-stochastic UCT and Minimax.
 *
 * <p>Completed games are checkpointed immediately. On restart the inexpensive
 * control flow is replayed deterministically, but every already-completed game
 * is read from the checkpoint instead of being played again.</p>
 *
 * <p>Several searches (different agent/game pairs) may run concurrently in one
 * JVM; each instance owns its own Game, checkpoint directory, lock file and
 * log file ({@code run.log} next to the checkpoint).</p>
 */
public final class ResumableDifficultySearch implements AutoCloseable
{
    private static final DateTimeFormatter LOG_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public enum AgentKind
    {
        UCT,
        MINIMAX;

        /** A fresh agent of this kind with the given Beta(alpha, beta) move selection. */
        public AI createAgent(final BetaConfig config, final boolean minMaxNormalize)
        {
            return this == UCT
                ? new BetaStochasticUCT(config.alpha(), config.beta(), minMaxNormalize)
                : new BetaStochasticMinimax(config.alpha(), config.beta(), minMaxNormalize);
        }

        /**
         * True if a game suspended by a graceful stop can be continued later as
         * if it had never stopped: the agent keeps no search state from one move
         * to the next. Ludii's AlphaBetaSearch allocates and frees its
         * transposition table inside every selectAction; Ludii's MCTS reuses its
         * tree (treeReuse is on by default), which cannot be saved, so stopped UCT
         * games are replayed instead (user decision 2026-11-14).
         */
        public boolean resumable()
        {
            return this == MINIMAX;
        }
    }

    /** A graceful stop ({@link StopRequest}) ended the search; its state is checkpointed. */
    public static final class SearchStoppedException extends RuntimeException
    {
        private static final long serialVersionUID = 1L;

        SearchStoppedException()
        {
            super("stopped on request");
        }
    }

    public static final class Settings
    {
        public final float statPValue;
        public final int statNumGames;
        public final double thinkingTime;
        public final int maxSteps;
        public final float alphaBetaSum;
        public final int maxIterations;
        public final boolean minMaxNormalize;
        public final Path checkpointRoot;
        /**
         * Apply the official draw rules that Ludii's game definitions lack
         * (see {@link OfficialDrawRules}); has no effect on games without such rules.
         */
        public final boolean officialDrawRules;

        public Settings(
            final float statPValue,
            final int statNumGames,
            final double thinkingTime,
            final int maxSteps,
            final float alphaBetaSum,
            final int maxIterations,
            final boolean minMaxNormalize,
            final Path checkpointRoot)
        {
            this(statPValue, statNumGames, thinkingTime, maxSteps, alphaBetaSum,
                maxIterations, minMaxNormalize, checkpointRoot, false);
        }

        public Settings(
            final float statPValue,
            final int statNumGames,
            final double thinkingTime,
            final int maxSteps,
            final float alphaBetaSum,
            final int maxIterations,
            final boolean minMaxNormalize,
            final Path checkpointRoot,
            final boolean officialDrawRules)
        {
            if (statPValue <= 0.0f || statPValue >= 1.0f)
                throw new IllegalArgumentException("statPValue must be in (0, 1)");
            if (statNumGames < 2)
                throw new IllegalArgumentException("statNumGames must be >= 2");
            if (thinkingTime <= 0.0)
                throw new IllegalArgumentException("thinkingTime must be > 0");
            if (maxSteps <= 0)
                throw new IllegalArgumentException("maxSteps must be > 0");
            if (alphaBetaSum <= 0.0f)
                throw new IllegalArgumentException("alphaBetaSum must be > 0");
            if (maxIterations < 0)
                throw new IllegalArgumentException("maxIterations must be >= 0");
            if (checkpointRoot == null)
                throw new IllegalArgumentException("checkpointRoot cannot be null");

            this.statPValue = statPValue;
            this.statNumGames = statNumGames;
            this.thinkingTime = thinkingTime;
            this.maxSteps = maxSteps;
            this.alphaBetaSum = alphaBetaSum;
            this.maxIterations = maxIterations;
            this.minMaxNormalize = minMaxNormalize;
            this.checkpointRoot = checkpointRoot;
            this.officialDrawRules = officialDrawRules;
        }

        public Settings withMaxSteps(final int newMaxSteps)
        {
            return new Settings(
                statPValue,
                statNumGames,
                thinkingTime,
                newMaxSteps,
                alphaBetaSum,
                maxIterations,
                minMaxNormalize,
                checkpointRoot,
                officialDrawRules
            );
        }

        public Settings withOfficialDrawRules(final boolean newOfficialDrawRules)
        {
            return new Settings(
                statPValue,
                statNumGames,
                thinkingTime,
                maxSteps,
                alphaBetaSum,
                maxIterations,
                minMaxNormalize,
                checkpointRoot,
                newOfficialDrawRules
            );
        }

        public static Settings defaults()
        {
            return new Settings(
                0.05f,
                50,
                5.0,
                300,
                1000.0f,
                5,
                false,
                Paths.get("difficulty-checkpoints-v7")
            );
        }
    }

    private final AgentKind agentKind;
    private final String gameName;
    private final Settings settings;
    private final GameSlots slots;
    /** At most one game of the large-tree searches runs at a time (see {@link GameSlots}). */
    private final boolean largeTree;
    private final CoreLoadMonitor coreLoad;
    private final GameAuditLog auditLog;
    /** Idle Game instances; each concurrently running game uses its own. */
    private final ConcurrentLinkedQueue<Game> idleGames = new ConcurrentLinkedQueue<Game>();
    private final RedundantCheckpointStore<ExperimentProgress> checkpointStore;
    private final ExperimentProgress progress;
    private final String logPrefix;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private final PrintWriter logFile;

    /** Suspended games being continued right now (by identity; see {@link #claimSuspendedGame}). */
    private final Set<SuspendedGame> claimedGames =
        Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<SuspendedGame, Boolean>()));

    private final Set<BetaConfig> noStatisticallyDifferentBigger = new LinkedHashSet<BetaConfig>();
    private final Set<BetaConfig> noStatisticallyDifferentSmaller = new LinkedHashSet<BetaConfig>();

    private ResumableDifficultySearch(
        final AgentKind agentKind,
        final String gameName,
        final Settings settings,
        final GameSlots slots,
        final CoreLoadMonitor coreLoad,
        final GameAuditLog auditLog) throws IOException
    {
        this.agentKind = agentKind;
        this.gameName = gameName;
        this.settings = settings;
        this.slots = slots;
        this.largeTree = ExperimentMatrix.hasLargeTree(agentKind, gameName);
        this.coreLoad = coreLoad;
        this.auditLog = auditLog;
        this.logPrefix = "[" + agentKind + " | " + gameName + "] ";

        final Path checkpointDir = checkpointDir(agentKind, gameName, settings);
        Files.createDirectories(checkpointDir);

        // Refuse to run if another process (e.g. an old single-experiment JVM)
        // is already working on this checkpoint.
        this.lockChannel = FileChannel.open(
            checkpointDir.resolve("run.lock"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE
        );
        FileLock acquired = null;
        try
        {
            acquired = lockChannel.tryLock();
        }
        catch (final IOException e)
        {
            acquired = null;
        }
        if (acquired == null)
        {
            lockChannel.close();
            throw new IOException(
                "Checkpoint " + checkpointDir + " is in use by another process. "
                + "Stop the other experiment JVM first."
            );
        }
        this.lock = acquired;

        this.logFile = new PrintWriter(Files.newBufferedWriter(
            checkpointDir.resolve("run.log"),
            StandardCharsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND
        ), true);

        idleGames.add(MatchPlayer.loadGame(gameName));

        this.checkpointStore = new RedundantCheckpointStore<ExperimentProgress>(
            checkpointDir,
            "progress"
        );

        final String expectedSignature = experimentSignature(agentKind, gameName, settings);
        final Optional<ExperimentProgress> loaded = checkpointStore.load();
        if (loaded.isPresent())
        {
            final ExperimentProgress candidate = loaded.get();
            if (!expectedSignature.equals(candidate.experimentSignature()))
            {
                throw new IOException(
                    "Checkpoint settings do not match this run.\n"
                    + "Expected: " + expectedSignature + "\n"
                    + "Found:    " + candidate.experimentSignature() + "\n"
                    + "Use a different checkpoint directory or remove both checkpoint files "
                    + "if you intentionally want to start a new experiment."
                );
            }
            this.progress = candidate;
            log(
                "Loaded checkpoint for " + agentKind + " / " + gameName
                + " with " + progress.completedGames() + " completed games"
                + (progress.suspendedGames().isEmpty() ? "." : " and " + progress.suspendedGames().size()
                    + " suspended game(s) to resume.")
            );
        }
        else
        {
            this.progress = new ExperimentProgress(expectedSignature);
            checkpointStore.save(progress);
            log("Created new checkpoint for " + agentKind + " / " + gameName + ".");
        }
    }

    public static void run(
        final AgentKind agentKind,
        final List<String> gameNames,
        final Settings settings) throws IOException
    {
        for (final String gameName : gameNames)
            runOne(agentKind, gameName, settings);
    }

    /** Runs (or resumes) one agent/game search, playing one game at a time. */
    public static void runOne(
        final AgentKind agentKind,
        final String gameName,
        final Settings settings) throws IOException
    {
        runOne(agentKind, gameName, settings, GameSlots.sequential());
    }

    /**
     * {@link #runOne(AgentKind, String, Settings, GameSlots, CoreLoadMonitor, GameAuditLog)}
     * with the matrix's load log, CPU mask and game audit log.
     */
    public static void runOne(
        final AgentKind agentKind,
        final String gameName,
        final Settings settings,
        final GameSlots slots) throws IOException
    {
        runOne(agentKind, gameName, settings, slots,
            new CoreLoadMonitor(Paths.get("build", "logs", "cpu-load.csv"), Paths.get("build", "logs", "matrix.affinity")),
            new GameAuditLog(defaultAuditLog(settings)));
    }

    /** build/logs/games-&lt;checkpoint folder&gt;.csv, e.g. games-difficulty-checkpoints-v7.csv. */
    public static Path defaultAuditLog(final Settings settings)
    {
        return Paths.get("build", "logs", "games-" + settings.checkpointRoot.getFileName() + ".csv");
    }

    /**
     * Runs (or resumes) one agent/game search. Safe to call from several
     * threads; all searches sharing {@code slots} together never play more
     * than {@code slots.totalSlots()} games at once. A game is only recorded if
     * {@code coreLoad} shows its SMT siblings were quiet (unknown load: replayed);
     * every game, recorded or not, gets a row in {@code auditLog}.
     */
    public static void runOne(
        final AgentKind agentKind,
        final String gameName,
        final Settings settings,
        final GameSlots slots,
        final CoreLoadMonitor coreLoad,
        final GameAuditLog auditLog) throws IOException
    {
        slots.register();
        try (ResumableDifficultySearch search =
            new ResumableDifficultySearch(agentKind, gameName, settings, slots, coreLoad, auditLog))
        {
            search.log("============================================================");
            search.log("Agent: " + agentKind + " | Game: " + gameName + " | maxSteps: " + settings.maxSteps);
            search.runSearch();
        }
        finally
        {
            slots.unregister();
        }
    }

    /**
     * Reads a checkpoint without locking or loading the game. Returns null if
     * no checkpoint exists yet.
     */
    public static ExperimentProgress peekProgress(
        final AgentKind agentKind,
        final String gameName,
        final Settings settings) throws IOException
    {
        final RedundantCheckpointStore<ExperimentProgress> store =
            new RedundantCheckpointStore<ExperimentProgress>(
                checkpointDir(agentKind, gameName, settings),
                "progress"
            );
        return store.load().orElse(null);
    }

    public static boolean matchesSettings(
        final ExperimentProgress progress,
        final AgentKind agentKind,
        final String gameName,
        final Settings settings)
    {
        return experimentSignature(agentKind, gameName, settings).equals(progress.experimentSignature());
    }

    /** The official draw rules applied to this game, or null. */
    private static OfficialDrawRules drawRules(final String gameName, final Settings settings)
    {
        return settings.officialDrawRules ? OfficialDrawRules.forGame(gameName) : null;
    }

    /** The checkpoint folder of a search (package-private for {@link AuditRebuild}). */
    static Path checkpointDir(
        final AgentKind agentKind,
        final String gameName,
        final Settings settings)
    {
        return settings.checkpointRoot
            .resolve(agentKind.name().toLowerCase(Locale.ROOT))
            .resolve(sanitizeForPath(gameName) + "-steps" + settings.maxSteps
                + (drawRules(gameName, settings) != null ? "-official-draws" : ""));
    }

    @Override
    public void close() throws IOException
    {
        try
        {
            logFile.close();
            lock.release();
        }
        finally
        {
            lockChannel.close();
        }
    }

    private void log(final String message)
    {
        final String line = LocalDateTime.now().format(LOG_TIME) + " " + message;
        logFile.println(line);
        // One println per line keeps output from concurrent searches unmixed.
        System.out.println(logPrefix + line);
    }

    public static void main(final String[] args) throws Exception
    {
        if (args.length < 1)
        {
            System.out.println("Usage: java ResumableDifficultySearch <uct|minimax> [Game1.lud Game2.lud ...]");
            System.out.println("If no games are supplied, the historical defaults are used.");
            return;
        }

        final AgentKind kind;
        if ("uct".equalsIgnoreCase(args[0]))
            kind = AgentKind.UCT;
        else if ("minimax".equalsIgnoreCase(args[0]) || "alphabeta".equalsIgnoreCase(args[0]))
            kind = AgentKind.MINIMAX;
        else
            throw new IllegalArgumentException("Unknown agent kind: " + args[0]);

        final List<String> games = new ArrayList<String>();
        for (int i = 1; i < args.length; ++i)
            games.add(args[i]);

        if (games.isEmpty())
        {
            if (kind == AgentKind.UCT)
            {
                games.add("Fanorona.lud");
            }
            else
            {
                games.add("English Draughts.lud");
                games.add("Reversi.lud");
                games.add("Connect Four.lud");
                games.add("Fanorona.lud");
            }
        }

        run(kind, games, Settings.defaults());
    }

    private void runSearch() throws IOException
    {
        if (progress.searchComplete())
        {
            log("Search was already completed in the checkpoint.");
            printFinalConfigurations(progress.finalConfigurations());
            return;
        }

        final float alphaStart = settings.alphaBetaSum / 2.0f;
        final float betaStart = settings.alphaBetaSum / 2.0f;
        float alphaStep = settings.alphaBetaSum / 4.0f;
        float betaStep = settings.alphaBetaSum / 4.0f;

        final Set<BetaConfig> allConfigs = new LinkedHashSet<BetaConfig>();
        List<BetaConfig> statisticallyDifferentConfigs = new ArrayList<BetaConfig>();

        final BetaConfig startConfig = new BetaConfig(alphaStart, betaStart);
        statisticallyDifferentConfigs.add(startConfig);
        allConfigs.add(startConfig);

        float alpha2 = alphaStart / settings.alphaBetaSum;
        float alpha2Step = alpha2 / 2.0f;
        for (int i = 0; i < settings.maxIterations; ++i)
        {
            alpha2 += alpha2Step;
            alpha2Step /= 2.0f;
        }

        final BetaConfig startConfig2 = new BetaConfig(
            settings.alphaBetaSum * alpha2,
            settings.alphaBetaSum * (1.0f - alpha2)
        );
        allConfigs.add(startConfig2);

        final boolean startConfig2Different =
            isStatisticallyDifferentFromNeighbours(statisticallyDifferentConfigs, startConfig2);
        if (startConfig2Different)
            statisticallyDifferentConfigs.add(startConfig2);

        final BetaConfig startConfig3 = new BetaConfig(
            settings.alphaBetaSum * (1.0f - alpha2),
            settings.alphaBetaSum * alpha2
        );
        allConfigs.add(startConfig3);

        final boolean startConfig3Different =
            isStatisticallyDifferentFromNeighbours(statisticallyDifferentConfigs, startConfig3);
        if (startConfig3Different)
            statisticallyDifferentConfigs.add(startConfig3);

        if (!startConfig2Different && !startConfig3Different)
        {
            noStatisticallyDifferentBigger.clear();
            noStatisticallyDifferentSmaller.clear();

            final boolean extremesDifferent = compareConfigs(startConfig2, startConfig3);
            statisticallyDifferentConfigs = new ArrayList<BetaConfig>();
            allConfigs.clear();

            if (!extremesDifferent)
            {
                log("One statistically different configuration found for start config.");
                statisticallyDifferentConfigs.add(startConfig2);
                allConfigs.add(startConfig2);
            }
            else
            {
                log("Two statistically different configurations found for start config.");
                statisticallyDifferentConfigs.add(startConfig2);
                statisticallyDifferentConfigs.add(startConfig3);
                allConfigs.add(startConfig2);
                allConfigs.add(startConfig3);
            }
        }

        for (int iteration = 0; iteration < settings.maxIterations; ++iteration)
        {
            final List<BetaConfig> snapshot =
                new ArrayList<BetaConfig>(statisticallyDifferentConfigs);
            boolean newConfigGenerated = false;

            for (final BetaConfig config : snapshot)
            {
                printConfigurations("Current statistically different configurations", statisticallyDifferentConfigs);

                final BetaConfig largerAlpha = new BetaConfig(
                    config.alpha() + alphaStep,
                    config.beta() - betaStep
                );

                if (isValid(largerAlpha) && allConfigs.add(largerAlpha))
                {
                    if (isStatisticallyDifferentFromNeighbours(statisticallyDifferentConfigs, largerAlpha))
                    {
                        statisticallyDifferentConfigs.add(largerAlpha);
                        newConfigGenerated = true;
                    }
                }

                final BetaConfig smallerAlpha = new BetaConfig(
                    config.alpha() - alphaStep,
                    config.beta() + betaStep
                );

                if (isValid(smallerAlpha) && allConfigs.add(smallerAlpha))
                {
                    if (isStatisticallyDifferentFromNeighbours(statisticallyDifferentConfigs, smallerAlpha))
                    {
                        statisticallyDifferentConfigs.add(smallerAlpha);
                        newConfigGenerated = true;
                    }
                }
            }

            if (!newConfigGenerated)
            {
                log("No new config generated.");
                break;
            }

            alphaStep /= 2.0f;
            betaStep /= 2.0f;
        }

        printConfigurations("All generated configurations", new ArrayList<BetaConfig>(allConfigs));
        printFinalConfigurations(statisticallyDifferentConfigs);

        progress.markSearchComplete(statisticallyDifferentConfigs);
        checkpointStore.save(progress);
        log("Final state checkpointed. Total completed games: " + progress.completedGames());
    }

    private boolean isValid(final BetaConfig config)
    {
        return config.alpha() < settings.alphaBetaSum
            && config.alpha() > 0.0f
            && config.beta() < settings.alphaBetaSum
            && config.beta() > 0.0f;
    }

    private boolean isStatisticallyDifferentFromNeighbours(
        final List<BetaConfig> statisticallyDifferentConfigs,
        final BetaConfig currentConfig) throws IOException
    {
        log("Current config: " + currentConfig);

        final BetaConfig smallestBigger = findSmallestConfigBiggerThan(
            statisticallyDifferentConfigs,
            currentConfig
        );
        final BetaConfig biggestSmaller = findBiggestConfigSmallerThan(
            statisticallyDifferentConfigs,
            currentConfig
        );

        if (smallestBigger == null && biggestSmaller == null)
            return false;

        // Preserve the original pruning behaviour.
        if (smallestBigger != null)
        {
            if (noStatisticallyDifferentBigger.contains(currentConfig)
                || noStatisticallyDifferentSmaller.contains(smallestBigger))
            {
                return false;
            }
        }

        if (biggestSmaller != null)
        {
            if (noStatisticallyDifferentSmaller.contains(currentConfig)
                || noStatisticallyDifferentBigger.contains(biggestSmaller))
            {
                return false;
            }
        }

        boolean smallestDiff = true;
        boolean biggestDiff = true;

        if (smallestBigger != null)
        {
            log("Smallest config bigger than current config: " + smallestBigger);
            smallestDiff = compareConfigs(currentConfig, smallestBigger);
            if (!smallestDiff)
            {
                noStatisticallyDifferentBigger.add(currentConfig);
                noStatisticallyDifferentSmaller.add(smallestBigger);
            }
        }

        if (biggestSmaller != null)
        {
            log("Biggest config smaller than current config: " + biggestSmaller);
            biggestDiff = compareConfigs(currentConfig, biggestSmaller);
            if (!biggestDiff)
            {
                noStatisticallyDifferentSmaller.add(currentConfig);
                noStatisticallyDifferentBigger.add(biggestSmaller);
            }
        }

        return smallestDiff && biggestDiff;
    }

    /**
     * Preserves the original comparison direction:
     * currentConfig supplies the base/self-play distribution and neighbourConfig
     * is the other policy used in the cross-play distribution.
     */
    private boolean compareConfigs(
        final BetaConfig currentConfig,
        final BetaConfig neighbourConfig) throws IOException
    {
        // Both self-play baselines are fixed-size and independent, so their
        // missing games can be played concurrently.
        log("Checking base distributions for: " + currentConfig + " and " + neighbourConfig);
        final List<Demand> baseDemands = new ArrayList<Demand>();
        addBaseDemands(baseDemands, currentConfig);
        addBaseDemands(baseDemands, neighbourConfig);
        int missing = 0;
        for (final Demand demand : baseDemands)
            missing += demand.missing();
        log(missing == 0 ? "Base distributions already exist." : "Generating " + missing + " base games.");
        new GameBatch().playAll(baseDemands);

        final CompactTTest.Accumulator currentBase = baseDistribution(currentConfig);
        final CompactTTest.Accumulator neighbourBase = baseDistribution(neighbourConfig);

        return crossPlayUntilStatisticallyDifferent(
            neighbourConfig,
            currentConfig,
            neighbourBase,
            currentBase,
            settings.statNumGames,
            2
        );
    }

    private void addBaseDemands(final List<Demand> demands, final BetaConfig config)
    {
        final String key12 = baseKey(config, "starter-copy-a");
        final String key21 = baseKey(config, "starter-copy-b");
        demands.add(new Demand(key12, (settings.statNumGames + 1) / 2, config, config));
        demands.add(new Demand(key21, settings.statNumGames / 2, config, config));
    }

    /**
     * Self-play baseline, from the perspective of one copy of the policy: it
     * starts the starter-copy-a games and follows in the starter-copy-b games.
     * Outcomes are stored from the starter's perspective, so the b series is
     * inverted. This makes the baseline seat-balanced like the cross-play
     * series it is compared with, so a first-move advantage cancels out.
     */
    private CompactTTest.Accumulator baseDistribution(final BetaConfig config)
    {
        final int firstSeatGames = (settings.statNumGames + 1) / 2;
        final int secondSeatGames = settings.statNumGames / 2;
        final CompactTTest.Accumulator accumulator = new CompactTTest.Accumulator();
        addDirect(accumulator, progress.getOrCreate(baseKey(config, "starter-copy-a")), firstSeatGames);
        addInverted(accumulator, progress.getOrCreate(baseKey(config, "starter-copy-b")), secondSeatGames);
        return accumulator;
    }

    /**
     * Sequential cross-play test. Existing outcomes are consumed first. Starter
     * identity alternates globally (agent 1, agent 2, agent 1, ...), including
     * across checkpoint resumes.
     *
     * <p>When this search has more than one game slot, the next few games are
     * played ahead of time. The test still consumes outcomes strictly in order
     * and stops at exactly the same point as a one-game-at-a-time run would on
     * the same outcome series; games played beyond that point are kept in the
     * checkpoint.</p>
     */
    private boolean crossPlayUntilStatisticallyDifferent(
        final BetaConfig agent1,
        final BetaConfig agent2,
        final CompactTTest.Accumulator baseForAgent1,
        final CompactTTest.Accumulator baseForAgent2,
        final int numGames,
        final int numGamesStep) throws IOException
    {
        if (numGamesStep <= 0)
            throw new IllegalArgumentException("numGamesStep must be > 0");

        log("Performing statistical test.");
        log("Agent 1: " + describeAgent(agent1));
        log("Agent 2: " + describeAgent(agent2));

        final Demand agent1Starts = new Demand(crossKey(agent1, agent2, "agent1-starts"), 0, agent1, agent2);
        final Demand agent2Starts = new Demand(crossKey(agent1, agent2, "agent2-starts"), 0, agent2, agent1);

        final CompactTTest.Accumulator agent1Perspective = new CompactTTest.Accumulator();
        final CompactTTest.Accumulator agent2Perspective = new CompactTTest.Accumulator();

        final GameBatch batch = new GameBatch();
        try
        {
            for (int gameIndex = 0; gameIndex < numGames; ++gameIndex)
            {
                final boolean agent1StartsNow = MatchAccounting.agent1Starts(gameIndex);
                final Demand demand = agent1StartsNow ? agent1Starts : agent2Starts;

                while (demand.series.size() <= demand.consumed)
                {
                    // Look ahead: what game indices gameIndex .. gameIndex+window-1 need.
                    final int window = slots.fairShare();
                    int needA = agent1Starts.consumed;
                    int needB = agent2Starts.consumed;
                    for (int g = gameIndex; g < numGames && g < gameIndex + window; ++g)
                    {
                        if (MatchAccounting.agent1Starts(g))
                            needA++;
                        else
                            needB++;
                    }
                    agent1Starts.target = Math.max(agent1Starts.target, needA);
                    agent2Starts.target = Math.max(agent2Starts.target, needB);
                    batch.fillAndWaitForOne(agent1Starts, agent2Starts);
                }

                final byte starterOutcome = demand.series.get(demand.consumed);
                demand.consumed++;

                MatchAccounting.recordStarterPerspective(
                    starterOutcome,
                    agent1StartsNow,
                    agent1Perspective,
                    agent2Perspective
                );

                final int gamesConsumed = gameIndex + 1;
                final boolean testNow =
                    gamesConsumed % numGamesStep == 0 || gamesConsumed == numGames;
                if (!testNow)
                    continue;

                // A sample with zero variance (e.g. the first two cross-play games
                // both won) makes the Welch test wildly overconfident, so such an
                // interim look is skipped and more games are played. The final
                // look always tests.
                final boolean finalLook = gamesConsumed == numGames;
                final float pValue1 = interimPValue(baseForAgent1, agent1Perspective, finalLook);
                final float pValue2 = interimPValue(baseForAgent2, agent2Perspective, finalLook);

                if (pValue1 < settings.statPValue || pValue2 < settings.statPValue)
                {
                    if (pValue1 < settings.statPValue)
                        log("P value statistically significant for agent 1: " + pValue1);
                    if (pValue2 < settings.statPValue)
                        log("P value statistically significant for agent 2: " + pValue2);
                    return true;
                }
            }

            return false;
        }
        finally
        {
            // Games played ahead may still be running; keep their outcomes.
            batch.drain();
        }
    }

    private static float interimPValue(
        final CompactTTest.Accumulator base,
        final CompactTTest.Accumulator cross,
        final boolean finalLook)
    {
        if (!finalLook && (base.sampleVariance() == 0.0 || cross.sampleVariance() == 0.0))
            return 1.0f;
        return CompactTTest.pValue(base, cross);
    }

    /** An outcome series that should reach {@code target} games. */
    private final class Demand
    {
        final String key;
        final ExperimentProgress.OutcomeSeries series;
        final BetaConfig starter;
        final BetaConfig follower;
        int target;
        int inFlight;
        int consumed;
        /** Tickets of started games, in start order. */
        final ArrayDeque<Integer> startOrder = new ArrayDeque<Integer>();
        /** Finished games waiting for an earlier-started game of this series. */
        final Map<Integer, MatchPlayer.Result> finishedEarly = new HashMap<Integer, MatchPlayer.Result>();

        Demand(final String key, final int target, final BetaConfig starter, final BetaConfig follower)
        {
            this.key = key;
            this.series = progress.getOrCreate(key);
            this.target = target;
            this.starter = starter;
            this.follower = follower;
        }

        int missing()
        {
            return Math.max(0, target - series.size() - inFlight);
        }
    }

    /**
     * Plays games for this search on the shared slots. Only the search's own
     * thread touches {@link #progress}: games run on other threads and their
     * outcomes are appended and checkpointed here, one at a time.
     *
     * <p>Outcomes are appended to each series in the order the games were
     * STARTED. (Recording in finish order would put short, decisive games at
     * the front of the series and bias the sequential test's early looks.)</p>
     */
    private final class GameBatch
    {
        private final ExecutorCompletionService<MatchPlayer.Result> completion =
            new ExecutorCompletionService<MatchPlayer.Result>(slots.gameThreads());
        private final Map<Future<MatchPlayer.Result>, Demand> running = new HashMap<Future<MatchPlayer.Result>, Demand>();
        private final Map<Future<MatchPlayer.Result>, Integer> tickets = new HashMap<Future<MatchPlayer.Result>, Integer>();
        /** The suspended game each started game continues (by ticket), if any. */
        private final Map<Integer, SuspendedGame> continuedByTicket = new HashMap<Integer, SuspendedGame>();
        private int nextTicket;

        /** Plays until every demand has reached its target. */
        void playAll(final List<Demand> demands) throws IOException
        {
            final Demand[] array = demands.toArray(new Demand[0]);
            try
            {
                while (true)
                {
                    boolean anyMissing = false;
                    for (final Demand demand : array)
                        anyMissing |= demand.missing() > 0;
                    if (!anyMissing && running.isEmpty())
                        return;
                    // Graceful stop: running games end at their next move boundary and are
                    // saved or dropped by record(); then the search ends.
                    if (StopRequest.requested() && running.isEmpty())
                        throw new SearchStoppedException();
                    fillAndWaitForOne(array);
                }
            }
            finally
            {
                drain();
            }
        }

        /**
         * Starts missing games (up to this search's fair share of slots,
         * blocking for a slot only when nothing of ours is running), then
         * waits for one game to finish and records it.
         */
        void fillAndWaitForOne(final Demand... demands) throws IOException
        {
            for (final Demand demand : demands)
            {
                while (!StopRequest.requested() && demand.missing() > 0 && running.size() < slots.fairShare())
                {
                    if (running.isEmpty())
                        acquireSlot();
                    else if (!tryAcquireSlot())
                        break;
                    start(demand);
                }
            }
            if (!running.isEmpty())
                recordNext();
        }

        void drain() throws IOException
        {
            while (!running.isEmpty())
                recordNext();
        }

        /** Waits for a game slot; a graceful stop ends the wait (and the search). */
        private void acquireSlot() throws IOException
        {
            boolean acquired = false;
            boolean holdsLargeTree = false;
            try
            {
                if (largeTree)
                {
                    while (!slots.tryAcquireLargeTree(1L, TimeUnit.SECONDS))
                        if (StopRequest.requested())
                            throw new SearchStoppedException();
                    holdsLargeTree = true;
                }
                while (!slots.tryAcquire(1L, TimeUnit.SECONDS))
                    if (StopRequest.requested())
                        throw new SearchStoppedException();
                if (StopRequest.requested())
                {
                    slots.release();
                    throw new SearchStoppedException();
                }
                acquired = true;
            }
            catch (final InterruptedException e)
            {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for a game slot", e);
            }
            finally
            {
                if (holdsLargeTree && !acquired)
                    slots.releaseLargeTree();
            }
        }

        /** Takes a slot (and the large-tree permit, if this search needs it) only if free now. */
        private boolean tryAcquireSlot() throws IOException
        {
            try
            {
                if (largeTree && !slots.tryAcquireLargeTree(0L, TimeUnit.SECONDS))
                    return false;
                final boolean acquired = slots.tryAcquire();
                if (largeTree && !acquired)
                    slots.releaseLargeTree();
                return acquired;
            }
            catch (final InterruptedException e)
            {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while taking a game slot", e);
            }
        }

        private void releaseSlot()
        {
            slots.release();
            if (largeTree)
                slots.releaseLargeTree();
        }

        private void start(final Demand demand)
        {
            final Integer ticket = Integer.valueOf(nextTicket++);
            demand.startOrder.addLast(ticket);
            demand.inFlight++;
            // A game of this series suspended by a graceful stop is continued first.
            final SuspendedGame continued = claimSuspendedGame(demand);
            if (continued != null)
                continuedByTicket.put(ticket, continued);
            final Future<MatchPlayer.Result> future = completion.submit(() ->
            {
                try
                {
                    return playGame(demand.starter, demand.follower, continued);
                }
                finally
                {
                    releaseSlot();
                }
            });
            running.put(future, demand);
            tickets.put(future, ticket);
        }

        private void recordNext() throws IOException
        {
            final Future<MatchPlayer.Result> future;
            try
            {
                future = completion.take();
                final Demand demand = running.remove(future);
                final Integer ticket = tickets.remove(future);
                demand.finishedEarly.put(ticket, future.get());
                // Append every outcome whose earlier-started games are all done.
                while (!demand.startOrder.isEmpty()
                    && demand.finishedEarly.containsKey(demand.startOrder.peekFirst()))
                {
                    final Integer first = demand.startOrder.pollFirst();
                    final MatchPlayer.Result next = demand.finishedEarly.remove(first);
                    demand.inFlight--;
                    record(demand, next, continuedByTicket.remove(first));
                }
            }
            catch (final InterruptedException e)
            {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for a game", e);
            }
            catch (final ExecutionException e)
            {
                final Throwable cause = e.getCause();
                if (cause instanceof Error)
                    throw (Error) cause;
                if (cause instanceof RuntimeException)
                    throw (RuntimeException) cause;
                throw new IOException("Game failed", cause);
            }
        }

        /**
         * Records, discards or (graceful stop) saves a game.
         *
         * @param continued the suspended game it continued, or null; removed from
         *     the checkpoint now, as the game it became is accounted for here
         */
        private void record(final Demand demand, final MatchPlayer.Result result, final SuspendedGame continued)
            throws IOException
        {
            claimedGames.remove(continued);
            // Sibling load over the time actually played (all stretches of a resumed game).
            final CoreLoadMonitor.LoadParts segmentLoad = coreLoad.siblingLoad(result.segmentStartMillis, result.endMillis);
            final CoreLoadMonitor.LoadParts load =
                result.resumed() && continued != null ? continued.load.plus(segmentLoad) : segmentLoad;
            final double siblingLoad = load.busiestMean();
            progress.removeSuspendedGame(continued);

            if (result.end == MatchPlayer.End.SUSPENDED)
            {
                if (agentKind.resumable() && result.partial != null)
                {
                    progress.putSuspendedGame(new SuspendedGame(
                        demand.key, demand.starter, demand.follower, result.partial, load, CODE_DIGEST), null);
                    checkpointStore.save(progress);
                    audit(demand, GameAuditLog.Status.SUSPENDED, result, siblingLoad);
                    log("Suspended game saved by the graceful stop; resumes at ply " + (result.steps + 1)
                        + " | starter=" + describeAgent(demand.starter)
                        + " | follower=" + describeAgent(demand.follower)
                        + " | stretches played=" + result.segments);
                }
                else
                {
                    // UCT: the tree reused from move to move cannot be saved, so the game is
                    // replayed from scratch (the demand is missing a game again).
                    progress.countStoppedGame();
                    checkpointStore.save(progress);
                    audit(demand, GameAuditLog.Status.DISCARDED_STOPPED, result, siblingLoad);
                    log("Dropped game stopped at ply " + result.steps + " by the graceful stop (replayed"
                        + (result.partial == null && agentKind.resumable() ? "; a move could not be identified" : "")
                        + ") | starter=" + describeAgent(demand.starter)
                        + " | follower=" + describeAgent(demand.follower));
                }
                return;
            }

            if (result.timing.starvedMoves() > 0)
            {
                // A search hit its wall-time cap before getting its CPU budget: the
                // agents played weaker than intended. Not recorded; the demand is
                // missing a game again, so it is replayed.
                progress.countStarvedGame();
                checkpointStore.save(progress);
                audit(demand, GameAuditLog.Status.DISCARDED_STARVED, result, siblingLoad);
                log("Discarded starved game (replayed): " + result.timing.starvedMoves() + " of "
                    + result.timing.moves() + " searched moves hit the wall-time cap"
                    + " | starter=" + describeAgent(demand.starter)
                    + " | follower=" + describeAgent(demand.follower)
                    + " | steps=" + result.steps);
                return;
            }

            if (!CoreLoadMonitor.quietEnough(siblingLoad))
            {
                // A busy SMT sibling slows the search per CPU-second, which the CPU
                // budget cannot see. Not recorded; the demand is missing a game
                // again, so it is replayed.
                progress.countBusySiblingGame();
                checkpointStore.save(progress);
                audit(demand, GameAuditLog.Status.DISCARDED_BUSY_SIBLINGS, result, siblingLoad);
                log("Discarded game with busy SMT siblings (replayed): mean sibling load "
                    + (Double.isNaN(siblingLoad) ? "unknown (no load samples or CPU mask)"
                        : String.format(Locale.ROOT, "%.1f%%", siblingLoad))
                    + " > " + CoreLoadMonitor.MAX_MEAN_SIBLING_LOAD + "%"
                    + " | starter=" + describeAgent(demand.starter)
                    + " | follower=" + describeAgent(demand.follower)
                    + " | steps=" + result.steps);
                return;
            }

            progress.appendOutcome(
                demand.key, result.outcome, result.steps, result.end == MatchPlayer.End.STEP_CAP,
                result.end == MatchPlayer.End.RULE_DRAW, result.meanEffort, (float) siblingLoad);

            // Save immediately after every completed game. At most the games
            // currently running can be lost in a hard power failure.
            checkpointStore.save(progress);
            audit(demand, GameAuditLog.Status.RECORDED, result, siblingLoad);

            log(
                "Checkpointed game #" + progress.completedGames()
                + " | starter=" + describeAgent(demand.starter)
                + " | follower=" + describeAgent(demand.follower)
                + " | starter-outcome=" + outcomeLabel(result.outcome)
                + " | steps=" + result.steps
                + (result.end == MatchPlayer.End.STEP_CAP ? " (CUT at max steps)" : "")
                + (result.end == MatchPlayer.End.RULE_DRAW ? " (official-rule draw: " + result.ruleReason + ")" : "")
                + " | effort=" + String.format(Locale.ROOT, "%.1f", result.meanEffort)
                + " | cpu/wall=" + String.format(Locale.ROOT, "%.3f", result.timing.meanShare())
                + " | sibling load=" + String.format(Locale.ROOT, "%.1f%%", siblingLoad)
                + (result.resumed() ? " | resumed, played in " + result.segments + " stretches" : "")
                + (running.isEmpty() ? "" : " | other games running: " + running.size())
            );
        }

        private void audit(
            final Demand demand, final GameAuditLog.Status status, final MatchPlayer.Result result, final double siblingLoad)
        {
            auditLog.append(agentKind, gameName, demand.key, demand.starter, demand.follower, status, result,
                siblingLoad, progress.completedGames());
        }
    }

    /**
     * The oldest suspended game of {@code demand}'s series not yet being
     * continued, or null. It stays in the checkpoint until the game continuing
     * it ends, so a crash meanwhile loses nothing saved.
     */
    private SuspendedGame claimSuspendedGame(final Demand demand)
    {
        if (!agentKind.resumable())
            return null;
        for (final SuspendedGame saved : progress.suspendedGames())
        {
            if (saved.belongsTo(demand.key, demand.starter, demand.follower) && !claimedGames.contains(saved))
            {
                claimedGames.add(saved);
                return saved;
            }
        }
        return null;
    }

    /**
     * Plays one game on an idle Game instance of this search (or a new one),
     * continuing {@code continued} if given. Every game stops at the next move
     * boundary once a graceful stop is requested.
     */
    private MatchPlayer.Result playGame(
        final BetaConfig starterConfig, final BetaConfig followerConfig, final SuspendedGame continued)
    {
        Game game = idleGames.poll();
        if (game == null)
            game = MatchPlayer.loadGame(gameName);
        try
        {
            if (continued != null && !continued.sameCode(CODE_DIGEST))
            {
                // A game is continued only by the code it was played with (pause-contract pitfall:
                // changing code under a paused job mixes versions).
                log("A suspended game was saved by other code (digest " + continued.codeDigest + ", now "
                    + CODE_DIGEST + "); playing it from the start.");
            }
            else if (continued != null)
            {
                try
                {
                    warmUp(game, MatchPlayer.replay(game, continued.game), starterConfig);
                    log("Resuming a suspended game at ply " + (continued.game.steps() + 1)
                        + " | starter=" + describeAgent(starterConfig) + " | follower=" + describeAgent(followerConfig));
                    return playGame(game, starterConfig, followerConfig, continued.game);
                }
                catch (final MatchPlayer.ResumeMismatchException e)
                {
                    log("Could not resume a suspended game (" + e.getMessage() + "); playing it from the start.");
                }
            }
            if (!warmedUp.get())
            {
                warmUp(game, startPosition(game), starterConfig);
                log("Warmed up the JIT (" + WARM_UP_SEARCHES + " throwaway searches) before this search's first game in this JVM.");
            }
            return playGame(game, starterConfig, followerConfig, null);
        }
        finally
        {
            idleGames.add(game);
        }
    }

    private MatchPlayer.Result playGame(
        final Game game, final BetaConfig starterConfig, final BetaConfig followerConfig, final PartialGame resumeFrom)
    {
        return MatchPlayer.play(
            game,
            agentKind.createAgent(starterConfig, settings.minMaxNormalize),
            agentKind.createAgent(followerConfig, settings.minMaxNormalize),
            settings.thinkingTime,
            settings.maxSteps,
            drawRules(gameName, settings),
            null,
            resumeFrom,
            StopRequest::requested
        );
    }

    /** Digest of the source this JVM was compiled from (run-matrix.ps1: -Dmatrix.codeDigest), or null. */
    private static final String CODE_DIGEST = System.getProperty("matrix.codeDigest");

    /** Throwaway searches of a warm-up ({@link #warmUp}). */
    private static final int WARM_UP_SEARCHES = 3;

    /** Set once this search has warmed up the JIT in this JVM (see {@link #warmUp}). */
    private final java.util.concurrent.atomic.AtomicBoolean warmedUp = new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * A fresh JVM's first searches are slower until the JIT has compiled the
     * search code and this game's rules (on the one game CPU, the compiler
     * threads also take wall time from the search; 2026-11-18: a first game's
     * worst move got 0.25 of its wall time as search CPU, against ~0.95 warm).
     * So before this search's first game in a JVM, and before every resumed
     * game, a throwaway agent of the same kind searches the position (the
     * start, or the saved one) {@value #WARM_UP_SEARCHES} times with the
     * normal budget (about 15 s); its moves are discarded. Until 2026-11-18
     * (user decision) only resumed games were warmed up.
     */
    private void warmUp(final Game game, final Context position, final BetaConfig config)
    {
        warmedUp.set(true);
        final AI agent = agentKind.createAgent(config, settings.minMaxNormalize);
        agent.initAI(game, position.state().mover());
        try
        {
            for (int i = 0; i < WARM_UP_SEARCHES && !StopRequest.requested(); ++i)
                agent.selectAction(game, new Context(position), settings.thinkingTime, -1, -1);
        }
        finally
        {
            agent.closeAI();
        }
    }

    /** The game's initial position. */
    private static Context startPosition(final Game game)
    {
        final Context context = new Context(game, new other.trial.Trial(game));
        game.start(context);
        return context;
    }

    private String describeAgent(final BetaConfig config)
    {
        return (agentKind == AgentKind.UCT ? "UCT" : "AlphaBeta")
            + " alpha:" + config.alpha()
            + " beta:" + config.beta();
    }

    private static BetaConfig findSmallestConfigBiggerThan(
        final List<BetaConfig> configs,
        final BetaConfig current)
    {
        BetaConfig smallest = null;
        for (final BetaConfig config : configs)
        {
            if (config.alpha() > current.alpha()
                && (smallest == null || config.alpha() < smallest.alpha()))
            {
                smallest = config;
            }
        }
        return smallest;
    }

    private static BetaConfig findBiggestConfigSmallerThan(
        final List<BetaConfig> configs,
        final BetaConfig current)
    {
        BetaConfig biggest = null;
        for (final BetaConfig config : configs)
        {
            if (config.alpha() < current.alpha()
                && (biggest == null || config.alpha() > biggest.alpha()))
            {
                biggest = config;
            }
        }
        return biggest;
    }

    private static void addInverted(
        final CompactTTest.Accumulator accumulator,
        final ExperimentProgress.OutcomeSeries series,
        final int count)
    {
        for (int i = 0; i < count; ++i)
            accumulator.addInvertedOutcome(series.get(i));
    }

    private static void addDirect(
        final CompactTTest.Accumulator accumulator,
        final ExperimentProgress.OutcomeSeries series,
        final int count)
    {
        for (int i = 0; i < count; ++i)
            accumulator.addOutcome(series.get(i));
    }

    private String baseKey(final BetaConfig config, final String direction)
    {
        return "BASE|" + agentKind + "|" + gameName + "|" + config.stableKey() + "|" + direction;
    }

    private String crossKey(
        final BetaConfig agent1,
        final BetaConfig agent2,
        final String direction)
    {
        return "CROSS|" + agentKind + "|" + gameName
            + "|" + agent1.stableKey()
            + "|" + agent2.stableKey()
            + "|" + direction;
    }

    /**
     * v7: thinking time is a CPU-time budget on the search thread (see
     * {@link SearchCpuMeter}), and games whose SMT siblings were busy are
     * replayed (see {@link CoreLoadMonitor}); otherwise as v5 (seat-balanced
     * self-play baseline; interim looks skipped when a sample has zero
     * variance). v6 had the CPU budget only; v5 and earlier used a wall-clock
     * budget. Neither is comparable.
     */
    static String experimentSignature(
        final AgentKind kind,
        final String gameName,
        final Settings settings)
    {
        return experimentSignature("v7-cpu-time-budget-quiet-siblings", kind, gameName, settings)
            + "|max-sibling-load=" + CoreLoadMonitor.MAX_MEAN_SIBLING_LOAD
            + (kind == AgentKind.MINIMAX ? "|minimax-values=rescaled-0.8" : "")
            + (drawRules(gameName, settings) != null ? "|draw-rules=" + OfficialDrawRules.VERSION : "");
    }

    private static String experimentSignature(
        final String version,
        final AgentKind kind,
        final String gameName,
        final Settings settings)
    {
        return version
            + "|agent=" + kind
            + "|game=" + gameName
            + "|p=" + Float.toHexString(settings.statPValue)
            + "|n=" + settings.statNumGames
            + "|thinking=" + Double.toHexString(settings.thinkingTime)
            + "|steps=" + settings.maxSteps
            + "|sum=" + Float.toHexString(settings.alphaBetaSum)
            + "|iterations=" + settings.maxIterations
            + "|normalize=" + settings.minMaxNormalize;
    }

    private static String sanitizeForPath(final String value)
    {
        return value.replaceAll("[^A-Za-z0-9._-]+", "_");
    }

    private static String outcomeLabel(final byte outcome)
    {
        if (outcome == ExperimentProgress.WIN)
            return "WIN";
        if (outcome == ExperimentProgress.DRAW)
            return "DRAW";
        return "LOSS";
    }

    private void printConfigurations(final String title, final List<BetaConfig> configs)
    {
        log(title + ":");
        for (final BetaConfig config : configs)
            log("  " + config);
    }

    private void printFinalConfigurations(final List<BetaConfig> configs)
    {
        printConfigurations("Statistically different configurations", configs);
    }
}
