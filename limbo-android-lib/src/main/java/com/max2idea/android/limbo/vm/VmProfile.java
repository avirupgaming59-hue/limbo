/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.vm;

import com.max2idea.android.limbo.machine.Machine;
import com.max2idea.android.limbo.security.PathSecurity;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Schema-validated JSON VM profile supporting modern QEMU 9.x options while preserving
 * full backward compatibility with legacy Limbo Machine records.
 */
public class VmProfile {
    public static final int CURRENT_SCHEMA_VERSION = 1;

    public int schemaVersion = CURRENT_SCHEMA_VERSION;
    public String vmId;
    public String name;
    public String architecture = "arm64";
    public String machineType = "virt";
    public String cpuModel = "cortex-a53";
    public int cpuCores = 1;
    public int ramMB = 512;
    public List<String> diskImages = new ArrayList<>();
    public String diskFormat = "qcow2";
    public String diskCache = "writeback";
    public String firmware = "";
    public String kernel = "";
    public String initrd = "";
    public String kernelArgs = "";
    public String network = "user";
    public String hostForwarding = "";
    public String serialMode = "unix";
    public boolean qmpEnabled = true;
    public boolean headless = true;
    public boolean virtioRng = true;
    public boolean lanAccessEnabled = false;
    public boolean sharedFolderReadOnly = true;
    public String sharedFolderUri = "";
    public Map<String, String> customEnvironment = new LinkedHashMap<>();
    public String customQemuArgs = "";
    public String runtimeProfile = "arm64-linux-serial";

    public VmProfile() {
        this.vmId = "vm-" + UUID.randomUUID().toString().substring(0, 8);
    }

    public VmProfile(String vmId, String name) {
        this.vmId = PathSecurity.sanitizeVmId(vmId);
        this.name = name != null ? name.trim() : this.vmId;
    }

    /**
     * Validates all fields and returns a list of human-readable errors (empty means valid).
     */
    public List<String> validate() {
        List<String> errors = new ArrayList<>();
        if (schemaVersion <= 0 || schemaVersion > CURRENT_SCHEMA_VERSION) {
            errors.add("Unsupported schemaVersion: " + schemaVersion);
        }
        if (!PathSecurity.isValidVmId(vmId)) {
            errors.add("Invalid vmId: " + vmId);
        }
        if (name == null || name.trim().isEmpty()) {
            errors.add("VM name must not be empty");
        }
        if (cpuCores < 1 || cpuCores > 8) {
            errors.add("cpuCores must be between 1 and 8, got: " + cpuCores);
        }
        if (ramMB < 16 || ramMB > 4096) {
            errors.add("ramMB must be between 16 and 4096 MB for mobile TCG targets, got: " + ramMB);
        }
        String cache = diskCache != null ? diskCache.toLowerCase() : "default";
        if (!cache.equals("default") && !cache.equals("writeback") && !cache.equals("writethrough")
                && !cache.equals("none") && !cache.equals("directsync") && !cache.equals("unsafe")) {
            errors.add("Invalid diskCache mode: " + diskCache);
        }
        String fmt = diskFormat != null ? diskFormat.toLowerCase() : "qcow2";
        if (!fmt.equals("qcow2") && !fmt.equals("raw") && !fmt.equals("img")
                && !fmt.equals("vdi") && !fmt.equals("vmdk")) {
            errors.add("Unsupported diskFormat: " + diskFormat);
        }
        for (String disk : diskImages) {
            if (disk != null && !disk.trim().isEmpty() && PathSecurity.containsTraversalSegment(disk)) {
                errors.add("Disk path contains traversal segment: " + disk);
            }
        }
        if (firmware != null && !firmware.isEmpty() && PathSecurity.containsTraversalSegment(firmware)) {
            errors.add("Firmware path contains traversal segment");
        }
        if (kernel != null && !kernel.isEmpty() && PathSecurity.containsTraversalSegment(kernel)) {
            errors.add("Kernel path contains traversal segment");
        }
        if (initrd != null && !initrd.isEmpty() && PathSecurity.containsTraversalSegment(initrd)) {
            errors.add("Initrd path contains traversal segment");
        }
        for (Map.Entry<String, String> entry : customEnvironment.entrySet()) {
            String key = entry.getKey();
            if (key == null || key.isEmpty() || key.startsWith("LD_") || !key.matches("^[A-Za-z_][A-Za-z0-9_]*$")) {
                errors.add("Unsafe or invalid environment variable name: " + key);
            }
        }
        return errors;
    }

    public JSONObject toJson() throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("schemaVersion", schemaVersion);
        obj.put("vmId", vmId);
        obj.put("name", name != null ? name : "");
        obj.put("architecture", architecture != null ? architecture : "arm64");
        obj.put("machineType", machineType != null ? machineType : "virt");
        obj.put("cpuModel", cpuModel != null ? cpuModel : "cortex-a53");
        obj.put("cpuCores", cpuCores);
        obj.put("ramMB", ramMB);

        JSONArray disksArr = new JSONArray();
        for (String disk : diskImages) {
            if (disk != null && !disk.trim().isEmpty()) {
                disksArr.put(disk);
            }
        }
        obj.put("diskImages", disksArr);
        obj.put("diskFormat", diskFormat != null ? diskFormat : "qcow2");
        obj.put("diskCache", diskCache != null ? diskCache : "writeback");
        obj.put("firmware", firmware != null ? firmware : "");
        obj.put("kernel", kernel != null ? kernel : "");
        obj.put("initrd", initrd != null ? initrd : "");
        obj.put("kernelArgs", kernelArgs != null ? kernelArgs : "");
        obj.put("network", network != null ? network : "user");
        obj.put("hostForwarding", hostForwarding != null ? hostForwarding : "");
        obj.put("serialMode", serialMode != null ? serialMode : "unix");
        obj.put("qmpEnabled", qmpEnabled);
        obj.put("headless", headless);
        obj.put("virtioRng", virtioRng);
        obj.put("lanAccessEnabled", lanAccessEnabled);
        obj.put("sharedFolderReadOnly", sharedFolderReadOnly);
        obj.put("sharedFolderUri", sharedFolderUri != null ? sharedFolderUri : "");

        JSONObject envObj = new JSONObject();
        for (Map.Entry<String, String> entry : customEnvironment.entrySet()) {
            envObj.put(entry.getKey(), entry.getValue() != null ? entry.getValue() : "");
        }
        obj.put("customEnvironment", envObj);
        obj.put("customQemuArgs", customQemuArgs != null ? customQemuArgs : "");
        obj.put("runtimeProfile", runtimeProfile != null ? runtimeProfile : "default");
        return obj;
    }

    public static VmProfile fromJson(JSONObject obj) throws JSONException {
        VmProfile p = new VmProfile();
        p.schemaVersion = obj.optInt("schemaVersion", CURRENT_SCHEMA_VERSION);
        p.vmId = PathSecurity.sanitizeVmId(obj.optString("vmId", p.vmId));
        p.name = obj.optString("name", p.vmId);
        p.architecture = obj.optString("architecture", "arm64");
        p.machineType = obj.optString("machineType", "virt");
        p.cpuModel = obj.optString("cpuModel", "cortex-a53");
        p.cpuCores = obj.optInt("cpuCores", 1);
        p.ramMB = obj.optInt("ramMB", 512);

        p.diskImages = new ArrayList<>();
        JSONArray disksArr = obj.optJSONArray("diskImages");
        if (disksArr != null) {
            for (int i = 0; i < disksArr.length(); i++) {
                String d = disksArr.optString(i, "");
                if (!d.trim().isEmpty()) {
                    p.diskImages.add(d);
                }
            }
        }
        p.diskFormat = obj.optString("diskFormat", "qcow2");
        p.diskCache = obj.optString("diskCache", "writeback");
        p.firmware = obj.optString("firmware", "");
        p.kernel = obj.optString("kernel", "");
        p.initrd = obj.optString("initrd", "");
        p.kernelArgs = obj.optString("kernelArgs", "");
        p.network = obj.optString("network", "user");
        p.hostForwarding = obj.optString("hostForwarding", "");
        p.serialMode = obj.optString("serialMode", "unix");
        p.qmpEnabled = obj.optBoolean("qmpEnabled", true);
        p.headless = obj.optBoolean("headless", true);
        p.virtioRng = obj.optBoolean("virtioRng", true);
        p.lanAccessEnabled = obj.optBoolean("lanAccessEnabled", false);
        p.sharedFolderReadOnly = obj.optBoolean("sharedFolderReadOnly", true);
        p.sharedFolderUri = obj.optString("sharedFolderUri", "");

        p.customEnvironment = new LinkedHashMap<>();
        JSONObject envObj = obj.optJSONObject("customEnvironment");
        if (envObj != null) {
            Iterator<String> keys = envObj.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                p.customEnvironment.put(key, envObj.optString(key, ""));
            }
        }
        p.customQemuArgs = obj.optString("customQemuArgs", "");
        p.runtimeProfile = obj.optString("runtimeProfile", "default");
        return p;
    }

    /**
     * Converts a legacy Limbo Machine object into a VmProfile without deleting or mutating the legacy record.
     */
    public static VmProfile fromLegacyMachine(Machine machine) {
        VmProfile p = new VmProfile(PathSecurity.sanitizeVmId(machine.getName()), machine.getName());
        p.architecture = machine.getArch() != null ? machine.getArch().toLowerCase() : "x86_64";
        p.machineType = machine.getMachineType() != null ? machine.getMachineType() : "Default";
        p.cpuModel = machine.getCpu() != null ? machine.getCpu() : "Default";
        p.cpuCores = Math.max(1, machine.getCpuNum());
        p.ramMB = Math.max(16, machine.getMemory());

        p.diskImages = new ArrayList<>();
        if (machine.getHdaImagePath() != null && !machine.getHdaImagePath().isEmpty()) {
            p.diskImages.add(machine.getHdaImagePath());
        }
        if (machine.getHdbImagePath() != null && !machine.getHdbImagePath().isEmpty()) {
            p.diskImages.add(machine.getHdbImagePath());
        }
        if (machine.getHdcImagePath() != null && !machine.getHdcImagePath().isEmpty()) {
            p.diskImages.add(machine.getHdcImagePath());
        }
        if (machine.getHddImagePath() != null && !machine.getHddImagePath().isEmpty()) {
            p.diskImages.add(machine.getHddImagePath());
        }

        p.kernel = machine.getKernel() != null ? machine.getKernel() : "";
        p.initrd = machine.getInitRd() != null ? machine.getInitRd() : "";
        p.kernelArgs = machine.getAppend() != null ? machine.getAppend() : "";
        p.network = machine.getNetwork() != null ? machine.getNetwork().toLowerCase() : "none";
        p.hostForwarding = machine.getHostFwd() != null ? machine.getHostFwd() : "";
        p.headless = "nographic".equalsIgnoreCase(machine.getVga());
        p.sharedFolderUri = machine.getSharedFolderPath() != null ? machine.getSharedFolderPath() : "";
        p.customQemuArgs = machine.getExtraParams() != null ? machine.getExtraParams() : "";
        p.runtimeProfile = p.headless ? "legacy-headless" : "legacy-gui";
        return p;
    }

    public String[] toEnvArray() {
        List<String> list = new ArrayList<>();
        for (Map.Entry<String, String> entry : customEnvironment.entrySet()) {
            list.add(entry.getKey() + "=" + (entry.getValue() != null ? entry.getValue() : ""));
        }
        return list.toArray(new String[0]);
    }
}
