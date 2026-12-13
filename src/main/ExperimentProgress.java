package main;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Set;

/**
 * Compact, serializable experiment state.
 *
 * <p>Only durable experiment data is stored here. Ludii Game, Context, Trial,
 * AI, search trees, transposition tables, etc. are intentionally excluded.</p>
 *
 * <p>Checkpoints are Java-serialized: renaming or retyping a field silently
 * drops its value from existing checkpoints.</p>
 */
public final class ExperimentProgress implements Serializable
{
    private static final long serialVersionUID = 2L;

    public static final byte LOSS = 0;
    public static final byte DRAW = 1;
    public static final byte WIN = 2;

    private final String experimentSignature;
    private final HashMap<String, OutcomeSeries> outcomesByKey = new HashMap<String, OutcomeSeries>();
    private long completedGames;
    /**
     * Length of every game played since lengths were recorded, in play order:
     * steps, negated when the max-steps cap ended the game. Null in
     * checkpoints written before this field existed.
     */
    private ArrayList<Integer> gameLengths;
    /**
     * Mean search effort per searched move of every game, in play order
     * (MCTS iterations or alpha-beta depth). Null in older checkpoints.
     */
    private ArrayList<Float> gameSearchEffort;
    /**
     * Number of recorded games drawn by an official draw rule missing from Ludii
     * (named after the earlier no-progress rule; kept for checkpoint compatibility).
     */
    private long noProgressDraws;
    /**
     * Games played but not recorded because a search was starved of CPU (see
     * {@link SearchEffortReporting#lastSearchStarved()}); added 2026-11-08,
     * so 0 when loaded from older checkpoints.
     */
    private long starvedGames;
    /**
     * Games played but not recorded because their SMT siblings were busy (see
     * {@link CoreLoadMonitor}); added 2026-11-08 (v7).
     */
    private long busySiblingGames;
    /** Mean SMT-sibling load (percent) of every recorded game, in play order (v7). */
    private ArrayList<Float> gameSiblingLoad;
    /**
     * Minimax games suspended by a graceful stop ({@link StopRequest}), resumed
     * when the search next starts the same series; added 2026-11-14, null before.
     */
    private ArrayList<SuspendedGame> suspendedGames;
    /** UCT games dropped by a graceful stop (replayed; their tree cannot be saved); added 2026-11-14. */
    private long stoppedGames;
    /** Splitting rounds the search finished with; -1 while it has not finished. */
    private int completedRounds = -1;
    private final ArrayList<BetaConfig> finalConfigurations = new ArrayList<BetaConfig>();

    public ExperimentProgress(final String experimentSignature)
    {
        if (experimentSignature == null || experimentSignature.trim().isEmpty())
            throw new IllegalArgumentException("experimentSignature cannot be blank");
        this.experimentSignature = experimentSignature;
    }

    public String experimentSignature()
    {
        return experimentSignature;
    }

    public long completedGames()
    {
        return completedGames;
    }

    /** True if the search finished with at least this many splitting rounds. */
    public boolean searchComplete(final int splittingRounds)
    {
        return completedRounds >= splittingRounds;
    }

    public List<BetaConfig> finalConfigurations()
    {
        return new ArrayList<BetaConfig>(finalConfigurations);
    }

    public void markSearchComplete(final List<BetaConfig> configs, final int splittingRounds)
    {
        finalConfigurations.clear();
        finalConfigurations.addAll(configs);
        completedRounds = splittingRounds;
    }

    public OutcomeSeries getOrCreate(final String key)
    {
        OutcomeSeries series = outcomesByKey.get(key);
        if (series == null)
        {
            series = new OutcomeSeries();
            outcomesByKey.put(key, series);
        }
        return series;
    }

    /** Every outcome-series key, in no particular order. */
    public Set<String> keys()
    {
        return Collections.unmodifiableSet(outcomesByKey.keySet());
    }

    public OutcomeSeries get(final String key)
    {
        return outcomesByKey.get(key);
    }

    /**
     * Records one game, including its length, whether the step cap cut it short,
     * whether an official draw rule ended it, and its SMT-sibling load.
     */
    public void appendOutcome(
        final String key, final byte outcome, final int steps, final boolean cut,
        final boolean officialRuleDraw, final float meanEffort, final float siblingLoad)
    {
        appendOutcome(key, outcome);
        if (officialRuleDraw)
            noProgressDraws++;
        if (gameLengths == null)
            gameLengths = new ArrayList<Integer>();
        gameLengths.add(Integer.valueOf(cut ? -steps : steps));
        if (gameSearchEffort == null)
            gameSearchEffort = new ArrayList<Float>();
        gameSearchEffort.add(Float.valueOf(meanEffort));
        if (gameSiblingLoad == null)
            gameSiblingLoad = new ArrayList<Float>();
        gameSiblingLoad.add(Float.valueOf(siblingLoad));
    }

    /** Recorded games drawn by an official draw rule missing from Ludii. */
    public long officialRuleDraws()
    {
        return noProgressDraws;
    }

    /** Games discarded (and replayed) because a search was starved of CPU. */
    public long starvedGames()
    {
        return starvedGames;
    }

    public void countStarvedGame()
    {
        starvedGames++;
    }

    /** Games discarded (and replayed) because their SMT siblings were busy. */
    public long busySiblingGames()
    {
        return busySiblingGames;
    }

    public void countBusySiblingGame()
    {
        busySiblingGames++;
    }

    /** Games dropped (and replayed) because a graceful stop interrupted them. */
    public long stoppedGames()
    {
        return stoppedGames;
    }

    public void countStoppedGame()
    {
        stoppedGames++;
    }

    /** Suspended games waiting to be resumed, oldest first. */
    public List<SuspendedGame> suspendedGames()
    {
        return suspendedGames == null
            ? Collections.<SuspendedGame>emptyList()
            : Collections.unmodifiableList(new ArrayList<SuspendedGame>(suspendedGames));
    }

    /** Saves a suspended game; {@code replaced} (the one it continued, or null) is removed. */
    public void putSuspendedGame(final SuspendedGame game, final SuspendedGame replaced)
    {
        removeSuspendedGame(replaced);
        if (suspendedGames == null)
            suspendedGames = new ArrayList<SuspendedGame>();
        suspendedGames.add(game);
    }

    /** Removes a suspended game (by identity) once it has been resumed and ended; null is ignored. */
    public void removeSuspendedGame(final SuspendedGame game)
    {
        if (game == null || suspendedGames == null)
            return;
        suspendedGames.removeIf(saved -> saved == game);
    }

    /** Mean SMT-sibling load (percent) of every recorded game, in play order; empty before v7. */
    public List<Float> gameSiblingLoad()
    {
        return gameSiblingLoad == null
            ? Collections.<Float>emptyList()
            : Collections.unmodifiableList(gameSiblingLoad);
    }

    /** Mean search effort per searched move of every recorded game, in play order. */
    public List<Float> gameSearchEffort()
    {
        return gameSearchEffort == null
            ? Collections.<Float>emptyList()
            : Collections.unmodifiableList(gameSearchEffort);
    }

    /** Game lengths in play order; negative = cut at the step cap. Empty if never recorded. */
    public List<Integer> gameLengths()
    {
        return gameLengths == null
            ? Collections.<Integer>emptyList()
            : Collections.unmodifiableList(gameLengths);
    }

    public void appendOutcome(final String key, final byte outcome)
    {
        validateOutcome(outcome);
        getOrCreate(key).add(outcome);
        completedGames++;
    }

    private static void validateOutcome(final byte outcome)
    {
        if (outcome != LOSS && outcome != DRAW && outcome != WIN)
            throw new IllegalArgumentException("Invalid outcome code: " + outcome);
    }

    /** One byte per game, preserving exact order for resumable prefix tests. */
    public static final class OutcomeSeries implements Serializable
    {
        private static final long serialVersionUID = 1L;

        private byte[] data = new byte[16];
        private int size;

        public int size()
        {
            return size;
        }

        public byte get(final int index)
        {
            if (index < 0 || index >= size)
                throw new IndexOutOfBoundsException("index=" + index + ", size=" + size);
            return data[index];
        }

        public void add(final byte value)
        {
            validateOutcome(value);
            if (size == data.length)
                data = Arrays.copyOf(data, data.length * 2);
            data[size++] = value;
        }

        public byte[] toArray()
        {
            return Arrays.copyOf(data, size);
        }
    }
}
