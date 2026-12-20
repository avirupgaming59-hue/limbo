cmake_minimum_required(VERSION 3.22.1)
project(limbo_native C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)

option(LIMBO_HEADLESS "Build headless variant without SDL GUI dependencies" OFF)
option(LIMBO_BUILD_QEMU_IMG "Link or stage qemu-img helper when built by Meson" ON)
option(LIMBO_BUILD_SDL_EXT "Build compat-SDL2-ext and compat-SDL2-addons against prebuilt SDL2" OFF)

set(SDL2_SRC_DIR "" CACHE PATH "Path to patched SDL2-2.0.8 source directory")
set(SDL2_BUILD_INCLUDE_DIR "" CACHE PATH "Path to generated SDL2 build include directory (SDL_config.h)")
set(SDL2_LIB_PATH "" CACHE FILEPATH "Path to prebuilt libSDL2.so")
set(LIMBO_SHUTDOWN_CAUSE_HOST_SIGNAL "" CACHE STRING "QEMU ShutdownCause enum value for host-signal")
set(LIMBO_SHUTDOWN_CAUSE_GUEST_RESET "" CACHE STRING "QEMU ShutdownCause enum value for guest-reset")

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

if(NOT LIMBO_SHUTDOWN_CAUSE_HOST_SIGNAL STREQUAL "")
    target_compile_definitions(limbo PRIVATE
        LIMBO_SHUTDOWN_CAUSE_HOST_SIGNAL=${LIMBO_SHUTDOWN_CAUSE_HOST_SIGNAL}
    )
endif()

if(NOT LIMBO_SHUTDOWN_CAUSE_GUEST_RESET STREQUAL "")
    target_compile_definitions(limbo PRIVATE
        LIMBO_SHUTDOWN_CAUSE_GUEST_RESET=${LIMBO_SHUTDOWN_CAUSE_GUEST_RESET}
    )
endif()

target_link_libraries(limbo
    compat-limbo
    log
    android
    dl
)

# Link-time hardening
target_link_options(limbo PRIVATE
    -Wl,-z,relro
    -Wl,-z,now
    -Wl,-z,noexecstack
)

if(LIMBO_BUILD_SDL_EXT AND NOT LIMBO_HEADLESS)
    if(NOT SDL2_SRC_DIR OR NOT EXISTS "${SDL2_SRC_DIR}/include/SDL.h")
        message(FATAL_ERROR "LIMBO_BUILD_SDL_EXT=ON requires SDL2_SRC_DIR pointing to SDL2 source tree")
    endif()
    if(NOT SDL2_LIB_PATH OR NOT EXISTS "${SDL2_LIB_PATH}")
        message(FATAL_ERROR "LIMBO_BUILD_SDL_EXT=ON requires SDL2_LIB_PATH pointing to built libSDL2.so")
    endif()

    add_library(SDL2_prebuilt SHARED IMPORTED)
    set_target_properties(SDL2_prebuilt PROPERTIES IMPORTED_LOCATION "${SDL2_LIB_PATH}")

    add_library(compat-SDL2-ext SHARED
        compat/sdl-extensions/SDL_limbomouse.c
        compat/sdl-extensions/SDL_limboscreen.c
    )
    target_include_directories(compat-SDL2-ext PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/compat/sdl-extensions
        ${SDL2_BUILD_INCLUDE_DIR}
        ${SDL2_SRC_DIR}
        ${SDL2_SRC_DIR}/include
        ${SDL2_SRC_DIR}/src
    )
    target_compile_definitions(compat-SDL2-ext PRIVATE __LIMBO__ __ANDROID__)
    target_link_libraries(compat-SDL2-ext
        SDL2_prebuilt
        log
        android
    )
    target_link_options(compat-SDL2-ext PRIVATE
        -Wl,-z,relro
        -Wl,-z,now
        -Wl,-z,noexecstack
    )

    if(DEFINED ANDROID_PLATFORM_LEVEL AND ANDROID_PLATFORM_LEVEL GREATER_EQUAL 26)
        add_library(compat-SDL2-addons SHARED
            compat/sdl-addons/SDL_limboaudio.c
        )
        target_include_directories(compat-SDL2-addons PRIVATE
            ${CMAKE_CURRENT_SOURCE_DIR}/compat/sdl-addons
        )
        target_compile_definitions(compat-SDL2-addons PRIVATE __LIMBO__ __ANDROID__ __ENABLE_AAUDIO__)
        target_link_libraries(compat-SDL2-addons
            aaudio
            log
            m
        )
        target_link_options(compat-SDL2-addons PRIVATE
            -Wl,-z,relro
            -Wl,-z,now
            -Wl,-z,noexecstack
        )
    else()
        message(STATUS "Skipping compat-SDL2-addons (AAudio requires Android API >= 26)")
    endif()
endif()
