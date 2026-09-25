package tests;

import main.MatchAccounting;

import java.util.Arrays;
import java.util.List;

import game.Game;
import other.GameLoader;
import other.context.Context;
import other.trial.Trial;

/**
 * Real-Ludii integration test. Run this with the actual Ludii JAR, not stubs.
 * It verifies that the experiment's target games expose a concrete two-player
 * initial mover after game.start(context), which is the seat that the runner
 * assigns to the requested starter configuration.
 */
public final class LudiiInitialMoverIntegrationSelfTest
{
    private LudiiInitialMoverIntegrationSelfTest() {}

    public static void main(final String[] args)
    {
        final List<String> games = args.length == 0
            ? Arrays.asList(
                "English Draughts.lud",
                "Reversi.lud",
                "Connect Four.lud",
                "Fanorona.lud"
            )
            : Arrays.asList(args);

        for (final String gameName : games)
        {
            final Game game = GameLoader.loadGameFromName(gameName);
            for (int trialIndex = 0; trialIndex < 4; ++trialIndex)
            {
                final Trial trial = new Trial(game);
                final Context context = new Context(game, trial);
                game.start(context);
                final int mover = context.state().mover();
                TestSupport.assertTrue(
                    mover == MatchAccounting.PLAYER_ONE || mover == MatchAccounting.PLAYER_TWO,
                    "NIST-LI-001 initial mover must be P1/P2 for " + gameName
                );
                TestSupport.assertTrue(
                    MatchAccounting.otherPlayer(mover) != mover,
                    "NIST-LI-002 starter/follower IDs must differ for " + gameName
                );

                final List<String> slots =
                    MatchAccounting.assignTwoPlayerSlots("STARTER", "FOLLOWER", mover);
                TestSupport.assertTrue(
                    "STARTER".equals(slots.get(mover)),
                    "NIST-LI-003 requested starter occupies actual mover slot for " + gameName
                );
                TestSupport.assertTrue(
                    "FOLLOWER".equals(slots.get(MatchAccounting.otherPlayer(mover))),
                    "NIST-LI-004 follower occupies non-mover slot for " + gameName
                );
            }
            System.out.println("PASS initial-mover integration: " + gameName);
        }
    }
}
