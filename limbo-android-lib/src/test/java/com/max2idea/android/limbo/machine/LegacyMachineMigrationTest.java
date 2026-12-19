/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.machine;

import com.max2idea.android.limbo.vm.VmProfile;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class LegacyMachineMigrationTest {

    @Test
    public void legacyMachineMigrationIsNonDestructive() {
        Machine m = new Machine("My Legacy VM", false);
        m.setArch("ARM64");
        m.setMemory(768);
        m.setCpuNum(2);
        m.setVga("nographic");
        m.setHostFwd("tcp:2222:22");

        VmProfile profile = VmProfile.fromLegacyMachine(m);
        assertEquals("My Legacy VM", profile.name);
        assertEquals(768, profile.ramMB);
        assertEquals(2, profile.cpuCores);
        assertTrue(profile.headless);
        assertFalse(profile.vmId.contains(" "));
    }
}
