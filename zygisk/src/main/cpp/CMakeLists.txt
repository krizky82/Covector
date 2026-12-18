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
    # -DVECTOR_CARGO_OFFLINE=OFF lets cargo fetch the libc crate (default: use the cargo cache).
    option(VECTOR_CARGO_OFFLINE "Pass --offline to cargo" ON)
    set(CARGO_FLAGS --locked --release --target ${RUST_TARGET} --target-dir ${RUST_OUT})
    if (VECTOR_CARGO_OFFLINE)
        list(APPEND CARGO_FLAGS --offline)
    endif ()
    file(GLOB RUST_SOURCES CONFIGURE_DEPENDS ${RUST_DIR}/src/*.rs)
    add_custom_command(OUTPUT ${RUST_LIB}
            COMMAND cargo build ${CARGO_FLAGS}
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
# Whole archive: nothing references zn_companion_module, the provider finds it with dlsym.
if (RUST_LIB)
    target_link_libraries(${PROJECT_NAME} -Wl,--whole-archive ${RUST_LIB} -Wl,--no-whole-archive)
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
