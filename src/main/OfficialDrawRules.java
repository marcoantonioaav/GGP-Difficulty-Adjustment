package main;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import game.Game;
import game.equipment.component.Component;
import game.types.board.SiteType;
import other.context.Context;
import other.state.container.ContainerState;

/**
 * Official draw rules that Ludii 1.3.2's game definitions leave out.
 *
 * <p>Ludii's versions of these games end only by a win (Chess also has its
 * 50-move rule and stalemate), so positions that the official rules declare
 * drawn are played forever. A {@link Tracker} is updated after every ply and
 * says when the official rules would end the game in a draw.</p>
 *
 * <ul>
 * <li>Chess (FIDE): threefold repetition; dead position by insufficient material
 *     (K-K, K+minor-K, K+B-K+B with bishops on the same colour). The 50-move rule
 *     and stalemate are already in Ludii's Chess.lud.</li>
 * <li>Xiangqi: threefold repetition; 60 moves (120 plies) without a capture.
 *     Simplification: perpetual check/chase, a loss under Asian rules, is a draw.</li>
 * <li>Shogi (JSA): sennichite, the same position (board, pieces in hand, side to
 *     move) four times. Simplification: perpetual check is a draw, not a loss;
 *     the impasse (jishogi) point rule is not modelled.</li>
 * <li>English Draughts (WCDF): threefold repetition; 40-move rule, 40 moves each
 *     (80 plies) without a capture or a man (uncrowned piece) move.</li>
 * <li>International Draughts (FMJD): threefold repetition; 25 moves each (50 plies)
 *     of only king moves without a capture; endgames of three pieces including a
 *     king against a lone king are drawn after 16 moves each (32 plies), and
 *     two-or-fewer pieces with a king against a lone king after 5 moves each (10 plies).</li>
 * </ul>
 *
 * <p>Go (superko, two passes), Reversi, Connect Four and Fanorona need nothing.</p>
 */
public final class OfficialDrawRules
{
    /** Identifies this rule set in checkpoint signatures. */
    public static final String VERSION = "official-draw-rules-v1";

    final int repetitionsForDraw;
    final int noProgressPlies;
    /** Name (without player number) of the piece whose moves count as progress, e.g. a draughts man. */
    final String progressPiece;
    final boolean chessDeadPosition;
    final boolean fmjdEndgames;

    private OfficialDrawRules(
        final int repetitionsForDraw,
        final int noProgressPlies,
        final String progressPiece,
        final boolean chessDeadPosition,
        final boolean fmjdEndgames)
    {
        this.repetitionsForDraw = repetitionsForDraw;
        this.noProgressPlies = noProgressPlies;
        this.progressPiece = progressPiece;
        this.chessDeadPosition = chessDeadPosition;
        this.fmjdEndgames = fmjdEndgames;
    }

    private static final Map<String, OfficialDrawRules> RULES = new HashMap<String, OfficialDrawRules>();
    static
    {
        RULES.put("Chess.lud", new OfficialDrawRules(3, 0, null, true, false));
        RULES.put("Xiangqi.lud", new OfficialDrawRules(3, 120, null, false, false));
        RULES.put("Shogi.lud", new OfficialDrawRules(4, 0, null, false, false));
        RULES.put("English Draughts.lud", new OfficialDrawRules(3, 80, "Counter", false, false));
        RULES.put("International Draughts.lud", new OfficialDrawRules(3, 50, "Counter", false, true));
    }

    /** The missing official draw rules for this game, or null if there are none. */
    public static OfficialDrawRules forGame(final String gameName)
    {
        return RULES.get(gameName);
    }

    public Tracker newTracker(final Game game)
    {
        return new Tracker(game);
    }

    /** Why a tracker ended a game. */
    public enum Reason
    {
        REPETITION,
        NO_PROGRESS,
        DEAD_POSITION,
        ENDGAME_LIMIT
    }

    /** Per-game state. Call {@link #afterPly} after every ply; non-null means draw. */
    public final class Tracker
    {
        private final Game game;
        private final SiteType type;
        private final int numSites;
        private final Map<Long, Integer> positionCounts = new HashMap<Long, Integer>();
        private int pliesWithoutProgress;
        private int endgamePlies;
        private int lastPieceCount = -1;
        private long lastProgressSignature;
        private String lastEndgame;

        Tracker(final Game game)
        {
            this.game = game;
            this.type = game.board().defaultSite();
            this.numSites = game.board().topology().getGraphElements(type).size();
        }

        /** Records the initial position. */
        public void start(final Context context)
        {
            snapshot(context, true);
        }

        public Reason afterPly(final Context context)
        {
            return snapshot(context, false);
        }

        private Reason snapshot(final Context context, final boolean first)
        {
            final ContainerState cs = context.containerState(0);
            final Component[] components = game.equipment().components();

            int pieces = 0;
            long progressSignature = 17L;
            // Chess material / FMJD endgame bookkeeping, per player 1 and 2.
            final int[] total = new int[3];
            final int[] kings = new int[3];
            final List<String> minors = new ArrayList<String>();
            final List<Integer> bishopColours = new ArrayList<Integer>();
            boolean onlyKingsAndMinors = true;

            for (int site = 0; site < numSites; ++site)
            {
                final int what = cs.what(site, type);
                if (what <= 0)
                    continue;
                pieces++;
                final Component piece = components[what];
                final String name = piece.getNameWithoutNumber();
                final int owner = piece.owner();
                if (owner == 1 || owner == 2)
                    total[owner]++;
                if (progressPiece != null && progressPiece.equals(name))
                    progressSignature = progressSignature * 31L + site * 2L + owner;
                if (chessDeadPosition)
                {
                    if ("King".equals(name))
                        continue;
                    if ("Bishop".equals(name) || "Knight".equals(name))
                    {
                        minors.add(name);
                        if ("Bishop".equals(name))
                            bishopColours.add(Integer.valueOf(((site / 8) + (site % 8)) % 2));
                    }
                    else
                        onlyKingsAndMinors = false;
                }
                if (fmjdEndgames && "DoubleCounter".equals(name) && (owner == 1 || owner == 2))
                    kings[owner]++;
            }

            // Progress: a capture (piece count changes) or a move by the progress piece.
            final boolean progress = first
                || pieces != lastPieceCount
                || (progressPiece != null && progressSignature != lastProgressSignature);
            lastPieceCount = pieces;
            lastProgressSignature = progressSignature;
            if (first)
                positionCounts.clear();

            if (progress)
            {
                pliesWithoutProgress = 0;
                // An irreversible move: earlier positions can never come back.
                positionCounts.clear();
            }
            else
            {
                pliesWithoutProgress++;
            }

            if (repetitionsForDraw > 0)
            {
                final long position = context.state().fullHash();
                final int seen = positionCounts.merge(Long.valueOf(position), Integer.valueOf(1), Integer::sum).intValue();
                if (!first && seen >= repetitionsForDraw)
                    return Reason.REPETITION;
            }
            if (first)
                return null;

            if (noProgressPlies > 0 && pliesWithoutProgress >= noProgressPlies)
                return Reason.NO_PROGRESS;

            if (chessDeadPosition && onlyKingsAndMinors)
            {
                if (minors.isEmpty() || minors.size() == 1)
                    return Reason.DEAD_POSITION;
                if (minors.size() == 2 && bishopColours.size() == 2
                    && bishopColours.get(0).equals(bishopColours.get(1))
                    && total[1] == 2 && total[2] == 2)
                    return Reason.DEAD_POSITION;
            }

            if (fmjdEndgames)
            {
                // One side has a lone king; the other a king and at most two more pieces.
                String endgame = null;
                int limit = 0;
                for (int strong = 1; strong <= 2; ++strong)
                {
                    final int weak = 3 - strong;
                    if (total[weak] == 1 && kings[weak] == 1 && kings[strong] >= 1 && total[strong] <= 3)
                    {
                        endgame = strong + ":" + total[strong] + ":" + kings[strong];
                        limit = total[strong] == 3 ? 32 : 10;
                    }
                }
                if (endgame == null)
                {
                    endgamePlies = 0;
                }
                else
                {
                    endgamePlies = endgame.equals(lastEndgame) ? endgamePlies + 1 : 1;
                    if (endgamePlies >= limit)
                    {
                        lastEndgame = endgame;
                        return Reason.ENDGAME_LIMIT;
                    }
                }
                lastEndgame = endgame;
            }
            return null;
        }
    }
}
