cmake_minimum_required(VERSION 3.22.1)
project(veridroid_llama LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(LLAMA_CPP_DIR "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp")

if(EXISTS "${LLAMA_CPP_DIR}/CMakeLists.txt")
    message(STATUS "VeriDroid: building against vendored llama.cpp at ${LLAMA_CPP_DIR}")
    set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
    add_subdirectory("${LLAMA_CPP_DIR}" llama_build EXCLUDE_FROM_ALL)

    add_library(veridroid_llama SHARED veridroid_llama.cpp)
    target_compile_definitions(veridroid_llama PRIVATE VERIDROID_HAS_LLAMA=1)
    target_include_directories(veridroid_llama PRIVATE
        "${LLAMA_CPP_DIR}/include"
        "${LLAMA_CPP_DIR}/ggml/include"
    )
    if(ANDROID)
        target_link_libraries(veridroid_llama PRIVATE llama log android)
    else()
        target_link_libraries(veridroid_llama PRIVATE llama)
    endif()
else()
    message(WARNING "VeriDroid: llama.cpp submodule not found at ${LLAMA_CPP_DIR}. Building stub JNI library for M0 scripted mode.")
    add_library(veridroid_llama SHARED veridroid_llama.cpp)
    target_compile_definitions(veridroid_llama PRIVATE VERIDROID_HAS_LLAMA=0)
    if(ANDROID)
        target_link_libraries(veridroid_llama PRIVATE log android)
    endif()
endif()
