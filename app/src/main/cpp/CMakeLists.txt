cmake_minimum_required(VERSION 3.22.1)
project(tinyworkshop LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(tinyworkshop SHARED native-lib.cpp engine.cpp modules.cpp)
target_compile_options(tinyworkshop PRIVATE -O3 -ffast-math -fno-finite-math-only -Wall)
target_link_libraries(tinyworkshop aaudio log)
