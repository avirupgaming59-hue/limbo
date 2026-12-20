#!/usr/bin/env bash
# Verifies Limbo <-> QEMU 9.1.2 JNI ABI across Java declarations, C source,
# QEMU 9.1.2 source headers/QAPI, and built ARM64 ELF shared libraries.
#
# Modes (can be combined):
#   --java <VMExecutor.java> --jni <vm-executor-jni.c>
#   --qemu-src <qemu-9.1.2-dir> [--env-out <file>]
#   --qemu-so <libqemu-system-aarch64.so> [--sdl-so <libSDL2.so>]
#       [--readelf <llvm-readelf>] [--nm <llvm-nm>] [--report <file>]
#       [--strict-limbo-syms]
set -euo pipefail

JAVA_FILE=""
JNI_FILE=""
QEMU_SRC=""
ENV_OUT=""
QEMU_SO=""
SDL_SO=""
READELF_BIN="${READELF:-llvm-readelf}"
NM_BIN="${NM:-llvm-nm}"
REPORT_FILE=""
STRICT_LIMBO_SYMS=0

while [[ $# -gt 0 ]]; do
    case "$1" in
        --java) JAVA_FILE="$2"; shift 2 ;;
        --jni) JNI_FILE="$2"; shift 2 ;;
        --qemu-src) QEMU_SRC="$2"; shift 2 ;;
        --env-out) ENV_OUT="$2"; shift 2 ;;
        --qemu-so) QEMU_SO="$2"; shift 2 ;;
        --sdl-so) SDL_SO="$2"; shift 2 ;;
        --readelf) READELF_BIN="$2"; shift 2 ;;
        --nm) NM_BIN="$2"; shift 2 ;;
        --report) REPORT_FILE="$2"; shift 2 ;;
        --strict-limbo-syms) STRICT_LIMBO_SYMS=1; shift ;;
        -h|--help)
            sed -n '2,12p' "$0"
            exit 0
            ;;
        *)
            echo "ERROR: Unknown argument: $1" >&2
            exit 1
            ;;
    esac
done

if [[ -z "${JAVA_FILE}" && -z "${QEMU_SRC}" && -z "${QEMU_SO}" && -z "${SDL_SO}" ]]; then
    echo "ERROR: Specify at least one mode (--java/--jni, --qemu-src, --qemu-so, or --sdl-so)." >&2
    exit 1
fi

if [[ -n "${REPORT_FILE}" ]]; then
    mkdir -p "$(dirname "${REPORT_FILE}")"
    : > "${REPORT_FILE}"
fi

log_report() {
    echo "$1"
    if [[ -n "${REPORT_FILE}" ]]; then
        echo "$1" >> "${REPORT_FILE}"
    fi
}

# 1. Static Java <-> C JNI signature verification
if [[ -n "${JAVA_FILE}" || -n "${JNI_FILE}" ]]; then
    if [[ -z "${JAVA_FILE}" || -z "${JNI_FILE}" ]]; then
        echo "ERROR: Both --java and --jni are required for static JNI ABI verification." >&2
        exit 1
    fi
    if [[ ! -f "${JAVA_FILE}" ]]; then
        echo "ERROR: Java file not found: ${JAVA_FILE}" >&2
        exit 1
    fi
    if [[ ! -f "${JNI_FILE}" ]]; then
        echo "ERROR: C JNI file not found: ${JNI_FILE}" >&2
        exit 1
    fi

    python3 - "${JAVA_FILE}" "${JNI_FILE}" <<'PYEOF' | tee -a "${REPORT_FILE:-/dev/null}"
import re
import sys

java_path, jni_path = sys.argv[1], sys.argv[2]
with open(java_path, "r", encoding="utf-8") as f:
    java_src = f.read()
with open(jni_path, "r", encoding="utf-8") as f:
    jni_src = f.read()

TYPE_MAP = {
    "void": "void",
    "int": "jint",
    "long": "jlong",
    "boolean": "jboolean",
    "byte": "jbyte",
    "short": "jshort",
    "float": "jfloat",
    "double": "jdouble",
    "String": "jstring",
    "Object[]": "jobjectArray",
    "String[]": "jobjectArray",
    "int[]": "jintArray",
    "byte[]": "jbyteArray",
}

def strip_comments(text):
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    text = re.sub(r"//.*", "", text)
    return text

java_clean = strip_comments(java_src)
jni_clean = strip_comments(jni_src)

java_methods = {}
for m in re.finditer(
    r"\b(?:public|private|protected)?\s*native\s+([\w\[\]]+)\s+(\w+)\s*\(([^)]*)\)\s*;",
    java_clean,
):
    ret, name, params_raw = m.group(1).strip(), m.group(2).strip(), m.group(3).strip()
    params = []
    if params_raw:
        for p in params_raw.split(","):
            toks = p.strip().split()
            if toks:
                params.append(toks[0])
    java_methods[name] = (ret, params)

prefix = "Java_com_max2idea_android_limbo_jni_VMExecutor_"
c_funcs = {}
for m in re.finditer(
    r"JNIEXPORT\s+(\w+)\s+JNICALL\s+" + re.escape(prefix) + r"(\w+)\s*\(([^)]*)\)\s*\{",
    jni_clean,
    flags=re.S,
):
    ret, name, params_raw = m.group(1).strip(), m.group(2).strip(), m.group(3).strip()
    params = []
    if params_raw:
        for p in params_raw.split(","):
            p = p.strip()
            if p:
                tok = p.split()[0].replace("*", "")
                params.append(tok)
    c_funcs[name] = (ret, params)

# Methods defined in liblimbo.so (vm-executor-jni.c).
# Note: nativeMouseEvent, nativeMouseBounds, nativeFullscreen live in compat-SDL2-ext;
# nativeEnableAaudio lives in patched SDL2 (SDL_android.c).
EXTERNAL_METHODS = {
    "nativeMouseEvent",
    "nativeMouseBounds",
    "nativeFullscreen",
    "nativeEnableAaudio",
}

errors = []
checked = 0
for name, (jret, jparams) in sorted(java_methods.items()):
    if name in EXTERNAL_METHODS:
        print(f"[SKIP-EXT] {name} (implemented outside vm-executor-jni.c)")
        continue
    if name not in c_funcs:
        errors.append(f"MISSING C JNI implementation for VMExecutor.{name}")
        continue
    cret, cparams = c_funcs[name]
    exp_ret = TYPE_MAP.get(jret)
    if exp_ret != cret:
        errors.append(f"{name}: return type mismatch (Java {jret} -> {exp_ret}, C {cret})")
    if len(cparams) < 2 or cparams[0] != "JNIEnv" or cparams[1] != "jobject":
        errors.append(f"{name}: C signature missing (JNIEnv*, jobject) prefix: {cparams}")
        continue
    c_user_params = cparams[2:]
    exp_params = [TYPE_MAP.get(p, f"UNKNOWN({p})") for p in jparams]
    if exp_params != c_user_params:
        errors.append(
            f"{name}: parameter mismatch\n"
            f"  Java: ({', '.join(jparams)}) -> expected C ({', '.join(exp_params)})\n"
            f"  C:    ({', '.join(c_user_params)})"
        )
    else:
        print(f"[OK-JNI] {name}({', '.join(jparams)}) -> {jret}")
    checked += 1

if checked == 0:
    errors.append("No matching VMExecutor native methods were checked!")

if errors:
    print("\nJNI ABI VERIFICATION FAILED:", file=sys.stderr)
    for e in errors:
        print("  - " + e, file=sys.stderr)
    sys.exit(1)

print(f"JNI static ABI check PASSED ({checked} methods matched).")
PYEOF
fi

# 2. QEMU 9.1.2 source QAPI ShutdownCause + lifecycle declaration check
if [[ -n "${QEMU_SRC}" ]]; then
    if [[ ! -d "${QEMU_SRC}" ]]; then
        echo "ERROR: QEMU source directory not found: ${QEMU_SRC}" >&2
        exit 1
    fi
    log_report "[QEMU-SRC] Checking ${QEMU_SRC}"

    QAPI_FILE="${QEMU_SRC}/qapi/run-state.json"
    if [[ ! -f "${QAPI_FILE}" ]]; then
        echo "ERROR: Missing ${QAPI_FILE}" >&2
        exit 1
    fi

    ENV_TMP="$(mktemp)"
    trap 'rm -f "${ENV_TMP}"' EXIT

    python3 - "${QAPI_FILE}" "${ENV_TMP}" <<'PYEOF' | tee -a "${REPORT_FILE:-/dev/null}"
import ast
import re
import sys

qapi_path, env_out = sys.argv[1], sys.argv[2]
with open(qapi_path, "r", encoding="utf-8") as f:
    text = f.read()

# Find the JSON-like object defining 'enum': 'ShutdownCause'
m = re.search(
    r"\{\s*'enum'\s*:\s*'ShutdownCause'.*?'data'\s*:\s*\[(.*?)\]\s*\}",
    text,
    flags=re.S,
)
if not m:
    print("ERROR: Could not locate ShutdownCause enum in qapi/run-state.json", file=sys.stderr)
    sys.exit(1)

data_block = m.group(1)
# Strip line comments inside QAPI block
cleaned_lines = []
for line in data_block.splitlines():
    stripped = line.lstrip()
    if stripped.startswith("#"):
        continue
    cleaned_lines.append(line.split("#", 1)[0])
cleaned = "\n".join(cleaned_lines)

# Extract quoted enum names (supports simple string entries or {'name': '...'} dicts)
entries = []
for em in re.finditer(r"\{\s*'name'\s*:\s*'([^']+)'[^}]*\}|'([^']+)'", cleaned, flags=re.S):
    name = em.group(1) or em.group(2)
    entries.append(name)

if not entries:
    print("ERROR: ShutdownCause enum list parsed empty!", file=sys.stderr)
    sys.exit(1)

print("ShutdownCause enum values from qapi/run-state.json:")
for idx, val in enumerate(entries):
    print(f"  {idx}: {val}")

required = {
    "host-signal": "LIMBO_SHUTDOWN_CAUSE_HOST_SIGNAL",
    "guest-reset": "LIMBO_SHUTDOWN_CAUSE_GUEST_RESET",
}
out_lines = []
for qapi_name, macro in required.items():
    if qapi_name not in entries:
        print(f"ERROR: Missing ShutdownCause entry '{qapi_name}'!", file=sys.stderr)
        sys.exit(1)
    idx = entries.index(qapi_name)
    out_lines.append(f"{macro}={idx}\n")

with open(env_out, "w", encoding="utf-8") as f:
    f.writelines(out_lines)
print(f"ShutdownCause check PASSED: {', '.join(l.strip() for l in out_lines)}")
PYEOF

    if [[ -n "${ENV_OUT}" ]]; then
        mkdir -p "$(dirname "${ENV_OUT}")"
        cp "${ENV_TMP}" "${ENV_OUT}"
        log_report "[QEMU-SRC] Wrote ShutdownCause defines to ${ENV_OUT}"
    fi

    SYSEMU_HEADER=""
    for cand in "${QEMU_SRC}/include/sysemu/sysemu.h" "${QEMU_SRC}/include/system/sysemu.h" "${QEMU_SRC}/include/sysemu/runstate.h" "${QEMU_SRC}/include/system/runstate.h"; do
        if [[ -f "${cand}" ]]; then
            SYSEMU_HEADER="${SYSEMU_HEADER} ${cand}"
        fi
    done
    if [[ -z "${SYSEMU_HEADER}" ]]; then
        echo "ERROR: Could not locate sysemu/runstate headers under ${QEMU_SRC}/include" >&2
        exit 1
    fi

    for sym in qemu_init qemu_main_loop qemu_cleanup qemu_system_shutdown_request qemu_system_reset_request; do
        # shellcheck disable=SC2086
        if grep -rnE "\b${sym}\s*\(" ${SYSEMU_HEADER} "${QEMU_SRC}/include/qemu-main.h" 2>/dev/null | head -n 3 | grep -q .; then
            log_report "[OK-SRC] Found declaration for ${sym}"
        else
            echo "ERROR: Missing expected declaration for ${sym} in QEMU headers" >&2
            exit 1
        fi
    done

    # Verify exact QEMU 9.1.2 lifecycle ABI signatures
    # shellcheck disable=SC2086
    if grep -rnE "void[[:space:]]+qemu_init\s*\(\s*int\s+argc\s*,\s*char\s*\*\*\s*argv\s*\)\s*;" ${SYSEMU_HEADER} 2>/dev/null | grep -q .; then
        log_report "[OK-SRC] Verified void qemu_init(int argc, char **argv);"
    else
        echo "ERROR: Expected QEMU 9.1.2 void qemu_init(int argc, char **argv); signature!" >&2
        exit 1
    fi
    # shellcheck disable=SC2086
    if grep -rnE "int[[:space:]]+qemu_main_loop\s*\(\s*void\s*\)\s*;" ${SYSEMU_HEADER} 2>/dev/null | grep -q .; then
        log_report "[OK-SRC] Verified int qemu_main_loop(void);"
    else
        echo "ERROR: Expected QEMU 9.1.2 int qemu_main_loop(void); signature!" >&2
        exit 1
    fi
    # shellcheck disable=SC2086
    if grep -rnE "void[[:space:]]+qemu_cleanup\s*\(\s*int[^)]*\)\s*;" ${SYSEMU_HEADER} 2>/dev/null | grep -q .; then
        log_report "[OK-SRC] Verified void qemu_cleanup(int);"
    else
        echo "ERROR: Expected QEMU 9.1.2 void qemu_cleanup(int); signature!" >&2
        exit 1
    fi
fi

# 3. Built ELF ARM64 shared library verification
check_elf_shared() {
    local so_path="$1"
    local label="$2"

    if [[ ! -f "${so_path}" ]]; then
        echo "ERROR: Shared library not found: ${so_path}" >&2
        exit 1
    fi
    if ! command -v "${READELF_BIN}" >/dev/null 2>&1; then
        echo "ERROR: readelf tool not found: ${READELF_BIN}" >&2
        exit 1
    fi
    if ! command -v "${NM_BIN}" >/dev/null 2>&1; then
        echo "ERROR: nm tool not found: ${NM_BIN}" >&2
        exit 1
    fi

    local hdr
    hdr="$("${READELF_BIN}" -h "${so_path}")"
    if ! echo "${hdr}" | grep -q "ELF64"; then
        echo "ERROR: ${label} (${so_path}) is not ELF64!" >&2
        exit 1
    fi
    if ! echo "${hdr}" | grep -q "AArch64"; then
        echo "ERROR: ${label} (${so_path}) is not AArch64!" >&2
        exit 1
    fi
    if ! echo "${hdr}" | grep -qE "Type:[[:space:]]+DYN"; then
        echo "ERROR: ${label} (${so_path}) is NOT an ET_DYN shared object (refusing renamed executable)!" >&2
        exit 1
    fi
    log_report "[OK-ELF] ${label}: ELF64 AArch64 ET_DYN verified (${so_path})"

    local needed
    needed="$("${READELF_BIN}" -d "${so_path}" | grep NEEDED || true)"
    log_report "[DT_NEEDED] ${label}:"
    while IFS= read -r line; do
        [[ -n "${line}" ]] && log_report "  ${line}"
    done <<< "${needed}"

    if echo "${needed}" | grep -qE "libc\.so\.6|libpthread\.so\.0|libX11|libwayland|libgtk|libgdk"; then
        echo "ERROR: ${label} leaks desktop Linux/glibc/X11/Wayland DT_NEEDED dependency!" >&2
        exit 1
    fi
}

if [[ -n "${QEMU_SO}" ]]; then
    check_elf_shared "${QEMU_SO}" "libqemu-system-aarch64.so"
    QEMU_SYMS="$("${NM_BIN}" -D --defined-only "${QEMU_SO}")"

    for sym in qemu_init qemu_main_loop qemu_cleanup qemu_system_shutdown_request qemu_system_reset_request; do
        if grep -qE "[[:space:]]${sym}$" <<< "${QEMU_SYMS}"; then
            log_report "[OK-SYM] libqemu: exported ${sym}"
        else
            echo "ERROR: libqemu-system-aarch64.so is missing required exported symbol: ${sym}" >&2
            exit 1
        fi
    done

    for sym in limbo_sdl_scale_hint limbo_vga_full_update limbo_ignore_breakpoint_invalidate \
               gui_refresh_interval_default gui_refresh_interval_idle \
               vnc_refresh_interval_inc vnc_refresh_interval_base; do
        if grep -qE "[[:space:]]${sym}$" <<< "${QEMU_SYMS}"; then
            log_report "[OK-SYM] libqemu: exported optional/control ${sym}"
        elif [[ "${STRICT_LIMBO_SYMS}" -eq 1 ]]; then
            echo "ERROR: libqemu-system-aarch64.so missing Limbo control symbol: ${sym}" >&2
            exit 1
        else
            log_report "[WARN-SYM] libqemu: missing optional/control symbol ${sym}"
        fi
    done
fi

if [[ -n "${SDL_SO}" ]]; then
    check_elf_shared "${SDL_SO}" "libSDL2.so"
    SDL_SYMS="$("${NM_BIN}" -D --defined-only "${SDL_SO}")"
    for sym in SDL_Init SDL_Quit Java_org_libsdl_app_SDLActivity_nativeSetupJNI; do
        if grep -qE "[[:space:]]${sym}$" <<< "${SDL_SYMS}"; then
            log_report "[OK-SYM] libSDL2: exported ${sym}"
        else
            echo "ERROR: libSDL2.so is missing required exported symbol: ${sym}" >&2
            exit 1
        fi
    done
fi

log_report "All requested ABI verification checks completed successfully."
