cmake_minimum_required(VERSION 3.22.1)
project("projectm-bridge")

# Pre-built libprojectM-4.so
add_library(projectM-4 SHARED IMPORTED)
set_target_properties(projectM-4 PROPERTIES
    IMPORTED_LOCATION ${CMAKE_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libprojectM-4.so
)

# Pre-built libprojectM-4-playlist.so
add_library(projectM-4-playlist SHARED IMPORTED)
set_target_properties(projectM-4-playlist PROPERTIES
    IMPORTED_LOCATION ${CMAKE_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libprojectM-4-playlist.so
)

# Our JNI bridge
add_library(projectm-bridge SHARED projectm_jni.cpp)

target_include_directories(projectm-bridge PRIVATE
    ${CMAKE_SOURCE_DIR}/include
)

target_link_libraries(projectm-bridge
    projectM-4
    projectM-4-playlist
    log
    android
    GLESv3
    EGL
)
