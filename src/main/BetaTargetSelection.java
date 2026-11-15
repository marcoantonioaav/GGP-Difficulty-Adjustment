package main;
import org.apache.commons.math3.distribution.BetaDistribution;

/**
 * The move-selection rule shared by {@link BetaStochasticSelection} (UCT) and
 * {@link BetaStochasticMinimax}: draw a target move quality from
 * Beta(alpha, beta) and play the move whose quality (in [0, 1]) is closest to it.
 */
final class BetaTargetSelection
{
    private BetaTargetSelection() {}

    /**
     * Rescales the qualities in place so the worst is 0 and the best 1. Does
     * nothing for fewer than two moves or when all qualities are equal.
     */
    static void minMaxNormalize(final float[] qualities)
    {
        if (qualities.length <= 1)
            return;

        float min = Float.POSITIVE_INFINITY;
        float max = Float.NEGATIVE_INFINITY;
        for (final float quality : qualities)
        {
            if (quality < min)
                min = quality;
            if (quality > max)
                max = quality;
        }

        if (min != max && min != Float.POSITIVE_INFINITY && max != Float.NEGATIVE_INFINITY)
            for (int i = 0; i < qualities.length; ++i)
                qualities[i] = (qualities[i] - min) / (max - min);
    }

    /** A target move quality drawn from Beta(alpha, beta). */
    static float sampleTargetQuality(final float alpha, final float beta)
    {
        final BetaDistribution betaDist = new BetaDistribution(alpha, beta);
        return (float) betaDist.inverseCumulativeProbability(Math.random());
    }

    /**
     * Index of the quality closest to {@code target}, the first one on ties;
     * -1 if there are none.
     */
    static int closestTo(final float[] qualities, final float target)
    {
        int selected = -1;
        float selectedDifference = Float.POSITIVE_INFINITY;
        for (int i = 0; i < qualities.length; ++i)
        {
            final float difference = Math.abs(qualities[i] - target);
            if (difference < selectedDifference)
            {
                selected = i;
                selectedDifference = difference;
            }
        }
        return selected;
    }
}
