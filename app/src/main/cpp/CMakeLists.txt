cmake_minimum_required(VERSION 3.22.1)
project(whisper_android)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(WHISPER_DIR ${CMAKE_CURRENT_SOURCE_DIR}/whisper.cpp)

if(NOT EXISTS "${WHISPER_DIR}/CMakeLists.txt")
    message(FATAL_ERROR "whisper.cpp sources not found at ${WHISPER_DIR}. Run ./setup.sh first.")
endif()

# GGML's CMake auto-probe runs try_compile with host flags on NDK cross-builds and
# errors out ("Failed to get ARM features") leaving us with a scalar fallback —
# which is ~10x slower. Skip the probe and target ARMv8.2-A+dotprod+fp16 via
# GGML_CPU_ARM_ARCH (safe for Helio G96 Cortex-A76/A55 as well as newer SoCs)
# without leaking -march globally into KleidiAI's per-file SME/I8MM kernels.
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16" CACHE STRING "" FORCE)
add_compile_definitions(GGML_USE_CPU)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(GGML_CPU_KLEIDIAI ON CACHE BOOL "" FORCE)
    if(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/kleidiai/CMakeLists.txt")
        set(FETCHCONTENT_SOURCE_DIR_KLEIDIAI "${CMAKE_CURRENT_SOURCE_DIR}/kleidiai" CACHE PATH "" FORCE)
    endif()
endif()
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)

add_subdirectory(${WHISPER_DIR} ${CMAKE_BINARY_DIR}/whisper.cpp EXCLUDE_FROM_ALL)

# Suppress third-party -Wdouble-promotion warnings inside Arm KleidiAI FP16 kernels
if(TARGET kleidiai)
    target_compile_options(kleidiai PRIVATE -Wno-double-promotion)
endif()

add_library(whisper_jni SHARED whisper_jni.cpp)

target_include_directories(whisper_jni PRIVATE
    ${WHISPER_DIR}/include
    ${WHISPER_DIR}/ggml/include
)

target_link_libraries(whisper_jni
    whisper
    log
    android
)

target_compile_options(whisper_jni PRIVATE
    -O3
    -march=armv8.2-a+dotprod+fp16
    -fvisibility=hidden
    -ffunction-sections
    -fdata-sections
)

target_link_options(whisper_jni PRIVATE
    -Wl,--gc-sections
    -Wl,--exclude-libs,ALL
    -Wl,-O1
)
