cmake_minimum_required(VERSION 3.22.1)
project(quicktest_log_compression LANGUAGES C CXX)

add_library(qtguard SHARED qtguard.c)

add_library(rapidgzip_jni SHARED rapidgzip_jni.cpp)

target_include_directories(
        rapidgzip_jni
        PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/rapidgzip/src)

target_compile_features(rapidgzip_jni PRIVATE cxx_std_17)

target_compile_options(
        rapidgzip_jni
        PRIVATE
        -O3
        -fvisibility=hidden
        -fvisibility-inlines-hidden
        -ffunction-sections
        -fdata-sections)

target_link_libraries(rapidgzip_jni PRIVATE z)

target_link_options(
        rapidgzip_jni
        PRIVATE
        -Wl,--gc-sections
        -Wl,-z,max-page-size=16384)

target_compile_options(
        qtguard
        PRIVATE
        -Os
        -fvisibility=hidden
        -ffunction-sections
        -fdata-sections)

target_link_options(
        qtguard
        PRIVATE
        -Wl,--gc-sections
        -Wl,-z,max-page-size=16384)
