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
    private boolean searchComplete;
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

    public OutcomeSeries get(final String key)
    {
        return outcomesByKey.get(key);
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
