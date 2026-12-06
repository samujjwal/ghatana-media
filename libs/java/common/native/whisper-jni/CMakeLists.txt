cmake_minimum_required(VERSION 3.16)
project(media_whisper_native_runtime LANGUAGES C CXX)

if(NOT WHISPER_CPP_ROOT OR NOT EXISTS "${WHISPER_CPP_ROOT}/CMakeLists.txt")
    message(FATAL_ERROR "WHISPER_CPP_ROOT must name an existing whisper.cpp checkout")
endif()

# Keep every shared object in one relocatable package directory. Upstream sees
# this wrapper as the top-level project, so configure-time source edits that it
# performs only for standalone builds are not applied to the pinned checkout.
set(CMAKE_LIBRARY_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/bin")
set(CMAKE_RUNTIME_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/bin")
set(CMAKE_ARCHIVE_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/lib")
set(CMAKE_BUILD_RPATH "$ORIGIN")
set(CMAKE_INSTALL_RPATH "$ORIGIN")
set(CMAKE_BUILD_RPATH_USE_ORIGIN ON)
set(CMAKE_BUILD_WITH_INSTALL_RPATH ON)

set(BUILD_SHARED_LIBS ON CACHE BOOL "Build relocatable shared whisper runtime" FORCE)
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_IS_DEV OFF CACHE BOOL "Use the pinned release runtime version" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "Build for the generic host ABI" FORCE)

add_subdirectory("${WHISPER_CPP_ROOT}" whisper-cpp)
