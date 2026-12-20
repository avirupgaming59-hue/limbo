/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.windows;

import com.max2idea.android.limbo.catalog.MediaIntegrityVerifier;
import com.max2idea.android.limbo.catalog.OsCatalogModels;
import com.max2idea.android.limbo.linux.LinuxVmConfig;
import com.max2idea.android.limbo.security.PathSecurity;

import java.io.File;
import java.util.Locale;

/**
 * Manages legitimate Windows guest driver media (such as user-provided {@code virtio-win.iso})
 * and enforces architecture- and OS-specific driver compatibility rules.
 *
 * <p>NEVER bundles proprietary drivers and NEVER assumes Windows can boot from VirtIO
 * storage or use VirtIO networking without the matching driver ISO attached.
 */
public final class WindowsDriverManager {

    public static final class DriverCheckResult {
        public final boolean compatible;
        public final boolean driverIsoRequired;
        public final String message;
        public final LinuxVmConfig.StorageController recommendedFallback;

        public DriverCheckResult(boolean compatible,
                                 boolean driverIsoRequired,
                                 String message,
                                 LinuxVmConfig.StorageController recommendedFallback) {
            this.compatible = compatible;
            this.driverIsoRequired = driverIsoRequired;
            this.message = message;
            this.recommendedFallback = recommendedFallback;
        }
    }

    private WindowsDriverManager() {
    }

    public static boolean isVirtioStorage(LinuxVmConfig.StorageController controller) {
        return controller == LinuxVmConfig.StorageController.VIRTIO_BLK
                || controller == LinuxVmConfig.StorageController.VIRTIO_SCSI;
    }

    public static boolean isVirtioNic(String nicModel) {
        return nicModel != null && nicModel.toLowerCase(Locale.US).startsWith("virtio-net");
    }

    public static LinuxVmConfig.StorageController recommendFallbackController(
            WindowsOsCatalog.WindowsCatalogEntry entry, OsCatalogModels.CpuArch arch) {
        if (arch == OsCatalogModels.CpuArch.ARM64) {
            // ARM64 virt machine has no legacy IDE; SATA AHCI or VIRTIO_SCSI (with drivers) are used.
            return LinuxVmConfig.StorageController.SATA_AHCI;
        }
        if (entry == null) {
            return LinuxVmConfig.StorageController.SATA_AHCI;
        }
        if (entry.isLegacyGuest() || !entry.compatibleStorageControllers.contains(LinuxVmConfig.StorageController.SATA_AHCI)) {
            return LinuxVmConfig.StorageController.IDE;
        }
        return LinuxVmConfig.StorageController.SATA_AHCI;
    }

    public static String recommendSafeNicModel(WindowsOsCatalog.WindowsCatalogEntry entry,
                                               OsCatalogModels.CpuArch arch,
                                               boolean driverIsoAttached) {
        if (arch == OsCatalogModels.CpuArch.ARM64) {
            return "virtio-net-device";
        }
        if (driverIsoAttached && entry != null && entry.compatibleNicModelsX86_64.contains("virtio-net-pci")) {
            return "virtio-net-pci";
        }
        if (entry != null) {
            return entry.defaultNicModelX86_64;
        }
        return "e1000e";
    }

    /**
     * Validates whether the chosen storage controller can be used safely with the target Windows guest.
     * Refuses VirtIO storage on Windows when no driver ISO is attached.
     */
    public static DriverCheckResult validateStorageController(WindowsOsCatalog.WindowsCatalogEntry entry,
                                                              OsCatalogModels.CpuArch arch,
                                                              LinuxVmConfig.StorageController controller,
                                                              boolean driverIsoAttached) {
        if (controller == null) {
            return new DriverCheckResult(false, false, "Storage controller is null",
                    recommendFallbackController(entry, arch));
        }
        if (arch == OsCatalogModels.CpuArch.ARM64 && controller == LinuxVmConfig.StorageController.IDE) {
            return new DriverCheckResult(false, false,
                    "IDE controller is unsupported on ARM64 virt machine",
                    LinuxVmConfig.StorageController.SATA_AHCI);
        }
        if (entry != null && !entry.compatibleStorageControllers.contains(controller)) {
            return new DriverCheckResult(false, false,
                    "Controller " + controller.id + " is not compatible with " + entry.displayName,
                    recommendFallbackController(entry, arch));
        }
        if (isVirtioStorage(controller) && (entry == null || entry.virtioStorageRequiresDriver) && !driverIsoAttached) {
            LinuxVmConfig.StorageController fallback = recommendFallbackController(entry, arch);
            return new DriverCheckResult(false, true,
                    "VirtIO storage (" + controller.id + ") requires an attached virtio-win driver ISO for Windows; fallback to " + fallback.id,
                    fallback);
        }
        return new DriverCheckResult(true, isVirtioStorage(controller),
                "Storage controller " + controller.id + " validated",
                recommendFallbackController(entry, arch));
    }

    /**
     * Validates a user-provided driver ISO image (exists, readable, .iso, safe path, optional SHA-256).
     * Never accepts an empty file or directory.
     */
    public static DriverCheckResult validateDriverIsoFile(File driverIso, String expectedSha256) {
        if (driverIso == null || !driverIso.isFile() || !driverIso.canRead()) {
            return new DriverCheckResult(false, true, "Driver ISO file not found or unreadable: " + driverIso, null);
        }
        if (!PathSecurity.isSafeBackingChainPath(driverIso.getAbsolutePath())) {
            return new DriverCheckResult(false, true, "Unsafe driver ISO path rejected: " + driverIso.getAbsolutePath(), null);
        }
        if (!driverIso.getName().toLowerCase(Locale.US).endsWith(".iso")) {
            return new DriverCheckResult(false, true, "Driver media must have .iso extension: " + driverIso.getName(), null);
        }
        if (driverIso.length() <= 0) {
            return new DriverCheckResult(false, true, "Driver ISO file is empty (0 bytes)", null);
        }
        WindowsMediaManager.IsoContainerFormat fmt = WindowsMediaManager.probeIsoContainer(driverIso);
        if (fmt == WindowsMediaManager.IsoContainerFormat.INVALID) {
            return new DriverCheckResult(false, true, "Driver ISO header appears invalid/corrupted", null);
        }
        if (expectedSha256 != null && !expectedSha256.trim().isEmpty()) {
            MediaIntegrityVerifier.ChecksumVerificationResult res =
                    MediaIntegrityVerifier.verifyFileChecksums(driverIso, expectedSha256.trim(), "", null);
            if (!res.verified) {
                return new DriverCheckResult(false, true, "Driver ISO SHA-256 mismatch: " + res.message, null);
            }
        }
        return new DriverCheckResult(true, false, "Driver ISO validated (" + fmt + ")", null);
    }
}
