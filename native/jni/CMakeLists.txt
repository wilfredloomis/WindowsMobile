cmake_minimum_required(VERSION 3.22.1)
project(lumiax_native LANGUAGES CXX)

# The engine is shared with the host test build; its tests are never built for Android.
set(LUMIAX_BUILD_TESTS OFF)
add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/../cpp-engine ${CMAKE_CURRENT_BINARY_DIR}/cpp-engine)

add_library(lumiax_native SHARED src/main/cpp/pe_jni.cpp src/main/cpp/exec_probe.cpp)
target_link_libraries(lumiax_native PRIVATE lumiax_engine)
target_compile_features(lumiax_native PRIVATE cxx_std_17)
target_compile_options(lumiax_native PRIVATE -Wall -Wextra -Werror)
