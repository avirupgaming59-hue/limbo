/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.vm;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class RamGuardTest {

    @Test
    public void safeWhenPlentyOfHeadroomOn4GbDevice() {
        RamGuard.Decision d = RamGuard.evaluate(1800, 0, 512, 512, false);
        assertEquals(RamGuard.Status.SAFE, d.status);
        assertTrue(d.isAllowed());
        assertEquals(776, d.remainingAfterLaunchMB);
    }

    @Test
    public void warnsWhenTightHeadroomOn3GbHelioG35() {
        RamGuard.Decision d = RamGuard.evaluate(1200, 0, 512, 512, false);
        assertEquals(RamGuard.Status.WARN, d.status);
        assertTrue(d.isAllowed());
        assertEquals(176, d.remainingAfterLaunchMB);
    }

    @Test
    public void rejectsWhenMultiVmSumExceedsAvailableMinusMargin() {
        RamGuard.Decision d = RamGuard.evaluate(1400, 512, 512, 512, false);
        assertEquals(RamGuard.Status.REJECT, d.status);
        assertFalse(d.isAllowed());
    }

    @Test
    public void rejectsWhenAndroidReportsLowMemory() {
        RamGuard.Decision d = RamGuard.evaluate(2000, 0, 256, 512, true);
        assertEquals(RamGuard.Status.REJECT, d.status);
        assertFalse(d.isAllowed());
    }

    @Test
    public void rejectsZeroOrNegativeRamRequest() {
        RamGuard.Decision d = RamGuard.evaluate(2000, 0, 0, 512, false);
        assertEquals(RamGuard.Status.REJECT, d.status);
        assertFalse(d.isAllowed());
    }
}
