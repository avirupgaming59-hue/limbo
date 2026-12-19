cmake_minimum_required(VERSION 3.22.1)
project(limbo_native C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)

option(LIMBO_HEADLESS "Build headless variant without SDL GUI dependencies" OFF)
option(LIMBO_BUILD_QEMU_IMG "Link or stage qemu-img helper when built by Meson" ON)

add_compile_options(
    -Wall
    -Wextra
    -Wno-unused-parameter
    -Wno-sign-compare
    -fPIC
    -fstack-protector-strong
)

if(CMAKE_ANDROID_ARCH_ABI STREQUAL "arm64-v8a")
    add_compile_options(-march=armv8-a -mtune=cortex-a53)
endif()

add_library(compat-limbo SHARED
    compat/limbo_compat.c
    compat/limbo_compat_filesystem.c
    compat/limbo_compat_qemu.c
    compat/limbo_compat_signals.cpp
)

target_include_directories(compat-limbo PUBLIC
    ${CMAKE_CURRENT_SOURCE_DIR}/compat
)

target_link_libraries(compat-limbo
    log
    android
    dl
    pthread
)

add_library(limbo SHARED
    limbo/vm-executor-jni.c
)

target_include_directories(limbo PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/limbo
    ${CMAKE_CURRENT_SOURCE_DIR}/compat
)

if(LIMBO_HEADLESS)
    target_compile_definitions(limbo PRIVATE LIMBO_HEADLESS_BUILD=1)
endif()

target_compile_definitions(limbo PRIVATE
    LIMBO_TARGET_QEMU_MAJOR=9
    _FORTIFY_SOURCE=2
)

target_link_libraries(limbo
    compat-limbo
    log
    android
    dl
    pthread
)

# Link-time hardening
target_link_options(limbo PRIVATE
    -Wl,-z,relro
    -Wl,-z,now
    -Wl,-z,noexecstack
)
