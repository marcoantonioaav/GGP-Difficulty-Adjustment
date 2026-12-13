package tests;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import main.BetaConfig;
import main.ConfigurationSearch;
import main.ExperimentProgress;
import main.OutcomeTally;
import main.Pairing;
import main.ResumableDifficultySearch;
import main.SequentialDifferenceTest;
import main.SettingComparison;
import main.SettingScale;

/**
 * The search, its comparisons and their test, run on simulated players (no Ludii games):
 * which settings meet, what is found, that a resumed search repeats itself, and the
 * test's error rate.
 */
public final class SharedOpponentSearchSelfTest
{
    private static final SettingScale SCALE = new SettingScale(1000.0f, 5);

    private SharedOpponentSearchSelfTest() {}

    /** The probability that {@code a} beats {@code b}, and that they draw. */
    private interface Players
    {
        double win(double a, double b);

        double draw(double a, double b);
    }

    /** Plays simulated games, keeping them as the checkpoint does. */
    private static final class SimulatedGames implements SettingComparison.GameSource
    {
        private final Players players;
        private final Random random;
        private final Map<String, List<Byte>> series = new HashMap<String, List<Byte>>();
        private final Set<String> met = new HashSet<String>();
        private int played;

        SimulatedGames(final Players players, final long seed)
        {
            this.players = players;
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

        private Byte play(final Pairing pairing, final boolean higherStarts)
        {
            played++;
            met.add(pairing.higher().alpha() + " v " + pairing.lower().alpha());
            final double starter = (higherStarts ? pairing.higher() : pairing.lower()).alpha();
            final double follower = (higherStarts ? pairing.lower() : pairing.higher()).alpha();
            final double roll = random.nextDouble();
            final double win = players.win(starter, follower);
            return roll < win ? ExperimentProgress.WIN
                : roll < win + players.draw(starter, follower) ? ExperimentProgress.DRAW : ExperimentProgress.LOSS;
        }

        @Override
        public byte outcome(final Pairing pairing, final boolean higherStarts, final int index)
        {
            return series(pairing, higherStarts).get(index);
        }
    }

    private static String search(final SimulatedGames games) throws IOException
    {
        final List<BetaConfig> found = new ConfigurationSearch(
            SCALE, 5, new SettingComparison(SCALE, games, line -> {}), line -> {}).run();
        final StringBuilder alphas = new StringBuilder();
        for (final BetaConfig config : found)
            alphas.append(alphas.length() == 0 ? "" : " ").append(config.alpha());
        return alphas.toString();
    }

    public static void main(final String[] args) throws IOException
    {
        testScale();
        testPairing();
        testPerfectPlayerAndPerfectDrawerAreToldApart();
        testEquivalentSettingsGiveOne();
        testExtremesDifferOnlyFromEachOther();
        testHalvingReachesBetweenNeighbours();
        testResumeRepeatsTheSearch();
        testErrorRates();
        System.out.println("PASS SharedOpponentSearchSelfTest");
    }

    private static void testScale()
    {
        TestSupport.assertTrue(SCALE.strongest().equals(new BetaConfig(984.375f, 15.625f)), "SO-001 strongest as in v7");
        TestSupport.assertTrue(SCALE.weakest().equals(new BetaConfig(15.625f, 984.375f)), "SO-002 weakest as in v7");
        assertHalfway(984.375f, 500.0f, 750.0f);
        assertHalfway(15.625f, 500.0f, 250.0f);
        assertHalfway(984.375f, 750.0f, 875.0f);
        assertHalfway(750.0f, 500.0f, 625.0f);
        assertHalfway(984.375f, 968.75f, 976.5625f);
    }

    private static void assertHalfway(final float a, final float b, final float expected)
    {
        final BetaConfig first = new BetaConfig(a, 1000.0f - a);
        final BetaConfig second = new BetaConfig(b, 1000.0f - b);
        TestSupport.assertNear(expected, SCALE.halfway(first, second).alpha(), 0.0, "SO-003 halfway " + a + " and " + b);
        TestSupport.assertTrue(SCALE.halfway(first, second).equals(SCALE.halfway(second, first)), "SO-004 order does not matter");
        TestSupport.assertNear(1000.0, SCALE.halfway(first, second).alpha() + SCALE.halfway(first, second).beta(), 0.0, "SO-005 sum");
    }

    private static void testPairing()
    {
        final BetaConfig high = SCALE.strongest();
        final BetaConfig low = SCALE.center();
        TestSupport.assertTrue(Pairing.of(high, low).seriesKey(ResumableDifficultySearch.AgentKind.UCT, "G", true)
            .equals(Pairing.of(low, high).seriesKey(ResumableDifficultySearch.AgentKind.UCT, "G", true)), "SO-006 one series per pairing");
        TestSupport.expectThrows(IllegalArgumentException.class, () -> Pairing.of(high, SCALE.strongest()), "SO-007 no self-play");
    }

    /** Wins need a mistake: the perfect player beats anyone imperfect, the drawer (500) holds everyone to a draw. */
    private static void testPerfectPlayerAndPerfectDrawerAreToldApart() throws IOException
    {
        final Players players = new Players()
        {
            public double win(final double a, final double b)
            {
                return a == 500.0 || b == 500.0 ? 0.0 : a > b ? 0.95 : 0.0;
            }

            public double draw(final double a, final double b)
            {
                return a == 500.0 || b == 500.0 ? 1.0 : 0.05;
            }
        };
        final SimulatedGames games = new SimulatedGames(players, 1L);
        final String found = search(games);
        TestSupport.assertTrue(found.contains("500.0") && found.contains("984.375") && found.contains("15.625"), "SO-008 found " + found);
        TestSupport.assertTrue(!games.met.contains("984.375 v 500.0") && !games.met.contains("500.0 v 15.625"),
            "SO-009 compared settings never meet: " + games.met);
        TestSupport.assertTrue(games.met.contains("984.375 v 750.0") && games.met.contains("750.0 v 500.0")
            && games.met.contains("500.0 v 250.0") && games.met.contains("250.0 v 15.625"), "SO-010 first opponents " + games.met);
    }

    private static Players fixed(final double win, final double draw)
    {
        return new Players()
        {
            public double win(final double a, final double b)
            {
                return win;
            }

            public double draw(final double a, final double b)
            {
                return draw;
            }
        };
    }

    private static void testEquivalentSettingsGiveOne() throws IOException
    {
        final SimulatedGames games = new SimulatedGames(fixed(0.0, 1.0), 2L);
        TestSupport.assertTrue("984.375".equals(search(games)), "SO-011 all draws: one setting");
        TestSupport.assertEquals(100L, games.played, "SO-012 five pairings, each stopped as alike at 20 games");
    }

    private static void testExtremesDifferOnlyFromEachOther() throws IOException
    {
        final Players players = new Players()
        {
            public double win(final double a, final double b)
            {
                return a - b > 900.0 ? 1.0 : 0.0;
            }

            public double draw(final double a, final double b)
            {
                return Math.abs(a - b) > 900.0 ? 0.0 : 1.0;
            }
        };
        TestSupport.assertTrue("15.625 984.375".equals(search(new SimulatedGames(players, 3L))), "SO-013 two extremes");
    }

    /** A large skill gap at every step: each of the first two halvings finds new settings on both sides. */
    private static void testHalvingReachesBetweenNeighbours() throws IOException
    {
        final Players players = new Players()
        {
            public double win(final double a, final double b)
            {
                return 1.0 / (1.0 + Math.exp((b - a) / 10.0));
            }

            public double draw(final double a, final double b)
            {
                return 0.0;
            }
        };
        final String found = search(new SimulatedGames(players, 4L));
        for (final String alpha : new String[] { "15.625", "250.0", "375.0", "500.0", "625.0", "750.0", "984.375" })
            TestSupport.assertTrue((" " + found + " ").contains(" " + alpha + " "), "SO-014 " + alpha + " missing from " + found);
    }

    /** As after a restart: the recorded games are read again and nothing is replayed. */
    private static void testResumeRepeatsTheSearch() throws IOException
    {
        final SimulatedGames games = new SimulatedGames(fixed(0.4, 0.3), 5L);
        final String first = search(games);
        final int played = games.played;
        TestSupport.assertTrue(first.equals(search(games)), "SO-015 same result");
        TestSupport.assertEquals(played, games.played, "SO-016 no game played twice");
    }

    private static void testErrorRates()
    {
        final Random random = new Random(6L);
        for (final double[] mix : new double[][] { { 0.5, 0.0 }, { 0.25, 0.5 }, { 0.05, 0.9 }, { 0.9, 0.0 } })
            assertRate(random, mix, mix, 0.0, 0.06, "SO-017 false positives");
        assertRate(random, new double[] { 0.9, 0.05 }, new double[] { 0.05, 0.9 }, 0.99, 1.0, "SO-018 strong vs drawer");
        assertRate(random, new double[] { 0.5, 0.0 }, new double[] { 0.0, 1.0 }, 0.99, 1.0, "SO-019 same score, other mix");
        int wrong = 0;
        for (int i = 0; i < 20000; ++i)
        {
            final OutcomeTally tally = new OutcomeTally();
            boolean different;
            do
            {
                addLook(tally, random, new double[] { 0.5, 0.0 });
                different = SequentialDifferenceTest.headToHeadDiffers(tally);
            }
            while (!different && !SequentialDifferenceTest.headToHeadAlike(tally));
            wrong += different ? 1 : 0;
        }
        TestSupport.assertTrue(wrong / 20000.0 <= 0.055, "SO-020 head-to-head false positives: " + wrong / 20000.0);
    }

    private static void assertRate(
        final Random random, final double[] mixA, final double[] mixB, final double least, final double most, final String id)
    {
        int different = 0;
        for (int i = 0; i < 20000; ++i)
        {
            final OutcomeTally a = new OutcomeTally();
            final OutcomeTally b = new OutcomeTally();
            boolean found;
            do
            {
                addLook(a, random, mixA);
                addLook(b, random, mixB);
                found = SequentialDifferenceTest.mixesDiffer(a, b);
            }
            while (!found && !SequentialDifferenceTest.mixesAlike(a, b));
            different += found ? 1 : 0;
        }
        final double rate = different / 20000.0;
        System.out.println(id + " win " + mixA[0] + "/" + mixB[0] + " draw " + mixA[1] + "/" + mixB[1] + ": " + rate);
        TestSupport.assertTrue(rate >= least && rate <= most, id + ": " + rate);
    }

    private static void addLook(final OutcomeTally tally, final Random random, final double[] mix)
    {
        for (int i = 0; i < SequentialDifferenceTest.LOOK_EVERY; ++i)
        {
            final double roll = random.nextDouble();
            tally.add(roll < mix[0] ? ExperimentProgress.WIN : roll < mix[0] + mix[1] ? ExperimentProgress.DRAW
                : ExperimentProgress.LOSS, true);
        }
    }
}
