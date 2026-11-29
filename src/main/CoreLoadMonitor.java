package main;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Load on the SMT siblings of the CPUs the games run on. A busy sibling slows
 * the search per CPU-second, which the CPU-time budget (see
 * {@link SearchCpuMeter}) cannot see. Measured on 2026-11-08: a synthetic,
 * memory-heavy sibling load costs 0.6-0.75% of search speed per percentage
 * point (pilots/sibling-load/analyse-sibling-test.py); the machine's REAL background
 * load below 20% costs about 0.3% per point (pooled 95% CI 0.1-0.5%;
 * pilots/sibling-load/analyse-real-sibling-load.py), and clearly more above 20%.
 *
 * <p>Reads the per-CPU load log written by {@code sample-cpu-load.ps1} (one
 * row every 5 s: end time in epoch ms, then the % busy of each logical CPU)
 * and the CPU mask file of the JVM ({@code build/logs/matrix.affinity} or an
 * instance's own). A game's sibling load is the mean load over the game of the
 * BUSIEST sibling (CPU number xor 1) of the masked CPUs, so that with several
 * games a quiet core cannot hide a busy one (user decision 2026-11-29). Before,
 * it was the mean over the siblings: the same thing with a one-CPU mask. The
 * mask at the time of the check is used.</p>
 */
public final class CoreLoadMonitor
{
    /**
     * Highest mean sibling load (percent) for a game to be recorded: about
     * 2.3% of search speed by the real-load measurement above (at most about
     * 3.8% at its upper confidence bound). Chosen by the user on 2026-11-08
     * (3% recorded no game in a day); reported as a limitation.
     */
    public static final double MAX_MEAN_SIBLING_LOAD = 8.0;

    /** Interval of the load log. */
    static final long SAMPLE_MS = 5_000L;

    /** Share of a game's duration that load samples must cover; otherwise the load is unknown. */
    static final double MIN_COVERAGE = 0.8;

    /** Samples older than this are forgotten (longer than any game). */
    private static final long KEEP_MS = 12L * 3_600_000L;

    private final Path loadLog;
    private final Path maskFile;
    private final Deque<double[]> samples = new ArrayDeque<double[]>();   // [epoch ms, load of CPU 0, 1, ...]
    private long readPosition;
    private String partialLine = "";

    public CoreLoadMonitor(final Path loadLog, final Path maskFile)
    {
        this.loadLog = loadLog;
        this.maskFile = maskFile;
    }

    /**
     * Mean load (percent) of the busiest sibling of the masked CPUs from
     * {@code startMillis} to {@code endMillis}, or NaN if it is unknown (no
     * mask, or load samples cover less than {@link #MIN_COVERAGE} of the time).
     */
    public double meanSiblingLoad(final long startMillis, final long endMillis)
    {
        return siblingLoad(startMillis, endMillis).busiestMean();
    }

    /**
     * Sibling load over one stretch of play, kept as sums so the stretches of a
     * game suspended by a graceful stop and resumed later (maybe hours later,
     * after these samples are forgotten) can be combined: {@link LoadParts#plus}.
     */
    public synchronized LoadParts siblingLoad(final long startMillis, final long endMillis)
    {
        refresh();
        final long mask = readMask(maskFile);
        final long duration = Math.max(0L, endMillis - startMillis);
        if (mask == 0L || endMillis <= startMillis)
            return new LoadParts(new double[64], new long[64], 0L, duration);
        final double[] sums = new double[64];
        final long[] counts = new long[64];
        int covering = 0;
        for (final double[] sample : samples)
        {
            // A sample covers the 5 s before its time stamp.
            if (sample[0] <= startMillis || sample[0] - SAMPLE_MS >= endMillis)
                continue;
            covering++;
            for (int cpu = 0; cpu < 64; ++cpu)
            {
                final int sibling = cpu ^ 1;
                if ((mask & (1L << cpu)) != 0 && sibling + 1 < sample.length)
                {
                    sums[sibling] += sample[sibling + 1];
                    counts[sibling]++;
                }
            }
        }
        return new LoadParts(sums, counts, covering * SAMPLE_MS, duration);
    }

    /** Summed sibling-load samples over one or more stretches of play. */
    public static final class LoadParts implements java.io.Serializable
    {
        /** Unchanged on purpose: checkpoints with older saved games must still load. */
        private static final long serialVersionUID = 1L;

        /**
         * Per sibling CPU. Null in a game saved before 2026-11-29 (one sum over all
         * siblings then); such a game is replayed anyway, as its code digest differs.
         */
        private final double[] sums;
        private final long[] counts;
        private final long coveredMillis;
        private final long durationMillis;

        LoadParts(final double[] sums, final long[] counts, final long coveredMillis, final long durationMillis)
        {
            this.sums = sums;
            this.counts = counts;
            this.coveredMillis = coveredMillis;
            this.durationMillis = durationMillis;
        }

        public LoadParts plus(final LoadParts other)
        {
            final long covered = coveredMillis + other.coveredMillis;
            final long played = durationMillis + other.durationMillis;
            if (sums == null || other.sums == null)
                return new LoadParts(null, null, covered, played);
            final double[] totalSums = sums.clone();
            final long[] totalCounts = counts.clone();
            for (int cpu = 0; cpu < totalSums.length; ++cpu)
            {
                totalSums[cpu] += other.sums[cpu];
                totalCounts[cpu] += other.counts[cpu];
            }
            return new LoadParts(totalSums, totalCounts, covered, played);
        }

        /**
         * Mean load (percent) of the busiest sibling, or NaN if unknown: no mask, or the
         * samples cover less than {@link #MIN_COVERAGE} of the time played.
         */
        public double busiestMean()
        {
            if (sums == null || coveredMillis < MIN_COVERAGE * durationMillis)
                return Double.NaN;
            double busiest = Double.NaN;
            for (int cpu = 0; cpu < sums.length; ++cpu)
                if (counts[cpu] > 0 && !(sums[cpu] / counts[cpu] <= busiest))
                    busiest = sums[cpu] / counts[cpu];
            return busiest;
        }
    }

    /** True if a game with this mean sibling load may be recorded. */
    public static boolean quietEnough(final double meanSiblingLoad)
    {
        return meanSiblingLoad <= MAX_MEAN_SIBLING_LOAD;   // false for NaN (unknown)
    }

    /** The hex CPU mask stored in {@code file} (e.g. 0x540), or 0 if it is missing or unreadable. */
    static long readMask(final Path file)
    {
        try
        {
            if (file == null || !Files.exists(file))
                return 0L;
            String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8).trim().replace("﻿", "");
            if (text.startsWith("0x") || text.startsWith("0X"))
                text = text.substring(2);
            return Long.parseUnsignedLong(text, 16);
        }
        catch (final IOException | NumberFormatException e)
        {
            return 0L;
        }
    }

    /** Reads the rows appended to the load log since the last call. */
    private void refresh()
    {
        try
        {
            if (!Files.exists(loadLog))
                return;
            try (RandomAccessFile file = new RandomAccessFile(loadLog.toFile(), "r"))
            {
                if (file.length() < readPosition)   // log replaced: start over
                {
                    readPosition = 0L;
                    partialLine = "";
                    samples.clear();
                }
                file.seek(readPosition);
                final byte[] bytes = new byte[(int) (file.length() - readPosition)];
                file.readFully(bytes);
                readPosition += bytes.length;
                final String text = partialLine + new String(bytes, StandardCharsets.US_ASCII);
                final int lastNewline = text.lastIndexOf('\n');
                partialLine = text.substring(lastNewline + 1);
                for (final String line : text.substring(0, lastNewline + 1).split("\r?\n"))
                    parse(line);
            }
        }
        catch (final IOException e)
        {
            // Unreadable now: games checked meanwhile count as unknown and are replayed.
        }
        if (!samples.isEmpty())
        {
            final double cutoff = samples.peekLast()[0] - KEEP_MS;
            while (samples.peekFirst()[0] < cutoff)
                samples.removeFirst();
        }
    }

    private void parse(final String line)
    {
        if (line.isEmpty() || !Character.isDigit(line.charAt(0)))
            return;   // header or blank
        final String[] fields = line.split(",");
        final double[] sample = new double[fields.length];
        try
        {
            for (int i = 0; i < fields.length; ++i)
                sample[i] = Double.parseDouble(fields[i]);
        }
        catch (final NumberFormatException e)
        {
            return;
        }
        samples.addLast(sample);
    }
}
