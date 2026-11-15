package main;
import java.util.Arrays;

/** Backwards-compatible Minimax entry point. */
public final class MinimaxBinarySearchAutoDifficultyAdjustment
{
    private MinimaxBinarySearchAutoDifficultyAdjustment() {}

    public static void main(final String[] args) throws Exception
    {
        ResumableDifficultySearch.run(
            ResumableDifficultySearch.AgentKind.MINIMAX,
            Arrays.asList(
                "Go.lud", "Xiangqi.lud", "Shogi.lud", "International Draughts.lud"
            	//"Chess.lud", "English Draughts.lud", "Reversi.lud", "Connect Four.lud", "Fanorona.lud"
            ),
            ResumableDifficultySearch.Settings.defaults()
        );
    }
}
