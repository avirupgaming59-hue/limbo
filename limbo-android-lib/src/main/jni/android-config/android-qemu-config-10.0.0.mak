#### QEMU 10.0.x optional experimental configuration (Android NDK / Meson / TCG-only)
# Default recommended target remains 9.1.2 LTS until QEMU 10.x Android NDK build is verified in CI.

include $(QEMU_CONFIG_DIR)/android-qemu-config-9.1.2.mak

# QEMU 10.x removes several legacy options already excluded above.
QEMU_10_NOTES = "Experimental QEMU 10.x profile; verify meson cross-file & bionic compat patches in CI."
