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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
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
import other.GameLoader;
import other.context.Context;
import other.model.Model;
import other.trial.Trial;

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
    /** Checkpoints written under the v4 rules; read-only, used to seed v5 checkpoints. */
    public static final Path LEGACY_V4_ROOT = Paths.get("difficulty-checkpoints");

    /** Ludii's game compiler is not documented as thread-safe; load games one at a time. */
    private static final Object GAME_LOADER_LOCK = new Object();
    private static final DateTimeFormatter LOG_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public enum AgentKind
    {
        UCT,
        MINIMAX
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
                Paths.get("difficulty-checkpoints-v5")
            );
        }
    }

    private final AgentKind agentKind;
    private final String gameName;
    private final Settings settings;
    private final GameSlots slots;
    /** Idle Game instances; each concurrently running game uses its own. */
    private final ConcurrentLinkedQueue<Game> idleGames = new ConcurrentLinkedQueue<Game>();
    private final RedundantCheckpointStore<ExperimentProgress> checkpointStore;
    private final ExperimentProgress progress;
    private final String logPrefix;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private final PrintWriter logFile;

    private final Set<BetaConfig> noStatisticallyDifferentBigger = new LinkedHashSet<BetaConfig>();
    private final Set<BetaConfig> noStatisticallyDifferentSmaller = new LinkedHashSet<BetaConfig>();

    private ResumableDifficultySearch(
        final AgentKind agentKind,
        final String gameName,
        final Settings settings,
        final GameSlots slots) throws IOException
    {
        this.agentKind = agentKind;
        this.gameName = gameName;
        this.settings = settings;
        this.slots = slots;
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

        idleGames.add(loadGame(gameName));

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
                + " with " + progress.completedGames() + " completed games."
            );
        }
        else if (legacyProgress(agentKind, gameName, settings) != null)
        {
            final ExperimentProgress legacy = legacyProgress(agentKind, gameName, settings);
            this.progress = ExperimentProgress.reuseOutcomes(expectedSignature, legacy);
            checkpointStore.save(progress);
            log(
                "Created checkpoint from the v4 checkpoint for " + agentKind + " / " + gameName
                + ": reusing " + progress.completedGames() + " stored games; replaying the search "
                + "under the v5 rules (the v4 files are left untouched)."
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
     * Runs (or resumes) one agent/game search. Safe to call from several
     * threads; all searches sharing {@code slots} together never play more
     * than {@code slots.totalSlots()} games at once.
     */
    public static void runOne(
        final AgentKind agentKind,
        final String gameName,
        final Settings settings,
        final GameSlots slots) throws IOException
    {
        slots.register();
        try (ResumableDifficultySearch search =
            new ResumableDifficultySearch(agentKind, gameName, settings, slots))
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

    private static Game loadGame(final String gameName)
    {
        synchronized (GAME_LOADER_LOCK)
        {
            return GameLoader.loadGameFromName(gameName);
        }
    }

    private static Path checkpointDir(
        final AgentKind agentKind,
        final String gameName,
        final Settings settings)
    {
        return settings.checkpointRoot
            .resolve(agentKind.name().toLowerCase(Locale.ROOT))
            .resolve(sanitizeForPath(gameName) + "-steps" + settings.maxSteps
                + (drawRules(gameName, settings) != null ? "-official-draws" : ""));
    }

    /**
     * The v4 checkpoint for exactly these settings (same max steps, thinking
     * time, ...), or null. Its outcomes are valid under v5; only the decisions
     * made from them change.
     */
    public static ExperimentProgress legacyProgress(
        final AgentKind agentKind,
        final String gameName,
        final Settings settings) throws IOException
    {
        // v4 Minimax games used Ludii's squeezed root values (see
        // BetaStochasticMinimax.rescaleLudiiValue); the agent has changed, so
        // they cannot be reused.
        if (agentKind == AgentKind.MINIMAX)
            return null;
        // v4 games were played without the official draw rules.
        if (drawRules(gameName, settings) != null)
            return null;

        final Path dir = LEGACY_V4_ROOT
            .resolve(agentKind.name().toLowerCase(Locale.ROOT))
            .resolve(sanitizeForPath(gameName));
        if (!Files.isDirectory(dir))
            return null;
        final ExperimentProgress legacy =
            new RedundantCheckpointStore<ExperimentProgress>(dir, "progress").load().orElse(null);
        if (legacy == null
            || !experimentSignature("v4-agent-aware", agentKind, gameName, settings)
                .equals(legacy.experimentSignature()))
            return null;
        return legacy;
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
        final java.util.ArrayDeque<Integer> startOrder = new java.util.ArrayDeque<Integer>();
        /** Finished games waiting for an earlier-started game of this series. */
        final Map<Integer, GameResult> finishedEarly = new HashMap<Integer, GameResult>();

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
        private final ExecutorCompletionService<GameResult> completion =
            new ExecutorCompletionService<GameResult>(slots.gameThreads());
        private final Map<Future<GameResult>, Demand> running = new HashMap<Future<GameResult>, Demand>();
        private final Map<Future<GameResult>, Integer> tickets = new HashMap<Future<GameResult>, Integer>();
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
                while (demand.missing() > 0 && running.size() < slots.fairShare())
                {
                    if (running.isEmpty())
                        acquireSlot();
                    else if (!slots.tryAcquire())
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

        private void acquireSlot() throws IOException
        {
            try
            {
                slots.acquire();
            }
            catch (final InterruptedException e)
            {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for a game slot", e);
            }
        }

        private void start(final Demand demand)
        {
            final Integer ticket = Integer.valueOf(nextTicket++);
            demand.startOrder.addLast(ticket);
            demand.inFlight++;
            final Future<GameResult> future = completion.submit(() ->
            {
                try
                {
                    return playGame(demand.starter, demand.follower);
                }
                finally
                {
                    slots.release();
                }
            });
            running.put(future, demand);
            tickets.put(future, ticket);
        }

        private void recordNext() throws IOException
        {
            final Future<GameResult> future;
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
                    final GameResult next = demand.finishedEarly.remove(demand.startOrder.pollFirst());
                    demand.inFlight--;
                    record(demand, next);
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

        private void record(final Demand demand, final GameResult result) throws IOException
        {
            progress.appendOutcome(
                demand.key, result.outcome, result.steps, result.end == GameEnd.STEP_CAP,
                result.end == GameEnd.RULE_DRAW, result.meanEffort);

            // Save immediately after every completed game. At most the games
            // currently running can be lost in a hard power failure.
            checkpointStore.save(progress);

            log(
                "Checkpointed game #" + progress.completedGames()
                + " | starter=" + describeAgent(demand.starter)
                + " | follower=" + describeAgent(demand.follower)
                + " | starter-outcome=" + outcomeLabel(result.outcome)
                + " | steps=" + result.steps
                + (result.end == GameEnd.STEP_CAP ? " (CUT at max steps)" : "")
                + (result.end == GameEnd.RULE_DRAW ? " (official-rule draw: " + result.ruleReason + ")" : "")
                + " | effort=" + String.format(Locale.ROOT, "%.1f", result.meanEffort)
                + (running.isEmpty() ? "" : " | other games running: " + running.size())
            );
        }
    }

    /**
     * Plays one game with an explicit starter contract.
     *
     * <p>{@code starterConfig} is assigned to whichever Ludii player ID is the
     * initial mover after {@code game.start(context)}. This means swapping the
     * method arguments really swaps who moves first even for a two-player game
     * whose initial mover is Player 2. The returned outcome is always from the
     * starter configuration's perspective.</p>
     */
    /** How a game ended. */
    enum GameEnd
    {
        /** By the game's own rules. */
        NATURAL,
        /** Cut at max steps; scored as a draw. */
        STEP_CAP,
        /** Draw by an official rule missing from Ludii (see {@link OfficialDrawRules}). */
        RULE_DRAW
    }

    /** One finished game: starter-perspective outcome, length, and how it ended. */
    private static final class GameResult
    {
        final byte outcome;
        final int steps;
        final GameEnd end;
        /** Which official draw rule ended the game, for RULE_DRAW. */
        OfficialDrawRules.Reason ruleReason;
        /** Mean search effort per searched move, both players (see {@link SearchEffortReporting}). */
        final float meanEffort;

        GameResult(final byte outcome, final int steps, final GameEnd end, final float meanEffort)
        {
            this.outcome = outcome;
            this.steps = steps;
            this.end = end;
            this.meanEffort = meanEffort;
        }
    }

    private GameResult playGame(final BetaConfig starterConfig, final BetaConfig followerConfig)
    {
        Game game = idleGames.poll();
        if (game == null)
            game = loadGame(gameName);
        try
        {
            return playGame(game, starterConfig, followerConfig);
        }
        finally
        {
            idleGames.add(game);
        }
    }

    private GameResult playGame(
        final Game game,
        final BetaConfig starterConfig,
        final BetaConfig followerConfig)
    {
        final Trial trial = new Trial(game);
        final Context context = new Context(game, trial);
        game.start(context);

        final int starterPlayerId = context.state().mover();
        if (starterPlayerId != MatchAccounting.PLAYER_ONE
            && starterPlayerId != MatchAccounting.PLAYER_TWO)
        {
            throw new IllegalStateException(
                "This experiment requires a two-player sequential game whose initial mover "
                + "is Player 1 or Player 2. Ludii reported mover=" + starterPlayerId
                + " for " + gameName
            );
        }
        final int followerPlayerId = MatchAccounting.otherPlayer(starterPlayerId);

        final AI starterAgent = createAgent(starterConfig);
        final AI followerAgent = createAgent(followerConfig);

        try
        {
            final List<AI> ais = MatchAccounting.assignTwoPlayerSlots(
                starterAgent,
                followerAgent,
                starterPlayerId
            );

            starterAgent.initAI(game, starterPlayerId);
            followerAgent.initAI(game, followerPlayerId);

            int steps = 0;
            final Model model = context.model();
            // Search effort of the moves that needed a search (more than one legal move).
            long effortSum = 0L;
            int effortMoves = 0;
            final OfficialDrawRules rules = drawRules(gameName, settings);
            final OfficialDrawRules.Tracker tracker = rules == null ? null : rules.newTracker(game);
            if (tracker != null)
                tracker.start(context);
            OfficialDrawRules.Reason ruleDraw = null;

            while (!context.trial().over() && steps < settings.maxSteps)
            {
                final AI mover = ais.get(context.state().playerToAgent(context.state().mover()));
                final boolean realChoice = game.moves(context).moves().size() > 1;
                model.startNewStep(context, ais, settings.thinkingTime);
                steps++;
                if (realChoice && mover instanceof SearchEffortReporting)
                {
                    effortSum += ((SearchEffortReporting) mover).lastSearchEffort();
                    effortMoves++;
                }
                if (tracker != null && !context.trial().over())
                {
                    ruleDraw = tracker.afterPly(context);
                    if (ruleDraw != null)
                        break;
                }
            }
            final float meanEffort = effortMoves == 0 ? 0.0f : (float) ((double) effortSum / effortMoves);

            if (ruleDraw != null)
            {
                final GameResult result = new GameResult(ExperimentProgress.DRAW, steps, GameEnd.RULE_DRAW, meanEffort);
                result.ruleReason = ruleDraw;
                return result;
            }
            if (context.trial().status() == null)
                return new GameResult(ExperimentProgress.DRAW, steps, GameEnd.STEP_CAP, meanEffort);

            final double[] ranking = context.trial().ranking();
            final int starterFinalPlayerId = MatchAccounting.playerControlledByAgent(
                starterPlayerId,
                context.state().playerToAgent(MatchAccounting.PLAYER_ONE),
                context.state().playerToAgent(MatchAccounting.PLAYER_TWO)
            );
            return new GameResult(
                MatchAccounting.outcomeForRanking(ranking, starterFinalPlayerId), steps, GameEnd.NATURAL, meanEffort);
        }
        finally
        {
            try
            {
                starterAgent.closeAI();
            }
            finally
            {
                followerAgent.closeAI();
            }
        }
    }

    private AI createAgent(final BetaConfig config)
    {
        switch (agentKind)
        {
            case UCT:
                return new BetaStochasticUCT(
                    config.alpha(),
                    config.beta(),
                    settings.minMaxNormalize
                );
            case MINIMAX:
                return new BetaStochasticMinimax(
                    config.alpha(),
                    config.beta(),
                    settings.minMaxNormalize
                );
            default:
                throw new IllegalStateException("Unsupported agent kind: " + agentKind);
        }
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
     * v5: seat-balanced self-play baseline; interim looks skipped when a sample
     * has zero variance. (v4 = original rules.)
     */
    private static String experimentSignature(
        final AgentKind kind,
        final String gameName,
        final Settings settings)
    {
        return experimentSignature("v5-seat-balanced-base-zero-variance-guard", kind, gameName, settings)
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
