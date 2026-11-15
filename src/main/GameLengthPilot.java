package main;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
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
 * <p>Resumable: every game has a deterministic task id (same arguments give
 * the same task list); on restart, ids already in the CSV are skipped.</p>
 *
 * <p>Usage: {@code java main.GameLengthPilot [--games-per-cell N] [--thinking S1,S2,...]
 * [--hard-cap N] [--threads N] [--out file.csv] [Game.lud ...]}</p>
 */
public final class GameLengthPilot
{
    private static final float[] ALPHAS = {15.625f, 250.0f, 500.0f, 750.0f, 984.375f};
    private static final float ALPHA_BETA_SUM = 1000.0f;

    private static final List<String> DEFAULT_GAMES = Arrays.asList(
        "Go.lud", "Xiangqi.lud", "Shogi.lud", "Chess.lud", "International Draughts.lud",
        "English Draughts.lud", "Fanorona.lud", "Reversi.lud", "Connect Four.lud"
    );

    private GameLengthPilot() {}

    private static final class Task
    {
        final String gameName;
        final ResumableDifficultySearch.AgentKind kind;
        final float starterAlpha;
        final float followerAlpha;
        final double thinking;
        int id;

        Task(final String gameName, final ResumableDifficultySearch.AgentKind kind,
            final float starterAlpha, final float followerAlpha, final double thinking)
        {
            this.thinking = thinking;
            this.gameName = gameName;
            this.kind = kind;
            this.starterAlpha = starterAlpha;
            this.followerAlpha = followerAlpha;
        }
    }

    public static void main(final String[] args) throws Exception
    {
        int gamesPerCell = 12;
        double[] thinkingTimes = {1.0, 5.0};
        int hardCap = 2000;
        int threads = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
        Path out = Paths.get("build", "pilot", "game-lengths.csv");
        final List<String> games = new ArrayList<String>();

        for (int i = 0; i < args.length; ++i)
        {
            switch (args[i])
            {
                case "--games-per-cell": gamesPerCell = Integer.parseInt(args[++i]); break;
                case "--thinking":
                    thinkingTimes = Arrays.stream(args[++i].split(",")).mapToDouble(Double::parseDouble).toArray();
                    break;
                case "--hard-cap": hardCap = Integer.parseInt(args[++i]); break;
                case "--threads": threads = Integer.parseInt(args[++i]); break;
                case "--out": out = Paths.get(args[++i]); break;
                default: games.add(args[i]);
            }
        }
        if (games.isEmpty())
            games.addAll(DEFAULT_GAMES);

        final Random random = new Random(20261022L);
        final List<Task> tasks = new ArrayList<Task>();
        for (final double thinking : thinkingTimes)
        {
            final List<Task> block = new ArrayList<Task>();
            for (int i = 0; i < gamesPerCell; ++i)
                for (final String game : games)
                    for (final ResumableDifficultySearch.AgentKind kind : ResumableDifficultySearch.AgentKind.values())
                        block.add(new Task(game, kind,
                            ALPHAS[random.nextInt(ALPHAS.length)], ALPHAS[random.nextInt(ALPHAS.length)], thinking));
            // Mixed order, so every game type has some results early on.
            Collections.shuffle(block, random);
            tasks.addAll(block);
        }
        for (int i = 0; i < tasks.size(); ++i)
            tasks.get(i).id = i;

        Files.createDirectories(out.toAbsolutePath().getParent());
        final boolean existed = Files.exists(out);
        final java.util.Set<Integer> done = new java.util.HashSet<Integer>();
        if (existed)
            for (final String line : Files.readAllLines(out, StandardCharsets.UTF_8))
                if (!line.isEmpty() && Character.isDigit(line.charAt(0)))
                    done.add(Integer.valueOf(line.substring(0, line.indexOf(','))));
        final PrintWriter csv = new PrintWriter(Files.newBufferedWriter(out, StandardCharsets.UTF_8,
            java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND), true);
        if (!existed)
            csv.println("task_id,game,agent,starter_alpha,follower_alpha,thinking_s,hard_cap,steps,finished");
        System.out.println(tasks.size() + " pilot games, " + done.size() + " already done.");

        final int cap = hardCap;
        final ThreadLocal<Map<String, Game>> loaded = ThreadLocal.withInitial(HashMap::new);
        final ExecutorService pool = Executors.newFixedThreadPool(threads);
        final List<Future<?>> futures = new ArrayList<Future<?>>();
        for (final Task task : tasks)
        {
            if (done.contains(Integer.valueOf(task.id)))
                continue;
            futures.add(pool.submit(() ->
            {
                final Game game = loaded.get().computeIfAbsent(task.gameName, GameLengthPilot::load);
                final int[] result = play(game, task, task.thinking, cap);
                synchronized (csv)
                {
                    csv.println(String.format(Locale.ROOT, "%d,%s,%s,%s,%s,%s,%d,%d,%s",
                        task.id, task.gameName, task.kind, task.starterAlpha, task.followerAlpha,
                        task.thinking, cap, result[0], result[1] == 1));
                }
                System.out.println(task.gameName + " " + task.kind + " " + task.thinking + "s steps=" + result[0]
                    + (result[1] == 1 ? "" : " (hit hard cap)"));
                return null;
            }));
        }
        pool.shutdown();
        for (final Future<?> future : futures)
            future.get();
        csv.close();
        System.out.println("Pilot finished: " + out.toAbsolutePath());
    }

    private static Game load(final String name)
    {
        synchronized (GameLengthPilot.class)
        {
            return GameLoader.loadGameFromName(name);
        }
    }

    /** Returns {steps, finished ? 1 : 0}. Same step loop as the experiment. */
    private static int[] play(final Game game, final Task task, final double thinking, final int hardCap)
    {
        final Trial trial = new Trial(game);
        final Context context = new Context(game, trial);
        game.start(context);
        final int starter = context.state().mover();
        final int follower = MatchAccounting.otherPlayer(starter);
        final AI starterAgent = agent(task.kind, task.starterAlpha);
        final AI followerAgent = agent(task.kind, task.followerAlpha);
        try
        {
            final List<AI> ais = MatchAccounting.assignTwoPlayerSlots(starterAgent, followerAgent, starter);
            starterAgent.initAI(game, starter);
            followerAgent.initAI(game, follower);
            final Model model = context.model();
            int steps = 0;
            while (!trial.over() && steps < hardCap)
            {
                model.startNewStep(context, ais, thinking);
                steps++;
            }
            return new int[] {steps, trial.over() ? 1 : 0};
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
