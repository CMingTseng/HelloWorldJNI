# JNI native library.
#
# Two ways to configure:
#   1. Via the org.kmp.jni Gradle plugin, which passes
#      -DGRADLE_MANAGED_JNI_INCLUDE_DIR / -DGRADLE_MANAGED_JNI_MD_INCLUDE_DIR
#      pointing at the downloaded target JDK headers (cross-compile safe).
#   2. Standalone:  cmake -S . -B build   (uses JAVA_HOME / FindJNI)
# On Android (AGP externalNativeBuild) jni.h comes from the NDK sysroot,
# so neither is needed.
#
# 3.18 is the oldest CMake bundled with the Android SDK that we target
# (SDK also ships 3.22/3.31); desktop CMake is usually newer.
cmake_minimum_required(VERSION 3.18)

project(JniDllExample LANGUAGES C CXX)

# Overridable from outside, e.g.
#   -DJNI_LIBRARY_NAME=MyLib -DJNI_SOURCES="a.cpp;b.cpp"
# JNI_LIBRARY_NAME is the name used in System.loadLibrary("<name>").
set(JNI_LIBRARY_NAME "HelloWorld" CACHE STRING "JNI library name (System.loadLibrary name)")
if(NOT DEFINED JNI_SOURCES)
    set(JNI_SOURCES HelloWorld.cpp)
endif()

add_library(${JNI_LIBRARY_NAME} SHARED ${JNI_SOURCES})

set_target_properties(${JNI_LIBRARY_NAME} PROPERTIES
    OUTPUT_NAME "${JNI_LIBRARY_NAME}"
    CXX_STANDARD 17
    CXX_STANDARD_REQUIRED ON
    CXX_EXTENSIONS OFF
    POSITION_INDEPENDENT_CODE ON
    # Hide everything except JNIEXPORT symbols (Java_* entry points).
    CXX_VISIBILITY_PRESET hidden
    C_VISIBILITY_PRESET hidden
    VISIBILITY_INLINES_HIDDEN ON
)

if(MSVC)
    target_compile_options(${JNI_LIBRARY_NAME} PRIVATE /W4)
else()
    target_compile_options(${JNI_LIBRARY_NAME} PRIVATE -Wall -Wextra)
endif()

# --- JNI headers -----------------------------------------------------------
if(ANDROID)
    # jni.h is in the NDK sysroot; link the Android system libraries.
    find_library(ANDROID_LOG_LIB log)
    find_library(ANDROID_LIB android)
    target_link_libraries(${JNI_LIBRARY_NAME} PRIVATE ${ANDROID_LOG_LIB} ${ANDROID_LIB})
    message(STATUS "Android build: jni.h from NDK, linking log/android")
elseif(DEFINED GRADLE_MANAGED_JNI_INCLUDE_DIR AND NOT GRADLE_MANAGED_JNI_INCLUDE_DIR STREQUAL "")
    # Gradle plugin supplied the target JDK headers explicitly.
    if(NOT EXISTS "${GRADLE_MANAGED_JNI_INCLUDE_DIR}/jni.h")
        message(FATAL_ERROR
            "jni.h not found in GRADLE_MANAGED_JNI_INCLUDE_DIR: "
            "${GRADLE_MANAGED_JNI_INCLUDE_DIR}/jni.h. Check Gradle parameters.")
    endif()
    target_include_directories(${JNI_LIBRARY_NAME} PRIVATE "${GRADLE_MANAGED_JNI_INCLUDE_DIR}")
    if(DEFINED GRADLE_MANAGED_JNI_MD_INCLUDE_DIR
            AND EXISTS "${GRADLE_MANAGED_JNI_MD_INCLUDE_DIR}/jni_md.h")
        target_include_directories(${JNI_LIBRARY_NAME} PRIVATE "${GRADLE_MANAGED_JNI_MD_INCLUDE_DIR}")
    else()
        message(WARNING
            "jni_md.h not found via GRADLE_MANAGED_JNI_MD_INCLUDE_DIR "
            "('${GRADLE_MANAGED_JNI_MD_INCLUDE_DIR}'); relying on jni.h to locate it.")
    endif()
    message(STATUS "JNI headers (Gradle managed): ${GRADLE_MANAGED_JNI_INCLUDE_DIR}")
else()
    # Standalone build: locate a JDK via JAVA_HOME / PATH.
    find_package(JNI REQUIRED)
    target_include_directories(${JNI_LIBRARY_NAME} PRIVATE ${JNI_INCLUDE_DIRS})
    message(STATUS "JNI headers (FindJNI): ${JNI_INCLUDE_DIRS}")
endif()

# --- Output naming: HelloWorld.dll / libHelloWorld.so / libHelloWorld.dylib
if(WIN32)
    set_target_properties(${JNI_LIBRARY_NAME} PROPERTIES PREFIX "" SUFFIX ".dll")
elseif(APPLE)
    set_target_properties(${JNI_LIBRARY_NAME} PROPERTIES PREFIX "lib" SUFFIX ".dylib")
else() # Linux, Android, other UNIX
    set_target_properties(${JNI_LIBRARY_NAME} PROPERTIES PREFIX "lib" SUFFIX ".so")
endif()

include(GNUInstallDirs)
install(TARGETS ${JNI_LIBRARY_NAME}
    LIBRARY DESTINATION ${CMAKE_INSTALL_LIBDIR}
    RUNTIME DESTINATION ${CMAKE_INSTALL_BINDIR}
    ARCHIVE DESTINATION ${CMAKE_INSTALL_LIBDIR}
)

message(STATUS "JNI library target: ${JNI_LIBRARY_NAME} (${CMAKE_SYSTEM_NAME}/${CMAKE_SYSTEM_PROCESSOR})")
message(STATUS "C++ compiler: ${CMAKE_CXX_COMPILER}")
