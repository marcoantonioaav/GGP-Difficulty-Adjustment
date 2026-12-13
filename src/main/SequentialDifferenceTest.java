package main;

/**
 * Group-sequential tests that two settings differ. They look after every
 * {@value #LOOK_EVERY} games per pairing, up to {@value #MAX_GAMES}, with a
 * threshold that is strict at the early looks and loosens as games accumulate
 * (Wang-Tsiatis boundary, Delta = 0.25): the statistic is weighted by
 * sqrt(games / {@value #MAX_GAMES}) and compared with one constant.
 *
 * <p>From game {@value #ALIKE_FROM_GAMES} on, a comparison also stops, as not different, when the
 * two settings look clearly alike: its weighted statistic is at most a small
 * constant times games / {@value #MAX_GAMES}. That can only lower the false positives; it costs a few
 * points of power at most.</p>
 *
 * <p>The constants keep the false positives over all looks of one comparison
 * at or below 5% for every draw rate and first-move advantage simulated by
 * {@code pilots/comparison-test/calibrate.py}. They hold only for this number
 * of games and looks: recalibrate them when either changes.</p>
 */
public final class SequentialDifferenceTest
{
    public static final int MAX_GAMES = 50;
    public static final int LOOK_EVERY = 2;
    /** False positives per comparison the constants below are calibrated for. */
    public static final float FALSE_POSITIVE_RATE = 0.05f;

    static final double CRITICAL_MIX = 7.4;
    static final double CRITICAL_HEAD_TO_HEAD = 5.2;

    /** First look at which a comparison may stop because the settings look alike. */
    public static final int ALIKE_FROM_GAMES = 20;
    static final double ALIKE_MIX = 1.0;
    static final double ALIKE_HEAD_TO_HEAD = 0.5;

    private SequentialDifferenceTest() {}

    /**
     * Two settings that played the same number of games against a shared
     * opponent: do their win/draw/loss mixes differ? Pearson's chi-squared, so
     * a setting that always draws differs from one that wins half and loses
     * half, although both score 0.5.
     */
    public static boolean mixesDiffer(final OutcomeTally a, final OutcomeTally b)
    {
        return reaches(mixStatistic(a, b), CRITICAL_MIX);
    }

    /**
     * Two settings that played each other: equal settings win equally often
     * (seats are balanced), so a setting differs when its wins and losses are
     * unbalanced. Draws say nothing either way.
     */
    public static boolean headToHeadDiffers(final OutcomeTally a)
    {
        return reaches(headToHeadStatistic(a), CRITICAL_HEAD_TO_HEAD);
    }

    /** For the test of {@link #mixesDiffer}: is it pointless to play on, or are the games used up? */
    public static boolean mixesAlike(final OutcomeTally a, final OutcomeTally b)
    {
        return isAlike(mixStatistic(a, b), ALIKE_MIX, a.games());
    }

    /** For the test of {@link #headToHeadDiffers}: is it pointless to play on, or are the games used up? */
    public static boolean headToHeadAlike(final OutcomeTally a)
    {
        return isAlike(headToHeadStatistic(a), ALIKE_HEAD_TO_HEAD, a.games());
    }

    /** Meant for a statistic that does not reach its critical value. */
    private static boolean isAlike(final double statistic, final double limit, final int games)
    {
        return games >= MAX_GAMES
            || games >= ALIKE_FROM_GAMES && statistic <= limit * games / MAX_GAMES + 1e-4;
    }

    /** Weighted chi-squared of two equally large samples: the sum of (x - y)^2 / (x + y). */
    static double mixStatistic(final OutcomeTally a, final OutcomeTally b)
    {
        if (a.games() != b.games())
            throw new IllegalArgumentException("Both settings need the same number of games: " + a + " and " + b);
        return weight(a.games()) * (imbalance(a.wins(), b.wins())
            + imbalance(a.draws(), b.draws())
            + imbalance(a.losses(), b.losses()));
    }

    static double headToHeadStatistic(final OutcomeTally a)
    {
        return weight(a.games()) * imbalance(a.wins(), a.losses());
    }

    private static double weight(final int games)
    {
        if (games > MAX_GAMES)
            throw new IllegalArgumentException("Calibrated for at most " + MAX_GAMES + " games, got " + games);
        return Math.sqrt((double) games / MAX_GAMES);
    }

    private static double imbalance(final int x, final int y)
    {
        final double difference = x - y;
        return x + y == 0 ? 0.0 : difference * difference / (x + y);
    }

    /** The tolerance matches the calibration's, so a statistic equal to the constant counts in both. */
    private static boolean reaches(final double statistic, final double critical)
    {
        return statistic >= critical - 1e-4;
    }
}
