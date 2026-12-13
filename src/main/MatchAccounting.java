package main;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure helper for balanced two-player match scheduling and result accounting.
 *
 * <p>The experiment stores every game's result from the perspective of the
 * agent that was deliberately assigned to move first. This class converts
 * Ludii player IDs into that perspective without relying on string parsing;
 * {@link OutcomeTally} turns stored results into each setting's.</p>
 */
public final class MatchAccounting
{
    public static final int PLAYER_ONE = 1;
    public static final int PLAYER_TWO = 2;

    private MatchAccounting() {}

    public static int otherPlayer(final int playerId)
    {
        if (playerId == PLAYER_ONE)
            return PLAYER_TWO;
        if (playerId == PLAYER_TWO)
            return PLAYER_ONE;
        throw new IllegalArgumentException("Expected Ludii player ID 1 or 2, got " + playerId);
    }

    /**
     * Builds Ludii's 1-based two-player slot list while assigning the requested
     * starter object to the actual initial mover. Index 0 is intentionally null.
     */
    public static <T> List<T> assignTwoPlayerSlots(
        final T starter,
        final T follower,
        final int starterPlayerId)
    {
        final int followerPlayerId = otherPlayer(starterPlayerId);
        final List<T> slots = new ArrayList<T>(3);
        slots.add(null);
        slots.add(null);
        slots.add(null);
        slots.set(starterPlayerId, starter);
        slots.set(followerPlayerId, follower);
        return slots;
    }


    /**
     * Returns the player/colour whose final ranking belongs to the requested
     * agent index. In ordinary games this is the identity mapping. Ludii games
     * with a swap rule may map player indices to different agent indices.
     */
    public static int playerControlledByAgent(
        final int agentId,
        final int playerOneAgentId,
        final int playerTwoAgentId)
    {
        if (agentId != PLAYER_ONE && agentId != PLAYER_TWO)
            throw new IllegalArgumentException("Expected agent ID 1 or 2, got " + agentId);
        if (playerOneAgentId != PLAYER_ONE && playerOneAgentId != PLAYER_TWO)
            throw new IllegalArgumentException(
                "Expected Player 1 to map to agent 1 or 2, got " + playerOneAgentId
            );
        if (playerTwoAgentId != PLAYER_ONE && playerTwoAgentId != PLAYER_TWO)
            throw new IllegalArgumentException(
                "Expected Player 2 to map to agent 1 or 2, got " + playerTwoAgentId
            );
        if (playerOneAgentId == playerTwoAgentId)
            throw new IllegalArgumentException(
                "Expected a one-to-one two-player player-to-agent mapping"
            );

        if (playerOneAgentId == agentId)
            return PLAYER_ONE;
        if (playerTwoAgentId == agentId)
            return PLAYER_TWO;
        throw new IllegalArgumentException("Agent " + agentId + " controls no player");
    }

    /**
     * Converts Ludii's final ranking to WIN/DRAW/LOSS from one player's
     * perspective. Ludii rankings are 1-based by player ID and lower is better.
     */
    public static byte outcomeForRanking(
        final double[] ranking,
        final int perspectivePlayerId)
    {
        if (perspectivePlayerId != PLAYER_ONE && perspectivePlayerId != PLAYER_TWO)
            throw new IllegalArgumentException(
                "Expected perspective player ID 1 or 2, got " + perspectivePlayerId
            );
        if (ranking == null || ranking.length <= PLAYER_TWO)
            throw new IllegalArgumentException("Expected a Ludii two-player ranking array");

        final int opponentPlayerId = otherPlayer(perspectivePlayerId);
        final double perspectiveRank = ranking[perspectivePlayerId];
        final double opponentRank = ranking[opponentPlayerId];

        if (!Double.isFinite(perspectiveRank) || !Double.isFinite(opponentRank))
            throw new IllegalArgumentException("Ranking values must be finite");
        if (perspectiveRank <= 0.0 || opponentRank <= 0.0)
            throw new IllegalArgumentException(
                "Terminal ranking values must be positive; got "
                + perspectiveRank + " and " + opponentRank
            );

        if (Double.compare(perspectiveRank, opponentRank) == 0)
            return ExperimentProgress.DRAW;
        return perspectiveRank < opponentRank
            ? ExperimentProgress.WIN
            : ExperimentProgress.LOSS;
    }
}
