cmake_minimum_required(VERSION 3.22.1)
project(pb_sd CXX C)

include(FetchContent)
# stable-diffusion.cpp master-1052-f5df5f8 (2026-11-05) and the ggml fork commit it pins as a
# submodule (GitHub archives omit submodules, so ggml is fetched separately). Both SHA-256 pinned.
FetchContent_Declare(
    sdcpp_ggml
    URL https://github.com/leejet/ggml/archive/135ce1e0e3f2b0693d3de93d4f6b5fa0a1947820.tar.gz
    URL_HASH SHA256=8eb563d3e5b1a5eef6f174ac29e85ba46b27ea25558185c7a8bc1261d92166ac
)
FetchContent_Declare(
    sdcpp
    URL https://github.com/leejet/stable-diffusion.cpp/archive/refs/tags/master-1052-f5df5f8.tar.gz
    URL_HASH SHA256=a6f91408cfa679407f4d34433ecb7d0d50b0e6389b372d8b8836fb229ddd075d
)
FetchContent_GetProperties(sdcpp_ggml)
if(NOT sdcpp_ggml_POPULATED)
    FetchContent_Populate(sdcpp_ggml)
endif()

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(SD_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(SD_BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(SD_WEBP OFF CACHE BOOL "" FORCE)
set(SD_WEBM OFF CACHE BOOL "" FORCE)
set(SD_GGML_SOURCE_DIR "${sdcpp_ggml_SOURCE_DIR}" CACHE PATH "" FORCE)
# Measured on Mali-G72: sd.cpp OpenCL is Adreno-only and Vulkan needs 1.2 → CPU build.
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)

FetchContent_GetProperties(sdcpp)
if(NOT sdcpp_POPULATED)
    FetchContent_Populate(sdcpp)
    add_subdirectory(${sdcpp_SOURCE_DIR} ${sdcpp_BINARY_DIR})
endif()

add_library(pb_sd SHARED sd_jni.cpp)
target_include_directories(pb_sd PRIVATE ${sdcpp_SOURCE_DIR}/include)
target_link_libraries(pb_sd PRIVATE stable-diffusion log android)
# Own private ggml copy: export only JNI symbols so it never clashes with llama.cpp's ggml.
target_compile_options(pb_sd PRIVATE -fvisibility=hidden -O3)
target_link_options(pb_sd PRIVATE -Wl,--exclude-libs,ALL -Wl,--gc-sections)
