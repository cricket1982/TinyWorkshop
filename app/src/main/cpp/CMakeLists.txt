cmake_minimum_required(VERSION 3.22.1)
project(tinyworkshop LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Mutable Instruments Plaits + stmlib (MIT), used by the Macro Osc module
file(GLOB_RECURSE MI_SOURCES CONFIGURE_DEPENDS ${CMAKE_CURRENT_SOURCE_DIR}/third_party/mi/*.cc)

# Airwindows effects (MIT) + the small host that runs them
include(third_party/airwindows/airwindows.cmake)
add_library(airwindows STATIC ${AIRWINDOWS_SOURCES} awfx/awfx.cpp)
target_compile_options(airwindows PRIVATE -O2 -w)
target_compile_definitions(airwindows PRIVATE _USE_MATH_DEFINES)
target_include_directories(airwindows PUBLIC ${CMAKE_CURRENT_SOURCE_DIR})

add_library(tinyworkshop SHARED native-lib.cpp engine.cpp modules.cpp plaits_module.cpp ${MI_SOURCES})
target_include_directories(tinyworkshop PRIVATE ${CMAKE_CURRENT_SOURCE_DIR} ${CMAKE_CURRENT_SOURCE_DIR}/third_party/mi)
# TEST selects stmlib's portable code paths instead of Cortex-M4 assembly
target_compile_definitions(tinyworkshop PRIVATE TEST)
target_compile_options(tinyworkshop PRIVATE -O3 -ffast-math -fno-finite-math-only -Wall)
set_source_files_properties(${MI_SOURCES} PROPERTIES COMPILE_OPTIONS "-w")
target_link_libraries(tinyworkshop airwindows aaudio log)
