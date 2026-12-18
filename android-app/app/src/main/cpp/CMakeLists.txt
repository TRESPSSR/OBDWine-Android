cmake_minimum_required(VERSION 3.22.1)
project("vagwine_pty" C)

add_library(vagwine_pty SHARED vagwine_pty.c vagwine_x11_bg.c vagwine_x11_zorder.c)
target_compile_options(vagwine_pty PRIVATE -Wall -Wextra -Werror=implicit-function-declaration)
target_link_options(vagwine_pty PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")

find_library(log-lib log)
target_link_libraries(vagwine_pty ${log-lib})
