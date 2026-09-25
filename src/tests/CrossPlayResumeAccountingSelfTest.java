package tests;

import main.ExperimentProgress;
import main.CompactTTest;
import main.MatchAccounting;

/**
 * Regression test for the exact durable representation used by cross-play.
 *
 * <p>Checkpoint series store outcomes from the starter's perspective. This
 * test simulates an interrupted run, then reconstructs both agents' statistics
 * from the two orientation-specific series. It catches the common bug where
 * Player 1/Player 2 identity is confused with Agent A/Agent B identity.</p>
 */
public final class CrossPlayResumeAccountingSelfTest
{
    private CrossPlayResumeAccountingSelfTest() {}

    public static void main(final String[] args)
    {
        final ExperimentProgress progress = new ExperimentProgress("seat-regression");
        final String aStartsKey = "A-starts";
        final String bStartsKey = "B-starts";

        // Four globally alternating games:
        // 0: A starts, A wins.
        // 1: B starts, B wins.
        // 2: A starts, A loses (therefore B wins).
        // 3: B starts, B loses (therefore A wins).
        //
        // The durable bytes are ALWAYS from the starter's perspective.
        progress.appendOutcome(aStartsKey, ExperimentProgress.WIN);
        progress.appendOutcome(bStartsKey, ExperimentProgress.WIN);
        progress.appendOutcome(aStartsKey, ExperimentProgress.LOSS);
        progress.appendOutcome(bStartsKey, ExperimentProgress.LOSS);

        TestSupport.assertEquals(4L, progress.completedGames(), "NIST-CR-001 durable game count");
        TestSupport.assertEquals(2L, progress.get(aStartsKey).size(), "NIST-CR-002 A-start series size");
        TestSupport.assertEquals(2L, progress.get(bStartsKey).size(), "NIST-CR-003 B-start series size");

        final CompactTTest.Accumulator a = new CompactTTest.Accumulator();
        final CompactTTest.Accumulator b = new CompactTTest.Accumulator();
        int aIndex = 0;
        int bIndex = 0;

        // This is the same resume/accounting rule used by the production loop:
        // game index determines the starter orientation, and the outcome byte
        // from that orientation series is interpreted from the starter's view.
        for (int gameIndex = 0; gameIndex < 4; ++gameIndex)
        {
            final boolean aStarts = MatchAccounting.agent1Starts(gameIndex);
            final byte starterOutcome = aStarts
                ? progress.get(aStartsKey).get(aIndex++)
                : progress.get(bStartsKey).get(bIndex++);

            MatchAccounting.recordStarterPerspective(starterOutcome, aStarts, a, b);
        }

        TestSupport.assertEquals(4L, a.n(), "NIST-CR-004 A sees every resumed game");
        TestSupport.assertEquals(4L, b.n(), "NIST-CR-005 B sees every resumed game");
        TestSupport.assertNear(0.5, a.mean(), 0.0, "NIST-CR-006 A has exactly two wins");
        TestSupport.assertNear(0.5, b.mean(), 0.0, "NIST-CR-007 B has exactly two wins");

        // Check the individual swapped-start cases directly after reconstruction.
        // In game 1, B started and won: A must have received LOSS, B WIN.
        final CompactTTest.Accumulator game1A = new CompactTTest.Accumulator();
        final CompactTTest.Accumulator game1B = new CompactTTest.Accumulator();
        MatchAccounting.recordStarterPerspective(
            progress.get(bStartsKey).get(0), false, game1A, game1B);
        TestSupport.assertNear(0.0, game1A.mean(), 0.0, "NIST-CR-008 B-start/B-win gives A loss");
        TestSupport.assertNear(1.0, game1B.mean(), 0.0, "NIST-CR-009 B-start/B-win gives B win");

        // In game 3, B started and lost: A must have received WIN, B LOSS.
        final CompactTTest.Accumulator game3A = new CompactTTest.Accumulator();
        final CompactTTest.Accumulator game3B = new CompactTTest.Accumulator();
        MatchAccounting.recordStarterPerspective(
            progress.get(bStartsKey).get(1), false, game3A, game3B);
        TestSupport.assertNear(1.0, game3A.mean(), 0.0, "NIST-CR-010 B-start/B-loss gives A win");
        TestSupport.assertNear(0.0, game3B.mean(), 0.0, "NIST-CR-011 B-start/B-loss gives B loss");

        System.out.println("PASS CrossPlayResumeAccountingSelfTest");
    }
}
