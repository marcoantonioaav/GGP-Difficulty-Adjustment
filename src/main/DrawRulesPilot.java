package main;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Validates {@link OfficialDrawRules} before the experiment uses them: plays
 * games between agents with alphas drawn from the experiment's grid (as in the
 * real searches), with the experiment's step caps, and records how each game
 * ended: by the game's own rules, by which official draw rule, or at the cap.
 *
 * <p>Resumable (see {@link PilotRunner}). Usage: {@code java main.DrawRulesPilot
 * [--games-per-cell N] [--thinking S] [--threads N] [--out file.csv] [Game.lud ...]}</p>
 */
public final class DrawRulesPilot
{
    private DrawRulesPilot() {}

    public static void main(final String[] args) throws Exception
    {
        final PilotRunner.Options options =
            new PilotRunner.Options(6, new double[] {1.0}, 0, Paths.get("build", "pilot", "draw-rules.csv"));
        // Default: the games that have official draw rules.
        final List<String> ruleGames = new ArrayList<String>();
        for (final String game : ExperimentMatrix.GAMES.keySet())
            if (OfficialDrawRules.forGame(game) != null)
                ruleGames.add(game);
        options.parse(args, ruleGames);
        final double thinking = options.thinkingTimes[0];

        final Random random = new Random(20261026L);
        final List<PilotRunner.Task> tasks = new ArrayList<PilotRunner.Task>();
        int id = 0;
        for (int i = 0; i < options.gamesPerCell; ++i)
            for (final String game : options.games)
                for (final ResumableDifficultySearch.AgentKind kind : ResumableDifficultySearch.AgentKind.values())
                    tasks.add(new PilotRunner.Task(id++, game, kind,
                        PilotRunner.randomAlpha(random), PilotRunner.randomAlpha(random), thinking));
        Collections.shuffle(tasks, random);

        PilotRunner.run("Draw-rules pilot", tasks, options,
            "task_id,game,agent,starter_alpha,follower_alpha,thinking_s,max_steps,steps,end",
            (task, game) ->
            {
                final int cap = ExperimentMatrix.GAMES.get(task.gameName).maxSteps(task.kind);
                final MatchPlayer.Result result =
                    task.play(game, cap, OfficialDrawRules.forGame(task.gameName), null);
                final String end = result.end == MatchPlayer.End.RULE_DRAW ? result.ruleReason.name()
                    : result.end == MatchPlayer.End.STEP_CAP ? "CAP" : "NATURAL";
                System.out.println(task.gameName + " " + task.kind + " steps=" + result.steps + " end=" + end);
                return task.csvPrefix(cap) + "," + result.steps + "," + end;
            });
    }
}
