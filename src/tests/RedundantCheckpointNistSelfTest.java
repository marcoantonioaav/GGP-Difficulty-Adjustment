package tests;

import main.ExperimentProgress;
import main.RedundantCheckpointStore;

import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Random;

/**
 * Crash/corruption tests exercising black-box recovery and deterministic fuzzing.
 */
public final class RedundantCheckpointNistSelfTest
{
    private RedundantCheckpointNistSelfTest() {}

    public static void main(final String[] args) throws Exception
    {
        testNewestValidGenerationLoads();
        testTruncatedNewestFallsBack();
        testBitCorruptionFallsBack();
        testBothCorruptReturnsEmpty();
        fuzzSingleByteCorruption();
        System.out.println("PASS RedundantCheckpointNistSelfTest");
    }

    private static void testNewestValidGenerationLoads() throws Exception
    {
        final Path dir = Files.createTempDirectory("nist-checkpoint-newest-");
        final RedundantCheckpointStore<ExperimentProgress> store =
            new RedundantCheckpointStore<ExperimentProgress>(dir, "progress");
        final ExperimentProgress state = new ExperimentProgress("newest");
        state.appendOutcome("x", ExperimentProgress.WIN);
        store.save(state);
        state.appendOutcome("x", ExperimentProgress.DRAW);
        store.save(state);

        final ExperimentProgress loaded = require(new RedundantCheckpointStore<ExperimentProgress>(dir, "progress").load());
        TestSupport.assertEquals(2L, loaded.completedGames(), "NIST-CP-001 newest valid generation");
    }

    private static void testTruncatedNewestFallsBack() throws Exception
    {
        final Fixture f = fixtureWithNewerA("truncate");
        try (RandomAccessFile file = new RandomAccessFile(f.store.slotAPath().toFile(), "rw"))
        {
            file.setLength(Math.max(1L, file.length() / 4L));
        }
        final ExperimentProgress loaded = require(
            new RedundantCheckpointStore<ExperimentProgress>(f.dir, "progress").load()
        );
        TestSupport.assertEquals(1L, loaded.completedGames(), "NIST-CP-002 truncated newest fallback");
    }

    private static void testBitCorruptionFallsBack() throws Exception
    {
        final Fixture f = fixtureWithNewerA("bitflip");
        flipByte(f.store.slotAPath(), 12L);
        final ExperimentProgress loaded = require(
            new RedundantCheckpointStore<ExperimentProgress>(f.dir, "progress").load()
        );
        TestSupport.assertEquals(1L, loaded.completedGames(), "NIST-CP-003 checksum corruption fallback");
    }

    private static void testBothCorruptReturnsEmpty() throws Exception
    {
        final Fixture f = fixtureWithNewerA("both-corrupt");
        try (RandomAccessFile a = new RandomAccessFile(f.store.slotAPath().toFile(), "rw"))
        {
            a.setLength(3L);
        }
        try (RandomAccessFile b = new RandomAccessFile(f.store.slotBPath().toFile(), "rw"))
        {
            b.setLength(3L);
        }
        final Optional<ExperimentProgress> loaded =
            new RedundantCheckpointStore<ExperimentProgress>(f.dir, "progress").load();
        TestSupport.assertTrue(!loaded.isPresent(), "NIST-CP-004 both invalid fail closed");
    }

    private static void fuzzSingleByteCorruption() throws Exception
    {
        final Random random = new Random(0x8397L);
        for (int trial = 0; trial < 32; ++trial)
        {
            final Fixture f = fixtureWithNewerA("fuzz-" + trial);
            final long length = Files.size(f.store.slotAPath());
            final long offset = Math.floorMod(random.nextLong(), length);
            flipByte(f.store.slotAPath(), offset);

            final ExperimentProgress loaded = require(
                new RedundantCheckpointStore<ExperimentProgress>(f.dir, "progress").load()
            );
            TestSupport.assertEquals(
                1L,
                loaded.completedGames(),
                "NIST-CP-005 fuzz corruption trial " + trial + " offset " + offset
            );
        }
    }

    private static Fixture fixtureWithNewerA(final String signature) throws Exception
    {
        final Path dir = Files.createTempDirectory("nist-checkpoint-");
        final RedundantCheckpointStore<ExperimentProgress> store =
            new RedundantCheckpointStore<ExperimentProgress>(dir, "progress");
        final ExperimentProgress state = new ExperimentProgress(signature);
        state.appendOutcome("x", ExperimentProgress.WIN);
        store.save(state); // A=1, B=2, both contain one game.
        state.appendOutcome("x", ExperimentProgress.DRAW);
        store.save(state); // A=3, newest, contains two games.
        return new Fixture(dir, store);
    }

    private static void flipByte(final Path path, final long offset) throws Exception
    {
        try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "rw"))
        {
            file.seek(offset);
            final int old = file.read();
            if (old < 0)
                throw new AssertionError("Could not read byte at offset " + offset);
            file.seek(offset);
            file.write(old ^ 0x5A);
        }
    }

    private static ExperimentProgress require(final Optional<ExperimentProgress> value)
    {
        if (!value.isPresent())
            throw new AssertionError("Expected a valid checkpoint");
        return value.get();
    }

    private static final class Fixture
    {
        final Path dir;
        final RedundantCheckpointStore<ExperimentProgress> store;

        Fixture(final Path dir, final RedundantCheckpointStore<ExperimentProgress> store)
        {
            this.dir = dir;
            this.store = store;
        }
    }
}
