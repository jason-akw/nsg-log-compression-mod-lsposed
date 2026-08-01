cmake_minimum_required(VERSION 3.22.1)
project(qtguard LANGUAGES C)

add_library(qtguard SHARED qtguard.c)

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
