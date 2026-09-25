package tests;

import main.ExperimentProgress;

public final class ExperimentProgressSelfTest
{
    private ExperimentProgressSelfTest() {}

    public static void main(final String[] args)
    {
        final ExperimentProgress p = new ExperimentProgress("test-signature");
        p.appendOutcome("A-starts", ExperimentProgress.WIN);
        p.appendOutcome("B-starts", ExperimentProgress.LOSS);
        p.appendOutcome("A-starts", ExperimentProgress.DRAW);

        TestSupport.assertEquals(3L, p.completedGames(), "NIST-EP-001 completed game count");
        TestSupport.assertEquals(2L, p.get("A-starts").size(), "NIST-EP-002 independent A series");
        TestSupport.assertEquals(1L, p.get("B-starts").size(), "NIST-EP-003 independent B series");
        TestSupport.assertEquals(ExperimentProgress.WIN, p.get("A-starts").get(0), "NIST-EP-004 ordering");
        TestSupport.assertEquals(ExperimentProgress.DRAW, p.get("A-starts").get(1), "NIST-EP-005 ordering");

        TestSupport.expectThrows(
            IllegalArgumentException.class,
            new TestSupport.ThrowingRunnable() { public void run() { p.appendOutcome("bad", (byte) 99); } },
            "NIST-EP-006 invalid outcome rejected"
        );
        TestSupport.expectThrows(
            IndexOutOfBoundsException.class,
            new TestSupport.ThrowingRunnable() { public void run() { p.get("A-starts").get(2); } },
            "NIST-EP-007 out-of-range read rejected"
        );

        System.out.println("PASS ExperimentProgressSelfTest");
    }
}
