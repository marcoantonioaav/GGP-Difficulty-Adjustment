package tests;

import main.ExperimentProgress;
import main.CompactTTest;
import main.MatchAccounting;

/**
 * NIST IR 8397-style automated black-box + structural regression tests for
 * starter alternation and winner attribution.
 */
public final class MatchAccountingSelfTest
{
    private MatchAccountingSelfTest() {}

    public static void main(final String[] args)
    {
        testAlternatingStarterSchedule();
        testPlayerSlotAssignment();
        testRankingMappingForBothPlayerIds();
        testPlayerToAgentMapping();
        testDrawMapping();
        testInvalidIdsFailClosed();
        testStarterWinCreditedToCorrectAgentAfterSwap();
        testStarterLossCreditedToCorrectAgentAfterSwap();
        System.out.println("PASS MatchAccountingSelfTest");
    }

    private static void testAlternatingStarterSchedule()
    {
        for (int i = 0; i < 20; ++i)
        {
            final boolean expected = (i % 2) == 0;
            TestSupport.assertTrue(
                MatchAccounting.agent1Starts(i) == expected,
                "NIST-MA-001 alternating starter at game " + i
            );
        }

        int a = 0;
        int b = 0;
        for (int i = 0; i < 50; ++i)
        {
            if (MatchAccounting.agent1Starts(i)) a++; else b++;
        }
        TestSupport.assertEquals(25L, a, "NIST-MA-002 agent 1 starts half of 50 games");
        TestSupport.assertEquals(25L, b, "NIST-MA-003 agent 2 starts half of 50 games");

        a = 0;
        b = 0;
        for (int i = 0; i < 51; ++i)
        {
            if (MatchAccounting.agent1Starts(i)) a++; else b++;
        }
        TestSupport.assertEquals(26L, a, "NIST-MA-004 odd game count gives A one extra start");
        TestSupport.assertEquals(25L, b, "NIST-MA-005 odd game count preserves maximum balance");
    }


    private static void testPlayerSlotAssignment()
    {
        final java.util.List<String> p1Starts =
            MatchAccounting.assignTwoPlayerSlots("A", "B", MatchAccounting.PLAYER_ONE);
        TestSupport.assertTrue("A".equals(p1Starts.get(1)), "NIST-MA-006 starter in P1 slot");
        TestSupport.assertTrue("B".equals(p1Starts.get(2)), "NIST-MA-007 follower in P2 slot");

        final java.util.List<String> p2Starts =
            MatchAccounting.assignTwoPlayerSlots("A", "B", MatchAccounting.PLAYER_TWO);
        TestSupport.assertTrue("B".equals(p2Starts.get(1)), "NIST-MA-008 follower in P1 slot when P2 starts");
        TestSupport.assertTrue("A".equals(p2Starts.get(2)), "NIST-MA-009 starter in P2 slot");
    }

    private static void testRankingMappingForBothPlayerIds()
    {
        final double[] p1Wins = {0.0, 1.0, 2.0};
        final double[] p2Wins = {0.0, 2.0, 1.0};

        TestSupport.assertEquals(
            ExperimentProgress.WIN,
            MatchAccounting.outcomeForRanking(p1Wins, 1),
            "NIST-MA-010 P1 perspective/P1 wins"
        );
        TestSupport.assertEquals(
            ExperimentProgress.LOSS,
            MatchAccounting.outcomeForRanking(p2Wins, 1),
            "NIST-MA-011 P1 perspective/P2 wins"
        );
        TestSupport.assertEquals(
            ExperimentProgress.WIN,
            MatchAccounting.outcomeForRanking(p2Wins, 2),
            "NIST-MA-012 P2 perspective/P2 wins"
        );
        TestSupport.assertEquals(
            ExperimentProgress.LOSS,
            MatchAccounting.outcomeForRanking(p1Wins, 2),
            "NIST-MA-013 P2 perspective/P1 wins"
        );
    }


    private static void testPlayerToAgentMapping()
    {
        TestSupport.assertEquals(
            MatchAccounting.PLAYER_ONE,
            MatchAccounting.playerControlledByAgent(1, 1, 2),
            "NIST-MA-025 identity mapping: agent 1 controls P1"
        );
        TestSupport.assertEquals(
            MatchAccounting.PLAYER_TWO,
            MatchAccounting.playerControlledByAgent(2, 1, 2),
            "NIST-MA-026 identity mapping: agent 2 controls P2"
        );
        TestSupport.assertEquals(
            MatchAccounting.PLAYER_TWO,
            MatchAccounting.playerControlledByAgent(1, 2, 1),
            "NIST-MA-027 swap mapping: agent 1 controls P2"
        );
        TestSupport.assertEquals(
            MatchAccounting.PLAYER_ONE,
            MatchAccounting.playerControlledByAgent(2, 2, 1),
            "NIST-MA-028 swap mapping: agent 2 controls P1"
        );
        TestSupport.expectThrows(
            IllegalArgumentException.class,
            new TestSupport.ThrowingRunnable()
            {
                public void run() { MatchAccounting.playerControlledByAgent(1, 1, 1); }
            },
            "NIST-MA-029 non-bijective mapping rejected"
        );
    }

    private static void testDrawMapping()
    {
        final double[] draw = {0.0, 1.5, 1.5};
        TestSupport.assertEquals(
            ExperimentProgress.DRAW,
            MatchAccounting.outcomeForRanking(draw, 1),
            "NIST-MA-014 draw from P1 perspective"
        );
        TestSupport.assertEquals(
            ExperimentProgress.DRAW,
            MatchAccounting.outcomeForRanking(draw, 2),
            "NIST-MA-015 draw from P2 perspective"
        );
    }

    private static void testInvalidIdsFailClosed()
    {
        TestSupport.expectThrows(
            IllegalArgumentException.class,
            new TestSupport.ThrowingRunnable() { public void run() { MatchAccounting.otherPlayer(0); } },
            "NIST-MA-016 invalid player ID"
        );
        TestSupport.expectThrows(
            IllegalArgumentException.class,
            new TestSupport.ThrowingRunnable() { public void run() { MatchAccounting.outcomeForRanking(new double[] {0.0, 1.0, 2.0}, 3); } },
            "NIST-MA-017 invalid perspective player ID"
        );
        TestSupport.expectThrows(
            IllegalArgumentException.class,
            new TestSupport.ThrowingRunnable() { public void run() { MatchAccounting.agent1Starts(-1); } },
            "NIST-MA-018 negative game index"
        );
    }

    private static void testStarterWinCreditedToCorrectAgentAfterSwap()
    {
        final CompactTTest.Accumulator a = new CompactTTest.Accumulator();
        final CompactTTest.Accumulator b = new CompactTTest.Accumulator();

        // Game 0: A starts and wins.
        MatchAccounting.recordStarterPerspective(ExperimentProgress.WIN, true, a, b);
        // Game 1: B starts and wins.
        MatchAccounting.recordStarterPerspective(ExperimentProgress.WIN, false, a, b);

        TestSupport.assertEquals(2L, a.n(), "NIST-MA-019 A receives both games");
        TestSupport.assertEquals(2L, b.n(), "NIST-MA-020 B receives both games");
        TestSupport.assertNear(0.5, a.mean(), 0.0, "NIST-MA-021 A gets win only when A wins");
        TestSupport.assertNear(0.5, b.mean(), 0.0, "NIST-MA-022 B gets win only when B wins");
    }

    private static void testStarterLossCreditedToCorrectAgentAfterSwap()
    {
        final CompactTTest.Accumulator a = new CompactTTest.Accumulator();
        final CompactTTest.Accumulator b = new CompactTTest.Accumulator();

        // B is the starter but loses. The stored outcome is LOSS from B's
        // perspective; A must receive the inverted WIN.
        MatchAccounting.recordStarterPerspective(ExperimentProgress.LOSS, false, a, b);

        TestSupport.assertNear(1.0, a.mean(), 0.0, "NIST-MA-023 non-starter A credited with win");
        TestSupport.assertNear(0.0, b.mean(), 0.0, "NIST-MA-024 starter B credited with loss");
    }
}
