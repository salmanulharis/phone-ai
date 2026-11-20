cmake_minimum_required(VERSION 3.22.1)
project(pb_llama CXX C)

include(FetchContent)
# Pinned release b12138 (2026-11-05), verified by SHA-256 of the source archive.
FetchContent_Declare(
    llama
    URL https://github.com/ggml-org/llama.cpp/archive/refs/tags/b12138.tar.gz
    URL_HASH SHA256=a766c9ae851b9b6c63461748608b3ff741f5f98b5e04d5d2537e6d71d0bddfe2
)

# Embed as static libs; only the pieces we need (llama + ggml-cpu + mtmd).
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_MTMD ON CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
set(LLAMA_SUBPROCESS OFF CACHE BOOL "" FORCE)
set(MTMD_VIDEO OFF CACHE BOOL "" FORCE)
# docs/android.md: portable CPU build. GGML_NATIVE would target the build host.
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
# OpenCL (Adreno) needs the Khronos ICD loader + headers built against the NDK; off by default.
set(GGML_OPENCL ${PB_LLAMA_OPENCL} CACHE BOOL "" FORCE)

FetchContent_MakeAvailable(llama)

add_library(pb_llama SHARED llama_jni.cpp)
target_include_directories(pb_llama PRIVATE ${llama_SOURCE_DIR}/tools/mtmd)
target_link_libraries(pb_llama PRIVATE llama mtmd log android)
# Export only JNI entry points so the statically linked ggml cannot clash with other native libs.
target_compile_options(pb_llama PRIVATE -fvisibility=hidden -O3)
target_link_options(pb_llama PRIVATE -Wl,--exclude-libs,ALL -Wl,--gc-sections)
