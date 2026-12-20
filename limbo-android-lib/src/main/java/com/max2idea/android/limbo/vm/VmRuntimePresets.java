/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.vm;

import org.json.JSONException;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Pure profile-to-profile runtime presets. Applying a preset never writes to disk and
 * never mutates the caller's profile, so the caller can review and persist the result.
 */
public final class VmRuntimePresets {

    public enum Preset {
        LOW_MEMORY("low-memory"),
        BALANCED("balanced"),
        PERFORMANCE("performance"),
        COMPATIBILITY("compatibility");

        private final String id;

        Preset(String id) {
            this.id = id;
        }

        public String getId() {
            return id;
        }
    }

    private static final List<Preset> AVAILABLE =
            Collections.unmodifiableList(Arrays.asList(Preset.values()));

    private VmRuntimePresets() {
    }

    public static List<Preset> available() {
        return AVAILABLE;
    }

    /**
     * Returns a validated copy with conservative execution limits for the selected mode.
     * Existing storage, firmware, network, forwarding, and custom arguments are preserved.
     */
    public static VmProfile apply(VmProfile source, Preset preset) {
        if (source == null) {
            throw new IllegalArgumentException("Source VM profile must not be null");
        }
        if (preset == null) {
            throw new IllegalArgumentException("Runtime preset must not be null");
        }

        List<String> sourceErrors = source.validate();
        if (!sourceErrors.isEmpty()) {
            throw new IllegalArgumentException("Cannot apply preset to invalid VM profile: "
                    + sourceErrors.get(0));
        }

        final VmProfile result;
        try {
            // A JSON round trip provides a defensive deep copy of lists and maps.
            result = VmProfile.fromJson(source.toJson());
        } catch (JSONException e) {
            throw new IllegalStateException("Unable to copy VM profile before applying preset", e);
        }

        switch (preset) {
            case LOW_MEMORY:
                result.cpuCores = 1;
                result.ramMB = Math.min(result.ramMB, 512);
                result.headless = true;
                break;
            case BALANCED:
                result.cpuCores = Math.min(result.cpuCores, 2);
                break;
            case PERFORMANCE:
                // Never increases the user's configured CPU or RAM allocation.
                result.cpuCores = Math.min(result.cpuCores, 4);
                break;
            case COMPATIBILITY:
                result.cpuCores = 1;
                break;
            default:
                throw new IllegalArgumentException("Unsupported runtime preset: " + preset);
        }

        result.runtimeProfile = preset.getId();
        List<String> resultErrors = result.validate();
        if (!resultErrors.isEmpty()) {
            throw new IllegalStateException("Runtime preset produced an invalid VM profile: "
                    + resultErrors.get(0));
        }
        return result;
    }
}
