package tests;

import main.ResumableDifficultySearch;

import java.nio.file.Paths;

public final class SettingsValidationSelfTest
{
    private SettingsValidationSelfTest() {}

    public static void main(final String[] args)
    {
        final ResumableDifficultySearch.Settings ok = ResumableDifficultySearch.Settings.defaults();
        TestSupport.assertTrue(ok.statNumGames >= 2, "NIST-ST-001 defaults valid");

        expectBad(0.0f, 50, 5.0, 100, 1000.0f, 5, "NIST-ST-002 p=0");
        expectBad(1.0f, 50, 5.0, 100, 1000.0f, 5, "NIST-ST-003 p=1");
        expectBad(0.05f, 1, 5.0, 100, 1000.0f, 5, "NIST-ST-004 too few games");
        expectBad(0.05f, 50, 0.0, 100, 1000.0f, 5, "NIST-ST-005 zero thinking time");
        expectBad(0.05f, 50, 5.0, 0, 1000.0f, 5, "NIST-ST-006 zero max steps");
        expectBad(0.05f, 50, 5.0, 100, 0.0f, 5, "NIST-ST-007 zero alpha+beta sum");
        expectBad(0.05f, 50, 5.0, 100, 1000.0f, -1, "NIST-ST-008 negative iterations");

        System.out.println("PASS SettingsValidationSelfTest");
    }

    private static void expectBad(
        final float p, final int n, final double thinking, final int steps,
        final float sum, final int iterations, final String id)
    {
        TestSupport.expectThrows(
            IllegalArgumentException.class,
            new TestSupport.ThrowingRunnable()
            {
                public void run()
                {
                    new ResumableDifficultySearch.Settings(
                        p, n, thinking, steps, sum, iterations, false, Paths.get("tmp")
                    );
                }
            },
            id
        );
    }
}
