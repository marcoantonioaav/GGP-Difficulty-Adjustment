package main;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Decides whether two settings play differently.
 *
 * <p>Playing them against each other can hide a difference: where perfect play
 * is a draw, a setting that aims for a draw (500/500) holds the strongest one to
 * a draw. So both play the same opponent instead, the setting halfway between
 * them, and their win/draw/loss mixes are compared. The two never meet, and no
 * setting ever plays itself.</p>
 */
public final class SettingComparison implements ConfigurationSearch.Comparison
{
    /** Plays and stores games; the comparison only reads their outcomes. */
    public interface GameSource
    {
        /** Returns once {@code games} games of every pairing are recorded, half started by each side. */
        void playUntil(List<Pairing> pairings, int games) throws IOException;

        /** Outcome, from the starter's perspective, of the pairing's index-th game started by that side. */
        byte outcome(Pairing pairing, boolean higherStarts, int index);
    }

    private final SettingScale scale;
    private final GameSource games;
    private final Consumer<String> log;

    public SettingComparison(final SettingScale scale, final GameSource games, final Consumer<String> log)
    {
        this.scale = scale;
        this.games = games;
        this.log = log;
    }

    @Override
    public boolean differ(final BetaConfig a, final BetaConfig b) throws IOException
    {
        final BetaConfig opponent = scale.halfway(a, b);
        log.accept("Comparing " + a + " and " + b + " through the shared opponent " + opponent + ".");
        final List<Pairing> pairings = Arrays.asList(Pairing.of(a, opponent), Pairing.of(b, opponent));
        final OutcomeTally tallyA = new OutcomeTally();
        final OutcomeTally tallyB = new OutcomeTally();
        boolean different;
        do
        {
            games.playUntil(pairings, tallyA.games() + SequentialDifferenceTest.LOOK_EVERY);
            addNextLook(tallyA, pairings.get(0), a);
            addNextLook(tallyB, pairings.get(1), b);
            different = SequentialDifferenceTest.mixesDiffer(tallyA, tallyB);
        }
        while (!different && !SequentialDifferenceTest.mixesAlike(tallyA, tallyB));
        logDecision(different, a, b, tallyA + " and " + tallyB, SequentialDifferenceTest.mixStatistic(tallyA, tallyB));
        return different;
    }

    @Override
    public boolean differHeadToHead(final BetaConfig a, final BetaConfig b) throws IOException
    {
        log.accept("Comparing " + a + " and " + b + " head to head.");
        final Pairing pairing = Pairing.of(a, b);
        final OutcomeTally tally = new OutcomeTally();
        boolean different;
        do
        {
            games.playUntil(Collections.singletonList(pairing), tally.games() + SequentialDifferenceTest.LOOK_EVERY);
            addNextLook(tally, pairing, a);
            different = SequentialDifferenceTest.headToHeadDiffers(tally);
        }
        while (!different && !SequentialDifferenceTest.headToHeadAlike(tally));
        logDecision(different, a, b, tally.toString(), SequentialDifferenceTest.headToHeadStatistic(tally));
        return different;
    }

    /** Adds the pairing's games of the next look, as seen by {@code setting}; each side starts half of them. */
    private void addNextLook(final OutcomeTally tally, final Pairing pairing, final BetaConfig setting)
    {
        final boolean isHigher = setting.equals(pairing.higher());
        final int first = tally.games() / 2;
        for (int i = first; i < first + SequentialDifferenceTest.LOOK_EVERY / 2; ++i)
        {
            tally.add(games.outcome(pairing, true, i), isHigher);
            tally.add(games.outcome(pairing, false, i), !isHigher);
        }
    }

    private void logDecision(
        final boolean different, final BetaConfig a, final BetaConfig b, final String results, final double statistic)
    {
        log.accept((different ? "Different: " : "Not different: ") + a + " and " + b
            + " | win/draw/loss " + results + " | weighted statistic " + String.format(Locale.ROOT, "%.2f", statistic));
    }
}
