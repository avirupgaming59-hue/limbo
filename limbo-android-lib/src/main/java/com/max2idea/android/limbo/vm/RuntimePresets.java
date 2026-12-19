/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.vm;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Lightweight TCG-only runtime presets tuned for Cortex-A53 / Helio G35-P35 (3-4 GB RAM) Android devices.
 * Selectable via backend API or existing Extra Params directive (#preset=<id>).
 */
public final class RuntimePresets {

    private RuntimePresets() {
    }

    public static VmProfile createPreset(String presetId, String vmId, String name) {
        VmProfile p = new VmProfile(vmId, name);
        String id = presetId != null ? presetId.trim().toLowerCase() : "arm64-linux-serial";
        p.runtimeProfile = id;
        p.headless = true;
        p.qmpEnabled = true;
        p.virtioRng = true;
        p.lanAccessEnabled = false;
        p.serialMode = "unix";
        p.diskFormat = "qcow2";
        p.diskCache = "writeback";
        p.network = "user";

        switch (id) {
            case "x86_64-linux-serial":
                p.architecture = "x86_64";
                p.machineType = "q35";
                p.cpuModel = "max";
                p.cpuCores = 1;
                p.ramMB = 512;
                p.kernelArgs = "console=ttyS0,115200 earlyprintk=serial";
                break;
            case "x86-linux-serial":
                p.architecture = "x86";
                p.machineType = "pc";
                p.cpuModel = "qemu32";
                p.cpuCores = 1;
                p.ramMB = 256;
                p.kernelArgs = "console=ttyS0,115200";
                break;
            case "bsd-serial":
                p.architecture = "x86_64";
                p.machineType = "pc";
                p.cpuModel = "qemu64";
                p.cpuCores = 1;
                p.ramMB = 512;
                p.kernelArgs = "console=comconsole,115200";
                break;
            case "windows-ems-sac":
                p.architecture = "x86_64";
                p.machineType = "q35";
                p.cpuModel = "qemu64";
                p.cpuCores = 1;
                p.ramMB = 1024;
                p.kernelArgs = "";
                p.diskCache = "writethrough";
                break;
            case "alpine-micro-arm64":
                p.architecture = "arm64";
                p.machineType = "virt";
                p.cpuModel = "cortex-a53";
                p.cpuCores = 1;
                p.ramMB = 256;
                p.kernelArgs = "console=ttyAMA0,115200 quiet";
                break;
            case "arm64-linux-serial":
            default:
                p.runtimeProfile = "arm64-linux-serial";
                p.architecture = "arm64";
                p.machineType = "virt";
                p.cpuModel = "cortex-a53";
                p.cpuCores = 1;
                p.ramMB = 512;
                p.kernelArgs = "console=ttyAMA0,115200";
                break;
        }
        return p;
    }

    public static Map<String, String> getPresetDescriptions() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("arm64-linux-serial", "ARM64 virt + Cortex-A53 + ttyAMA0 headless (512 MB)");
        map.put("alpine-micro-arm64", "Ultra-light ARM64 Alpine headless (256 MB)");
        map.put("x86_64-linux-serial", "x86_64 q35 + ttyS0 headless (512 MB)");
        map.put("x86-linux-serial", "x86 pc + ttyS0 headless (256 MB)");
        map.put("bsd-serial", "x86_64 BSD comconsole headless (512 MB)");
        map.put("windows-ems-sac", "x86_64 Windows EMS/SAC serial config (1024 MB)");
        return Collections.unmodifiableMap(map);
    }
}
