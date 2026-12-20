# Final Test & Verification Results

## 1. Automated JVM Unit Tests (`AUTOMATED TESTED`)

Command:
```bash
./gradlew --no-daemon :limbo-android-lib:compileDebugJavaWithJavac :limbo-android-lib:testDebugUnitTest
```

Result: **BUILD SUCCESSFUL**
- **Suites:** `21`
- **Tests:** `86`
- **Failures:** `0`
- **Errors:** `0`
- **Skipped:** `0`

Covered subsystems:
- OS catalog, source resolver, download & integrity verifier
- Linux ARM64 & x86-64 config, command builder, disk/console/workflow
- Windows compatibility catalog, driver/media/serial/workflow
- Storage security, format capabilities, SAF/multi-disk logic, snapshots & backup recovery
- Networking config, command builder, multi-NIC, MAC/mode validation, JSON persistence
- Port-forward conflict detection, **real JVM loopback `ServerSocket` busy-port probe**, connectivity transitions, honest diagnostics (`guestInternetVerified=false`)
- VM lifecycle, authorized force stop, multi-VM isolation, process-global QEMU owner guard, OPPO CPH2269 / Helio P35 low-memory resource policy, trim handling, machine-type & firmware validation, `-enable-kvm` override protection, crash cleanup (`DiskLockRegistry` + `PortForwardRegistry`)

*Note: These are JVM unit tests (with real loopback socket probing in `PortForwardAndRuntimeTest`), NOT ARM64 Android Bionic QEMU execution tests.*

## 2. Static JNI ABI & Shell Script Verification (`NATIVE RUNTIME VERIFIED` — build/static checks)

- `bash -n` syntax check passed on `build_qemu_deps_android.sh`, `build_qemu_android.sh`, and `verify_qemu_jni_abi.sh`.
- `verify_qemu_jni_abi.sh` passed **12/12** Java↔C JNI method signatures between `VMExecutor.java` and `vm-executor-jni.c` (4 external methods implemented in SDL2/compat-SDL2-ext skipped as expected).

## 3. ARM64 ELF & Symbol Verification (`NATIVE RUNTIME VERIFIED` — static ELF audit)

Verified with NDK r27c `llvm-readelf` and `llvm-nm` after `llvm-strip --strip-unneeded`:
- `libqemu-system-aarch64.so` (38 MB): `ELF64 AArch64 ET_DYN`, `NEEDED`: `libdl.so`, `libm.so`, `libSDL2.so`, `libc.so`. Exported required symbols: `qemu_init`, `qemu_main_loop`, `qemu_cleanup`, `qemu_system_shutdown_request`, `qemu_system_reset_request`. Optional Limbo control symbols: 7 `[WARN-SYM]` (safely null-checked in `vm-executor-jni.c`).
- `libqemu-img.so` (3.0 MB): `ELF64 AArch64 ET_DYN` (PIE), `INTERP: /system/bin/linker64`, `NEEDED`: `libm.so`, `libc.so`.
- `libSDL2.so` (962 KB): `ELF64 AArch64 ET_DYN`, exported `SDL_Init`, `SDL_Quit`, `Java_org_libsdl_app_SDLActivity_nativeSetupJNI`.
- `libcompat-limbo.so` (23 KB), `liblimbo.so` (21 KB), `libcompat-SDL2-addons.so` (14 KB), `libcompat-SDL2-ext.so` (6.8 KB): all `ELF64 AArch64 ET_DYN`, zero glibc/X11/Wayland dependencies.

## 4. UI Integrity Verification

- Protected UI baseline (`res/layout*/*`, `res/menu/*`, `res/values*/colors.xml`, `styles.xml`, `themes.xml`, `res/drawable*/*`, `AndroidManifest.xml`): **188/188 files match SHA-256 unchanged.**

## 5. Tests Pending Physical Android Device (`PHYSICAL DEVICE TEST PENDING`)

- Executing `libqemu-system-aarch64.so` and `libqemu-img.so` under Android 11 Bionic linker on ARM64 hardware
- Real QCOW2/RAW/VDI/VMDK creation, inspection, resize, conversion, and QCOW2 snapshot operations on-device
- Android 11 SAF directory selection and SD-card import/export
- Real guest boot, SLIRP DHCP lease, DNS resolution, and outbound internet connectivity
- Real RAM, CPU, thermal, and battery behavior on OPPO CPH2269 (MediaTek Helio P35)
