package main;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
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

/**
 * Shared machinery of the pilots ({@link GameLengthPilot}, {@link ProgressPilot},
 * {@link DrawRulesPilot}): command-line options, the task list, and a
 * resumable CSV.
 *
 * <p>Every game is a {@link Task} with a deterministic id (same arguments give
 * the same task list); on restart, ids already in the CSV are skipped.</p>
 */
final class PilotRunner
{
    /** The experiment's alpha grid: alpha + beta = 1000. */
    static final float ALPHA_BETA_SUM = 1000.0f;
    static final float[] ALPHAS = {15.625f, 250.0f, 500.0f, 750.0f, 984.375f};

    private PilotRunner() {}

    /** An alpha drawn uniformly from {@link #ALPHAS}. */
    static float randomAlpha(final Random random)
    {
        return ALPHAS[random.nextInt(ALPHAS.length)];
    }

    /** Options common to the pilots; construct with the pilot's defaults, then {@link #parse}. */
    static final class Options
    {
        int gamesPerCell;
        double[] thinkingTimes;
        int hardCap;
        int threads = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
        Path out;
        final List<String> games = new ArrayList<String>();

        Options(final int gamesPerCell, final double[] thinkingTimes, final int hardCap, final Path out)
        {
            this.gamesPerCell = gamesPerCell;
            this.thinkingTimes = thinkingTimes;
            this.hardCap = hardCap;
            this.out = out;
        }

        /**
         * Reads {@code --games-per-cell N}, {@code --thinking S1,S2,...},
         * {@code --hard-cap N}, {@code --threads N}, {@code --out file.csv} and
         * game names (default: every game of the experiment). Returns the values
         * of the pilot's own {@code extraFlags}, by flag.
         */
        Map<String, String> parse(final String[] args, final List<String> defaultGames, final String... extraFlags)
        {
            final Map<String, String> extra = new HashMap<String, String>();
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
                    default:
                        if (Arrays.asList(extraFlags).contains(args[i]))
                            extra.put(args[i], args[++i]);
                        else
                            games.add(args[i]);
                }
            }
            if (games.isEmpty())
                games.addAll(defaultGames);
            return extra;
        }
    }

    /** One pilot game. */
    static final class Task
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
            this.id = id;
            this.gameName = gameName;
            this.kind = kind;
            this.starterAlpha = starterAlpha;
            this.followerAlpha = followerAlpha;
            this.thinking = thinking;
        }

        Task withId(final int newId)
        {
            return new Task(newId, gameName, kind, starterAlpha, followerAlpha, thinking);
        }

        /** Plays this task's game with the experiment's agents and step loop. */
        MatchPlayer.Result play(
            final Game game,
            final int maxSteps,
            final OfficialDrawRules rules,
            final MatchPlayer.PlyObserver observer)
        {
            return MatchPlayer.play(game, agent(starterAlpha), agent(followerAlpha), thinking, maxSteps, rules, observer);
        }

        /** The CSV columns every pilot starts with: id, game, agent, alphas, thinking time, cap. */
        String csvPrefix(final int cap)
        {
            return String.format(Locale.ROOT, "%d,%s,%s,%s,%s,%s,%d",
                id, gameName, kind, starterAlpha, followerAlpha, thinking, cap);
        }

        private AI agent(final float alpha)
        {
            return kind.createAgent(new BetaConfig(alpha, ALPHA_BETA_SUM - alpha), false);
        }
    }

    /** Plays one task and returns its CSV line. */
    interface TaskBody
    {
        String play(Task task, Game game);
    }

    /**
     * Plays every task whose id is not yet in {@code options.out}, on
     * {@code options.threads} threads, appending one CSV line per game.
     */
    static void run(
        final String label,
        final List<Task> tasks,
        final Options options,
        final String csvHeader,
        final TaskBody body) throws Exception
    {
        final Path out = options.out;
        Files.createDirectories(out.toAbsolutePath().getParent());
        final boolean existed = Files.exists(out);
        final Set<Integer> done = existed ? doneIds(out) : new HashSet<Integer>();
        final PrintWriter csv = new PrintWriter(Files.newBufferedWriter(out, StandardCharsets.UTF_8,
            StandardOpenOption.CREATE, StandardOpenOption.APPEND), true);
        if (!existed)
            csv.println(csvHeader);
        System.out.println(tasks.size() + " " + label + " games, " + done.size() + " already done.");

        // One Game instance per thread and game.
        final ThreadLocal<Map<String, Game>> loaded = ThreadLocal.withInitial(HashMap::new);
        final ExecutorService pool = Executors.newFixedThreadPool(options.threads);
        final List<Future<?>> futures = new ArrayList<Future<?>>();
        for (final Task task : tasks)
        {
            if (done.contains(Integer.valueOf(task.id)))
                continue;
            futures.add(pool.submit(() ->
            {
                final Game game = loaded.get().computeIfAbsent(task.gameName, MatchPlayer::loadGame);
                final String line = body.play(task, game);
                synchronized (csv)
                {
                    csv.println(line);
                }
                return null;
            }));
        }
        pool.shutdown();
        for (final Future<?> future : futures)
            future.get();
        csv.close();
        System.out.println(label + " finished: " + out.toAbsolutePath());
    }

    /** Task ids already in the CSV. */
    private static Set<Integer> doneIds(final Path csv) throws IOException
    {
        final Set<Integer> done = new HashSet<Integer>();
        for (final String line : Files.readAllLines(csv, StandardCharsets.UTF_8))
            if (!line.isEmpty() && Character.isDigit(line.charAt(0)))
                done.add(Integer.valueOf(line.substring(0, line.indexOf(','))));
        return done;
    }
}
