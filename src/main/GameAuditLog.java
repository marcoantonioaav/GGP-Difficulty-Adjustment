package main;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;

/**
 * One CSV row per game played, recorded or discarded, so every recorded game
 * can be shown to have had its CPU budget on quiet cores, and every discarded
 * one why it was not recorded. Shared by the searches of a JVM; each row is
 * flushed at once.
 */
public final class GameAuditLog
{
    /** Why a game was or was not recorded. */
    public enum Status
    {
        RECORDED,
        DISCARDED_STARVED,
        DISCARDED_BUSY_SIBLINGS,
        /** Minimax game saved by a graceful stop; a later row (RECORDED or discarded) ends it. */
        SUSPENDED,
        /** UCT game interrupted by a graceful stop: dropped and replayed. */
        DISCARDED_STOPPED
    }

    /** Header before 2026-11-14, without the segments column. */
    private static final String OLD_HEADER = "end_time,agent,game,series,starter_alpha,follower_alpha,status,outcome,steps,"
        + "end,start_ms,end_ms,searched_moves,search_cpu_s,search_wall_s,mean_cpu_share,min_cpu_share,starved_moves,"
        + "mean_effort,sibling_load_pct,completed_games";
    /**
     * segments: stretches the game was played in (1, or more after graceful stops;
     * then start_ms is the first start and the sibling load covers the time played).
     */
    private static final String HEADER = OLD_HEADER + ",segments";

    private final Path file;

    public GameAuditLog(final Path file)
    {
        this.file = file;
        upgradeHeader();
    }

    /** Adds the segments column to the header of a log written before it existed (older rows: empty). */
    private void upgradeHeader()
    {
        try
        {
            if (!Files.exists(file))
                return;
            final java.util.List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            if (lines.isEmpty() || !lines.get(0).equals(OLD_HEADER))
                return;
            lines.set(0, HEADER);
            final Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(temp, lines, StandardCharsets.UTF_8);
            Files.move(temp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        }
        catch (final IOException e)
        {
            System.err.println("Could not add the segments column to " + file + ": " + e);
        }
    }

    public synchronized void append(
        final ResumableDifficultySearch.AgentKind agentKind,
        final String gameName,
        final String seriesKey,
        final BetaConfig starter,
        final BetaConfig follower,
        final Status status,
        final MatchPlayer.Result result,
        final double siblingLoad,
        final long completedGames)
    {
        final SearchTiming timing = result.timing;
        final String row = String.format(Locale.ROOT,
            "%s,%s,\"%s\",\"%s\",%s,%s,%s,%d,%d,%s,%d,%d,%d,%.3f,%.3f,%.4f,%.4f,%d,%.1f,%.2f,%d,%d",
            java.time.Instant.ofEpochMilli(result.endMillis), agentKind, gameName, seriesKey,
            starter.alpha(), follower.alpha(), status, result.outcome, result.steps, result.end,
            result.startMillis, result.endMillis, timing.moves(), timing.cpuSeconds(), timing.wallSeconds(),
            timing.meanShare(), timing.minShare(), timing.starvedMoves(), result.meanEffort, siblingLoad,
            completedGames, result.segments);
        try
        {
            Files.createDirectories(file.toAbsolutePath().getParent());
            final boolean existed = Files.exists(file);
            try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND)))
            {
                if (!existed)
                    out.println(HEADER);
                out.println(row);
            }
        }
        catch (final IOException e)
        {
            System.err.println("Could not write the game audit log " + file + ": " + e);
        }
    }
}
