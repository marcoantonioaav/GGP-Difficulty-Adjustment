import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

import main.ConfigurationSearch;
import main.Pairing;
import main.ResumableDifficultySearch;
import main.SettingComparison;
import main.SettingScale;

/**
 * Games a whole difficulty search needs, from the real search code on simulated
 * players: the expected score is logistic in the alpha difference, with a share
 * of draws that is largest between equals. Plays no Ludii games (~20 s).
 *
 * <p>Compile and run against the experiment's classes; takes no arguments.</p>
 */
public final class SearchCost
{
    private static final int RUNS = 300;
    private static final SettingScale SCALE = new SettingScale(1000.0f);

    private SearchCost() {}

    /** Simulated games, kept per pairing and starter as the checkpoint does. */
    private static final class SimulatedGames implements SettingComparison.GameSource
    {
        private final double spread;
        private final double drawShare;
        private final Random random;
        private final Map<String, List<Byte>> series = new HashMap<String, List<Byte>>();
        private int played;

        SimulatedGames(final double spread, final double drawShare, final long seed)
        {
            this.spread = spread;
            this.drawShare = drawShare;
            this.random = new Random(seed);
        }

        private List<Byte> series(final Pairing pairing, final boolean higherStarts)
        {
            return series.computeIfAbsent(
                pairing.seriesKey(ResumableDifficultySearch.AgentKind.UCT, "Simulated", higherStarts), k -> new ArrayList<Byte>());
        }

        @Override
        public void playUntil(final List<Pairing> pairings, final int games)
        {
            for (final Pairing pairing : pairings)
                for (final boolean higherStarts : new boolean[] { true, false })
                    while (series(pairing, higherStarts).size() < games / 2)
                        series(pairing, higherStarts).add(play(pairing, higherStarts));
        }

        /** LOSS 0, DRAW 1, WIN 2 for the starter, as in ExperimentProgress. */
        private Byte play(final Pairing pairing, final boolean higherStarts)
        {
            played++;
            final double score = expectedScore(pairing.higher().alpha() - pairing.lower().alpha(), spread);
            final double draw = drawShare * 4.0 * score * (1.0 - score);
            final double win = score - draw / 2.0;
            final double roll = random.nextDouble();
            final int higherOutcome = roll < win ? 2 : roll < win + draw ? 1 : 0;
            return (byte) (higherStarts ? higherOutcome : 2 - higherOutcome);
        }

        @Override
        public byte outcome(final Pairing pairing, final boolean higherStarts, final int index)
        {
            return series(pairing, higherStarts).get(index);
        }
    }

    private static double expectedScore(final double alphaDifference, final double spread)
    {
        return 1.0 / (1.0 + Math.exp(-alphaDifference / spread));
    }

    public static void main(final String[] args) throws Exception
    {
        for (final int rounds : new int[] { 1, 2, 5 })
            table(rounds);
    }

    private static void table(final int rounds) throws Exception
    {
        System.out.println("Splitting rounds: " + rounds);
        System.out.println("draws | score 984 v 500 | games: median  p90   max | settings found: median max");
        for (final double drawShare : new double[] { 0.0, 0.5, 0.9 })
            for (final double spread : new double[] { 1e9, 400.0, 200.0, 100.0, 50.0 })
                report(rounds, drawShare, spread);
    }

    private static void report(final int rounds, final double drawShare, final double spread) throws Exception
    {
        final int[] games = new int[RUNS];
        final int[] found = new int[RUNS];
        for (int run = 0; run < RUNS; ++run)
        {
            final SimulatedGames source = new SimulatedGames(spread, drawShare, 1000L * run + 7L);
            found[run] = new ConfigurationSearch(
                SCALE, rounds, new SettingComparison(SCALE, source, line -> {}), line -> {}).run().size();
            games[run] = source.played;
        }
        Arrays.sort(games);
        Arrays.sort(found);
        System.out.println(String.format(Locale.ROOT, " %.1f  |      %.2f       |        %5d %5d %5d | %15d %3d",
            drawShare, expectedScore(484.375, spread), games[RUNS / 2], games[9 * RUNS / 10], games[RUNS - 1],
            found[RUNS / 2], found[RUNS - 1]));
    }
}
