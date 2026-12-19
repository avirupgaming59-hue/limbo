/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.vm;

import com.max2idea.android.limbo.machine.Machine;
import com.max2idea.android.limbo.security.PathSecurity;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Atomic JSON profile store backed by <vmsRootDir>/<vmId>/config.json.
 * Includes backup-before-migration, schema validation, legacy migration (non-destructive),
 * and zip-slip-safe ZIP import/export.
 */
public class VmProfileStore {
    public static final String CONFIG_FILENAME = "config.json";
    public static final String BACKUP_FILENAME = "config.json.bak";
    public static final String RUNTIME_STATE_FILENAME = "runtime_state.json";
    private static final int BUFFER_SIZE = 16 * 1024;
    private static final long MAX_ZIP_ENTRY_BYTES = 10L * 1024L * 1024L; // 10 MB per profile JSON

    private final File vmsRootDir;

    public VmProfileStore(File vmsRootDir) {
        this.vmsRootDir = vmsRootDir;
    }

    public File getVmsRootDir() {
        return vmsRootDir;
    }

    public File getVmDir(String vmId) throws IOException {
        String safeId = PathSecurity.sanitizeVmId(vmId);
        return PathSecurity.resolveContainedFile(vmsRootDir, safeId);
    }

    public File getConfigFile(String vmId) throws IOException {
        return new File(getVmDir(vmId), CONFIG_FILENAME);
    }

    /**
     * Atomically writes config.json (temp file -> fsync -> rename), creating a backup if overwriting.
     */
    public synchronized void save(VmProfile profile) throws IOException, JSONException {
        if (profile == null) {
            throw new IllegalArgumentException("Profile must not be null");
        }
        List<String> errors = profile.validate();
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException("Invalid VM profile: " + errors.get(0));
        }
        File vmDir = getVmDir(profile.vmId);
        if (!vmDir.exists() && !vmDir.mkdirs()) {
            throw new IOException("Could not create VM directory: " + vmDir.getAbsolutePath());
        }

        File target = new File(vmDir, CONFIG_FILENAME);
        if (target.exists()) {
            copyFile(target, new File(vmDir, BACKUP_FILENAME));
        }

        File tmp = new File(vmDir, CONFIG_FILENAME + ".tmp");
        byte[] data = profile.toJson().toString(2).getBytes(StandardCharsets.UTF_8);
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(data);
            fos.flush();
            fos.getFD().sync();
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw e;
        }

        if (target.exists() && !target.delete()) {
            // On POSIX renameTo overwrites atomically; only abort if rename also fails.
        }
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Atomic rename failed for " + target.getAbsolutePath());
        }
    }

    /**
     * Saves a profile only if no profile with the same vmId already exists on disk.
     * Prevents silently overwriting existing user VM profiles.
     */
    public synchronized boolean saveIfAbsent(VmProfile profile) throws IOException, JSONException {
        if (profile == null) {
            throw new IllegalArgumentException("Profile must not be null");
        }
        File target = getConfigFile(profile.vmId);
        if (target.exists()) {
            return false;
        }
        save(profile);
        return true;
    }

    /**
     * Persists last-known runtime metadata for honest recovery after Android process death.
     */
    public synchronized void saveRuntimeState(String vmId, VmRuntime.State state, int exitCode, String error)
            throws IOException, JSONException {
        File vmDir = getVmDir(vmId);
        if (!vmDir.exists() && !vmDir.mkdirs()) {
            throw new IOException("Could not create VM directory: " + vmDir.getAbsolutePath());
        }
        JSONObject obj = new JSONObject();
        obj.put("state", state != null ? state.name() : VmRuntime.State.STOPPED.name());
        obj.put("exitCode", exitCode);
        obj.put("lastError", error != null ? error : "");
        obj.put("updatedAtMs", System.currentTimeMillis());

        File target = new File(vmDir, RUNTIME_STATE_FILENAME);
        File tmp = new File(vmDir, RUNTIME_STATE_FILENAME + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(obj.toString(2).getBytes(StandardCharsets.UTF_8));
            fos.flush();
            fos.getFD().sync();
        }
        if (target.exists()) {
            //noinspection ResultOfMethodCallIgnored
            target.delete();
        }
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Atomic rename failed for runtime state: " + target.getAbsolutePath());
        }
    }

    public synchronized VmRuntime.State loadRuntimeState(String vmId) {
        try {
            File stateFile = new File(getVmDir(vmId), RUNTIME_STATE_FILENAME);
            if (!stateFile.exists()) {
                return VmRuntime.State.STOPPED;
            }
            JSONObject obj = new JSONObject(readTextFile(stateFile));
            String rawState = obj.optString("state", VmRuntime.State.STOPPED.name());
            return VmRuntime.State.valueOf(rawState);
        } catch (Exception ignored) {
            return VmRuntime.State.STOPPED;
        }
    }

    public synchronized VmProfile load(String vmId) throws IOException, JSONException {
        File configFile = getConfigFile(vmId);
        if (!configFile.exists()) {
            return null;
        }
        String text = readTextFile(configFile);
        VmProfile profile = VmProfile.fromJson(new JSONObject(text));
        List<String> errors = profile.validate();
        if (!errors.isEmpty()) {
            throw new IOException("Profile validation failed for " + vmId + ": " + errors.get(0));
        }
        return profile;
    }

    public synchronized List<VmProfile> loadAll() {
        List<VmProfile> result = new ArrayList<>();
        if (!vmsRootDir.exists() || !vmsRootDir.isDirectory()) {
            return result;
        }
        File[] dirs = vmsRootDir.listFiles();
        if (dirs == null) {
            return result;
        }
        for (File dir : dirs) {
            if (!dir.isDirectory()) {
                continue;
            }
            File cfg = new File(dir, CONFIG_FILENAME);
            if (!cfg.exists()) {
                continue;
            }
            try {
                VmProfile profile = load(dir.getName());
                if (profile != null) {
                    result.add(profile);
                }
            } catch (Exception ignored) {
                // Keep loading other valid profiles even if one is corrupted
            }
        }
        return result;
    }

    /**
     * Migrates a legacy Limbo Machine into a JSON VmProfile without deleting the legacy SQLite record.
     */
    public synchronized VmProfile migrateLegacyMachine(Machine machine) throws IOException, JSONException {
        if (machine == null) {
            return null;
        }
        VmProfile profile = VmProfile.fromLegacyMachine(machine);
        save(profile);
        return profile;
    }

    /**
     * Exports all stored JSON VM profiles into a ZIP archive.
     */
    public synchronized void exportAllToZip(File destZip) throws IOException {
        File parent = destZip.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Cannot create export directory: " + parent.getAbsolutePath());
        }
        File tmpZip = new File(destZip.getAbsolutePath() + ".tmp");
        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(tmpZip)))) {
            if (vmsRootDir.exists()) {
                File[] dirs = vmsRootDir.listFiles();
                if (dirs != null) {
                    for (File dir : dirs) {
                        if (!dir.isDirectory()) {
                            continue;
                        }
                        File cfg = new File(dir, CONFIG_FILENAME);
                        if (!cfg.exists()) {
                            continue;
                        }
                        String entryName = PathSecurity.sanitizeVmId(dir.getName()) + "/" + CONFIG_FILENAME;
                        zos.putNextEntry(new ZipEntry(entryName));
                        try (InputStream in = new BufferedInputStream(new FileInputStream(cfg))) {
                            byte[] buf = new byte[BUFFER_SIZE];
                            int read;
                            while ((read = in.read(buf)) > 0) {
                                zos.write(buf, 0, read);
                            }
                        }
                        zos.closeEntry();
                    }
                }
            }
            zos.finish();
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            tmpZip.delete();
            throw e;
        }
        if (!tmpZip.renameTo(destZip)) {
            if (destZip.exists()) {
                //noinspection ResultOfMethodCallIgnored
                destZip.delete();
            }
            if (!tmpZip.renameTo(destZip)) {
                //noinspection ResultOfMethodCallIgnored
                tmpZip.delete();
                throw new IOException("Failed to finalize export ZIP: " + destZip.getAbsolutePath());
            }
        }
    }

    /**
     * Imports VM profiles from a ZIP archive with strict zip-slip and entry-size protection.
     */
    public synchronized List<VmProfile> importFromZip(InputStream zipStream) throws IOException {
        List<VmProfile> imported = new ArrayList<>();
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(zipStream))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    zis.closeEntry();
                    continue;
                }
                String entryName = entry.getName().replace('\\', '/');
                if (entryName.startsWith("/") || PathSecurity.containsTraversalSegment(entryName)) {
                    zis.closeEntry();
                    throw new SecurityException("Zip-slip entry rejected: " + entryName);
                }
                if (!entryName.endsWith("/" + CONFIG_FILENAME) && !entryName.equals(CONFIG_FILENAME)) {
                    zis.closeEntry();
                    continue;
                }
                byte[] jsonBytes = readBounded(zis, MAX_ZIP_ENTRY_BYTES);
                String jsonText = new String(jsonBytes, StandardCharsets.UTF_8);
                try {
                    VmProfile profile = VmProfile.fromJson(new JSONObject(jsonText));
                    save(profile);
                    imported.add(profile);
                } catch (JSONException | IllegalArgumentException e) {
                    throw new IOException("Invalid VM profile in archive entry " + entryName + ": " + e.getMessage(), e);
                }
                zis.closeEntry();
            }
        }
        return imported;
    }

    private static byte[] readBounded(InputStream in, long maxBytes) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[BUFFER_SIZE];
        long total = 0;
        int read;
        while ((read = in.read(buf)) > 0) {
            total += read;
            if (total > maxBytes) {
                throw new IOException("Archive entry exceeds size limit of " + maxBytes + " bytes");
            }
            bos.write(buf, 0, read);
        }
        return bos.toByteArray();
    }

    private static String readTextFile(File file) throws IOException {
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            return new String(readBounded(in, MAX_ZIP_ENTRY_BYTES), StandardCharsets.UTF_8);
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (InputStream in = new BufferedInputStream(new FileInputStream(src));
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[BUFFER_SIZE];
            int read;
            while ((read = in.read(buf)) > 0) {
                out.write(buf, 0, read);
            }
            out.flush();
            out.getFD().sync();
        }
    }
}
