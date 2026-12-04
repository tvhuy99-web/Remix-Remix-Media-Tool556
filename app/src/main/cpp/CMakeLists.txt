cmake_minimum_required(VERSION 3.22.1)
project(mediatool_spatial LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

include(FetchContent)

set(LIBTYPE STATIC CACHE STRING "" FORCE)
set(ALSOFT_UTILS OFF CACHE BOOL "" FORCE)
set(ALSOFT_EXAMPLES OFF CACHE BOOL "" FORCE)
set(ALSOFT_TESTS OFF CACHE BOOL "" FORCE)
set(ALSOFT_INSTALL OFF CACHE BOOL "" FORCE)
set(ALSOFT_INSTALL_CONFIG OFF CACHE BOOL "" FORCE)
set(ALSOFT_INSTALL_HRTF_DATA OFF CACHE BOOL "" FORCE)
set(ALSOFT_INSTALL_AMBDEC_PRESETS OFF CACHE BOOL "" FORCE)
set(ALSOFT_INSTALL_EXAMPLES OFF CACHE BOOL "" FORCE)
set(ALSOFT_INSTALL_UTILS OFF CACHE BOOL "" FORCE)
set(ALSOFT_BACKEND_OPENSL OFF CACHE BOOL "" FORCE)
set(ALSOFT_BACKEND_OBOE OFF CACHE BOOL "" FORCE)
set(ALSOFT_BACKEND_WAVE OFF CACHE BOOL "" FORCE)
set(ALSOFT_EMBED_HRTF_DATA ON CACHE BOOL "" FORCE)
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(ALSOFT_REQUIRE_NEON ON CACHE BOOL "" FORCE)
endif()

FetchContent_Declare(
    openal_soft
    URL https://github.com/kcat/openal-soft/archive/refs/tags/1.23.1.tar.gz
)
FetchContent_MakeAvailable(openal_soft)

add_library(phonon SHARED IMPORTED)
set_target_properties(
    phonon
    PROPERTIES
    IMPORTED_LOCATION "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libphonon.so"
)

add_library(
    mediatool_spatial
    SHARED
    spatial_audio_jni.cpp
    realtime_spatial_jni.cpp
    multi_object_spatial_jni.cpp
)

target_compile_definitions(
    mediatool_spatial
    PRIVATE
    AL_ALEXT_PROTOTYPES
    AL_LIBTYPE_STATIC
)

target_include_directories(
    mediatool_spatial
    PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/third_party/steam_audio/include"
    "${openal_soft_SOURCE_DIR}/include"
)

target_compile_options(
    mediatool_spatial
    PRIVATE
    -Wall
    -Wextra
    -Werror=return-type
    -fno-exceptions
    -fno-rtti
)

target_link_libraries(
    mediatool_spatial
    PRIVATE
    OpenAL
    phonon
    android
    log
)
