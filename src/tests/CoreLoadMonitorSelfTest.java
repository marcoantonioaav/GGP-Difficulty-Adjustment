package tests;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import main.CoreLoadMonitor;

/** Each sibling is judged on its own: a quiet one must not hide a busy one (2026-11-29). */
public final class CoreLoadMonitorSelfTest
{
    private static final int CPUS = 12;

    private CoreLoadMonitorSelfTest() {}

    public static void main(final String[] args) throws Exception
    {
        final Path dir = Files.createTempDirectory("core-load-test");
        final Path log = dir.resolve("cpu-load.csv");
        final Path mask = dir.resolve("matrix.affinity");
        try
        {
            final StringBuilder rows = new StringBuilder("epoch_ms,cpu0\n");
            for (long t = 5_000L; t <= 100_000L; t += 5_000L)
            {
                rows.append(t);
                for (int cpu = 0; cpu < CPUS; ++cpu)
                    rows.append(',').append(cpu == 9 ? "14.0" : cpu == 11 ? "0.0" : "50.0");
                rows.append('\n');
            }
            Files.write(log, rows.toString().getBytes(StandardCharsets.US_ASCII));

            // CPUs 8 and 10; siblings 9 (14%) and 11 (0%): their mean, 7%, would have passed.
            Files.write(mask, "0x500".getBytes(StandardCharsets.US_ASCII));
            final CoreLoadMonitor two = new CoreLoadMonitor(log, mask);
            TestSupport.assertNear(14.0, two.meanSiblingLoad(0L, 100_000L), 1e-9, "the busiest sibling counts");
            TestSupport.assertTrue(!CoreLoadMonitor.quietEnough(two.meanSiblingLoad(0L, 100_000L)), "and it is too busy");

            // One CPU: the same as the old mean.
            Files.write(mask, "0x400".getBytes(StandardCharsets.US_ASCII));
            final CoreLoadMonitor one = new CoreLoadMonitor(log, mask);
            TestSupport.assertNear(0.0, one.meanSiblingLoad(0L, 100_000L), 1e-9, "CPU 10 alone: sibling 11");
            Files.write(mask, "0x100".getBytes(StandardCharsets.US_ASCII));
            final CoreLoadMonitor eight = new CoreLoadMonitor(log, mask);
            TestSupport.assertNear(14.0, eight.meanSiblingLoad(0L, 100_000L), 1e-9, "CPU 8 alone: sibling 9");

            // Two stretches of a resumed game combine per sibling.
            final CoreLoadMonitor.LoadParts parts =
                eight.siblingLoad(0L, 50_000L).plus(eight.siblingLoad(50_000L, 100_000L));
            TestSupport.assertNear(14.0, parts.busiestMean(), 1e-9, "stretches combine");

            // Unknown load is never quiet.
            TestSupport.assertTrue(Double.isNaN(eight.meanSiblingLoad(0L, 500_000L)), "too few samples: unknown");
            TestSupport.assertTrue(!CoreLoadMonitor.quietEnough(Double.NaN), "unknown is not quiet");
        }
        finally
        {
            Files.deleteIfExists(log);
            Files.deleteIfExists(mask);
            Files.deleteIfExists(dir);
        }
        System.out.println("PASS CoreLoadMonitorSelfTest");
    }
}
