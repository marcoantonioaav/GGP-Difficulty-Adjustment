package main;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * A graceful stop of the matrix JVM, asked for by creating a stop file
 * (run-matrix.ps1 -Stop, used by the machine-wide pause). Games stop at their
 * next move boundary ({@link MatchPlayer}); Minimax games are saved and resume
 * from there, UCT games are dropped and replayed (their search tree, reused
 * from move to move, cannot be saved: user decision 2026-11-14); no new game
 * starts; then the JVM exits with {@link ExperimentMatrix#STOPPED_EXIT}.
 */
public final class StopRequest
{
    private static volatile boolean requested;

    private StopRequest() {}

    public static boolean requested()
    {
        return requested;
    }

    public static void request()
    {
        requested = true;
    }

    /** For tests only. */
    static void reset()
    {
        requested = false;
    }

    /** Requests the stop once {@code file} exists (checked every second, on a daemon thread). */
    public static void watch(final Path file)
    {
        final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(runnable ->
        {
            final Thread thread = new Thread(runnable, "stop-file-poller");
            thread.setDaemon(true);
            return thread;
        });
        poller.scheduleWithFixedDelay(() ->
        {
            if (!requested && Files.exists(file))
            {
                System.out.println(java.time.LocalDateTime.now().withNano(0) + " Stop file " + file
                    + " found: stopping at the next move boundary.");
                request();
            }
        }, 0L, 1L, TimeUnit.SECONDS);
    }
}
