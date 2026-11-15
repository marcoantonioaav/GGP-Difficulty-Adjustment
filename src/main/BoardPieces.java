package main;
import game.Game;
import game.types.board.SiteType;
import other.context.Context;
import other.state.container.ContainerState;

/**
 * Counts the pieces on the main board. A capture changes this count, so a long
 * run of plies with an unchanged count means no captures (no progress).
 */
public final class BoardPieces
{
    private BoardPieces() {}

    /** Pieces on the main board, for the board's default site type. */
    public static int count(final Game game, final Context context)
    {
        final SiteType type = game.board().defaultSite();
        final int numSites = game.board().topology().getGraphElements(type).size();
        final ContainerState cs = context.containerState(0);
        final boolean stacking = game.isStacking();
        int count = 0;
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
}
