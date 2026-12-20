# OS Compatibility Matrix

*Hardware baseline: OPPO CPH2269 / OPPO A16 (Android 11 / API 30, ARM64-v8a, MediaTek Helio P35, TCG software emulation only — NO KVM).*

## Native Emulator Packaging Status

- **ARM64 (`aarch64-softmmu`):** `libqemu-system-aarch64.so` **BUILT & STAGED** in `limbo-android-arm`.
- **x86-64 (`x86_64-softmmu`):** Backend command builders & catalog entries `IMPLEMENTED`, native `libqemu-system-x86_64.so` `NOT IMPLEMENTED` (not built/staged in this ARM64-only build).

## Guest Categories

| Guest Family | Guest Arch | Machine / Firmware | Console Support | Staged Native Support | Status |
| --- | --- | --- | --- | --- | --- |
| Alpine / Debian / Ubuntu Server / Fedora / Arch ARM64 | `arm64` | `virt` + user-supplied `QEMU_EFI.fd` (AAVMF) | Serial (`ttyAMA0`) & SDL2 | Yes (`libqemu-system-aarch64.so`) | `PHYSICAL DEVICE TEST PENDING` |
| Linux x86-64 (Debian, Ubuntu, Alpine, Fedora) | `x86_64` | `q35` / `pc` + SeaBIOS or OVMF | Serial (`ttyS0`) & SDL2 | No (`libqemu-system-x86_64.so` not staged) | `COMPILED` (backend only) |
| BSD (FreeBSD / OpenBSD / NetBSD) | `x86_64` / `arm64` | `pc`/`virt` | `comconsole` / serial | ARM64 only | `COMPILED` (config/builder) |
| Windows (legacy & modern catalog entries) | `x86_64` / `arm64` | `q35`/`pc`/`virt` + UEFI/BIOS per `WindowsOsCatalog` | Classified honestly in `WindowsOsCatalog` (GUI-only vs EMS/SAC serial-capable) | ARM64 only; no Windows ISOs bundled; no license bypass | `COMPILED` (backend classification) |
| Custom User ISO | `arm64` / `x86_64` | User-configured | Depends on guest | ARM64 only | `IMPLEMENTED`, `PHYSICAL DEVICE TEST PENDING` |

## Disk Format Capabilities (`DiskFormatCapabilities`)

| Format | Create | Inspect | Grow Resize | Shrink Resize | Internal Snapshots | External Backup (SHA-256) |
| --- | --- | --- | --- | --- | --- | --- |
| `qcow2` | Yes | Yes | Yes | No | **Yes** | Yes |
| `raw` / `img` | Yes | Yes | Yes | Yes | **No** | Yes |
| `vdi` | Yes | Yes | No | No | **No** | Yes |
| `vmdk` | Yes | Yes | No | No | **No** | Yes |

## Networking Modes (`VmNetworkConfig`)

| Mode | QEMU Backend | Supported on Unrooted Android |
| --- | --- | --- |
| `USER_NAT` | SLIRP `-netdev user` | Yes |
| `ISOLATED` | SLIRP `-netdev user,restrict=on` | Yes |
| `PORT_FORWARDED` | SLIRP `-netdev user,hostfwd=...` (`>=1024`, `127.0.0.1` default) | Yes |
| `OFFLINE` | `-net none` | Yes |
| `tap` / `bridge` / `macvtap` / `vde` | Requires root/kernel privileges | **No (explicitly rejected)** |
