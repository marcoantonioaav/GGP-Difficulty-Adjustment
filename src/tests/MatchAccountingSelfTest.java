package tests;

import main.ExperimentProgress;
import main.MatchAccounting;
import main.OutcomeTally;

/**
 * NIST IR 8397-style automated black-box + structural regression tests for
 * seat assignment and winner attribution.
 */
public final class MatchAccountingSelfTest
{
    private MatchAccountingSelfTest() {}

    public static void main(final String[] args)
    {
        testPlayerSlotAssignment();
        testRankingMappingForBothPlayerIds();
        testPlayerToAgentMapping();
        testDrawMapping();
        testInvalidIdsFailClosed();
        testStarterWinCreditedToCorrectAgentAfterSwap();
        testStarterLossCreditedToCorrectAgentAfterSwap();
        System.out.println("PASS MatchAccountingSelfTest");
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
    }

    private static void testStarterWinCreditedToCorrectAgentAfterSwap()
    {
        final OutcomeTally a = new OutcomeTally();
        final OutcomeTally b = new OutcomeTally();
        // A starts and wins, then B starts and wins.
        addGame(a, b, ExperimentProgress.WIN, true);
        addGame(a, b, ExperimentProgress.WIN, false);
        TestSupport.assertTrue("1/0/0 starting, 0/0/1 following".equals(a.toString()), "NIST-MA-019 A wins only the game A won: " + a);
        TestSupport.assertTrue("1/0/0 starting, 0/0/1 following".equals(b.toString()), "NIST-MA-020 B wins only the game B won: " + b);
    }

    private static void testStarterLossCreditedToCorrectAgentAfterSwap()
    {
        final OutcomeTally a = new OutcomeTally();
        final OutcomeTally b = new OutcomeTally();
        // B starts but loses: the stored LOSS is B's, so A gets the win.
        addGame(a, b, ExperimentProgress.LOSS, false);
        TestSupport.assertTrue("0/0/0 starting, 1/0/0 following".equals(a.toString()), "NIST-MA-023 non-starter A credited with the win: " + a);
        TestSupport.assertTrue("0/0/1 starting, 0/0/0 following".equals(b.toString()), "NIST-MA-024 starter B credited with the loss: " + b);
    }

    private static void addGame(final OutcomeTally a, final OutcomeTally b, final byte starterOutcome, final boolean aStarted)
    {
        a.add(starterOutcome, aStarted);
        b.add(starterOutcome, !aStarted);
    }
}
