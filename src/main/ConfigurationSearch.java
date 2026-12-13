package main;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;

/**
 * Finds the settings that play differently. It starts from the strongest
 * (984/16), the one aiming for a draw (500/500) and the one aiming to lose
 * (16/984), then tries the setting halfway between neighbours that differ. A
 * new setting is kept if it differs from both neighbours, and the two intervals
 * it creates are halved in the next round. Between equivalent settings nothing is
 * tried. More rounds only add comparisons: those of earlier rounds stay the same.
 *
 * <p>If both extremes are equivalent to 500/500, they play each other; if they
 * are equivalent too, a single setting is reported: any would do.</p>
 *
 * <p>Which settings to try is decided here, whether two differ by the
 * {@link Comparison}.</p>
 */
public final class ConfigurationSearch
{
    /** Decides whether two settings play differently. */
    public interface Comparison
    {
        /** Through a shared opponent: the two settings do not play each other. */
        boolean differ(BetaConfig a, BetaConfig b) throws IOException;

        /** By playing each other; only for two settings neither of which aims for a draw. */
        boolean differHeadToHead(BetaConfig a, BetaConfig b) throws IOException;
    }

    /** Two neighbouring settings known to differ. */
    private static final class Interval
    {
        final BetaConfig lower;
        final BetaConfig upper;

        Interval(final BetaConfig lower, final BetaConfig upper)
        {
            this.lower = lower;
            this.upper = upper;
        }
    }

    private final SettingScale scale;
    private final int splittingRounds;
    private final Comparison comparison;
    private final Consumer<String> log;

    public ConfigurationSearch(
        final SettingScale scale, final int splittingRounds, final Comparison comparison, final Consumer<String> log)
    {
        this.scale = scale;
        this.splittingRounds = splittingRounds;
        this.comparison = comparison;
        this.log = log;
    }

    /** Runs the search and returns the settings that play differently, weakest first. */
    public List<BetaConfig> run() throws IOException
    {
        final boolean strongestDiffers = comparison.differ(scale.strongest(), scale.center());
        final boolean weakestDiffers = comparison.differ(scale.weakest(), scale.center());
        if (!strongestDiffers && !weakestDiffers)
            return extremesOnly();

        final List<BetaConfig> found = new ArrayList<BetaConfig>();
        List<Interval> open = new ArrayList<Interval>();
        found.add(scale.center());
        if (strongestDiffers)
        {
            found.add(scale.strongest());
            open.add(new Interval(scale.center(), scale.strongest()));
        }
        if (weakestDiffers)
        {
            found.add(scale.weakest());
            open.add(new Interval(scale.weakest(), scale.center()));
        }
        for (int round = 0; round < splittingRounds && !open.isEmpty(); ++round)
            open = halve(open, found);
        found.sort(Comparator.comparingDouble(BetaConfig::alpha));
        return found;
    }

    /** Both extremes match 500/500: they differ from each other, or every setting is equivalent. */
    private List<BetaConfig> extremesOnly() throws IOException
    {
        final List<BetaConfig> found = new ArrayList<BetaConfig>();
        if (comparison.differHeadToHead(scale.strongest(), scale.weakest()))
            found.add(scale.weakest());
        else
            log.accept("Every setting is equivalent; one is reported.");
        found.add(scale.strongest());
        return found;
    }

    /** Tries the setting halfway through each interval; returns the intervals the new settings create. */
    private List<Interval> halve(final List<Interval> open, final List<BetaConfig> found) throws IOException
    {
        final List<Interval> next = new ArrayList<Interval>();
        for (final Interval interval : open)
        {
            final BetaConfig candidate = scale.halfway(interval.lower, interval.upper);
            log.accept("Trying " + candidate + ", halfway between " + interval.lower + " and " + interval.upper + ".");
            if (comparison.differ(candidate, interval.upper) && comparison.differ(candidate, interval.lower))
            {
                found.add(candidate);
                next.add(new Interval(candidate, interval.upper));
                next.add(new Interval(interval.lower, candidate));
            }
        }
        return next;
    }
}
