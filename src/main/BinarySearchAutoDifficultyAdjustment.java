package main;
import java.util.Arrays;

/** Backwards-compatible UCT entry point. */
public final class BinarySearchAutoDifficultyAdjustment
{
    private BinarySearchAutoDifficultyAdjustment() {}

    public static void main(final String[] args) throws Exception
    {
        ResumableDifficultySearch.run(
            ResumableDifficultySearch.AgentKind.UCT,
            Arrays.asList(
            	//"Go.lud", "Xiangqi.lud", "Shogi.lud", "International Draughts.lud"
            	"Chess.lud", "English Draughts.lud", "Reversi.lud", "Connect Four.lud", "Fanorona.lud"
            ),
            ResumableDifficultySearch.Settings.defaults()
        );
    }
}
