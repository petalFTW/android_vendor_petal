# Builds only the unencrypted stub. The pipeline (petalhdr) is built and
# encrypted separately by the build script and shipped as an asset.
cmake_minimum_required(VERSION 3.18)
project(petalcam)
add_library(petalcam SHARED petaljni.cpp)
if(PETAL_DIRECT)
    target_sources(petalcam PRIVATE petalhdr.cpp)
    target_compile_definitions(petalcam PRIVATE PETAL_DIRECT=1)
endif()
target_compile_options(petalcam PRIVATE -O2 -fvisibility=hidden -ffunction-sections -fdata-sections)
target_link_options(petalcam PRIVATE -Wl,--gc-sections -Wl,-z,max-page-size=16384)
target_link_libraries(petalcam log android)
