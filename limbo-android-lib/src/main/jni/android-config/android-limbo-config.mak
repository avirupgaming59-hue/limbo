############### Limbo Configuration (QEMU 9.x / ARM64 / TCG-only) ##############

# Auto-detect NDK from CI/developer environment (no hardcoded user path required)
NDK_ROOT ?= $(if $(ANDROID_NDK_HOME),$(ANDROID_NDK_HOME),$(if $(ANDROID_NDK_ROOT),$(ANDROID_NDK_ROOT),/opt/android/ndk))
USE_GCC ?= false

### API 24 minimum (Android 7.0+); target device is Android 11 (API 30+)
NDK_PLATFORM_API ?= 24
USE_NDK_PLATFORM21 ?= true
USE_NDK_PLATFORM26 ?= true

USE_OPTIMIZATION ?= true
USE_SECURITY ?= true
NDK_ENV ?= linux-x86_64
BUILD_THREADS ?= 4

############## QEMU Host and Guest

# Primary host ABI: arm64-v8a (Helio G35/P35 Cortex-A53 class)
BUILD_HOST ?= arm64-v8a

# Default guest architecture (optional splits preserved)
BUILD_GUEST ?= aarch64-softmmu

# QEMU Version (values: 2.9.1, 5.1.0, 9.1.2 [default LTS], 10.0.0 [experimental])
USE_QEMU_VERSION ?= 9.1.2

# Headless terminal-only variant (strips SDL/VNC/desktop GUI deps when true)
USE_HEADLESS ?= false

# VirtIO-9P host folder sharing (requires staged POSIX directory)
USE_VIRTFS ?= true

# GUI/Audio options (ignored when USE_HEADLESS=true)
USE_SDL ?= true
USE_SDL_AUDIO ?= true
USE_AAUDIO ?= true

# TCG-only software emulation for unrooted Android 11 Cortex-A53 devices
USE_KVM ?= false
