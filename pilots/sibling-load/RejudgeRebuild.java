package main;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Takes the games that fail the per-sibling load rule (rejudge-per-sibling.py) out of the checkpoints, so the
 * matrix replays them. Run it in a folder holding difficulty-checkpoints-v7 (a copy, or the live one with the
 * matrix stopped), compiled against the LIVE src/main: suspended games must keep that code's classes.
 *
 * <p>The checkpoint lists its games in play order but not their series; the audit log does. Each stored game is
 * matched to its audit row (steps, how it ended, effort, sibling load), and the match must give every series its
 * exact outcome sequence back. Then the progress is rebuilt without the failed games; the same rebuild with
 * nothing left out must reproduce the checkpoint exactly, or the tool stops before writing anything.</p>
 *
 * <p>Usage: {@code java main.RejudgeRebuild "<audit.csv>[;<audit of another instance>]" <failed.csv> [--write]}. Without --write it only checks.
 * Back up the checkpoints first.</p>
 */
public final class RejudgeRebuild
{
    private RejudgeRebuild() {}

    public static void main(final String[] args) throws IOException
    {
        // Each instance (the main matrix, big-trees) has its own audit file.
        final List<Map<String, String>> audit = new ArrayList<Map<String, String>>();
        for (final String file : args[0].split(";"))
            audit.addAll(read(Paths.get(file)));
        final List<Map<String, String>> failedRows = read(Paths.get(args[1]));
        final boolean write = args.length > 2 && args[2].equals("--write");

        final Map<String, Set<String>> failed = new HashMap<String, Set<String>>();
        for (final Map<String, String> row : failedRows)
            failed.computeIfAbsent(search(row), k -> new HashSet<String>()).add(id(row));

        // Check every search before any is written.
        final List<Rebuild> rebuilds = new ArrayList<Rebuild>();
        for (final Map.Entry<String, Set<String>> entry : failed.entrySet())
            rebuilds.add(Rebuild.of(entry.getKey(), entry.getValue(), audit));
        int removed = 0;
        for (final Rebuild rebuild : rebuilds)
        {
            System.out.println(rebuild);
            removed += rebuild.removed;
        }
        System.out.println("games to remove: " + removed + " of " + failedRows.size() + " listed");
        if (removed != failedRows.size())
            throw new IllegalStateException("not every listed game was found");
        if (!write)
            return;
        for (final Rebuild rebuild : rebuilds)
        {
            rebuild.store.save(rebuild.after);
            rebuild.store.save(rebuild.after);   // both copies
            check(rebuild.store.load().get(), rebuild.after, rebuild.key);
        }
        System.out.println("written: " + rebuilds.size() + " checkpoints");
    }

    private static final class Rebuild
    {
        final String key;
        final RedundantCheckpointStore<ExperimentProgress> store;
        final ExperimentProgress before;
        final ExperimentProgress after;
        final int removed;

        private Rebuild(final String key, final RedundantCheckpointStore<ExperimentProgress> store,
            final ExperimentProgress before, final ExperimentProgress after, final int removed)
        {
            this.key = key;
            this.store = store;
            this.before = before;
            this.after = after;
            this.removed = removed;
        }

        static Rebuild of(final String key, final Set<String> failed, final List<Map<String, String>> audit)
            throws IOException
        {
            final String[] parts = key.split(":", 2);
            final ResumableDifficultySearch.AgentKind kind = ResumableDifficultySearch.AgentKind.valueOf(parts[0]);
            final ResumableDifficultySearch.Settings settings = ExperimentMatrix.settingsFor(kind, parts[1]);
            final RedundantCheckpointStore<ExperimentProgress> store = new RedundantCheckpointStore<ExperimentProgress>(
                ResumableDifficultySearch.checkpointDir(kind, parts[1], settings), "progress");
            final ExperimentProgress before = store.load().get();
            if (before.searchComplete())
                throw new IllegalStateException(key + ": search already complete");

            final List<Map<String, String>> recorded = new ArrayList<Map<String, String>>();
            for (final Map<String, String> row : audit)
                if (search(row).equals(key) && row.get("status").equals(GameAuditLog.Status.RECORDED.name()))
                    recorded.add(row);
            final List<Map<String, String>> games = inStoredOrder(key, before, recorded);

            check(rebuild(before, games, new HashSet<String>(), 0), before, key + " (nothing removed)");
            int removed = 0;
            for (final Map<String, String> game : games)
                if (failed.contains(id(game)))
                    removed++;
            return new Rebuild(key, store, before, rebuild(before, games, failed, removed), removed);
        }

        @Override
        public String toString()
        {
            return key + ": " + before.completedGames() + " games -> " + after.completedGames()
                + ", suspended games kept " + after.suspendedGames().size();
        }
    }

    /** The audit row of each stored game, in the checkpoint's play order. */
    private static List<Map<String, String>> inStoredOrder(
        final String key, final ExperimentProgress progress, final List<Map<String, String>> recorded)
    {
        final int n = progress.gameLengths().size();
        if (n != progress.completedGames() || n != progress.gameSearchEffort().size()
            || n != progress.gameSiblingLoad().size() || n != recorded.size())
            throw new IllegalStateException(key + ": " + progress.completedGames() + " games, lists " + n + "/"
                + progress.gameSearchEffort().size() + "/" + progress.gameSiblingLoad().size() + ", audit " + recorded.size());
        final List<Map<String, String>> unused = new ArrayList<Map<String, String>>(recorded);
        final List<Map<String, String>> games = new ArrayList<Map<String, String>>();
        for (int i = 0; i < n; ++i)
        {
            Map<String, String> match = null;
            for (final Map<String, String> row : unused)
                if (matches(progress, i, row))
                {
                    match = row;   // the earliest one left; the outcome sequences are verified by check()
                    break;
                }
            if (match == null)
                throw new IllegalStateException(key + ": no audit row for stored game " + i + " (steps "
                    + progress.gameLengths().get(i) + ", effort " + progress.gameSearchEffort().get(i) + ", sibling "
                    + progress.gameSiblingLoad().get(i) + ")");
            unused.remove(match);
            games.add(match);
        }
        return games;
    }

    private static boolean matches(final ExperimentProgress progress, final int i, final Map<String, String> row)
    {
        final int steps = Integer.parseInt(row.get("steps"));
        final int signed = row.get("end").equals(MatchPlayer.End.STEP_CAP.name()) ? -steps : steps;
        return progress.gameLengths().get(i).intValue() == signed
            // Rounded to one decimal; a large float (UCT's iterations per move) is coarser than that.
            && Math.abs(progress.gameSearchEffort().get(i) - Double.parseDouble(row.get("mean_effort")))
                <= 0.06 + Math.ulp(progress.gameSearchEffort().get(i))
            && Math.abs(progress.gameSiblingLoad().get(i) - Float.parseFloat(row.get("sibling_load_pct"))) <= 0.006;
    }

    private static ExperimentProgress rebuild(
        final ExperimentProgress before, final List<Map<String, String>> games, final Set<String> leftOut, final int removed)
    {
        final ExperimentProgress after = new ExperimentProgress(before.experimentSignature());
        for (int i = 0; i < games.size(); ++i)
        {
            final Map<String, String> game = games.get(i);
            if (leftOut.contains(id(game)))
                continue;
            final int length = before.gameLengths().get(i);
            after.appendOutcome(game.get("series"), Byte.parseByte(game.get("outcome")), Math.abs(length), length < 0,
                game.get("end").equals(MatchPlayer.End.RULE_DRAW.name()), before.gameSearchEffort().get(i),
                before.gameSiblingLoad().get(i));
        }
        for (long i = 0; i < before.starvedGames(); ++i)
            after.countStarvedGame();
        for (long i = 0; i < before.busySiblingGames() + removed; ++i)
            after.countBusySiblingGame();
        for (long i = 0; i < before.stoppedGames(); ++i)
            after.countStoppedGame();
        for (final SuspendedGame game : before.suspendedGames())
            after.putSuspendedGame(game, null);
        // Series a search has opened but not played yet.
        for (final String key : before.keys())
            after.getOrCreate(key);
        return after;
    }

    /** Both hold the same games, in the same order, with the same counters. */
    private static void check(final ExperimentProgress a, final ExperimentProgress b, final String what)
    {
        boolean same = a.experimentSignature().equals(b.experimentSignature())
            && a.completedGames() == b.completedGames() && a.keys().equals(b.keys())
            && a.gameLengths().equals(b.gameLengths()) && a.gameSearchEffort().equals(b.gameSearchEffort())
            && a.gameSiblingLoad().equals(b.gameSiblingLoad()) && a.officialRuleDraws() == b.officialRuleDraws()
            && a.starvedGames() == b.starvedGames() && a.busySiblingGames() == b.busySiblingGames()
            && a.stoppedGames() == b.stoppedGames() && a.suspendedGames().size() == b.suspendedGames().size()
            && a.searchComplete() == b.searchComplete();
        if (same)
            for (final String key : a.keys())
                same &= Arrays.equals(a.get(key).toArray(), b.get(key).toArray());
        if (!same)
            throw new IllegalStateException(what + ": not identical");
    }

    private static String search(final Map<String, String> row)
    {
        return row.get("agent") + ":" + row.get("game");
    }

    /** A game's identity in the audit log. */
    private static String id(final Map<String, String> row)
    {
        return row.get("series") + "@" + row.get("start_ms") + "-" + row.get("end_ms");
    }

    private static List<Map<String, String>> read(final Path file) throws IOException
    {
        final List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        final List<String> columns = parse(lines.get(0));
        final List<Map<String, String>> rows = new ArrayList<Map<String, String>>();
        for (final String line : lines.subList(1, lines.size()))
        {
            if (line.isEmpty())
                continue;
            final List<String> values = parse(line);
            final Map<String, String> row = new HashMap<String, String>();
            for (int i = 0; i < Math.min(columns.size(), values.size()); ++i)
                row.put(columns.get(i), values.get(i));
            rows.add(row);
        }
        return rows;
    }

    /** Splits one CSV line; fields may be double-quoted (no quotes inside). */
    private static List<String> parse(final String line)
    {
        final List<String> fields = new ArrayList<String>();
        final StringBuilder field = new StringBuilder();
        boolean quoted = false;
        for (final char c : line.replace("﻿", "").toCharArray())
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
