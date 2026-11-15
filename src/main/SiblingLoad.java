package main;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

/**
 * Synthetic load for an SMT sibling CPU, to measure how much a busy sibling
 * slows a game's search per CPU-second (which the CPU-time budget cannot see).
 * Pin it to the sibling of the core under test.
 *
 * <p>Cycles through duty cycles ({@code --levels}, percent of each 100 ms
 * period spent working), {@code --block-minutes} per level, repeated until
 * {@code --minutes}. The work fills a 64 MB buffer, roughly like the kernel
 * zeroing newly committed pages. Each level change is logged with its time to
 * {@code --out}, so benchmark rows can be attributed to a level.</p>
 *
 * <p>Usage: {@code java main.SiblingLoad --out levels.csv [--levels 0,20,40,60]
 * [--block-minutes 5] [--minutes 40]}</p>
 */
public final class SiblingLoad
{
    private static final int PERIOD_MS = 100;

    private SiblingLoad() {}

    public static void main(final String[] args) throws Exception
    {
        Path out = null;
        int[] levels = {0, 20, 40, 60};
        double blockMinutes = 5.0;
        double minutes = 40.0;
        for (int i = 0; i < args.length; ++i)
        {
            switch (args[i])
            {
                case "--out": out = Paths.get(args[++i]); break;
                case "--levels": levels = Arrays.stream(args[++i].split(",")).mapToInt(Integer::parseInt).toArray(); break;
                case "--block-minutes": blockMinutes = Double.parseDouble(args[++i]); break;
                case "--minutes": minutes = Double.parseDouble(args[++i]); break;
                default: throw new IllegalArgumentException("Unknown argument: " + args[i]);
            }
        }
        if (out == null)
            throw new IllegalArgumentException("--out is required");

        final long[] buffer = new long[8 * 1024 * 1024];   // 64 MB
        final long end = System.currentTimeMillis() + (long) (minutes * 60_000);
        final long blockMs = (long) (blockMinutes * 60_000);
        Files.createDirectories(out.toAbsolutePath().getParent());
        try (PrintWriter csv = new PrintWriter(Files.newBufferedWriter(out, StandardCharsets.UTF_8,
            StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING), true))
        {
            csv.println("epoch_ms,level_pct");
            long value = 0;
            for (int block = 0; System.currentTimeMillis() < end; ++block)
            {
                final int level = levels[block % levels.length];
                csv.println(System.currentTimeMillis() + "," + level);
                final long blockEnd = Math.min(end, System.currentTimeMillis() + blockMs);
                while (System.currentTimeMillis() < blockEnd)
                {
                    final long periodStart = System.nanoTime();
                    final long busyUntil = periodStart + level * 1_000_000L * PERIOD_MS / 100;
                    int i = 0;
                    while (System.nanoTime() < busyUntil)
                    {
                        Arrays.fill(buffer, i, i + 65536, value++);
                        i = (i + 65536) % buffer.length;
                    }
                    final long sleepMs = PERIOD_MS - (System.nanoTime() - periodStart) / 1_000_000L;
                    if (sleepMs > 0)
                        Thread.sleep(sleepMs);
                }
            }
            csv.println(System.currentTimeMillis() + ",end");
        }
    }
}
