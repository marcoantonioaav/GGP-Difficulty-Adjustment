package main;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import java.util.zip.CRC32;

/**
 * Two-slot crash-resistant checkpoint store.
 *
 * <p>The store maintains two independent files, {@code <name>-a.chk} and
 * {@code <name>-b.chk}. Every checkpoint has a monotonically increasing
 * generation number and a CRC32 checksum. On every normal save, the OLDER
 * slot is replaced; the newest known-valid slot is left untouched until the
 * replacement has been completely written and moved into place.</p>
 *
 * <p>On load, both files are validated independently and the newest valid
 * generation is returned. A truncated or checksum-invalid file is ignored.
 * This means a power failure during a write should leave the other slot usable.</p>
 *
 * <p>The state object must be {@link Serializable}. Do not put Ludii Game,
 * Context, Trial, AI, or search-tree objects in the state. Persist only compact
 * experiment data needed to reconstruct them.</p>
 */
public final class RedundantCheckpointStore<T extends Serializable>
{
    private static final int MAGIC = 0x52435031; // "RCP1"
    private static final int FORMAT_VERSION = 1;
    private static final int MAX_CHECKPOINT_BYTES = 512 * 1024 * 1024;

    private final Path directory;
    private final Path slotA;
    private final Path slotB;

    // Cached after the first load/save so per-game checkpoints do not reread
    // and deserialize both checkpoint files on every save. A value <= 0 means
    // that slot is currently absent/invalid.
    private boolean generationsKnown;
    private long generationA;
    private long generationB;

    public RedundantCheckpointStore(final Path directory, final String name)
    {
        if (directory == null)
            throw new IllegalArgumentException("directory cannot be null");
        if (name == null || name.trim().isEmpty())
            throw new IllegalArgumentException("name cannot be blank");

        this.directory = directory;
        this.slotA = directory.resolve(name + "-a.chk");
        this.slotB = directory.resolve(name + "-b.chk");
    }

    /**
     * Loads the newest valid checkpoint. If one slot is corrupt, the other slot
     * is still considered. Returns empty only when neither slot is valid.
     */
    public synchronized Optional<T> load() throws IOException
    {
        final Slot<T> a = readSlot(slotA);
        final Slot<T> b = readSlot(slotB);
        generationA = a == null ? 0L : a.generation;
        generationB = b == null ? 0L : b.generation;
        generationsKnown = true;

        final Slot<T> newest = newest(a, b);
        return newest == null ? Optional.<T>empty() : Optional.of(newest.state);
    }

    /**
     * Saves state to the older/invalid slot, preserving the newest valid slot.
     *
     * <p>On the first-ever save, both slots are created so redundancy exists as
     * soon as the save call completes.</p>
     */
    public synchronized void save(final T state) throws IOException
    {
        if (state == null)
            throw new IllegalArgumentException("state cannot be null");

        Files.createDirectories(directory);

        if (!generationsKnown)
        {
            final Slot<T> a = readSlot(slotA);
            final Slot<T> b = readSlot(slotB);
            generationA = a == null ? 0L : a.generation;
            generationB = b == null ? 0L : b.generation;
            generationsKnown = true;
        }

        final long maxGeneration = Math.max(generationA, generationB);

        // Bootstrap both files. If the machine dies while the second is being
        // created, the first one is already valid.
        if (generationA <= 0L && generationB <= 0L)
        {
            writeSlot(slotA, maxGeneration + 1L, state);
            generationA = maxGeneration + 1L;

            writeSlot(slotB, maxGeneration + 2L, state);
            generationB = maxGeneration + 2L;
            return;
        }

        final long newGeneration = maxGeneration + 1L;
        if (generationA <= 0L || (generationB > 0L && generationA <= generationB))
        {
            writeSlot(slotA, newGeneration, state);
            generationA = newGeneration;
        }
        else
        {
            writeSlot(slotB, newGeneration, state);
            generationB = newGeneration;
        }
    }

    public Path slotAPath()
    {
        return slotA;
    }

    public Path slotBPath()
    {
        return slotB;
    }

    private void writeSlot(final Path target, final long generation, final T state) throws IOException
    {
        final byte[] serializedState = serialize(state);

        final ByteArrayOutputStream bodyBytes = new ByteArrayOutputStream(serializedState.length + 32);
        try (DataOutputStream body = new DataOutputStream(bodyBytes))
        {
            body.writeInt(FORMAT_VERSION);
            body.writeLong(generation);
            body.writeInt(serializedState.length);
            body.write(serializedState);
        }

        final byte[] body = bodyBytes.toByteArray();
        final CRC32 crc = new CRC32();
        crc.update(body);

        final Path temp = target.resolveSibling(target.getFileName().toString() + ".tmp");

        // FileOutputStream is intentionally kept so getFD().sync() can force
        // buffered file data/metadata to the storage device before the move.
        try (FileOutputStream fileOut = new FileOutputStream(temp.toFile());
             BufferedOutputStream bufferedOut = new BufferedOutputStream(fileOut);
             DataOutputStream out = new DataOutputStream(bufferedOut))
        {
            out.writeInt(MAGIC);
            out.writeInt(body.length);
            out.write(body);
            out.writeLong(crc.getValue());
            out.flush();
            bufferedOut.flush();
            fileOut.getFD().sync();
        }

        moveWithRetry(temp, target);

        // Best-effort directory sync. This generally works on Unix-like systems;
        // some Windows/JDK/filesystem combinations do not permit opening a
        // directory as a FileChannel, in which case we simply keep the file sync.
        forceDirectoryBestEffort(directory);
    }

    /**
     * On Windows, replacing a file fails while another process (a status
     * reader, antivirus, backup) has it open; retry for a while before giving up.
     */
    private static void moveWithRetry(final Path temp, final Path target) throws IOException
    {
        for (int attempt = 0; ; ++attempt)
        {
            try
            {
                try
                {
                    Files.move(
                        temp,
                        target,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING
                    );
                }
                catch (final AtomicMoveNotSupportedException e)
                {
                    // Still safe with the two-slot design: the newest valid OTHER slot
                    // remains untouched while this target is replaced.
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            }
            catch (final java.nio.file.FileSystemException e)
            {
                if (attempt >= 50)
                    throw e;
                try
                {
                    Thread.sleep(100L * Math.min(10, attempt + 1));
                }
                catch (final InterruptedException interrupted)
                {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    private Slot<T> readSlot(final Path path) throws IOException
    {
        if (!Files.isRegularFile(path))
            return null;

        // Files.newInputStream (unlike FileInputStream) opens with FILE_SHARE_DELETE on
        // Windows, so a reader never makes the writer's replace fail.
        try (java.io.InputStream fileIn = Files.newInputStream(path);
             BufferedInputStream bufferedIn = new BufferedInputStream(fileIn);
             DataInputStream in = new DataInputStream(bufferedIn))
        {
            final int magic = in.readInt();
            if (magic != MAGIC)
                return null;

            final int bodyLength = in.readInt();
            if (bodyLength <= 0 || bodyLength > MAX_CHECKPOINT_BYTES)
                return null;

            final byte[] body = new byte[bodyLength];
            in.readFully(body);
            final long expectedCrc = in.readLong();

            final CRC32 crc = new CRC32();
            crc.update(body);
            if (crc.getValue() != expectedCrc)
                return null;

            try (DataInputStream bodyIn = new DataInputStream(new ByteArrayInputStream(body)))
            {
                final int formatVersion = bodyIn.readInt();
                if (formatVersion != FORMAT_VERSION)
                    return null;

                final long generation = bodyIn.readLong();
                final int payloadLength = bodyIn.readInt();
                if (payloadLength < 0 || payloadLength > bodyLength)
                    return null;

                final byte[] payload = new byte[payloadLength];
                bodyIn.readFully(payload);

                // No unparsed body bytes are expected in format version 1.
                if (bodyIn.available() != 0)
                    return null;

                return new Slot<T>(generation, deserialize(payload));
            }
        }
        catch (final EOFException e)
        {
            // Typical signature of a power loss/truncated checkpoint.
            return null;
        }
        catch (final ClassNotFoundException e)
        {
            throw new IOException("Could not deserialize checkpoint " + path, e);
        }
        catch (final RuntimeException e)
        {
            // Invalid serialized stream or otherwise corrupted contents.
            return null;
        }
    }

    private static byte[] serialize(final Serializable state) throws IOException
    {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes))
        {
            out.writeObject(state);
        }
        return bytes.toByteArray();
    }

    @SuppressWarnings("unchecked")
    private T deserialize(final byte[] payload) throws IOException, ClassNotFoundException
    {
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(payload)))
        {
            final Object value = in.readObject();
            return (T) value;
        }
    }

    private static <S extends Serializable> Slot<S> newest(final Slot<S> a, final Slot<S> b)
    {
        if (a == null)
            return b;
        if (b == null)
            return a;
        return a.generation >= b.generation ? a : b;
    }

    private static void forceDirectoryBestEffort(final Path directory)
    {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ))
        {
            channel.force(true);
        }
        catch (final IOException | UnsupportedOperationException ignored)
        {
            // Not all platforms allow directory fsync from Java.
        }
    }

    private static final class Slot<S extends Serializable>
    {
        final long generation;
        final S state;

        Slot(final long generation, final S state)
        {
            this.generation = generation;
            this.state = state;
        }
    }
}
