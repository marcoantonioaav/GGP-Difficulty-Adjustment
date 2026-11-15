package main;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Limits how many games are played at once across every search in the JVM.
 *
 * <p>Each game is single-threaded, so the number of slots is roughly the number
 * of busy CPU threads. Searches register while they run; each one may use a
 * fair share of the slots ({@code slots / running searches} rounded up), so
 * that when only a few searches are left they can play several games at once
 * instead of leaving the slots idle.</p>
 */
public final class GameSlots
{
    private final int totalSlots;
    private final Semaphore permits;
    private final AtomicInteger activeSearches = new AtomicInteger();
    private final ExecutorService gameThreads;

    public GameSlots(final int totalSlots)
    {
        if (totalSlots < 1)
            throw new IllegalArgumentException("totalSlots must be >= 1");
        this.totalSlots = totalSlots;
        this.permits = new Semaphore(totalSlots, true);
        final AtomicInteger counter = new AtomicInteger();
        this.gameThreads = Executors.newCachedThreadPool(runnable ->
        {
            final Thread thread = new Thread(runnable, "game-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
    }

    /** One slot, i.e. the historical strictly sequential behaviour. */
    public static GameSlots sequential()
    {
        return new GameSlots(1);
    }

    public int totalSlots()
    {
        return totalSlots;
    }

    public void register()
    {
        activeSearches.incrementAndGet();
    }

    public void unregister()
    {
        activeSearches.decrementAndGet();
    }

    /**
     * How many games a single search may have in flight right now. Rounded up,
     * so that the shares add up to at least every slot (e.g. 6 slots, 4 searches:
     * 2 each, not 1 each with 2 slots idle). Extra games beyond the first only
     * take free slots ({@link #tryAcquire()}), never one a waiting search needs.
     */
    public int fairShare()
    {
        final int active = Math.max(1, activeSearches.get());
        return Math.max(1, (totalSlots + active - 1) / active);
    }

    public void acquire() throws InterruptedException
    {
        permits.acquire();
    }

    /** Non-blocking, but (unlike {@code tryAcquire()}) never jumps ahead of a waiting search. */
    public boolean tryAcquire()
    {
        try
        {
            return permits.tryAcquire(0, TimeUnit.SECONDS);
        }
        catch (final InterruptedException e)
        {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public void release()
    {
        permits.release();
    }

    public ExecutorService gameThreads()
    {
        return gameThreads;
    }
}
