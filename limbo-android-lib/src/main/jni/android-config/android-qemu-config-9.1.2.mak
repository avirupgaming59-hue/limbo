#### QEMU 9.1.x LTS version-specific configuration (Android NDK / Meson / TCG-only)

# QEMU 9.x uses Meson + Ninja instead of legacy autotools Makefiles
USE_MESON_BUILD ?= true
USE_QEMUSTAB ?= false
USE_SLIRP_LIB ?= true
USE_SDL_ABI ?= false

# Target Android 11+ (API 30) / minSdk 24, primary ABI arm64-v8a
QEMU_MIN_API ?= 24
QEMU_HOST_OPTIMIZATION ?= -O2

# Lean TCG-only configuration (no KVM, no root, no desktop GUI backends)
QEMU_MESON_ARGS += --enable-tcg
QEMU_MESON_ARGS += --disable-kvm
QEMU_MESON_ARGS += --disable-xen
QEMU_MESON_ARGS += --disable-hvf
QEMU_MESON_ARGS += --disable-whpx
QEMU_MESON_ARGS += --disable-nvmm
QEMU_MESON_ARGS += --disable-gtk
QEMU_MESON_ARGS += --disable-cocoa
QEMU_MESON_ARGS += --disable-curses
QEMU_MESON_ARGS += --disable-opengl
QEMU_MESON_ARGS += --disable-virglrenderer
QEMU_MESON_ARGS += --disable-spice
QEMU_MESON_ARGS += --disable-brlapi
QEMU_MESON_ARGS += --disable-curl
QEMU_MESON_ARGS += --disable-libnfs
QEMU_MESON_ARGS += --disable-libiscsi
QEMU_MESON_ARGS += --disable-rbd
QEMU_MESON_ARGS += --disable-glusterfs
QEMU_MESON_ARGS += --disable-smartcard
QEMU_MESON_ARGS += --disable-libusb
QEMU_MESON_ARGS += --disable-usb-redir
QEMU_MESON_ARGS += --disable-tpm
QEMU_MESON_ARGS += --disable-docs
QEMU_MESON_ARGS += --disable-guest-agent
QEMU_MESON_ARGS += --disable-linux-aio
QEMU_MESON_ARGS += --disable-linux-io-uring
QEMU_MESON_ARGS += --disable-seccomp
QEMU_MESON_ARGS += --disable-cap-ng
QEMU_MESON_ARGS += --disable-attr
QEMU_MESON_ARGS += --disable-numa
QEMU_MESON_ARGS += --disable-vhost-net
QEMU_MESON_ARGS += --disable-vhost-scsi
QEMU_MESON_ARGS += --disable-vhost-crypto
QEMU_MESON_ARGS += --disable-vhost-user
QEMU_MESON_ARGS += --disable-modules
QEMU_MESON_ARGS += --disable-pie
QEMU_MESON_ARGS += --disable-werror
QEMU_MESON_ARGS += --disable-malloc-trim
QEMU_MESON_ARGS += --disable-capstone
QEMU_MESON_ARGS += --disable-gnutls
QEMU_MESON_ARGS += --disable-nettle
QEMU_MESON_ARGS += --disable-user
QEMU_MESON_ARGS += --enable-slirp
QEMU_MESON_ARGS += --enable-fdt
QEMU_MESON_ARGS += --enable-tools

# VirtIO-9P (requires staging POSIX directory on Android)
ifeq ($(USE_VIRTFS),true)
    QEMU_MESON_ARGS += --enable-virtfs
else
    QEMU_MESON_ARGS += --disable-virtfs
endif

# Headless variant strips all GUI/audio dependencies
ifeq ($(USE_HEADLESS),true)
    QEMU_MESON_ARGS += --disable-sdl
    QEMU_MESON_ARGS += --disable-sdl-image
    QEMU_MESON_ARGS += --disable-vnc
    QEMU_MESON_ARGS += --audio-drv-list=
else
    QEMU_MESON_ARGS += --enable-vnc
    QEMU_MESON_ARGS += --disable-vnc-jpeg
    QEMU_MESON_ARGS += --disable-vnc-sasl
    ifeq ($(USE_SDL),true)
        QEMU_MESON_ARGS += --enable-sdl
    else
        QEMU_MESON_ARGS += --disable-sdl
    endif
endif

# Cortex-A53 tuned flags for Helio G35/P35 class devices
ifeq ($(APP_ABI), arm64-v8a)
    QEMU_ARCH_CFLAGS += -march=armv8-a -mtune=cortex-a53 -fPIC
endif

MISC += $(QEMU_MESON_ARGS)
