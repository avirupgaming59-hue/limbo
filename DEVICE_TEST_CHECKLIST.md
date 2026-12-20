# Physical Device Test Checklist (OPPO CPH2269 / Android 11)

All items below are **`PHYSICAL DEVICE TEST PENDING`** and should be executed personally after installing the final debug APK.

## 1. Installation & Native Library Loading
- [ ] Install `limbo-android-arm-debug.apk` on OPPO CPH2269 (Android 11 / API 30, ARM64-v8a).
- [ ] Confirm app launches with unchanged UI and no `UnsatisfiedLinkError` in `logcat`.
- [ ] Confirm `libqemu-system-aarch64.so`, `libqemu-img.so`, `libSDL2.so`, `liblimbo.so`, `libcompat-limbo.so`, `libcompat-SDL2-ext.so`, and `libcompat-SDL2-addons.so` are extracted into `nativeLibraryDir` with execute permission.

## 2. Real `libqemu-img.so` Storage Verification (Phase 5)
- [ ] Run disk creation for `qcow2`, `raw`, `vdi`, and `vmdk` via `QemuImgManager`.
- [ ] Inspect created images (`info --output=json`) and verify format/virtual size match.
- [ ] Test `qcow2` snapshot create (`-c`), list (`-l`), apply (`-a`), and delete (`-d`).
- [ ] Confirm `raw`, `vdi`, and `vmdk` reject internal snapshots.
- [ ] Test `qcow2` / `raw` resize and format conversion.
- [ ] Verify backup creation, SHA-256 verification, and restore.
- [ ] Test active-disk lock prevents deleting/modifying a running VM disk.

## 3. Android 11 Scoped Storage & SD Card SAF (Phase 5)
- [ ] Select an SD-card directory via Android SAF (`ACTION_OPEN_DOCUMENT_TREE`).
- [ ] Force-stop and relaunch app; confirm persisted permission still reports accessible via `SafDiskStorageManager`.
- [ ] Import and export a test disk image to SD card; verify SHA-256 and FAT32 4 GiB-1 guard.
- [ ] Remove/unmount SD card (or revoke permission) and verify graceful unavailable message without crash.

## 4. Real ARM64 Guest Boot & Lifecycle (Phase 3 & 7)
- [ ] Provide a valid ARM64 `QEMU_EFI.fd` (AAVMF) and lightweight Alpine Linux ARM64 ISO/disk (256–512 MB RAM, 1 vCPU).
- [ ] Boot guest, verify serial/SDL2 output, and confirm stable operation without OOM kill.
- [ ] Pause, resume, graceful shutdown, and authorized forced termination.
- [ ] Verify stopping one VM profile does not disturb unrelated VM profiles or persisted configs.

## 5. Networking Verification (Phase 6)
- [ ] Boot Linux guest with `USER_NAT` (`virtio-net-device`) and confirm DHCP lease (`10.0.2.15`).
- [ ] Confirm DNS forwarding (`10.0.2.3`) and real outbound internet connectivity from inside the guest.
- [ ] Switch to `ISOLATED` (`restrict=on`) and confirm outbound traffic is blocked.
- [ ] Test `PORT_FORWARDED` (e.g., `tcp:2222:22` loopback-only) and confirm port release after VM stop/crash.
- [ ] Toggle Wi-Fi/mobile data off and on and verify host connectivity state updates accurately.

## 6. Low-RAM, Thermal & Battery Observation (OPPO CPH2269 / Helio P35)
- [ ] Verify `RamGuard.DeviceResourceProfile.OPPO_CPH2269_LOW_RAM` warns above 1024 MB / 2 vCPU and blocks concurrent heavy VMs.
- [ ] Monitor RAM usage, CPU temperature, and battery drain during a 15-minute guest session.
