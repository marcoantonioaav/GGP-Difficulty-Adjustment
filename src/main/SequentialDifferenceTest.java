package main;

/**
 * Group-sequential tests that two settings differ. They look after every
 * {@value #LOOK_EVERY} games per pairing, up to {@value #MAX_GAMES}, with a
 * threshold that is strict at the early looks and loosens as games accumulate
 * (Wang-Tsiatis boundary, Delta = 0.25): the statistic is weighted by
 * sqrt(games / {@value #MAX_GAMES}) and compared with one constant.
 *
 * <p>Who starts matters in many games, so results are compared within each
 * starting side and then combined (stratified tests of the
 * Cochran-Mantel-Haenszel family).</p>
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
    public static final int MAX_GAMES = 40;
    public static final int LOOK_EVERY = 2;
    /** False positives per comparison the constants below are calibrated for. */
    public static final float FALSE_POSITIVE_RATE = 0.05f;

    static final double CRITICAL_MIX = 7.2;
    static final double CRITICAL_HEAD_TO_HEAD = 5.2;

    /** First look at which a comparison may stop because the settings look alike. */
    public static final int ALIKE_FROM_GAMES = 20;
    static final double ALIKE_MIX = 1.0;
    static final double ALIKE_HEAD_TO_HEAD = 0.5;

    private static final double TOLERANCE = 1e-4;

    private SequentialDifferenceTest() {}

    /**
     * Two settings that played the same number of games against a shared
     * opponent: do their win/draw/loss mixes differ? A setting that always draws
     * differs from one that wins half and loses half, although both score 0.5.
     */
    public static boolean mixesDiffer(final OutcomeTally a, final OutcomeTally b)
    {
        return reaches(mixStatistic(a, b), CRITICAL_MIX);
    }

    /**
     * Two settings that played each other: if they are equal, the side that starts
     * scores the same whichever of them it is.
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
            || games >= ALIKE_FROM_GAMES && statistic <= limit * games / MAX_GAMES + TOLERANCE;
    }

    /**
     * Weighted generalized Cochran-Mantel-Haenszel statistic (general
     * association) of two 2 x 3 tables, one per starting side: the differences in
     * wins and losses are added over the sides and measured against their
     * hypergeometric covariance (draws follow from the other two).
     */
    public static double mixStatistic(final OutcomeTally a, final OutcomeTally b)
    {
        if (a.started().games() != b.started().games() || a.followed().games() != b.followed().games())
            throw new IllegalArgumentException("Both settings need the same number of games per side: " + a + " and " + b);
        double win = 0.0;
        double loss = 0.0;
        double winVariance = 0.0;
        double lossVariance = 0.0;
        double covariance = 0.0;
        for (final OutcomeTally.Side[] side : new OutcomeTally.Side[][] {
            { a.started(), b.started() }, { a.followed(), b.followed() } })
        {
            final int games = 2 * side[0].games();
            if (games < 2)
                continue;
            final double wins = side[0].wins() + side[1].wins();
            final double losses = side[0].losses() + side[1].losses();
            final double scale = 1.0 / (4.0 * (games - 1));
            win += (side[0].wins() - side[1].wins()) / 2.0;
            loss += (side[0].losses() - side[1].losses()) / 2.0;
            winVariance += scale * wins * (games - wins);
            lossVariance += scale * losses * (games - losses);
            covariance -= scale * wins * losses;
        }
        return weight(a.games()) * quadraticForm(win, loss, winVariance, lossVariance, covariance);
    }

    /** x' V^-1 x for the two-dimensional x = (win, loss); if V is singular, one dimension holds everything. */
    private static double quadraticForm(
        final double win, final double loss, final double winVariance, final double lossVariance, final double covariance)
    {
        final double determinant = winVariance * lossVariance - covariance * covariance;
        if (determinant > TOLERANCE)
            return (win * win * lossVariance + loss * loss * winVariance - 2.0 * win * loss * covariance) / determinant;
        if (Math.max(winVariance, lossVariance) <= 1e-6)
            return 0.0;   // every game of a side ended alike: nothing to compare
        return winVariance >= lossVariance ? win * win / winVariance : loss * loss / lossVariance;
    }

    /**
     * Weighted Mantel mean score statistic: the starter's score (win 1, draw 0,
     * loss -1) in the games this setting started against that in the games its
     * opponent started.
     */
    public static double headToHeadStatistic(final OutcomeTally a)
    {
        if (a.started().games() != a.followed().games())
            throw new IllegalArgumentException("Both settings need to start the same number of games: " + a);
        final int own = a.started().wins() - a.started().losses();
        final int opponent = a.followed().losses() - a.followed().wins();
        final double games = a.games();
        final double decided = games - a.started().draws() - a.followed().draws();
        final double spread = games * decided - (double) (own + opponent) * (own + opponent);
        final double difference = own - opponent;
        return spread < 0.5 ? 0.0 : weight(a.games()) * difference * difference * (games - 1.0) / spread;
    }

    private static double weight(final int games)
    {
        if (games > MAX_GAMES)
            throw new IllegalArgumentException("Calibrated for at most " + MAX_GAMES + " games, got " + games);
        return Math.sqrt((double) games / MAX_GAMES);
    }

    /** The tolerance matches the calibration's, so a statistic equal to the constant counts in both. */
    private static boolean reaches(final double statistic, final double critical)
    {
        return statistic >= critical - TOLERANCE;
    }
}
