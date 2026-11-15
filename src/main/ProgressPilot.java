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
import game.types.board.SiteType;
import other.AI;
import other.GameLoader;
import other.context.Context;
import other.model.Model;
import other.state.container.ContainerState;
import other.trial.Trial;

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
 * <p>Resumable like {@link GameLengthPilot}. Usage: {@code java main.ProgressPilot
 * [--games-per-cell N] [--thinking S1,S2] [--alpha A] [--hard-cap N] [--threads N]
 * [--out file.csv] [Game.lud ...]}</p>
 */
public final class ProgressPilot
{
    private static final float ALPHA_BETA_SUM = 1000.0f;

    private static final List<String> DEFAULT_GAMES = Arrays.asList(
        "Go.lud", "Xiangqi.lud", "Shogi.lud", "Chess.lud", "International Draughts.lud",
        "English Draughts.lud", "Fanorona.lud", "Reversi.lud", "Connect Four.lud"
    );

    private ProgressPilot() {}

    private static final class Task
    {
        final int id;
        final String gameName;
        final ResumableDifficultySearch.AgentKind kind;
        final float starterAlpha;
        final float followerAlpha;
        final double thinking;

        Task(final int id, final String gameName, final ResumableDifficultySearch.AgentKind kind,
            final float starterAlpha, final float followerAlpha, final double thinking)
        {
            this.thinking = thinking;
            this.id = id;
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
        float alpha = 984.375f;
        int hardCap = 2000;
        int listFirst = -1;
        int threads = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
        Path out = Paths.get("build", "pilot", "progress.csv");
        final List<String> games = new ArrayList<String>();
        for (int i = 0; i < args.length; ++i)
        {
            switch (args[i])
            {
                case "--games-per-cell": gamesPerCell = Integer.parseInt(args[++i]); break;
                case "--thinking":
                    thinkingTimes = Arrays.stream(args[++i].split(",")).mapToDouble(Double::parseDouble).toArray();
                    break;
                case "--alpha": alpha = Float.parseFloat(args[++i]); break;
                case "--list-first": listFirst = Integer.parseInt(args[++i]); break;
                case "--hard-cap": hardCap = Integer.parseInt(args[++i]); break;
                case "--threads": threads = Integer.parseInt(args[++i]); break;
                case "--out": out = Paths.get(args[++i]); break;
                default: games.add(args[i]);
            }
        }
        if (games.isEmpty())
            games.addAll(DEFAULT_GAMES);

        // All games of the first thinking time before the next; mixed order within.
        final Random random = new Random(20261024L);
        final List<Task> tasks = new ArrayList<Task>();
        int id = 0;
        for (final double thinking : thinkingTimes)
        {
            final List<Task> block = new ArrayList<Task>();
            for (int i = 0; i < gamesPerCell; ++i)
                for (final String game : games)
                    for (final ResumableDifficultySearch.AgentKind kind : ResumableDifficultySearch.AgentKind.values())
                        block.add(new Task(id++, game, kind, alpha, alpha, thinking));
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
            csv.println("task_id,game,agent,starter_alpha,follower_alpha,thinking_s,hard_cap,steps,finished,"
                + "max_no_change_run,last_change_step,start_pieces,end_pieces");
        System.out.println(tasks.size() + " progress-pilot games, " + done.size() + " already done.");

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
                final Game game = loaded.get().computeIfAbsent(task.gameName, ProgressPilot::load);
                final int[] r = play(game, task, task.thinking, cap);
                synchronized (csv)
                {
                    csv.println(String.format(Locale.ROOT, "%d,%s,%s,%s,%s,%s,%d,%d,%s,%d,%d,%d,%d",
                        task.id, task.gameName, task.kind, task.starterAlpha, task.followerAlpha,
                        task.thinking, cap, r[0], r[1] == 1, r[2], r[3], r[4], r[5]));
                }
                System.out.println(task.gameName + " " + task.kind + " " + task.thinking + "s steps=" + r[0]
                    + (r[1] == 1 ? "" : " (hit hard cap)") + " maxNoChange=" + r[2] + " lastChange=" + r[3]);
                return null;
            }));
        }
        pool.shutdown();
        for (final Future<?> future : futures)
            future.get();
        csv.close();
        System.out.println("Progress pilot finished: " + out.toAbsolutePath());
    }

    private static Game load(final String name)
    {
        synchronized (ProgressPilot.class)
        {
            return GameLoader.loadGameFromName(name);
        }
    }

    /** Pieces on the main board, for the board's default site type. */
    private static int boardPieces(final Game game, final Context context)
    {
        final SiteType type = game.board().defaultSite();
        final int numSites = game.board().topology().getGraphElements(type).size();
        final ContainerState cs = context.containerState(0);
        int count = 0;
        final boolean stacking = game.isStacking();
        for (int site = 0; site < numSites; ++site)
        {
            // Stacking games (e.g. Ludii's Connect Four columns) hold several pieces per site.
            if (stacking)
                count += cs.sizeStack(site, type);
            else if (!cs.isEmpty(site, type))
                count++;
        }
        return count;
    }

    /** Returns {steps, finished, maxNoChangeRun, lastChangeStep, startPieces, endPieces}. */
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
            final int startPieces = boardPieces(game, context);
            int pieces = startPieces;
            int steps = 0;
            int run = 0;
            int maxRun = 0;
            int lastChange = 0;
            while (!trial.over() && steps < hardCap)
            {
                model.startNewStep(context, ais, thinking);
                steps++;
                final int now = boardPieces(game, context);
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
            return new int[] {steps, trial.over() ? 1 : 0, maxRun, lastChange, startPieces, pieces};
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
