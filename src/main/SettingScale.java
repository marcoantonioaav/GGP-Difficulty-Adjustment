package main;

/**
 * The scale of Beta(alpha, beta) settings with a fixed sum: the three every
 * search starts from, and halving between two settings.
 */
public final class SettingScale
{
    private final float sum;
    private final BetaConfig strongest;
    private final BetaConfig center;
    private final BetaConfig weakest;

    /**
     * @param halvings halvings of the upper half that lead to the strongest
     *     setting: five give 984.375 of a sum of 1000 (beta must stay above 0)
     */
    public SettingScale(final float sum, final int halvings)
    {
        final float edge = sum / 2.0f / (1 << halvings);
        this.sum = sum;
        this.strongest = new BetaConfig(sum - edge, edge);
        this.center = new BetaConfig(sum / 2.0f, sum / 2.0f);
        this.weakest = new BetaConfig(edge, sum - edge);
    }

    /** Aims for the best move. */
    public BetaConfig strongest()
    {
        return strongest;
    }

    /** Aims for a draw. */
    public BetaConfig center()
    {
        return center;
    }

    /** Aims to lose. */
    public BetaConfig weakest()
    {
        return weakest;
    }

    /**
     * The setting halfway between two others. The extremes count as the ends of
     * the scale, so the one between 984.375 and 500 is 750, not 742.2; never
     * one of the two.
     */
    public BetaConfig halfway(final BetaConfig a, final BetaConfig b)
    {
        if (a.equals(b))
            throw new IllegalArgumentException("Nothing lies between a setting and itself: " + a);
        final float nominal = (position(a) + position(b)) / 2.0f;
        final float alpha = nominal == a.alpha() || nominal == b.alpha() ? (a.alpha() + b.alpha()) / 2.0f : nominal;
        return new BetaConfig(alpha, sum - alpha);
    }

    private float position(final BetaConfig config)
    {
        if (config.equals(strongest))
            return sum;
        return config.equals(weakest) ? 0.0f : config.alpha();
    }
}
