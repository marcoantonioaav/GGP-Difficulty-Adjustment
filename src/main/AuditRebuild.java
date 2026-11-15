package main;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One-off migration (2026-11-08): rebuilds the v7 checkpoints from the game
 * audit log ({@link GameAuditLog}) after the quiet-sibling threshold changed
 * ({@link CoreLoadMonitor#MAX_MEAN_SIBLING_LOAD}, 3% to 8%). Every game played
 * was audited with its outcome, length, how it ended, effort and sibling load,
 * so the games within the new threshold are appended to their series in START
 * order, exactly as the search records them, as if the threshold had applied
 * from the start. Selecting by sibling load is independent of the outcome.
 * Starved games stay discarded.
 *
 * <p>Refuses to run if any v7 checkpoint folder exists (move them aside
 * first), so it never overwrites recorded games. Writes the re-evaluated audit
 * log to {@code newAudit}.</p>
 *
 * <p>Usage: {@code java main.AuditRebuild <old audit.csv> <new audit.csv>}</p>
 */
public final class AuditRebuild
{
    private AuditRebuild() {}

    public static void main(final String[] args) throws IOException
    {
        final List<String> lines = Files.readAllLines(Paths.get(args[0]), StandardCharsets.UTF_8);
        final String header = lines.get(0);
        final List<String> columns = parse(header);
        final List<Map<String, String>> rows = new ArrayList<Map<String, String>>();
        for (final String line : lines.subList(1, lines.size()))
        {
            if (line.isEmpty())
                continue;
            final List<String> values = parse(line);
            final Map<String, String> row = new LinkedHashMap<String, String>();
            for (int i = 0; i < columns.size(); ++i)
                row.put(columns.get(i), values.get(i));
            row.put("_line", line);
            rows.add(row);
        }

        // Re-evaluate every game under the current threshold.
        for (final Map<String, String> row : rows)
        {
            if (row.get("status").equals(GameAuditLog.Status.DISCARDED_STARVED.name()))
                continue;
            row.put("status", CoreLoadMonitor.quietEnough(Double.parseDouble(row.get("sibling_load_pct")))
                ? GameAuditLog.Status.RECORDED.name() : GameAuditLog.Status.DISCARDED_BUSY_SIBLINGS.name());
        }

        // One checkpoint per search seen in the audit; recorded games in start order.
        final Map<String, List<Map<String, String>>> bySearch = new LinkedHashMap<String, List<Map<String, String>>>();
        for (final Map<String, String> row : rows)
            bySearch.computeIfAbsent(row.get("agent") + ":" + row.get("game"), k -> new ArrayList<Map<String, String>>()).add(row);
        for (final String search : bySearch.keySet())
        {
            final String[] parts = search.split(":", 2);
            final ResumableDifficultySearch.AgentKind kind = ResumableDifficultySearch.AgentKind.valueOf(parts[0]);
            final Path dir = ResumableDifficultySearch.checkpointDir(kind, parts[1], ExperimentMatrix.settingsFor(kind, parts[1]));
            if (Files.exists(dir))
                throw new IllegalStateException("Checkpoint folder exists, move it aside first: " + dir);
        }

        final Map<String, Long> completed = new LinkedHashMap<String, Long>();
        for (final Map.Entry<String, List<Map<String, String>>> entry : bySearch.entrySet())
        {
            final String[] parts = entry.getKey().split(":", 2);
            final ResumableDifficultySearch.AgentKind kind = ResumableDifficultySearch.AgentKind.valueOf(parts[0]);
            final ResumableDifficultySearch.Settings settings = ExperimentMatrix.settingsFor(kind, parts[1]);
            final ExperimentProgress progress =
                new ExperimentProgress(ResumableDifficultySearch.experimentSignature(kind, parts[1], settings));
            final List<Map<String, String>> games = new ArrayList<Map<String, String>>(entry.getValue());
            games.sort(Comparator.comparingLong(row -> Long.parseLong(row.get("start_ms"))));
            for (final Map<String, String> game : games)
            {
                final String status = game.get("status");
                if (status.equals(GameAuditLog.Status.DISCARDED_STARVED.name()))
                    progress.countStarvedGame();
                else if (status.equals(GameAuditLog.Status.DISCARDED_BUSY_SIBLINGS.name()))
                    progress.countBusySiblingGame();
                else
                {
                    final String end = game.get("end");
                    progress.appendOutcome(game.get("series"), Byte.parseByte(game.get("outcome")),
                        Integer.parseInt(game.get("steps")), end.equals(MatchPlayer.End.STEP_CAP.name()),
                        end.equals(MatchPlayer.End.RULE_DRAW.name()), Float.parseFloat(game.get("mean_effort")),
                        Float.parseFloat(game.get("sibling_load_pct")));
                }
            }
            final Path dir = ResumableDifficultySearch.checkpointDir(kind, parts[1], settings);
            final RedundantCheckpointStore<ExperimentProgress> store = new RedundantCheckpointStore<ExperimentProgress>(dir, "progress");
            store.save(progress);
            store.save(progress);
            completed.put(entry.getKey(), Long.valueOf(0L));
            System.out.println(entry.getKey() + ": " + progress.completedGames() + " games recorded, "
                + progress.busySiblingGames() + " discarded (busy siblings), " + progress.starvedGames() + " starved -> " + dir);
        }

        // The audit log, re-evaluated, in its original (end time) order.
        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(Paths.get(args[1]), StandardCharsets.UTF_8)))
        {
            out.println(header);
            for (final Map<String, String> row : rows)
            {
                final String search = row.get("agent") + ":" + row.get("game");
                if (row.get("status").equals(GameAuditLog.Status.RECORDED.name()))
                    completed.put(search, Long.valueOf(completed.get(search).longValue() + 1));
                final List<String> values = parse(row.get("_line"));
                values.set(columns.indexOf("status"), row.get("status"));
                values.set(columns.indexOf("completed_games"), String.valueOf(completed.get(search)));
                final StringBuilder line = new StringBuilder();
                for (int i = 0; i < values.size(); ++i)
                {
                    if (i > 0)
                        line.append(',');
                    final String name = columns.get(i);
                    line.append(name.equals("game") || name.equals("series") ? "\"" + values.get(i) + "\"" : values.get(i));
                }
                out.println(line);
            }
        }
    }

    /** Splits one CSV line; fields may be double-quoted (no quotes inside). */
    private static List<String> parse(final String line)
    {
        final List<String> fields = new ArrayList<String>();
        final StringBuilder field = new StringBuilder();
        boolean quoted = false;
        for (final char c : line.toCharArray())
        {
            if (c == '"')
                quoted = !quoted;
            else if (c == ',' && !quoted)
            {
                fields.add(field.toString());
                field.setLength(0);
            }
            else
                field.append(c);
        }
        fields.add(field.toString());
        return fields;
    }
}
