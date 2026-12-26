cmake_minimum_required(VERSION 3.22.1)
project(vault_jni LANGUAGES C)

set(CMAKE_C_STANDARD 23)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_C_EXTENSIONS OFF)

add_library(vault_jni SHARED
    vault_jni.c
    vault_bridge.h
)

target_include_directories(vault_jni PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
)

target_compile_options(vault_jni PRIVATE
    -Wall
    -Wextra
    -Werror
)

find_library(log-lib log)

target_link_libraries(vault_jni PRIVATE
    ${log-lib}
    dl
)
