package tests;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import main.GameSlots;

/** Slots, and at most one large-tree game at a time (two-game matrix, 2026-11-29). */
public final class GameSlotsSelfTest
{
    private GameSlotsSelfTest() {}

    public static void main(final String[] args) throws Exception
    {
        secondLargeTreeWaitsWhileSlotsAreFree();
        largeTreePermitIsHeldOnlyWithASlot();
        cancelledWaitLeavesNothingHeld();
        manyThreadsNeverOverlapLargeTrees();
        System.out.println("PASS GameSlotsSelfTest");
    }

    private static void secondLargeTreeWaitsWhileSlotsAreFree()
    {
        final GameSlots slots = new GameSlots(2);
        TestSupport.assertTrue(slots.tryAcquire(true), "first large tree starts");
        TestSupport.assertTrue(!slots.tryAcquire(true), "a second large tree must wait, though a slot is free");
        TestSupport.assertTrue(slots.tryAcquire(false), "a small game still gets the free slot");
        TestSupport.assertTrue(!slots.tryAcquire(false), "no third game");
        slots.release(true);
        TestSupport.assertTrue(slots.tryAcquire(true), "the next large tree starts after the first ended");
    }

    private static void largeTreePermitIsHeldOnlyWithASlot()
    {
        final GameSlots slots = new GameSlots(1);
        TestSupport.assertTrue(slots.tryAcquire(false), "the only slot");
        TestSupport.assertTrue(!slots.tryAcquire(true), "no slot for the large tree");
        slots.release(false);
        TestSupport.assertTrue(slots.tryAcquire(true), "the failed try did not keep the permit");
    }

    private static void cancelledWaitLeavesNothingHeld() throws Exception
    {
        final GameSlots slots = new GameSlots(1);
        TestSupport.assertTrue(slots.tryAcquire(false), "the only slot");
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicBoolean result = new AtomicBoolean(true);
        final Thread waiter = new Thread(() ->
        {
            try
            {
                result.set(slots.acquire(true, cancelled::get));
            }
            catch (final InterruptedException e)
            {
                Thread.currentThread().interrupt();
            }
        });
        waiter.start();
        Thread.sleep(300L);
        cancelled.set(true);
        waiter.join(5000L);
        TestSupport.assertTrue(!waiter.isAlive(), "a cancelled wait ends");
        TestSupport.assertTrue(!result.get(), "a cancelled wait acquires nothing");
        slots.release(false);
        TestSupport.assertTrue(slots.tryAcquire(true), "the cancelled wait released the large-tree permit");
    }

    private static void manyThreadsNeverOverlapLargeTrees() throws Exception
    {
        final GameSlots slots = new GameSlots(2);
        final AtomicInteger large = new AtomicInteger();
        final AtomicInteger all = new AtomicInteger();
        final AtomicInteger maxLarge = new AtomicInteger();
        final AtomicInteger maxAll = new AtomicInteger();
        final AtomicInteger played = new AtomicInteger();
        final Thread[] threads = new Thread[8];
        for (int i = 0; i < threads.length; ++i)
        {
            final boolean largeTree = i % 2 == 0;
            threads[i] = new Thread(() ->
            {
                try
                {
                    for (int game = 0; game < 20; ++game)
                    {
                        if (!slots.acquire(largeTree, () -> false))
                            return;
                        maxAll.accumulateAndGet(all.incrementAndGet(), Math::max);
                        if (largeTree)
                            maxLarge.accumulateAndGet(large.incrementAndGet(), Math::max);
                        Thread.sleep(2L);
                        if (largeTree)
                            large.decrementAndGet();
                        all.decrementAndGet();
                        played.incrementAndGet();
                        slots.release(largeTree);
                    }
                }
                catch (final InterruptedException e)
                {
                    Thread.currentThread().interrupt();
                }
            });
            threads[i].start();
        }
        for (final Thread thread : threads)
            thread.join(30_000L);
        TestSupport.assertEquals(160L, played.get(), "every game was played (no deadlock)");
        TestSupport.assertEquals(1L, maxLarge.get(), "never two large-tree games");
        TestSupport.assertEquals(2L, maxAll.get(), "two games at once, no more");
    }
}
