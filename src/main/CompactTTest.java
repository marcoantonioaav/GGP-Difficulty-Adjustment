package main;
import org.apache.commons.math3.stat.descriptive.StatisticalSummaryValues;
import org.apache.commons.math3.stat.inference.TTest;

/**
 * Welch two-sample t-test over compact win/draw/loss sufficient statistics.
 * This is equivalent to feeding the same 0/0.5/1 samples to Commons Math,
 * without keeping boxed Float objects or rebuilding DescriptiveStatistics.
 */
public final class CompactTTest
{
    private CompactTTest() {}

    public static final class Accumulator
    {
        private long n;
        private double sum;
        private double sumSquares;
        private double min = Double.POSITIVE_INFINITY;
        private double max = Double.NEGATIVE_INFINITY;

        public void addOutcome(final byte outcome)
        {
            addValue(toValue(outcome));
        }

        public void addInvertedOutcome(final byte outcome)
        {
            addValue(1.0 - toValue(outcome));
        }

        public void addValue(final double value)
        {
            n++;
            sum += value;
            sumSquares += value * value;
            if (value < min)
                min = value;
            if (value > max)
                max = value;
        }

        public long n()
        {
            return n;
        }

        public double mean()
        {
            return n == 0L ? Double.NaN : sum / n;
        }

        /** Commons Math's summary-based t-test expects the sample variance. */
        public double sampleVariance()
        {
            if (n == 0L)
                return Double.NaN;
            if (n == 1L)
                return 0.0;

            final double numerator = sumSquares - (sum * sum / n);
            // Floating point roundoff can make an exact zero very slightly negative.
            return Math.max(0.0, numerator / (n - 1L));
        }

        public StatisticalSummaryValues toSummary()
        {
            return new StatisticalSummaryValues(
                mean(),
                sampleVariance(),
                n,
                n == 0L ? Double.NaN : max,
                n == 0L ? Double.NaN : min,
                n == 0L ? Double.NaN : sum
            );
        }
    }

    public static float pValue(final Accumulator a, final Accumulator b)
    {
        if (a.n() < 2L || b.n() < 2L)
            return 1.0f;

        final double p = new TTest().tTest(a.toSummary(), b.toSummary());
        return Double.isNaN(p) ? 1.0f : (float) p;
    }

    public static double toValue(final byte outcome)
    {
        if (outcome == ExperimentProgress.WIN)
            return 1.0;
        if (outcome == ExperimentProgress.DRAW)
            return 0.5;
        if (outcome == ExperimentProgress.LOSS)
            return 0.0;
        throw new IllegalArgumentException("Invalid outcome code: " + outcome);
    }
}
