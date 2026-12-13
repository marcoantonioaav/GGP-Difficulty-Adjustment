package main;

/** Wins, draws and losses of one setting against one opponent, from the setting's perspective. */
public final class OutcomeTally
{
    private int wins;
    private int draws;
    private int losses;

    /** Adds a game whose outcome is stored from the starter's perspective. */
    public void add(final byte starterOutcome, final boolean settingStarted)
    {
        if (starterOutcome == ExperimentProgress.DRAW)
            draws++;
        else if (starterOutcome == ExperimentProgress.WIN)
            count(settingStarted);
        else if (starterOutcome == ExperimentProgress.LOSS)
            count(!settingStarted);
        else
            throw new IllegalArgumentException("Invalid outcome code: " + starterOutcome);
    }

    private void count(final boolean settingWon)
    {
        if (settingWon)
            wins++;
        else
            losses++;
    }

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
