package main;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Measures how long games last when played by the experiment's own agents,
 * to choose a per-game max-steps cap that (almost) never cuts a game short.
 *
 * <p>Each game is played with no practical cap (only {@code --hard-cap}),
 * between two Beta-stochastic agents of the same kind whose alpha is drawn
 * from the experiment's alpha grid, at one or more thinking times (all games
 * of the first thinking time are played before the next). The experiment
 * itself also records real game lengths, so the cut-off rate can be checked
 * during the real run.</p>
 *
 * <p>Resumable (see {@link PilotRunner}). Usage: {@code java main.GameLengthPilot
 * [--games-per-cell N] [--thinking S1,S2,...] [--hard-cap N] [--threads N]
 * [--out file.csv] [Game.lud ...]}</p>
 */
public final class GameLengthPilot
{
    private GameLengthPilot() {}

    public static void main(final String[] args) throws Exception
    {
        final PilotRunner.Options options =
            new PilotRunner.Options(12, new double[] {1.0, 5.0}, 2000, Paths.get("build", "pilot", "game-lengths.csv"));
        options.parse(args, new ArrayList<String>(ExperimentMatrix.GAMES.keySet()));

        final Random random = new Random(20261022L);
        final List<PilotRunner.Task> tasks = new ArrayList<PilotRunner.Task>();
        for (final double thinking : options.thinkingTimes)
        {
            final List<PilotRunner.Task> block = new ArrayList<PilotRunner.Task>();
            for (int i = 0; i < options.gamesPerCell; ++i)
                for (final String game : options.games)
                    for (final ResumableDifficultySearch.AgentKind kind : ResumableDifficultySearch.AgentKind.values())
                        block.add(new PilotRunner.Task(-1, game, kind,
                            PilotRunner.randomAlpha(random), PilotRunner.randomAlpha(random), thinking));
            // Mixed order, so every game type has some results early on.
            Collections.shuffle(block, random);
            tasks.addAll(block);
        }
        // Ids are positions in the final order.
        for (int i = 0; i < tasks.size(); ++i)
            tasks.set(i, tasks.get(i).withId(i));

        final int cap = options.hardCap;
        PilotRunner.run("Pilot", tasks, options,
            "task_id,game,agent,starter_alpha,follower_alpha,thinking_s,hard_cap,steps,finished",
            (task, game) ->
            {
                final MatchPlayer.Result result = task.play(game, cap, null, null);
                final boolean finished = result.end == MatchPlayer.End.NATURAL;
                System.out.println(task.gameName + " " + task.kind + " " + task.thinking + "s steps=" + result.steps
                    + (finished ? "" : " (hit hard cap)"));
                return task.csvPrefix(cap) + "," + result.steps + "," + finished;
            });
    }
}
