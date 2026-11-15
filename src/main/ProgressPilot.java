package main;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;

import game.Game;
import other.context.Context;

/**
 * Game-length benchmark with near-best play: both players use the strongest
 * configuration of the experiment's alpha grid (alpha 984.375, beta 15.625),
 * at the experiment's thinking times. Used to choose per-game max-steps caps,
 * and to check whether a no-progress draw rule would be safe: the number of
 * pieces on the board is tracked every ply.
 *
 * <p>Per game it records the longest run of consecutive plies in which the
 * board piece count did not change (for games that end, a draw rule must be
 * longer than this so it never cuts them) and the ply at which the count last
 * changed (for games that do not end, how soon such a rule would stop them).</p>
 *
 * <p>Resumable (see {@link PilotRunner}). Usage: {@code java main.ProgressPilot
 * [--games-per-cell N] [--thinking S1,S2] [--alpha A] [--hard-cap N] [--threads N]
 * [--list-first N] [--out file.csv] [Game.lud ...]}</p>
 */
public final class ProgressPilot
{
    private ProgressPilot() {}

    public static void main(final String[] args) throws Exception
    {
        final PilotRunner.Options options =
            new PilotRunner.Options(12, new double[] {1.0, 5.0}, 2000, Paths.get("build", "pilot", "progress.csv"));
        final Map<String, String> extra =
            options.parse(args, new ArrayList<String>(ExperimentMatrix.GAMES.keySet()), "--alpha", "--list-first");
        final float alpha = extra.containsKey("--alpha") ? Float.parseFloat(extra.get("--alpha")) : 984.375f;
        final int listFirst = extra.containsKey("--list-first") ? Integer.parseInt(extra.get("--list-first")) : -1;

        // All games of the first thinking time before the next; mixed order within.
        final Random random = new Random(20261024L);
        final List<PilotRunner.Task> tasks = new ArrayList<PilotRunner.Task>();
        int id = 0;
        for (final double thinking : options.thinkingTimes)
        {
            final List<PilotRunner.Task> block = new ArrayList<PilotRunner.Task>();
            for (int i = 0; i < options.gamesPerCell; ++i)
                for (final String game : options.games)
                    for (final ResumableDifficultySearch.AgentKind kind : ResumableDifficultySearch.AgentKind.values())
                        block.add(new PilotRunner.Task(id++, game, kind, alpha, alpha, thinking));
            Collections.shuffle(block, random);
            tasks.addAll(block);
        }

        if (listFirst >= 0)
        {
            // Queue order = start order (the pool is FIFO): prints the first N task ids.
            final StringBuilder ids = new StringBuilder();
            for (int i = 0; i < Math.min(listFirst, tasks.size()); ++i)
                ids.append(i == 0 ? "" : " ").append(tasks.get(i).id);
            System.out.println(ids);
            return;
        }

        final int cap = options.hardCap;
        PilotRunner.run("Progress pilot", tasks, options,
            "task_id,game,agent,starter_alpha,follower_alpha,thinking_s,hard_cap,steps,finished,"
                + "max_no_change_run,last_change_step,start_pieces,end_pieces",
            (task, game) ->
            {
                final PieceCounts counts = new PieceCounts(game);
                final MatchPlayer.Result result = task.play(game, cap, null, counts);
                final boolean finished = result.end == MatchPlayer.End.NATURAL;
                System.out.println(task.gameName + " " + task.kind + " " + task.thinking + "s steps=" + result.steps
                    + (finished ? "" : " (hit hard cap)") + " maxNoChange=" + counts.maxRun
                    + " lastChange=" + counts.lastChange);
                return task.csvPrefix(cap) + "," + result.steps + "," + finished + "," + counts.maxRun + ","
                    + counts.lastChange + "," + counts.startPieces + "," + counts.pieces;
            });
    }

    /** Tracks the board piece count over one game. */
    private static final class PieceCounts implements MatchPlayer.PlyObserver
    {
        private final Game game;
        int startPieces;
        int pieces;
        /** Current and longest run of plies without a change in the count. */
        int run;
        int maxRun;
        /** Ply at which the count last changed. */
        int lastChange;

        PieceCounts(final Game game)
        {
            this.game = game;
        }

        @Override
        public void start(final Context context)
        {
            startPieces = BoardPieces.count(game, context);
            pieces = startPieces;
        }

        @Override
        public void afterPly(final Context context, final int steps)
        {
            final int now = BoardPieces.count(game, context);
            if (now != pieces)
            {
                pieces = now;
                run = 0;
                lastChange = steps;
            }
            else
            {
                run++;
                maxRun = Math.max(maxRun, run);
            }
        }
    }
}
