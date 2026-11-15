package main;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;

/**
 * Compact, serializable experiment state.
 *
 * <p>Only durable experiment data is stored here. Ludii Game, Context, Trial,
 * AI, search trees, transposition tables, etc. are intentionally excluded.</p>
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
    private java.util.ArrayList<Integer> gameLengths;
    /**
     * Mean search effort per searched move of every game, in play order
     * (MCTS iterations or alpha-beta depth). Null in older checkpoints.
     */
    private java.util.ArrayList<Float> gameSearchEffort;
    /** Number of recorded games drawn by an official draw rule missing from Ludii. */
    private long noProgressDraws;
    private boolean searchComplete;
    private final ArrayList<BetaConfig> finalConfigurations = new ArrayList<BetaConfig>();

    public ExperimentProgress(final String experimentSignature)
    {
        if (experimentSignature == null || experimentSignature.trim().isEmpty())
            throw new IllegalArgumentException("experimentSignature cannot be blank");
        this.experimentSignature = experimentSignature;
    }

    /**
     * Copy of every stored game outcome under a new signature, with the search
     * marked incomplete, so the control flow can be replayed under new rules.
     */
    public static ExperimentProgress reuseOutcomes(final String newSignature, final ExperimentProgress source)
    {
        final ExperimentProgress copy = new ExperimentProgress(newSignature);
        for (final java.util.Map.Entry<String, OutcomeSeries> entry : source.outcomesByKey.entrySet())
        {
            final OutcomeSeries series = copy.getOrCreate(entry.getKey());
            for (int i = 0; i < entry.getValue().size(); ++i)
                series.add(entry.getValue().get(i));
        }
        copy.completedGames = source.completedGames;
        return copy;
    }

    public String experimentSignature()
    {
        return experimentSignature;
    }

    public long completedGames()
    {
        return completedGames;
    }

    public boolean searchComplete()
    {
        return searchComplete;
    }

    public List<BetaConfig> finalConfigurations()
    {
        return new ArrayList<BetaConfig>(finalConfigurations);
    }

    public void markSearchComplete(final List<BetaConfig> configs)
    {
        finalConfigurations.clear();
        finalConfigurations.addAll(configs);
        searchComplete = true;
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
    public java.util.Set<String> keys()
    {
        return java.util.Collections.unmodifiableSet(outcomesByKey.keySet());
    }

    public OutcomeSeries get(final String key)
    {
        return outcomesByKey.get(key);
    }

    /** Records one game, including its length and whether the step cap cut it short. */
    public void appendOutcome(
        final String key, final byte outcome, final int steps, final boolean cut,
        final boolean noProgressDraw, final float meanEffort)
    {
        appendOutcome(key, outcome);
        if (noProgressDraw)
            noProgressDraws++;
        if (gameLengths == null)
            gameLengths = new java.util.ArrayList<Integer>();
        gameLengths.add(Integer.valueOf(cut ? -steps : steps));
        if (gameSearchEffort == null)
            gameSearchEffort = new java.util.ArrayList<Float>();
        gameSearchEffort.add(Float.valueOf(meanEffort));
    }

    /** Recorded games drawn by an official draw rule missing from Ludii. */
    public long noProgressDraws()
    {
        return noProgressDraws;
    }

    /** Mean search effort per searched move of every recorded game, in play order. */
    public List<Float> gameSearchEffort()
    {
        return gameSearchEffort == null
            ? java.util.Collections.<Float>emptyList()
            : java.util.Collections.unmodifiableList(gameSearchEffort);
    }

    /** Game lengths in play order; negative = cut at the step cap. Empty if never recorded. */
    public List<Integer> gameLengths()
    {
        return gameLengths == null
            ? java.util.Collections.<Integer>emptyList()
            : java.util.Collections.unmodifiableList(gameLengths);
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
