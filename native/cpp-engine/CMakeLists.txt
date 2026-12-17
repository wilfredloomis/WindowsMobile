# LumiaX C++ engine. Built by native/jni for Android and standalone for host tests.
cmake_minimum_required(VERSION 3.22.1)
project(lumiax_cpp_engine LANGUAGES CXX)

option(LUMIAX_BUILD_TESTS "Build the host unit tests" ON)

add_library(lumiax_engine STATIC src/pe/pe_scanner.cpp src/pe/assembly_metadata.cpp)
target_include_directories(lumiax_engine PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/include)
target_compile_features(lumiax_engine PUBLIC cxx_std_17)
target_compile_options(lumiax_engine PRIVATE -Wall -Wextra -Werror)

if(LUMIAX_BUILD_TESTS)
    enable_testing()
    add_subdirectory(tests)
endif()
