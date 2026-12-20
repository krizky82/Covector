cmake_minimum_required(VERSION 3.10)

project(zygisk)

set(CMAKE_CXX_STANDARD 23)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_subdirectory(${VECTOR_ROOT}/native native)

# The HyperOS root companion is a Rust staticlib (../rust) that defines zn_companion_module. The
# HyperOS runtime is arm64-only (zn_modules.txt), so other ABIs build without it.
set(RUST_LIB "")
if (ANDROID_ABI STREQUAL "arm64-v8a")
    set(RUST_TARGET aarch64-linux-android)
    set(RUST_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../rust)
    set(RUST_OUT ${CMAKE_BINARY_DIR}/rust-target)
    set(RUST_LIB ${RUST_OUT}/${RUST_TARGET}/release/libvector_hyos_companion.a)
    # Offline is the default only when the pinned libc crate is already cached. A clean host would
    # otherwise fail before it could fetch the single dependency; override with -DVECTOR_CARGO_OFFLINE=ON|OFF.
    set(_cargo_home "$ENV{CARGO_HOME}")
    if (NOT _cargo_home)
        set(_cargo_home "$ENV{HOME}/.cargo")
    endif ()
    file(GLOB _cached_libc "${_cargo_home}/registry/src/*/libc-*")
    if (_cached_libc)
        set(_offline_default ON)
    else ()
        set(_offline_default OFF)
    endif ()
    option(VECTOR_CARGO_OFFLINE "Pass --offline to cargo" ${_offline_default})
    set(CARGO_FLAGS --locked --release --target ${RUST_TARGET} --target-dir ${RUST_OUT})
    if (VECTOR_CARGO_OFFLINE)
        list(APPEND CARGO_FLAGS --offline)
    endif ()
    file(GLOB RUST_SOURCES CONFIGURE_DEPENDS ${RUST_DIR}/src/*.rs)
    # Termux's default cc is a host GCC and cannot link the Android target (and has no liblog).
    # Use the NDK clang that AGP already selected for this build, matching minSdk 27.
    set(CARGO_LINKER "${RUST_DIR}/aarch64-clang")
    add_custom_command(OUTPUT ${RUST_LIB}
            COMMAND ${CMAKE_COMMAND} -E env
                    CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=${CARGO_LINKER}
                    CARGO_LINKER_CLANG=${CMAKE_C_COMPILER}
                    cargo build ${CARGO_FLAGS}
            WORKING_DIRECTORY ${RUST_DIR}
            DEPENDS ${RUST_DIR}/Cargo.toml ${RUST_DIR}/Cargo.lock ${RUST_SOURCES}
            COMMENT "cargo build (${RUST_TARGET})" VERBATIM)
    add_custom_target(hyos_companion_rust DEPENDS ${RUST_LIB})
endif ()

add_library(${PROJECT_NAME} SHARED module.cpp ipc_bridge.cpp hyos/zn_entry.cpp hyos/protocol.cpp
        hyos/loader.cpp hyos/native_host.cpp)
if (RUST_LIB)
    add_dependencies(${PROJECT_NAME} hyos_companion_rust)
endif ()
target_include_directories(${PROJECT_NAME} PUBLIC include)

target_link_libraries(${PROJECT_NAME} native log)
# Nothing references zn_companion_module from C++: ZN finds it with dlsym. Forcing that one symbol
# with -u pulls its object (and only its transitive dependencies) out of the Rust archive; with
# section GC the unused std/gimli/demangling members no longer inflate libzygisk.so. Whole-archive
# had been keeping all ~469 archive members alive.
if (RUST_LIB)
    target_link_libraries(${PROJECT_NAME} -Wl,-u,zn_companion_module -Wl,--gc-sections ${RUST_LIB})
endif ()

if (DEFINED DEBUG_SYMBOLS_PATH)
    message(STATUS "Debug symbols will be placed at ${DEBUG_SYMBOLS_PATH}")
    add_custom_command(TARGET ${PROJECT_NAME} POST_BUILD
            COMMAND ${CMAKE_COMMAND} -E make_directory ${DEBUG_SYMBOLS_PATH}/${ANDROID_ABI}
            COMMAND ${CMAKE_OBJCOPY} --only-keep-debug $<TARGET_FILE:${PROJECT_NAME}>
            ${DEBUG_SYMBOLS_PATH}/${ANDROID_ABI}/${PROJECT_NAME}.debug
            COMMAND ${CMAKE_STRIP} --strip-all $<TARGET_FILE:${PROJECT_NAME}>
            COMMAND ${CMAKE_OBJCOPY} --add-gnu-debuglink ${DEBUG_SYMBOLS_PATH}/${ANDROID_ABI}/${PROJECT_NAME}.debug
            $<TARGET_FILE:${PROJECT_NAME}>)
endif()
