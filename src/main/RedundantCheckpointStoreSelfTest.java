package main;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/** Simple no-JUnit crash/corruption smoke test. Run with -ea. */
public final class RedundantCheckpointStoreSelfTest
{
    private RedundantCheckpointStoreSelfTest() {}

    public static void main(final String[] args) throws Exception
    {
        final Path dir = Files.createTempDirectory("dual-checkpoint-test-");
        final RedundantCheckpointStore<ExperimentProgress> store =
            new RedundantCheckpointStore<ExperimentProgress>(dir, "progress");

        final ExperimentProgress state = new ExperimentProgress("self-test");
        state.appendOutcome("m1", ExperimentProgress.WIN);
        store.save(state); // bootstraps A+B

        state.appendOutcome("m1", ExperimentProgress.DRAW);
        store.save(state); // newer generation goes to A

        ExperimentProgress loaded = require(store.load());
        assert loaded.completedGames() == 2L : "Expected newest state";

        // After bootstrap (A=1,B=2), next save makes A=3, so A is newest.
        try (RandomAccessFile file = new RandomAccessFile(store.slotAPath().toFile(), "rw"))
        {
            file.setLength(Math.max(1L, file.length() / 3L));
        }

        // Use a fresh store to simulate a process restart after the corruption.
        final RedundantCheckpointStore<ExperimentProgress> restarted =
            new RedundantCheckpointStore<ExperimentProgress>(dir, "progress");
        loaded = require(restarted.load());
        assert loaded.completedGames() == 1L : "Expected fallback to older valid slot";

        System.out.println("PASS: corrupt newest checkpoint was ignored and older copy loaded.");
    }

    private static ExperimentProgress require(final Optional<ExperimentProgress> value)
    {
        if (!value.isPresent())
            throw new AssertionError("Expected a valid checkpoint");
        return value.get();
    }
}
