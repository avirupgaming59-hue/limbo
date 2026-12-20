package com.max2idea.android.limbo.vm;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;

public class VmRuntimePresetsTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private VmProfile createProfile() {
        VmProfile profile = new VmProfile("vm-presets", "Preset test");
        profile.architecture = "arm64";
        profile.machineType = "virt";
        profile.cpuCores = 6;
        profile.ramMB = 2048;
        profile.headless = false;
        profile.diskImages.add("/data/user/0/app/files/disk.qcow2");
        profile.hostForwarding = "tcp:2222:22";
        profile.customEnvironment.put("LANG", "C.UTF-8");
        profile.customQemuArgs = "-device virtio-rng-device";
        return profile;
    }

    @Test
    public void lowMemoryPresetCapsResourcesAndPreservesConfiguration() {
        VmProfile source = createProfile();
        VmProfile result = VmRuntimePresets.apply(source, VmRuntimePresets.Preset.LOW_MEMORY);

        assertNotSame(source, result);
        assertEquals(1, result.cpuCores);
        assertEquals(512, result.ramMB);
        assertTrue(result.headless);
        assertEquals("low-memory", result.runtimeProfile);
        assertEquals(source.diskImages, result.diskImages);
        assertEquals(source.hostForwarding, result.hostForwarding);
        assertEquals(source.customEnvironment, result.customEnvironment);
        assertEquals(source.customQemuArgs, result.customQemuArgs);

        // Applying a preset must not mutate the original saved profile.
        assertEquals(6, source.cpuCores);
        assertEquals(2048, source.ramMB);
        assertTrue(!source.headless);
    }

    @Test
    public void balancedAndPerformanceNeverIncreaseConfiguredResources() {
        VmProfile source = createProfile();

        VmProfile balanced = VmRuntimePresets.apply(source, VmRuntimePresets.Preset.BALANCED);
        VmProfile performance = VmRuntimePresets.apply(source, VmRuntimePresets.Preset.PERFORMANCE);

        assertEquals(2, balanced.cpuCores);
        assertEquals(2048, balanced.ramMB);
        assertEquals(4, performance.cpuCores);
        assertEquals(2048, performance.ramMB);
        assertEquals(6, source.cpuCores);
    }

    @Test
    public void compatibilityUsesSingleCoreWithoutChangingRam() {
        VmProfile source = createProfile();
        VmProfile result = VmRuntimePresets.apply(source, VmRuntimePresets.Preset.COMPATIBILITY);

        assertEquals(1, result.cpuCores);
        assertEquals(2048, result.ramMB);
        assertEquals("compatibility", result.runtimeProfile);
        assertEquals(source.diskImages, result.diskImages);
    }

    @Test
    public void exposesAllFourPresets() {
        assertEquals(4, VmRuntimePresets.available().size());
    }

    @Test
    public void managerPersistsPresetAndRefreshesStoppedInstance() throws Exception {
        File vmRoot = temporaryFolder.newFolder("vm-manager-presets");
        VmManager manager = new VmManager(vmRoot);
        VmProfile source = createProfile();
        manager.registerOrGet(source);

        VmProfile result = manager.applyRuntimePreset(source.vmId, VmRuntimePresets.Preset.LOW_MEMORY);

        assertEquals(512, result.ramMB);
        assertEquals(1, manager.getInstanceById(source.vmId).getProfile().cpuCores);
        assertEquals(512, manager.getProfileStore().load(source.vmId).ramMB);
    }

    @Test(expected = IllegalStateException.class)
    public void managerRejectsPresetChangesForActiveVm() throws Exception {
        File vmRoot = temporaryFolder.newFolder("vm-manager-active-presets");
        VmManager manager = new VmManager(vmRoot);
        VmProfile source = createProfile();
        manager.registerOrGet(source);
        manager.markRunning(source.vmId, 77L, source.ramMB);

        manager.applyRuntimePreset(source.vmId, VmRuntimePresets.Preset.LOW_MEMORY);
    }
}
