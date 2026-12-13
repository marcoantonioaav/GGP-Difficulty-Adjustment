package main;

/**
 * Wins, draws and losses of one setting against one opponent, from the
 * setting's perspective, kept apart for the games it started and those it did not.
 */
public final class OutcomeTally
{
    /** Results of the games with one starting side. */
    public static final class Side
    {
        private int wins;
        private int draws;
        private int losses;

        public int wins()
        {
            return wins;
        }

        public int draws()
        {
            return draws;
        }

        public int losses()
        {
            return losses;
        }

        public int games()
        {
            return wins + draws + losses;
        }

        @Override
        public String toString()
        {
            return wins + "/" + draws + "/" + losses;
        }
    }

    private final Side started = new Side();
    private final Side followed = new Side();

    /** Adds a game whose outcome is stored from the starter's perspective. */
    public void add(final byte starterOutcome, final boolean settingStarted)
    {
        final Side side = settingStarted ? started : followed;
        if (starterOutcome == ExperimentProgress.DRAW)
            side.draws++;
        else if (starterOutcome != ExperimentProgress.WIN && starterOutcome != ExperimentProgress.LOSS)
            throw new IllegalArgumentException("Invalid outcome code: " + starterOutcome);
        else if ((starterOutcome == ExperimentProgress.WIN) == settingStarted)
            side.wins++;
        else
            side.losses++;
    }

    /** The games this setting started. */
    public Side started()
    {
        return started;
    }

    /** The games its opponent started. */
    public Side followed()
    {
        return followed;
    }

    public int games()
    {
        return started.games() + followed.games();
    }

    @Override
    public String toString()
    {
        return started + " starting, " + followed + " following";
    }
}
