package main;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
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
 */
public final class ResumableDifficultySearch
{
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
        }

        public static Settings defaults()
        {
            return new Settings(
                0.05f,
                50,
                5.0,
                100,
                1000.0f,
                5,
                false,
                Paths.get("difficulty-checkpoints")
            );
        }
    }

    private final AgentKind agentKind;
    private final String gameName;
    private final Settings settings;
    private final Game game;
    private final RedundantCheckpointStore<ExperimentProgress> checkpointStore;
    private final ExperimentProgress progress;

    private final Set<BetaConfig> noStatisticallyDifferentBigger = new LinkedHashSet<BetaConfig>();
    private final Set<BetaConfig> noStatisticallyDifferentSmaller = new LinkedHashSet<BetaConfig>();

    private ResumableDifficultySearch(
        final AgentKind agentKind,
        final String gameName,
        final Settings settings) throws IOException
    {
        this.agentKind = agentKind;
        this.gameName = gameName;
        this.settings = settings;
        this.game = GameLoader.loadGameFromName(gameName);

        final Path checkpointDir = settings.checkpointRoot
            .resolve(agentKind.name().toLowerCase(Locale.ROOT))
            .resolve(sanitizeForPath(gameName));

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
            System.out.println(
                "Loaded checkpoint for " + agentKind + " / " + gameName
                + " with " + progress.completedGames() + " completed games."
            );
        }
        else
        {
            this.progress = new ExperimentProgress(expectedSignature);
            checkpointStore.save(progress);
            System.out.println("Created new checkpoint for " + agentKind + " / " + gameName + ".");
        }
    }

    public static void run(
        final AgentKind agentKind,
        final List<String> gameNames,
        final Settings settings) throws IOException
    {
        for (final String gameName : gameNames)
        {
            System.out.println("============================================================");
            System.out.println("Agent: " + agentKind + " | Game: " + gameName);
            final ResumableDifficultySearch search =
                new ResumableDifficultySearch(agentKind, gameName, settings);
            search.runSearch();
        }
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
            System.out.println("Search was already completed in the checkpoint.");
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
                System.out.println("One statistically different configuration found for start config.");
                statisticallyDifferentConfigs.add(startConfig2);
                allConfigs.add(startConfig2);
            }
            else
            {
                System.out.println("Two statistically different configurations found for start config.");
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
                System.out.println("No new config generated.");
                break;
            }

            alphaStep /= 2.0f;
            betaStep /= 2.0f;
        }

        printConfigurations("All generated configurations", new ArrayList<BetaConfig>(allConfigs));
        printFinalConfigurations(statisticallyDifferentConfigs);

        progress.markSearchComplete(statisticallyDifferentConfigs);
        checkpointStore.save(progress);
        System.out.println("Final state checkpointed. Total completed games: " + progress.completedGames());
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
        System.out.println("Current config: " + currentConfig);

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
            System.out.println("Smallest config bigger than current config: " + smallestBigger);
            smallestDiff = compareConfigs(currentConfig, smallestBigger);
            if (!smallestDiff)
            {
                noStatisticallyDifferentBigger.add(currentConfig);
                noStatisticallyDifferentSmaller.add(smallestBigger);
            }
        }

        if (biggestSmaller != null)
        {
            System.out.println("Biggest config smaller than current config: " + biggestSmaller);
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
        System.out.println("Checking base distribution for: " + currentConfig);
        final CompactTTest.Accumulator currentBase = ensureBaseDistribution(currentConfig);

        System.out.println("Checking base distribution 2 for: " + neighbourConfig);
        final CompactTTest.Accumulator neighbourBase = ensureBaseDistribution(neighbourConfig);

        return crossPlayUntilStatisticallyDifferent(
            neighbourConfig,
            currentConfig,
            neighbourBase,
            currentBase,
            settings.statNumGames,
            2
        );
    }

    /**
     * Generates/caches a self-play baseline. The historical code used half the
     * games in each seating direction. Because both policies are identical, the
     * two directional series are combined without inversion, matching the old
     * Distribution-name logic.
     */
    private CompactTTest.Accumulator ensureBaseDistribution(final BetaConfig config)
        throws IOException
    {
        final String key12 = baseKey(config, "starter-copy-a");
        final String key21 = baseKey(config, "starter-copy-b");

        final int firstSeatGames = (settings.statNumGames + 1) / 2;
        final int secondSeatGames = settings.statNumGames / 2;

        final ExperimentProgress.OutcomeSeries series12 = progress.getOrCreate(key12);
        final ExperimentProgress.OutcomeSeries series21 = progress.getOrCreate(key21);

        final boolean alreadyComplete =
            series12.size() >= firstSeatGames && series21.size() >= secondSeatGames;
        System.out.println(alreadyComplete ? "Base distribution already exists." : "Generating base distribution.");

        ensureSeriesLength(key12, series12, firstSeatGames, config, config);
        ensureSeriesLength(key21, series21, secondSeatGames, config, config);

        final CompactTTest.Accumulator accumulator = new CompactTTest.Accumulator();
        addDirect(accumulator, series12, firstSeatGames);
        addDirect(accumulator, series21, secondSeatGames);
        return accumulator;
    }

    /**
     * Sequential cross-play test. Existing outcomes are consumed first. Starter
     * identity alternates globally (agent 1, agent 2, agent 1, ...), including
     * across checkpoint resumes. Only the first missing game is actually played.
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

        System.out.println("Performing statistical test.");
        System.out.println("Agent 1: " + describeAgent(agent1));
        System.out.println("Agent 2: " + describeAgent(agent2));

        final String agent1StartsKey = crossKey(agent1, agent2, "agent1-starts");
        final String agent2StartsKey = crossKey(agent1, agent2, "agent2-starts");
        final ExperimentProgress.OutcomeSeries agent1StartsSeries =
            progress.getOrCreate(agent1StartsKey);
        final ExperimentProgress.OutcomeSeries agent2StartsSeries =
            progress.getOrCreate(agent2StartsKey);

        final CompactTTest.Accumulator agent1Perspective = new CompactTTest.Accumulator();
        final CompactTTest.Accumulator agent2Perspective = new CompactTTest.Accumulator();

        int consumedAgent1Starts = 0;
        int consumedAgent2Starts = 0;

        for (int gameIndex = 0; gameIndex < numGames; ++gameIndex)
        {
            final boolean agent1Starts = MatchAccounting.agent1Starts(gameIndex);
            final byte starterOutcome;

            if (agent1Starts)
            {
                starterOutcome = getOrPlayOutcome(
                    agent1StartsKey,
                    agent1StartsSeries,
                    consumedAgent1Starts,
                    agent1,
                    agent2
                );
                consumedAgent1Starts++;
            }
            else
            {
                starterOutcome = getOrPlayOutcome(
                    agent2StartsKey,
                    agent2StartsSeries,
                    consumedAgent2Starts,
                    agent2,
                    agent1
                );
                consumedAgent2Starts++;
            }

            MatchAccounting.recordStarterPerspective(
                starterOutcome,
                agent1Starts,
                agent1Perspective,
                agent2Perspective
            );

            final int gamesConsumed = gameIndex + 1;
            final boolean testNow =
                gamesConsumed % numGamesStep == 0 || gamesConsumed == numGames;
            if (!testNow)
                continue;

            final float pValue1 = CompactTTest.pValue(baseForAgent1, agent1Perspective);
            final float pValue2 = CompactTTest.pValue(baseForAgent2, agent2Perspective);

            if (pValue1 < settings.statPValue || pValue2 < settings.statPValue)
            {
                if (pValue1 < settings.statPValue)
                    System.out.println("P value statistically significant for agent 1: " + pValue1);
                if (pValue2 < settings.statPValue)
                    System.out.println("P value statistically significant for agent 2: " + pValue2);
                return true;
            }
        }

        return false;
    }

    private void ensureSeriesLength(
        final String key,
        final ExperimentProgress.OutcomeSeries series,
        final int targetSize,
        final BetaConfig starter,
        final BetaConfig follower) throws IOException
    {
        for (int index = series.size(); index < targetSize; ++index)
            getOrPlayOutcome(key, series, index, starter, follower);
    }

    private byte getOrPlayOutcome(
        final String key,
        final ExperimentProgress.OutcomeSeries series,
        final int index,
        final BetaConfig starter,
        final BetaConfig follower) throws IOException
    {
        if (index < series.size())
            return series.get(index);

        if (index != series.size())
            throw new IllegalStateException(
                "Non-contiguous outcome request for key " + key
                + ": requested index " + index + " but size is " + series.size()
            );

        final byte outcome = playGame(starter, follower);
        progress.appendOutcome(key, outcome);

        // Save immediately after every completed game. At most the currently
        // running game can be lost in a hard power failure.
        checkpointStore.save(progress);

        System.out.println(
            "Checkpointed game #" + progress.completedGames()
            + " | starter=" + describeAgent(starter)
            + " | follower=" + describeAgent(follower)
            + " | starter-outcome=" + outcomeLabel(outcome)
        );

        return outcome;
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
    private byte playGame(final BetaConfig starterConfig, final BetaConfig followerConfig)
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

            while (!context.trial().over() && steps < settings.maxSteps)
            {
                model.startNewStep(context, ais, settings.thinkingTime);
                steps++;
            }

            if (context.trial().status() == null)
                return ExperimentProgress.DRAW;

            final double[] ranking = context.trial().ranking();
            final int starterFinalPlayerId = MatchAccounting.playerControlledByAgent(
                starterPlayerId,
                context.state().playerToAgent(MatchAccounting.PLAYER_ONE),
                context.state().playerToAgent(MatchAccounting.PLAYER_TWO)
            );
            return MatchAccounting.outcomeForRanking(ranking, starterFinalPlayerId);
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

    private static String experimentSignature(
        final AgentKind kind,
        final String gameName,
        final Settings settings)
    {
        return "v4-agent-aware"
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

    private static void printConfigurations(final String title, final List<BetaConfig> configs)
    {
        System.out.println(title + ":");
        for (final BetaConfig config : configs)
            System.out.println("  " + config);
    }

    private static void printFinalConfigurations(final List<BetaConfig> configs)
    {
        printConfigurations("Statistically different configurations", configs);
    }
}
