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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Future;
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
        public final double thinkingTime;
        public final int maxSteps;
        public final float alphaBetaSum;
        /**
         * How often the search halves the intervals between settings that differ
         * ({@link ConfigurationSearch}). Not part of the experiment signature:
         * raising it reopens finished searches, which reuse all their games.
         */
        public final int splittingRounds;
        public final boolean minMaxNormalize;
        public final Path checkpointRoot;
        /**
         * Apply the official draw rules that Ludii's game definitions lack
         * (see {@link OfficialDrawRules}); has no effect on games without such rules.
         */
        public final boolean officialDrawRules;

        public Settings(
            final double thinkingTime,
            final int maxSteps,
            final float alphaBetaSum,
            final int splittingRounds,
            final boolean minMaxNormalize,
            final Path checkpointRoot)
        {
            this(thinkingTime, maxSteps, alphaBetaSum,
                splittingRounds, minMaxNormalize, checkpointRoot, false);
        }

        public Settings(
            final double thinkingTime,
            final int maxSteps,
            final float alphaBetaSum,
            final int splittingRounds,
            final boolean minMaxNormalize,
            final Path checkpointRoot,
            final boolean officialDrawRules)
        {
            if (thinkingTime <= 0.0)
                throw new IllegalArgumentException("thinkingTime must be > 0");
            if (maxSteps <= 0)
                throw new IllegalArgumentException("maxSteps must be > 0");
            if (alphaBetaSum <= 0.0f)
                throw new IllegalArgumentException("alphaBetaSum must be > 0");
            if (splittingRounds < 0)
                throw new IllegalArgumentException("splittingRounds must be >= 0");
            if (checkpointRoot == null)
                throw new IllegalArgumentException("checkpointRoot cannot be null");

            this.thinkingTime = thinkingTime;
            this.maxSteps = maxSteps;
            this.alphaBetaSum = alphaBetaSum;
            this.splittingRounds = splittingRounds;
            this.minMaxNormalize = minMaxNormalize;
            this.checkpointRoot = checkpointRoot;
            this.officialDrawRules = officialDrawRules;
        }

        public Settings withThinkingTime(final double newThinkingTime)
        {
            return new Settings(
                newThinkingTime,
                maxSteps,
                alphaBetaSum,
                splittingRounds,
                minMaxNormalize,
                checkpointRoot,
                officialDrawRules
            );
        }

        public Settings withMaxSteps(final int newMaxSteps)
        {
            return new Settings(
                thinkingTime,
                newMaxSteps,
                alphaBetaSum,
                splittingRounds,
                minMaxNormalize,
                checkpointRoot,
                officialDrawRules
            );
        }

        public Settings withOfficialDrawRules(final boolean newOfficialDrawRules)
        {
            return new Settings(
                thinkingTime,
                maxSteps,
                alphaBetaSum,
                splittingRounds,
                minMaxNormalize,
                checkpointRoot,
                newOfficialDrawRules
            );
        }

        public static Settings defaults()
        {
            return new Settings(
                5.0,
                300,
                1000.0f,
                1,
                false,
                Paths.get("difficulty-checkpoints-v8")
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

    /** build/logs/games-&lt;checkpoint folder&gt;.csv, e.g. games-difficulty-checkpoints-v8.csv. */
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
        if (progress.searchComplete(settings.splittingRounds))
        {
            log("Search was already completed in the checkpoint.");
            printFinalConfigurations(progress.finalConfigurations());
            return;
        }

        final SettingScale scale = new SettingScale(settings.alphaBetaSum);
        final List<BetaConfig> differentConfigs = new ConfigurationSearch(
            scale, settings.splittingRounds, new SettingComparison(scale, new RecordedGames(), this::log), this::log).run();
        printFinalConfigurations(differentConfigs);

        progress.markSearchComplete(differentConfigs, settings.splittingRounds);
        checkpointStore.save(progress);
        log("Final state checkpointed. Total completed games: " + progress.completedGames());
    }

    /**
     * This search's games, played as the comparisons ask for them and kept in
     * the checkpoint: a game once recorded is never played again.
     */
    private final class RecordedGames implements SettingComparison.GameSource
    {
        private final GameBatch batch = new GameBatch();

        @Override
        public void playUntil(final List<Pairing> pairings, final int games) throws IOException
        {
            final Demand[] demands = new Demand[2 * pairings.size()];
            // With more than one game slot, the next looks' games are started ahead of time. The
            // comparison still reads outcomes in order; games it does not need stay in the checkpoint.
            final int ahead = (slots.fairShare() - 1 + demands.length - 1) / demands.length;
            final int target = Math.min(SequentialDifferenceTest.MAX_GAMES / 2, games / 2 + ahead);
            for (int i = 0; i < pairings.size(); ++i)
            {
                demands[2 * i] = demand(pairings.get(i), true, target);
                demands[2 * i + 1] = demand(pairings.get(i), false, target);
            }
            batch.playUntil(games / 2, demands);
        }

        private Demand demand(final Pairing pairing, final boolean higherStarts, final int target)
        {
            return new Demand(pairing.seriesKey(agentKind, gameName, higherStarts), target,
                higherStarts ? pairing.higher() : pairing.lower(),
                higherStarts ? pairing.lower() : pairing.higher());
        }

        @Override
        public byte outcome(final Pairing pairing, final boolean higherStarts, final int index)
        {
            return progress.getOrCreate(pairing.seriesKey(agentKind, gameName, higherStarts)).get(index);
        }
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

        /** Plays until every demand's series holds at least {@code games} games (its target or fewer). */
        void playUntil(final int games, final Demand... demands) throws IOException
        {
            try
            {
                while (!allReached(games, demands))
                {
                    // Graceful stop: running games end at their next move boundary and are
                    // saved or dropped by record(); then the search ends.
                    if (StopRequest.requested() && running.isEmpty())
                        throw new SearchStoppedException();
                    fillAndWaitForOne(demands);
                }
            }
            finally
            {
                // Games started ahead may still be running; keep their outcomes.
                drain();
            }
        }

        private boolean allReached(final int games, final Demand[] demands)
        {
            for (final Demand demand : demands)
                if (demand.series.size() < games)
                    return false;
            return true;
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
                    else if (!slots.tryAcquire(largeTree))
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
            try
            {
                if (!slots.acquire(largeTree, StopRequest::requested))
                    throw new SearchStoppedException();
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
                    slots.release(largeTree);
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

    /**
     * v8: settings are compared through shared opponents, never by self-play
     * ({@link SettingComparison}), with a group-sequential test
     * ({@link SequentialDifferenceTest}). Games are played as in v7: thinking
     * time is a CPU-time budget on the search thread ({@link SearchCpuMeter}),
     * and games whose SMT siblings were busy are replayed ({@link CoreLoadMonitor}).
     */
    static String experimentSignature(
        final AgentKind kind,
        final String gameName,
        final Settings settings)
    {
        return experimentSignature("v8-stratified", kind, gameName, settings)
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
            + "|p=" + Float.toHexString(SequentialDifferenceTest.FALSE_POSITIVE_RATE)
            + "|n=" + SequentialDifferenceTest.MAX_GAMES
            + "|alike-from=" + SequentialDifferenceTest.ALIKE_FROM_GAMES
            + "|thinking=" + Double.toHexString(settings.thinkingTime)
            + "|steps=" + settings.maxSteps
            + "|sum=" + Float.toHexString(settings.alphaBetaSum)
            + "|edge-halvings=" + SettingScale.EDGE_HALVINGS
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
