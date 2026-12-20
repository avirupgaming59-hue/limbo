/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.linux;

import com.max2idea.android.limbo.catalog.OsCatalogModels;

import java.io.File;

/**
 * Honestly probes native QEMU system binaries, supporting libraries, and /dev/kvm
 * acceleration availability on Android Bionic hosts.
 *
 * <p>NEVER claims hardware acceleration or bundled QEMU availability unless verified on disk.
 */
public final class QemuEngineProbe {

    public static final class EngineReport {
        public final boolean aarch64EmulatorPresent;
        public final boolean x86_64EmulatorPresent;
        public final boolean qemuImgPresent;
        public final boolean sdl2Present;
        public final boolean kvmDevicePresent;
        public final boolean kvmAccessibleReadWrite;
        public final String nativeLibDir;
        public final String summary;

        public EngineReport(boolean aarch64EmulatorPresent,
                            boolean x86_64EmulatorPresent,
                            boolean qemuImgPresent,
                            boolean sdl2Present,
                            boolean kvmDevicePresent,
                            boolean kvmAccessibleReadWrite,
                            String nativeLibDir,
                            String summary) {
            this.aarch64EmulatorPresent = aarch64EmulatorPresent;
            this.x86_64EmulatorPresent = x86_64EmulatorPresent;
            this.qemuImgPresent = qemuImgPresent;
            this.sdl2Present = sdl2Present;
            this.kvmDevicePresent = kvmDevicePresent;
            this.kvmAccessibleReadWrite = kvmAccessibleReadWrite;
            this.nativeLibDir = nativeLibDir == null ? "" : nativeLibDir;
            this.summary = summary;
        }

        public boolean isEmulatorAvailable(OsCatalogModels.CpuArch arch) {
            if (arch == OsCatalogModels.CpuArch.ARM64) return aarch64EmulatorPresent;
            if (arch == OsCatalogModels.CpuArch.X86_64) return x86_64EmulatorPresent;
            return false;
        }

        public LinuxVmConfig.AccelerationMode selectSafeAcceleration(boolean preferMultiThreadTcg) {
            if (kvmAccessibleReadWrite) {
                return LinuxVmConfig.AccelerationMode.KVM;
            }
            return preferMultiThreadTcg
                    ? LinuxVmConfig.AccelerationMode.TCG_MULTI
                    : LinuxVmConfig.AccelerationMode.TCG_SINGLE;
        }
    }

    private QemuEngineProbe() {
    }

    public static EngineReport probe(File nativeLibDir) {
        return probe(nativeLibDir, new File("/dev/kvm"));
    }

    public static EngineReport probe(File nativeLibDir, File kvmNode) {
        boolean arm64 = existsReadableOrExec(nativeLibDir, "libqemu-system-aarch64.so");
        boolean x64 = existsReadableOrExec(nativeLibDir, "libqemu-system-x86_64.so");
        boolean img = existsReadableOrExec(nativeLibDir, "libqemu-img.so")
                || existsReadableOrExec(nativeLibDir, "qemu-img");
        boolean sdl = existsReadableOrExec(nativeLibDir, "libSDL2.so");

        boolean kvmPresent = kvmNode != null && kvmNode.exists();
        boolean kvmRw = kvmPresent && kvmNode.canRead() && kvmNode.canWrite();

        String accel = kvmRw ? "KVM available" : "TCG software emulation (KVM unavailable)";
        String summary = "QEMU probe: aarch64=" + arm64 + ", x86_64=" + x64
                + ", qemu-img=" + img + ", SDL2=" + sdl + ", accel=" + accel;

        return new EngineReport(arm64, x64, img, sdl, kvmPresent, kvmRw,
                nativeLibDir == null ? "" : nativeLibDir.getAbsolutePath(), summary);
    }

    private static boolean existsReadableOrExec(File dir, String name) {
        if (dir == null || !dir.isDirectory()) return false;
        File f = new File(dir, name);
        return f.isFile() && (f.canRead() || f.canExecute());
    }
}
