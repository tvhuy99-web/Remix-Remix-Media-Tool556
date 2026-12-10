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

# Oboe 1.9.3, pinned to the release commit. Link statically into the existing JNI library.
set(_saved_build_shared_libs "${BUILD_SHARED_LIBS}")
set(BUILD_SHARED_LIBS OFF)
FetchContent_Declare(oboe URL https://github.com/google/oboe/archive/b15f5e39c01a7ada306d959e5129620b145fb8b4.tar.gz)
FetchContent_MakeAvailable(oboe)
set(BUILD_SHARED_LIBS "${_saved_build_shared_libs}")
unset(_saved_build_shared_libs)

add_library(
    pffft
    STATIC
    third_party/pffft/src/pffft.c
    third_party/pffft/src/pffft_common.c
)
target_include_directories(
    pffft
    PUBLIC
    "${CMAKE_CURRENT_SOURCE_DIR}/third_party/pffft/include/pffft"
    PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/third_party/pffft/src"
)
target_compile_definitions(
    pffft
    PRIVATE
    PFFFT_COMMON_NO_DOUBLE
)
target_compile_options(
    pffft
    PRIVATE
    -O3
)

add_library(phonon SHARED IMPORTED)
set_target_properties(
    phonon
    PROPERTIES
    IMPORTED_LOCATION "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libphonon.so"
)

add_library(
    mediatool_spatial
    SHARED
    realtime_spatial_jni.cpp
    multi_object_spatial_jni.cpp
    steam_audio_environment_jni.cpp
    sofa_validation_jni.cpp
    hrtf_trial_jni.cpp
    environment_oboe_output_jni.cpp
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
    "${openal_soft_SOURCE_DIR}/include"
    "${CMAKE_CURRENT_SOURCE_DIR}/third_party/steam_audio/include"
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

# Catch BRIR allocation failures at admission, not in the audio callback.
set_source_files_properties(realtime_spatial_jni.cpp steam_audio_environment_jni.cpp PROPERTIES COMPILE_OPTIONS "-fexceptions")

target_link_libraries(
    mediatool_spatial
    PRIVATE
    OpenAL
    pffft
    phonon
    oboe
    dl
    android
    log
)

# Independent audio analyzer; existing spatial targets are unchanged.
add_subdirectory(audio_analysis)
