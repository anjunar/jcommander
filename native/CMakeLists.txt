cmake_minimum_required(VERSION 3.21)
project(jcommander_native LANGUAGES CXX)

if(NOT CMAKE_CONFIGURATION_TYPES AND NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Release CACHE STRING "Build type" FORCE)
endif()

if(NOT WIN32 OR NOT CMAKE_SIZEOF_VOID_P EQUAL 8 OR
   NOT CMAKE_SYSTEM_PROCESSOR MATCHES "^(AMD64|amd64|x86_64|X86_64)$")
    message(FATAL_ERROR "The native library currently targets Windows x64.")
endif()

add_library(jcommander_native SHARED src/windows/volumes.cpp src/windows/watch.cpp src/windows/fileops.cpp)
target_include_directories(jcommander_native PUBLIC include)
target_compile_features(jcommander_native PRIVATE cxx_std_20)
target_compile_definitions(jcommander_native PRIVATE JCN_BUILD UNICODE _UNICODE WIN32_LEAN_AND_MEAN NOMINMAX _WIN32_WINNT=0x0602)
set_target_properties(jcommander_native PROPERTIES PREFIX "")

if(MSVC)
    target_compile_options(jcommander_native PRIVATE /W4 /permissive-)
    set_property(TARGET jcommander_native PROPERTY MSVC_RUNTIME_LIBRARY "MultiThreaded$<$<CONFIG:Debug>:Debug>")
else()
    target_compile_options(jcommander_native PRIVATE -Wall -Wextra -Wpedantic)
    target_link_options(jcommander_native PRIVATE -static-libgcc -static-libstdc++)
endif()

install(TARGETS jcommander_native RUNTIME DESTINATION .)
