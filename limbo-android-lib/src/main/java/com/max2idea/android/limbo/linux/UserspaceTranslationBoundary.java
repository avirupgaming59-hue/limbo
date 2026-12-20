/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.linux;

/**
 * Architectural boundary separating optional userspace translation layers (e.g., Box64, Box86)
 * from the genuine full-system QEMU virtualization engine.
 *
 * <p>Implementations MUST NEVER replace QEMU full-system virtualization, present userspace
 * translation as an independent guest OS install, or introduce desktop GUI interfaces.
 */
public interface UserspaceTranslationBoundary {

    enum LayerType {
        BOX64,
        BOX86,
        OTHER_USERSPACE_TRANSLATOR
    }

    LayerType getLayerType();

    /** Returns true only if the optional native runtime is actually installed and executable. */
    boolean isAvailableOnDevice();

    /** Always false: userspace translators share the host kernel and are never full-system VMs. */
    default boolean isFullSystemVirtualization() {
        return false;
    }
}
