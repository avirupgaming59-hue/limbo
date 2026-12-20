# Limbo Android / QEMU 9.1.2 — Final Completion Report

**Project Target:** Limbo Android (`com.limbo.emu.main.arm`, ARM64-v8a, Android 11+ / API 30 target runtime, OPPO CPH2269 / MediaTek Helio P35 low-RAM profile)  
**Final APK Built:** `:limbo-android-arm:assembleDebug` (see `BUILD_AND_INSTALL.md` for exact output path & size after verification)  
**UI Integrity:** `188/188` protected UI files unchanged (SHA-256 verified)

## Phase-by-Phase Status Summary

| Phase | Subsystem | Status | Notes |
| --- | --- | --- | --- |
| Phase 1–2 | Core Architecture, VM Profiles, Persistence, Catalog Foundation | `IMPLEMENTED`, `COMPILED`, `AUTOMATED TESTED` | `VmProfile`, `VmProfileStore`, `VmInstance`, `VmManager`, `VmLifecycleManager`, `catalog/` package |
| Phase 3 | Official QEMU 9.1.2 + SDL2 2.0.8 ARM64 Native Engine & JNI | `IMPLEMENTED`, `COMPILED`, `NATIVE RUNTIME VERIFIED` (build/ELF/ABI), `PHYSICAL DEVICE TEST PENDING` | GPG-verified QEMU 9.1.2 LTS & SHA-256-verified SDL2 2.0.8 built with NDK r27c (API 30, ARM64-v8a) and staged in `limbo-android-arm/src/main/jniLibs/arm64-v8a/` |
| Phase 4 | OS Catalog, Official Download Manager, Linux & Windows Engines | `IMPLEMENTED`, `COMPILED`, `AUTOMATED TESTED`, `PHYSICAL DEVICE TEST PENDING` | Official-source resolvers, resumable SHA-256 downloader, Linux ARM64/x86-64 command builders, Windows compatibility matrix (no OS redistribution or license bypass) |
| Phase 5 | Advanced Storage, Disk Formats, SAF/SD Card, Snapshots & `libqemu-img.so` | `IMPLEMENTED`, `COMPILED`, `AUTOMATED TESTED`, `PHYSICAL DEVICE TEST PENDING` | Genuine ARM64 Bionic `libqemu-img.so` (3.0 MB stripped, `ELF64 AArch64 ET_DYN`, `/system/bin/linker64`) built & staged; Android 11 SAF directory query fix applied; device SAF/disk runtime pending |
| Phase 6 | VM Networking (SLIRP User-Mode NAT, Isolated, Port-Forwarded, Offline) | `IMPLEMENTED`, `COMPILED`, `AUTOMATED TESTED`, `PHYSICAL DEVICE TEST PENDING` | `VmNetworkConfig`, `PortForwardRegistry`, `VmNetworkCommandBuilder`, `VmNetworkRuntimeManager`; loopback-only default, real busy-port socket probe tested on JVM; TAP/bridged disabled without root; guest DHCP/DNS/internet pending device boot |
| Phase 7 | Runtime Stability, Authorized Force Stop, Low-RAM Policy & Compat | `IMPLEMENTED`, `COMPILED`, `AUTOMATED TESTED`, `PHYSICAL DEVICE TEST PENDING` | `RamGuard.DeviceResourceProfile.OPPO_CPH2269_LOW_RAM`, `forceStopWithAuthorization`, `onTrimMemory`, `canStartInCurrentProcess`, `DiskLockRegistry.releaseAllForOwner`, legacy `-enable-kvm`/`-net tap,vlan=0` removed from `VMExecutor` |
| Phase 8 | Final Integration, Native Staging, Documentation & Final Debug APK | `IMPLEMENTED`, `COMPILED`, `AUTOMATED TESTED`, `PHYSICAL DEVICE TEST PENDING` | All 7 ARM64 `.so` libraries stripped (`--strip-unneeded`, 42 MB total) and packaged under `limbo-android-arm/src/main/jniLibs/arm64-v8a/` |

## Genuine Technical Limitations (Honestly Disclosed)

- **x86-64 / PPC / SPARC QEMU shared libraries (`NOT IMPLEMENTED` in this build):** `build_qemu_android.sh` targets `arm64-v8a` / `aarch64-softmmu` only; only `libqemu-system-aarch64.so` and `libqemu-img.so` were cross-compiled and staged.
- **Optional Limbo control symbols (`[WARN-SYM]`):** The minimal QEMU 9.1.2 shared-library patch exports all 5 core lifecycle symbols (`qemu_init`, `qemu_main_loop`, `qemu_cleanup`, `qemu_system_shutdown_request`, `qemu_system_reset_request`). The 7 legacy Limbo control globals (`limbo_sdl_scale_hint`, `limbo_vga_full_update`, `limbo_ignore_breakpoint_invalidate`, `gui_refresh_interval_default`, `gui_refresh_interval_idle`, `vnc_refresh_interval_inc`, `vnc_refresh_interval_base`) are absent; `vm-executor-jni.c` checks `dlsym` for `NULL` safely.
- **Hardware virtualization (KVM):** Unavailable on unrooted Android 11 / OPPO CPH2269. Engine runs TCG software emulation only.
- **Root-only networking (TAP/bridge/macvtap/vde):** Intentionally rejected on unrooted Android. Only QEMU user-mode SLIRP (`USER_NAT`, `ISOLATED` with `restrict=on`, `PORT_FORWARDED`, `OFFLINE`) is exposed.
- **Guest UEFI firmware binaries (`.fd`):** No UEFI `QEMU_EFI.fd` / `OVMF_CODE.fd` binaries are bundled inside the APK; users supply verified firmware images validated by `FirmwareManager` / `QemuCommandBuilder.validateFirmwareFile`.
- **Git workspace:** No `.git` directory or GitHub credentials exist in this cloud workspace; synchronization to `master` is left to the user.
- **Physical device tests:** Installation, real Bionic execution of `libqemu-system-aarch64.so` / `libqemu-img.so`, SAF SD-card I/O, and live guest DHCP/DNS/internet access require the user's OPPO CPH2269 phone (see `DEVICE_TEST_CHECKLIST.md`).
