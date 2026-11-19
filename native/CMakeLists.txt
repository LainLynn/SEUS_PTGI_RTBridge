cmake_minimum_required(VERSION 3.20)
project(rtbridge CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
# Windows: static C runtime (matches NVIDIA's nvsdk_ngx_s.lib; players need no VC++ redistributable).
set(CMAKE_MSVC_RUNTIME_LIBRARY "MultiThreaded")

set(DLSS_SDK ${CMAKE_CURRENT_SOURCE_DIR}/../third_party/DLSS)

find_package(Vulkan REQUIRED)

# AMD FidelityFX SDK 1.1.4: only the FSR 3.1 frame interpolation + optical flow components and the Vulkan backend.
# Shaders are precompiled into third_party/ffx-shaders by tools/compile_ffx_shaders.sh.
set(FFX_SDK ${CMAKE_CURRENT_SOURCE_DIR}/../third_party/FidelityFX-SDK-1.1.4/sdk)
set(FFX_SHADERS ${CMAKE_CURRENT_SOURCE_DIR}/../third_party/ffx-shaders)
add_library(ffx_fg STATIC
    ${FFX_SDK}/src/shared/ffx_assert.cpp
    ${FFX_SDK}/src/shared/ffx_message.cpp
    ${FFX_SDK}/src/shared/ffx_object_management.cpp
    ${FFX_SDK}/src/shared/ffx_breadcrumbs_list.cpp
    ${FFX_SDK}/src/components/frameinterpolation/ffx_frameinterpolation.cpp
    ${FFX_SDK}/src/components/opticalflow/ffx_opticalflow.cpp
    ${FFX_SDK}/src/backends/shared/ffx_shader_blobs.cpp
    ${FFX_SDK}/src/backends/shared/blob_accessors/ffx_frameinterpolation_shaderblobs.cpp
    ${FFX_SDK}/src/backends/shared/blob_accessors/ffx_opticalflow_shaderblobs.cpp
    ${FFX_SDK}/src/backends/vk/ffx_vk.cpp
    ffx/ffx_stubs.cpp)
target_include_directories(ffx_fg PUBLIC ${FFX_SDK}/include PRIVATE
    ${FFX_SDK}/src/components ${FFX_SDK}/src/shared ${FFX_SDK}/src/backends/shared ${FFX_SHADERS})
target_compile_definitions(ffx_fg PRIVATE FFX_FI FFX_OF)
if(MSVC)
  # The SDK is written for MSVC: no compatibility shims needed.
  target_compile_options(ffx_fg PRIVATE /w)
else()
  target_compile_definitions(ffx_fg PUBLIC FFX_GCC)
  target_compile_options(ffx_fg PRIVATE -include ${CMAKE_CURRENT_SOURCE_DIR}/ffx/ffx_linux_compat.h -w)
endif()
target_link_libraries(ffx_fg PUBLIC Vulkan::Vulkan)

add_library(rtbridge SHARED rtbridge.cpp)
target_include_directories(rtbridge PRIVATE ${DLSS_SDK}/include)
if(WIN32)
  set(NGX_LIB ${DLSS_SDK}/lib/Windows_x86_64/x64/nvsdk_ngx_s.lib)
else()
  set(NGX_LIB ${DLSS_SDK}/lib/Linux_x86_64/libnvsdk_ngx.a)
endif()
target_link_libraries(rtbridge PRIVATE ${NGX_LIB} ffx_fg Vulkan::Vulkan ${CMAKE_DL_LIBS})
if(MSVC)
  target_compile_options(rtbridge PRIVATE /utf-8)
else()
  # --no-undefined: fail at build time rather than at load time inside the game.
  target_link_options(rtbridge PRIVATE -Wl,--no-undefined)
endif()
