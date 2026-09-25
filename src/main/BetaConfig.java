package main;
import java.io.Serializable;

/** Immutable alpha/beta configuration used as a stable cache/search key. */
public final class BetaConfig implements Serializable
{
    private static final long serialVersionUID = 1L;

    private final float alpha;
    private final float beta;

    public BetaConfig(final float alpha, final float beta)
    {
        this.alpha = alpha;
        this.beta = beta;
    }

    public float alpha()
    {
        return alpha;
    }

    public float beta()
    {
        return beta;
    }

    /** Stable across JVM restarts and independent of decimal formatting. */
    public String stableKey()
    {
        return Integer.toHexString(Float.floatToIntBits(alpha))
            + "_"
            + Integer.toHexString(Float.floatToIntBits(beta));
    }

    @Override
    public boolean equals(final Object obj)
    {
        if (this == obj)
            return true;
        if (!(obj instanceof BetaConfig))
            return false;
        final BetaConfig other = (BetaConfig) obj;
        return Float.floatToIntBits(alpha) == Float.floatToIntBits(other.alpha)
            && Float.floatToIntBits(beta) == Float.floatToIntBits(other.beta);
    }

    @Override
    public int hashCode()
    {
        int result = Float.floatToIntBits(alpha);
        result = 31 * result + Float.floatToIntBits(beta);
        return result;
    }

    @Override
    public String toString()
    {
        return "[" + alpha + ", " + beta + "]";
    }
}
