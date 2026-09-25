package tests;

public final class TestSupport
{
    private TestSupport() {}

    public static void assertTrue(final boolean condition, final String message)
    {
        if (!condition)
            throw new AssertionError(message);
    }

    public static void assertEquals(final long expected, final long actual, final String message)
    {
        if (expected != actual)
            throw new AssertionError(message + ": expected=" + expected + ", actual=" + actual);
    }

    public static void assertEquals(final byte expected, final byte actual, final String message)
    {
        if (expected != actual)
            throw new AssertionError(message + ": expected=" + expected + ", actual=" + actual);
    }

    public static void assertNear(
        final double expected,
        final double actual,
        final double tolerance,
        final String message)
    {
        if (Double.isNaN(actual) || Math.abs(expected - actual) > tolerance)
            throw new AssertionError(message + ": expected=" + expected + ", actual=" + actual);
    }

    public static void expectThrows(
        final Class<? extends Throwable> expected,
        final ThrowingRunnable body,
        final String message)
    {
        try
        {
            body.run();
        }
        catch (final Throwable t)
        {
            if (expected.isInstance(t))
                return;
            throw new AssertionError(message + ": expected " + expected.getName()
                + " but got " + t.getClass().getName(), t);
        }
        throw new AssertionError(message + ": expected exception " + expected.getName());
    }

    public interface ThrowingRunnable
    {
        void run() throws Exception;
    }
}
