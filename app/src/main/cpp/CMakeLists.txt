cmake_minimum_required(VERSION 3.4.1)

# ★ NDK 27 默认 -std=c11 太严格，原 AirplayServer 源码多处缺 string.h/stdlib.h 声明
# -std=gnu99 放宽到 C99 + GNU 扩展 + 4 个常见 warning 降为 warning 不当 error
if(ANDROID)
    set(CMAKE_C_FLAGS   "${CMAKE_C_FLAGS}   -std=gnu99 -Wno-error=implicit-function-declaration -Wno-implicit-function-declaration -Wno-pointer-sign -Wno-discarded-qualifiers")
    set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -std=c++17 -Wno-pointer-sign -Wno-discarded-qualifiers")
endif()

# AirplayServer native 层在 cpp/lib/ 下
set(RAOP_LIB_PATH    ${CMAKE_CURRENT_SOURCE_DIR}/lib)
add_subdirectory(${RAOP_LIB_PATH} build_raop)

add_library( raopserver_android
        SHARED
        jni_raop_server.cpp
        )

find_library( log-lib
              log )

target_link_libraries( raopserver_android
                       ${log-lib}
        raopserver)
