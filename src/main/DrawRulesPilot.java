package main;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import game.Game;
import other.AI;
import other.GameLoader;
import other.context.Context;
import other.model.Model;
import other.trial.Trial;

/**
 * Validates {@link OfficialDrawRules} before the experiment uses them: plays
 * games between agents with alphas drawn from the experiment's grid (as in the
 * real searches), with the experiment's step caps, and records how each game
 * ended: by the game's own rules, by which official draw rule, or at the cap.
 *
 * <p>Resumable like {@link GameLengthPilot}. Usage: {@code java main.DrawRulesPilot
 * [--games-per-cell N] [--thinking S] [--threads N] [--out file.csv] [Game.lud ...]}</p>
 */
public final class DrawRulesPilot
{
    private static final float[] ALPHAS = {15.625f, 250.0f, 500.0f, 750.0f, 984.375f};
    private static final float ALPHA_BETA_SUM = 1000.0f;
    private static final List<String> DEFAULT_GAMES = Arrays.asList(
        "Xiangqi.lud", "Shogi.lud", "Chess.lud", "International Draughts.lud", "English Draughts.lud");

    private DrawRulesPilot() {}

    private static final class Task
    {
        final int id;
        final String gameName;
        final ResumableDifficultySearch.AgentKind kind;
        final float starterAlpha;
        final float followerAlpha;

        Task(final int id, final String gameName, final ResumableDifficultySearch.AgentKind kind,
            final float starterAlpha, final float followerAlpha)
        {
            this.id = id;
            this.gameName = gameName;
            this.kind = kind;
            this.starterAlpha = starterAlpha;
            this.followerAlpha = followerAlpha;
        }
    }

    public static void main(final String[] args) throws Exception
    {
        int gamesPerCell = 6;
        double thinking = 1.0;
        int threads = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
        Path out = Paths.get("build", "pilot", "draw-rules.csv");
        final List<String> games = new ArrayList<String>();
        for (int i = 0; i < args.length; ++i)
        {
            switch (args[i])
            {
                case "--games-per-cell": gamesPerCell = Integer.parseInt(args[++i]); break;
                case "--thinking": thinking = Double.parseDouble(args[++i]); break;
                case "--threads": threads = Integer.parseInt(args[++i]); break;
                case "--out": out = Paths.get(args[++i]); break;
                default: games.add(args[i]);
            }
        }
        if (games.isEmpty())
            games.addAll(DEFAULT_GAMES);

        final Random random = new Random(20261026L);
        final List<Task> tasks = new ArrayList<Task>();
        int id = 0;
        for (int i = 0; i < gamesPerCell; ++i)
            for (final String game : games)
                for (final ResumableDifficultySearch.AgentKind kind : ResumableDifficultySearch.AgentKind.values())
                    tasks.add(new Task(id++, game, kind,
                        ALPHAS[random.nextInt(ALPHAS.length)], ALPHAS[random.nextInt(ALPHAS.length)]));
        Collections.shuffle(tasks, random);

        Files.createDirectories(out.toAbsolutePath().getParent());
        final boolean existed = Files.exists(out);
        final Set<Integer> done = new HashSet<Integer>();
        if (existed)
            for (final String line : Files.readAllLines(out, StandardCharsets.UTF_8))
                if (!line.isEmpty() && Character.isDigit(line.charAt(0)))
                    done.add(Integer.valueOf(line.substring(0, line.indexOf(','))));
        final java.io.PrintWriter csv = new java.io.PrintWriter(Files.newBufferedWriter(out, StandardCharsets.UTF_8,
            StandardOpenOption.CREATE, StandardOpenOption.APPEND), true);
        if (!existed)
            csv.println("task_id,game,agent,starter_alpha,follower_alpha,thinking_s,max_steps,steps,end");
        System.out.println(tasks.size() + " draw-rules pilot games, " + done.size() + " already done.");

        final double thinkingTime = thinking;
        final ThreadLocal<Map<String, Game>> loaded = ThreadLocal.withInitial(HashMap::new);
        final ExecutorService pool = Executors.newFixedThreadPool(threads);
        final List<Future<?>> futures = new ArrayList<Future<?>>();
        for (final Task task : tasks)
        {
            if (done.contains(Integer.valueOf(task.id)))
                continue;
            futures.add(pool.submit(() ->
            {
                final Game game = loaded.get().computeIfAbsent(task.gameName, DrawRulesPilot::load);
                final int cap = ExperimentMatrix.GAMES.get(task.gameName).maxSteps(task.kind);
                final String[] r = play(game, task, thinkingTime, cap);
                synchronized (csv)
                {
                    csv.println(String.format(Locale.ROOT, "%d,%s,%s,%s,%s,%s,%d,%s,%s",
                        task.id, task.gameName, task.kind, task.starterAlpha, task.followerAlpha,
                        thinkingTime, cap, r[0], r[1]));
                }
                System.out.println(task.gameName + " " + task.kind + " steps=" + r[0] + " end=" + r[1]);
                return null;
            }));
        }
        pool.shutdown();
        for (final Future<?> future : futures)
            future.get();
        csv.close();
        System.out.println("Draw-rules pilot finished: " + out.toAbsolutePath());
    }

    private static Game load(final String name)
    {
        synchronized (DrawRulesPilot.class)
        {
            return GameLoader.loadGameFromName(name);
        }
    }

    /** Returns {steps, end} where end is NATURAL, CAP or the official rule's reason. */
    private static String[] play(final Game game, final Task task, final double thinking, final int cap)
    {
        final Trial trial = new Trial(game);
        final Context context = new Context(game, trial);
        game.start(context);
        final int starter = context.state().mover();
        final int follower = MatchAccounting.otherPlayer(starter);
        final AI starterAgent = agent(task.kind, task.starterAlpha);
        final AI followerAgent = agent(task.kind, task.followerAlpha);
        final OfficialDrawRules rules = OfficialDrawRules.forGame(task.gameName);
        final OfficialDrawRules.Tracker tracker = rules == null ? null : rules.newTracker(game);
        try
        {
            final List<AI> ais = MatchAccounting.assignTwoPlayerSlots(starterAgent, followerAgent, starter);
            starterAgent.initAI(game, starter);
            followerAgent.initAI(game, follower);
            if (tracker != null)
                tracker.start(context);
            final Model model = context.model();
            int steps = 0;
            while (!trial.over() && steps < cap)
            {
                model.startNewStep(context, ais, thinking);
                steps++;
                if (tracker != null && !trial.over())
                {
                    final OfficialDrawRules.Reason reason = tracker.afterPly(context);
                    if (reason != null)
                        return new String[] {String.valueOf(steps), reason.name()};
                }
            }
            return new String[] {String.valueOf(steps), trial.over() ? "NATURAL" : "CAP"};
        }
        finally
        {
            starterAgent.closeAI();
            followerAgent.closeAI();
        }
    }

    private static AI agent(final ResumableDifficultySearch.AgentKind kind, final float alpha)
    {
        final float beta = ALPHA_BETA_SUM - alpha;
        return kind == ResumableDifficultySearch.AgentKind.UCT
            ? new BetaStochasticUCT(alpha, beta, false)
            : new BetaStochasticMinimax(alpha, beta, false);
    }
}
