package main;
import java.util.ArrayList;
import java.util.List;

import org.apache.commons.math3.stat.descriptive.DescriptiveStatistics;
import org.apache.commons.math3.stat.inference.TTest;

/**
 * Verifies that CompactTTest produces the same Welch p-value as the original
 * Distribution implementation for representative 0/0.5/1 samples.
 */
public final class CompactTTestEquivalenceSelfTest
{
    private CompactTTestEquivalenceSelfTest() {}

    public static void main(final String[] args)
    {
        final byte[] a = {
            ExperimentProgress.WIN, ExperimentProgress.WIN, ExperimentProgress.DRAW,
            ExperimentProgress.LOSS, ExperimentProgress.WIN, ExperimentProgress.DRAW,
            ExperimentProgress.WIN, ExperimentProgress.LOSS
        };
        final byte[] b = {
            ExperimentProgress.LOSS, ExperimentProgress.DRAW, ExperimentProgress.LOSS,
            ExperimentProgress.WIN, ExperimentProgress.DRAW, ExperimentProgress.LOSS,
            ExperimentProgress.DRAW, ExperimentProgress.WIN
        };

        final CompactTTest.Accumulator compactA = new CompactTTest.Accumulator();
        final CompactTTest.Accumulator compactB = new CompactTTest.Accumulator();
        final DescriptiveStatistics rawA = new DescriptiveStatistics();
        final DescriptiveStatistics rawB = new DescriptiveStatistics();

        for (final byte x : a)
        {
            compactA.addOutcome(x);
            rawA.addValue(CompactTTest.toValue(x));
        }
        for (final byte x : b)
        {
            compactB.addOutcome(x);
            rawB.addValue(CompactTTest.toValue(x));
        }

        final double expected = new TTest().tTest(rawA, rawB);
        final double actual = CompactTTest.pValue(compactA, compactB);

        if (Math.abs(expected - actual) > 1e-6)
            throw new AssertionError("p-value mismatch: expected=" + expected + ", actual=" + actual);

        System.out.println("PASS: compact summary t-test matches raw-sample Welch t-test.");
    }
}
