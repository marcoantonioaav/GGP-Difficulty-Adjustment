package tests;

import main.BetaConfig;

public final class BetaConfigSelfTest
{
    private BetaConfigSelfTest() {}

    public static void main(final String[] args)
    {
        final BetaConfig a = new BetaConfig(750.0f, 250.0f);
        final BetaConfig same = new BetaConfig(750.0f, 250.0f);
        final BetaConfig other = new BetaConfig(250.0f, 750.0f);

        TestSupport.assertTrue(a.equals(same), "NIST-BC-001 equal value objects");
        TestSupport.assertTrue(a.hashCode() == same.hashCode(), "NIST-BC-002 hash consistency");
        TestSupport.assertTrue(a.stableKey().equals(same.stableKey()), "NIST-BC-003 stable restart key");
        TestSupport.assertTrue(!a.equals(other), "NIST-BC-004 swapped alpha/beta remain distinct");
        TestSupport.assertTrue(!a.stableKey().equals(other.stableKey()), "NIST-BC-005 distinct keys");

        System.out.println("PASS BetaConfigSelfTest");
    }
}
