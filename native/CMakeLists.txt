cmake_minimum_required(VERSION 3.28)
project(ksu_adaptive_icon LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 23)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
add_compile_options($<$<COMPILE_LANGUAGE:CXX>:-fno-exceptions> $<$<COMPILE_LANGUAGE:CXX>:-fno-rtti>)

set(PROJ_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/..")
set(THIRD_PARTY "${PROJ_ROOT}/third_party")
include_directories("${CMAKE_CURRENT_SOURCE_DIR}/src")

# 1. Provide cxx::cxx imported target from org.lsposed.libcxx prefab for LSPlant C++23 modules
set(LIBCXX_PREFAB "${THIRD_PARTY}/libcxx/prefab/modules/cxx")
add_library(cxx::cxx STATIC IMPORTED GLOBAL)
set_target_properties(cxx::cxx PROPERTIES
    IMPORTED_LOCATION "${LIBCXX_PREFAB}/libs/android.${ANDROID_ABI}/libcxx.a"
    INTERFACE_INCLUDE_DIRECTORIES "${LIBCXX_PREFAB}/include"
)

# Check if libcxx prefab has module files or cmake config
file(GLOB LIBCXX_EXTRA_LIBS "${LIBCXX_PREFAB}/libs/android.${ANDROID_ABI}/*.a")
list(REMOVE_ITEM LIBCXX_EXTRA_LIBS "${LIBCXX_PREFAB}/libs/android.${ANDROID_ABI}/libcxx.a")
if (LIBCXX_EXTRA_LIBS)
    set_target_properties(cxx::cxx PROPERTIES INTERFACE_LINK_LIBRARIES "${LIBCXX_EXTRA_LIBS}")
endif()

# Provide a dummy cxxConfig.cmake in build dir so LSPlant's find_package(cxx REQUIRED CONFIG) succeeds
file(WRITE "${CMAKE_BINARY_DIR}/cxxConfig.cmake" "# Provided by parent CMakeLists\n")
set(cxx_DIR "${CMAKE_BINARY_DIR}" CACHE PATH "" FORCE)

# 2. Build LSPlant static library (supports Android 5-17 / API 21-37)
set(LSPLANT_BUILD_SHARED OFF CACHE BOOL "" FORCE)
set(LSPLANT_STANDALONE ON CACHE BOOL "" FORCE)
add_subdirectory("${THIRD_PARTY}/LSPlant/lsplant/src/main/jni" "${CMAKE_BINARY_DIR}/lsplant")

# 3. Build xDL static library directly from LSPlant's xDL submodule + xdl_dsym_prefix helper
# Note: test/src/main/jni/xdl.c #includes xdl/src/main/cpp/xdl.c directly, so exclude the original xdl.c
set(XDL_DIR "${THIRD_PARTY}/LSPlant/test/src/main/jni/external/xDL/xdl/src/main/cpp")
file(GLOB XDL_SOURCES "${XDL_DIR}/*.c")
list(REMOVE_ITEM XDL_SOURCES "${XDL_DIR}/xdl.c")
list(APPEND XDL_SOURCES "${THIRD_PARTY}/LSPlant/test/src/main/jni/xdl.c")
add_library(xdl_static STATIC ${XDL_SOURCES})
target_include_directories(xdl_static PUBLIC
    "${THIRD_PARTY}/LSPlant/test/src/main/jni"
    "${XDL_DIR}/include"
    "${XDL_DIR}"
)
target_compile_options(xdl_static PRIVATE -fPIC -O2)

# 4. Import Dobby static library
set(DOBBY_PREFAB "${THIRD_PARTY}/dobby/prefab/modules/dobby")
add_library(dobby_static STATIC IMPORTED)
set_target_properties(dobby_static PROPERTIES
    IMPORTED_LOCATION "${DOBBY_PREFAB}/libs/android.${ANDROID_ABI}/libdobby.a"
    INTERFACE_INCLUDE_DIRECTORIES "${DOBBY_PREFAB}/include"
)

# 5. Build Zygisk module shared library
add_library(zygisk_iconfix SHARED
    src/main.cpp
)
set_target_properties(zygisk_iconfix PROPERTIES
    CXX_SCAN_FOR_MODULES ON
    OUTPUT_NAME "zygisk_iconfix"
)
target_include_directories(zygisk_iconfix PRIVATE
    src
    "${THIRD_PARTY}/LSPlant/lsplant/src/main/jni/include"
    "${DOBBY_PREFAB}/include"
)
target_compile_options(zygisk_iconfix PRIVATE
    -O2
    -fvisibility=hidden
    -fvisibility-inlines-hidden
)
target_link_options(zygisk_iconfix PRIVATE
    -Wl,-z,max-page-size=16384
    -Wl,--gc-sections
    -Wl,--exclude-libs,ALL
)
target_link_libraries(zygisk_iconfix PRIVATE
    lsplant_static
    dobby_static
    xdl_static
    log
)
