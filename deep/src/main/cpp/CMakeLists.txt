# =============================================================================
# CMakeLists.txt — smile-torch Hourglass C API
#
# Builds a shared library (smile_torch) that exposes a stable C ABI over
# libtorch.  The Java/JNI layer (or any other caller) links only against
# this library and is therefore insulated from libtorch's C++ ABI.
#
# Usage (out-of-source build):
#
#   cmake -S deep/src/main/cpp \
#         -B build/cpp \
#         -DCMAKE_BUILD_TYPE=Release \
#         [-DLIBTORCH_ROOT=<path/to/libtorch>] \
#         [-DCMAKE_INSTALL_PREFIX=<install-dir>]
#   cmake --build build/cpp --config Release -j$(nproc)
#   cmake --install build/cpp
#
# The default LIBTORCH_ROOT is ${PROJECT_SOURCE_DIR}/../../../libtorch
# which resolves to deep/libtorch when the source directory is
# deep/src/main/cpp (i.e. the standard smile project layout).
# =============================================================================

cmake_minimum_required(VERSION 3.22)

project(smile_torch
    VERSION 3.1.0
    DESCRIPTION "Hourglass C API over libtorch for the SMILE deep-learning module"
    LANGUAGES CXX C)

# --------------------------------------------------------------------------
# C++ standard — libtorch 2.13+ requires C++20; keep parity with libtorch
# --------------------------------------------------------------------------
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# --------------------------------------------------------------------------
# Default build type
# --------------------------------------------------------------------------
if(NOT CMAKE_BUILD_TYPE AND NOT CMAKE_CONFIGURATION_TYPES)
    message(STATUS "No build type set; defaulting to Release")
    set(CMAKE_BUILD_TYPE Release CACHE STRING "Build type" FORCE)
endif()

# --------------------------------------------------------------------------
# Locate libtorch
# --------------------------------------------------------------------------
# Allow the user to point to a custom libtorch installation.
# Fall back to the bundled copy in deep/libtorch.
if(NOT LIBTORCH_ROOT)
    # ${CMAKE_CURRENT_SOURCE_DIR} == deep/src/main/cpp
    set(LIBTORCH_ROOT
        "${CMAKE_CURRENT_SOURCE_DIR}/../../../../libtorch"
        CACHE PATH "Root directory of the libtorch installation")
endif()

set(CMAKE_MACOSX_RPATH ON)
set(CMAKE_INSTALL_RPATH "@loader_path/;@loader_path/../libtorch")

# Resolve relative paths so find_package can locate TorchConfig.cmake.
get_filename_component(LIBTORCH_ROOT "${LIBTORCH_ROOT}" ABSOLUTE)
message(STATUS "LIBTORCH_ROOT = ${LIBTORCH_ROOT}")

list(APPEND CMAKE_PREFIX_PATH "${LIBTORCH_ROOT}/share/cmake/Torch")

# Minimum supported GPU is Ampere sm_80 (A100). Also emit Hopper (90) and
# Blackwell (100) for H100 / B200 (native FP4). Pin Torchs NVCC arch list
# BEFORE find_package(Torch) or cuda.cmake may inject -gencode arch=compute_50.
# Override with -DTORCH_CUDA_ARCH_LIST=... or ENV TORCH_CUDA_ARCH_LIST.
if(DEFINED ENV{TORCH_CUDA_ARCH_LIST} AND NOT DEFINED TORCH_CUDA_ARCH_LIST)
    set(TORCH_CUDA_ARCH_LIST "$ENV{TORCH_CUDA_ARCH_LIST}" CACHE STRING
        "CUDA arches for LibTorch / smile_torch (min sm_80)")
elseif(NOT DEFINED TORCH_CUDA_ARCH_LIST OR TORCH_CUDA_ARCH_LIST STREQUAL "")
    set(TORCH_CUDA_ARCH_LIST "8.0;9.0;10.0" CACHE STRING
        "CUDA arches for LibTorch / smile_torch (sm_80+; includes Blackwell FP4)")
endif()
message(STATUS "TORCH_CUDA_ARCH_LIST = ${TORCH_CUDA_ARCH_LIST}")

# LibTorch's cuda.cmake has three known-benign consumer warnings:
#  1) nvrtc shorthash — uses Python::Interpreter incorrectly; pre-seed the hash
#  2) CMAKE_CUDA_ARCHITECTURES — Torch enables CUDA then always warns; we use
#     TORCH_CUDA_ARCH_LIST + per-target CUDA_ARCHITECTURES instead
#  3) kineto — profiler lib not shipped in the libtorch zip (inference OK)
#
# Precompute CUDA_NVRTC_SHORTHASH so Torch skips its broken execute_process.
if(NOT CUDA_NVRTC_SHORTHASH)
    set(_smile_nvrtc_lib "")
    foreach(_cand
            "$ENV{CUDA_HOME}/lib64/libnvrtc.so"
            "$ENV{CUDA_PATH}/lib64/libnvrtc.so"
            "/usr/local/cuda/lib64/libnvrtc.so"
            "/usr/local/cuda/targets/x86_64-linux/lib/libnvrtc.so")
        if(_cand AND EXISTS "${_cand}")
            set(_smile_nvrtc_lib "${_cand}")
            break()
        endif()
    endforeach()
    if(_smile_nvrtc_lib)
        file(SHA256 "${_smile_nvrtc_lib}" _smile_nvrtc_sha)
        string(SUBSTRING "${_smile_nvrtc_sha}" 0 8 CUDA_NVRTC_SHORTHASH)
        set(CUDA_NVRTC_SHORTHASH "${CUDA_NVRTC_SHORTHASH}" CACHE STRING
            "SHA256 prefix of libnvrtc.so (seeded for LibTorch)" FORCE)
        message(STATUS "CUDA_NVRTC_SHORTHASH=${CUDA_NVRTC_SHORTHASH} (${_smile_nvrtc_lib})")
    endif()
endif()

# Torch enables CUDA inside find_package and then warns that CMAKE_CUDA_ARCHITECTURES
# is defined (CMake always defines it after enable_language(CUDA)). Unset is not
# enough; temporarily raise the log level to hide that + missing kineto.
unset(CMAKE_CUDA_ARCHITECTURES CACHE)
unset(CMAKE_CUDA_ARCHITECTURES)
set(_smile_cmake_log_level "${CMAKE_MESSAGE_LOG_LEVEL}")
set(CMAKE_MESSAGE_LOG_LEVEL ERROR)
find_package(Torch REQUIRED)
if(_smile_cmake_log_level)
    set(CMAKE_MESSAGE_LOG_LEVEL "${_smile_cmake_log_level}")
else()
    unset(CMAKE_MESSAGE_LOG_LEVEL)
endif()

message(STATUS "Torch version  : ${Torch_VERSION}")
message(STATUS "Torch libraries: ${TORCH_LIBRARIES}")
message(STATUS "Torch CXX flags: ${TORCH_CXX_FLAGS}")

# Apply flags required by libtorch (e.g. -D_GLIBCXX_USE_CXX11_ABI=1)
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} ${TORCH_CXX_FLAGS}")

# --------------------------------------------------------------------------
# Optional CUDA support
#
# CUDA device introspection (cudaMemGetInfo, emptyCache, …) requires both:
#   1. A CUDA-enabled LibTorch (libc10_cuda), and
#   2. The CUDA Toolkit headers/runtime for compiling against cuda_runtime.h.
#
# Building against a CPU LibTorch, or without CUDAToolkit, produces a CPU-only
# smile_torch where smile_cuda_mem_get_info always fails with a clear error.
# --------------------------------------------------------------------------
option(SMILE_TORCH_USE_CUDA "Enable CUDA device helpers in smile_torch" ON)

find_library(SMILE_C10_CUDA_LIBRARY c10_cuda
    PATHS "${LIBTORCH_ROOT}/lib"
    NO_DEFAULT_PATH)
find_package(CUDAToolkit QUIET)

set(SMILE_TORCH_CUDA_ENABLED OFF)
set(SMILE_TORCH_NCCL_ENABLED OFF)
if(SMILE_TORCH_USE_CUDA AND SMILE_C10_CUDA_LIBRARY AND CUDAToolkit_FOUND)
    set(SMILE_TORCH_CUDA_ENABLED ON)
    message(STATUS "CUDA enabled: toolkit ${CUDAToolkit_VERSION}, c10_cuda=${SMILE_C10_CUDA_LIBRARY}")
    # Restore arches for our .cu sources (Torch may have set this OFF).
    # Minimum sm_80 (A100); also Hopper (90) and Blackwell (100, native FP4).
    set(CMAKE_CUDA_ARCHITECTURES "80;90;100" CACHE STRING
        "NVCC GPU arches (minimum sm_80)" FORCE)
    enable_language(CUDA)
    set(CMAKE_CUDA_STANDARD 20)
    set(CMAKE_CUDA_STANDARD_REQUIRED ON)
    # Torch may still inject -gencode below sm_80; strip those so nvcc succeeds
    # (CUDA 13 rejects sm_50; we require Ampere+).
    foreach(_cuda_flag_var CMAKE_CUDA_FLAGS CMAKE_CUDA_FLAGS_RELEASE
                           CMAKE_CUDA_FLAGS_DEBUG CMAKE_CUDA_FLAGS_RELWITHDEBINFO)
        if(DEFINED ${_cuda_flag_var} AND NOT "${${_cuda_flag_var}}" STREQUAL "")
            set(_f "${${_cuda_flag_var}}")
            string(REGEX REPLACE "[-]gencode[= ]arch=compute_[5-7][0-9]a?,code=[^, ]+" "" _f "${_f}")
            string(REGEX REPLACE "  +" " " _f "${_f}")
            set(${_cuda_flag_var} "${_f}" CACHE STRING "" FORCE)
        endif()
    endforeach()
elseif(SMILE_TORCH_USE_CUDA AND SMILE_C10_CUDA_LIBRARY AND NOT CUDAToolkit_FOUND)
    message(WARNING
        "LibTorch has c10_cuda but CUDAToolkit was not found — "
        "building CPU-only smile_torch. Install the CUDA Toolkit matching "
        "this LibTorch (e.g. CUDA 13.4 for cu134) and reconfigure.")
elseif(SMILE_TORCH_USE_CUDA AND CUDAToolkit_FOUND AND NOT SMILE_C10_CUDA_LIBRARY)
    message(WARNING
        "CUDAToolkit ${CUDAToolkit_VERSION} found but LibTorch has no c10_cuda — "
        "building CPU-only smile_torch. Use a CUDA LibTorch build (e.g. cu134).")
else()
    message(STATUS "CUDA not enabled — building CPU-only smile_torch")
endif()

# Optional NCCL (TP / future PP collectives)
if(SMILE_TORCH_CUDA_ENABLED)
    find_path(NCCL_INCLUDE_DIR nccl.h
        HINTS
            ${CUDAToolkit_INCLUDE_DIRS}
            /usr/include
            /usr/local/include
            /usr/include/x86_64-linux-gnu
        PATH_SUFFIXES nccl)
    # LibTorch ships its own libnccl.so.2 and its lib directory comes first on the runtime library path, so that
    # is the NCCL the process loads: link the same one instead of a system copy it would hide.
    find_library(NCCL_LIBRARY NAMES libnccl.so.2 nccl
        PATHS "${LIBTORCH_ROOT}/lib"
        NO_DEFAULT_PATH)
    find_library(NCCL_LIBRARY NAMES nccl libnccl.so.2
        HINTS
            ${CUDAToolkit_LIBRARY_DIR}
            /usr/lib
            /usr/local/lib
            /usr/lib/x86_64-linux-gnu
            /usr/local/cuda/lib64)
    if(NCCL_INCLUDE_DIR AND NCCL_LIBRARY)
        set(SMILE_TORCH_NCCL_ENABLED ON)
        message(STATUS "NCCL enabled: include=${NCCL_INCLUDE_DIR}, lib=${NCCL_LIBRARY}")
    else()
        message(WARNING "CUDA enabled but NCCL not found — peer-copy TP collectives only")
    endif()
endif()

# --------------------------------------------------------------------------
# smile_torch shared library target
# --------------------------------------------------------------------------
# Optional FlashInfer-compatible paged attention (CUDA builds only).
option(USE_FLASHINFER "Build paged attention backend (CSR / FlashInfer ABI)" ON)
# Marlin FP16×INT4 weight GEMM failover for Ampere/Ada (sm_80–89).
option(USE_MARLIN "Build Marlin INT4 GEMM (Ampere/Ada failover)" ON)

set(SMILE_TORCH_SOURCES smile_torch.cpp smile_flashinfer.cpp smile_marlin.cpp)
if(SMILE_TORCH_CUDA_ENABLED)
    list(APPEND SMILE_TORCH_SOURCES smile_cuda_graph.cpp)
endif()
if(SMILE_TORCH_CUDA_ENABLED)
    list(APPEND SMILE_TORCH_SOURCES smile_gated_delta.cu)
    if(USE_FLASHINFER)
        list(APPEND SMILE_TORCH_SOURCES smile_flashinfer_kernels.cu)
        message(STATUS "FlashInfer-compatible paged attention: ON")
    else()
        message(STATUS "FlashInfer-compatible paged attention: OFF")
    endif()
    if(USE_MARLIN)
        list(APPEND SMILE_TORCH_SOURCES third_party/marlin/marlin_cuda_kernel.cu)
        message(STATUS "Marlin INT4 GEMM (Ampere/Ada failover): ON")
    else()
        message(STATUS "Marlin INT4 GEMM: OFF")
    endif()
endif()

# MXFP8 weight-only Marlin (vLLM generalized Marlin, Apache-2.0) for GPUs without native FP8.
# Compiled as its own object library for sm_80 only (it runs on newer GPUs through the embedded PTX).
option(USE_MARLIN_FP8 "Build MXFP8 Marlin GEMM (FP8 weights, E8M0 scales, bf16 activations)" ON)
set(SMILE_MARLIN_FP8_OBJECTS "")
if(SMILE_TORCH_CUDA_ENABLED AND USE_MARLIN_FP8)
    set(VLLM_MARLIN_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/vllm_marlin")
    add_library(smile_marlin_fp8 OBJECT
        smile_marlin_fp8.cu
        ${VLLM_MARLIN_DIR}/quantization/marlin/gptq_marlin_repack.cu
        ${VLLM_MARLIN_DIR}/quantization/marlin/sm80_kernel_bfloat16_fe4m3fn_bfloat16.cu
        smile_marlin_moe_fp8.cu
        smile_mxfp8_convert.cu
        smile_minimax_ops.cu
        smile_mistral_ops.cu
        smile_deepseek_ops.cu
        smile_glm_ops.cu
        smile_inkling_ops.cu
        ${VLLM_MARLIN_DIR}/moe/marlin_moe_wna16/sm80_kernel_bfloat16_fe4m3fn_bfloat16.cu
        ${VLLM_MARLIN_DIR}/moe/marlin_moe_wna16/sm80_kernel_bfloat16_fe4m3fn_bfloat16_bf16scales.cu
        ${VLLM_MARLIN_DIR}/moe/marlin_moe_wna16/sm80_kernel_bfloat16_fe2m1f_bfloat16.cu)
    target_include_directories(smile_marlin_fp8 PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
        ${VLLM_MARLIN_DIR}
        "${LIBTORCH_ROOT}/include"
        "${LIBTORCH_ROOT}/include/torch/csrc/api/include")
    target_compile_definitions(smile_marlin_fp8 PRIVATE USE_CUDA)
    # The kernel instantiations and the launcher that takes their addresses live in different
    # translation units; CUDA >= 12.8 gives template kernel stubs internal linkage unless told not to.
    target_compile_options(smile_marlin_fp8 PRIVATE
        $<$<COMPILE_LANGUAGE:CUDA>:-static-global-template-stub=false>)
    target_link_libraries(smile_marlin_fp8 PRIVATE ${TORCH_LIBRARIES} CUDA::cudart)
    set_target_properties(smile_marlin_fp8 PROPERTIES
        CUDA_ARCHITECTURES "80"
        CUDA_STANDARD 20
        CUDA_STANDARD_REQUIRED ON
        POSITION_INDEPENDENT_CODE ON)
    list(APPEND SMILE_MARLIN_FP8_OBJECTS $<TARGET_OBJECTS:smile_marlin_fp8>)
    message(STATUS "MXFP8 Marlin GEMM (vLLM generalized Marlin): ON")
else()
    message(STATUS "MXFP8 Marlin GEMM: OFF")
endif()

add_library(smile_torch SHARED ${SMILE_TORCH_SOURCES} ${SMILE_MARLIN_FP8_OBJECTS})

target_include_directories(smile_torch
    # Public: callers only need the C header
    PUBLIC
        $<BUILD_INTERFACE:${CMAKE_CURRENT_SOURCE_DIR}>
        $<INSTALL_INTERFACE:include>
    # Private: the implementation needs libtorch headers
    PRIVATE
        "${LIBTORCH_ROOT}/include"
        "${LIBTORCH_ROOT}/include/torch/csrc/api/include"
)

target_link_libraries(smile_torch PRIVATE ${TORCH_LIBRARIES})

if(SMILE_TORCH_CUDA_ENABLED)
    target_compile_definitions(smile_torch PRIVATE USE_CUDA)
    target_link_libraries(smile_torch PRIVATE CUDA::cudart)
    if(TARGET CUDA::cupti)
        target_link_libraries(smile_torch PRIVATE CUDA::cupti)
    endif()
    if(USE_FLASHINFER)
        target_compile_definitions(smile_torch PRIVATE USE_FLASHINFER)
        target_include_directories(smile_torch PRIVATE
            "${CMAKE_CURRENT_SOURCE_DIR}/third_party/flashinfer/include")
    endif()
    if(USE_MARLIN)
        target_compile_definitions(smile_torch PRIVATE USE_MARLIN)
        target_include_directories(smile_torch PRIVATE
            "${CMAKE_CURRENT_SOURCE_DIR}/third_party/marlin")
        # Marlin targets Ampere/Ada; still compile the translation unit under the
        # global 80;90;100 arch list (kernels are sm_80-oriented).
    endif()
    # Minimum sm_80 (A100); also Hopper (90) and Blackwell (100, native FP4).
    set_target_properties(smile_torch PROPERTIES
        CUDA_SEPARABLE_COMPILATION OFF
        CUDA_ARCHITECTURES "80;90;100"
    )
endif()

if(SMILE_TORCH_NCCL_ENABLED)
    target_compile_definitions(smile_torch PRIVATE USE_NCCL)
    target_include_directories(smile_torch PRIVATE ${NCCL_INCLUDE_DIR})
    target_link_libraries(smile_torch PRIVATE ${NCCL_LIBRARY})
endif()

# Hide all symbols by default; only SMILE_API-annotated functions are exported.
set_target_properties(smile_torch PROPERTIES
    CXX_VISIBILITY_PRESET     hidden
    VISIBILITY_INLINES_HIDDEN ON
    POSITION_INDEPENDENT_CODE ON
)

# On Windows libtorch ships as import-library + DLL; copy the DLLs on MSVC.
if(MSVC)
    # Ensure Release runtime is used (libtorch links against it)
    set_property(TARGET smile_torch PROPERTY
        MSVC_RUNTIME_LIBRARY "MultiThreadedDLL")

    # Copy libtorch & c10 DLLs next to the output library so the loader finds them.
    file(GLOB TORCH_DLLS "${LIBTORCH_ROOT}/lib/*.dll")
    add_custom_command(TARGET smile_torch POST_BUILD
        COMMAND ${CMAKE_COMMAND} -E copy_if_different
            ${TORCH_DLLS}
            $<TARGET_FILE_DIR:smile_torch>
        COMMENT "Copying libtorch DLLs to output directory")
endif()

# --------------------------------------------------------------------------
# Compiler warnings & hardening
# --------------------------------------------------------------------------
if(CMAKE_CXX_COMPILER_ID MATCHES "GNU|Clang|AppleClang")
    # Scope warning flags to CXX only so nvcc does not see them.
    target_compile_options(smile_torch PRIVATE
        $<$<COMPILE_LANGUAGE:CXX>:-Wall>
        $<$<COMPILE_LANGUAGE:CXX>:-Wextra>
        $<$<COMPILE_LANGUAGE:CXX>:-Wpedantic>
        $<$<COMPILE_LANGUAGE:CXX>:-Wno-unused-parameter>
        $<$<COMPILE_LANGUAGE:CXX>:-Wno-deprecated-declarations>
        # Macro-style one-liners (MAKE_TENSOR / BORROW_MODULE) trigger this.
        $<$<COMPILE_LANGUAGE:CXX>:-Wno-misleading-indentation>
    )
    if(CMAKE_CXX_COMPILER_ID STREQUAL "GNU")
        target_compile_options(smile_torch PRIVATE
            $<$<COMPILE_LANGUAGE:CXX>:-Wno-maybe-uninitialized>)
    endif()
    if(CMAKE_BUILD_TYPE STREQUAL "Release")
        target_compile_options(smile_torch PRIVATE
            $<$<COMPILE_LANGUAGE:CXX>:-O3>
            $<$<COMPILE_LANGUAGE:CXX>:-DNDEBUG>)
    endif()
endif()

# --------------------------------------------------------------------------
# Build a small smoke-test executable (only when BUILD_TESTING is ON)
# --------------------------------------------------------------------------
include(CTest)
if(BUILD_TESTING)
    add_executable(smile_torch_test
        test/smile_torch_test.c
    )
    target_include_directories(smile_torch_test PRIVATE
        # The test includes <smile_torch.h> which lives in this directory.
        ${CMAKE_CURRENT_SOURCE_DIR}
    )
    target_link_libraries(smile_torch_test PRIVATE smile_torch)
    add_test(NAME SmileTorchSmokeTest COMMAND smile_torch_test)
endif()

# --------------------------------------------------------------------------
# Install rules
# --------------------------------------------------------------------------
include(GNUInstallDirs)

install(TARGETS smile_torch
    EXPORT  SmileTorchTargets
    RUNTIME DESTINATION ${CMAKE_INSTALL_BINDIR}   # Windows DLL
    LIBRARY DESTINATION ${CMAKE_INSTALL_LIBDIR}   # Unix .so
    ARCHIVE DESTINATION ${CMAKE_INSTALL_LIBDIR}   # Windows .lib / Unix .a
)

install(FILES smile_torch.h
    DESTINATION ${CMAKE_INSTALL_INCLUDEDIR})

install(EXPORT SmileTorchTargets
    FILE        SmileTorchTargets.cmake
    NAMESPACE   smile::
    DESTINATION ${CMAKE_INSTALL_LIBDIR}/cmake/SmileTorch)

# Generate and install a config file so downstream projects can use
# find_package(SmileTorch).
include(CMakePackageConfigHelpers)
configure_package_config_file(
    "${CMAKE_CURRENT_SOURCE_DIR}/cmake/SmileTorchConfig.cmake.in"
    "${CMAKE_CURRENT_BINARY_DIR}/SmileTorchConfig.cmake"
    INSTALL_DESTINATION "${CMAKE_INSTALL_LIBDIR}/cmake/SmileTorch"
)
write_basic_package_version_file(
    "${CMAKE_CURRENT_BINARY_DIR}/SmileTorchConfigVersion.cmake"
    VERSION ${PROJECT_VERSION}
    COMPATIBILITY SameMajorVersion
)
install(FILES
    "${CMAKE_CURRENT_BINARY_DIR}/SmileTorchConfig.cmake"
    "${CMAKE_CURRENT_BINARY_DIR}/SmileTorchConfigVersion.cmake"
    DESTINATION "${CMAKE_INSTALL_LIBDIR}/cmake/SmileTorch")

