# libx2f_monero.so: JNI bridge for NativeMoneroWalletEngine (core/escrow/).
#
# Only configured when the app is built with -Px2f.nativeMonero=true; the default
# assembleDebug / CI build never runs CMake and does not need the NDK.
#
# This is the Stage-2 scaffold: x2f_monero_jni.cpp is a stub whose every wallet call
# returns ["ERR", "NOT_BUILT", ...]. See README.md here for linking monero_c later.
cmake_minimum_required(VERSION 3.22.1)
project(x2f_monero LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(x2f_monero SHARED x2f_monero_jni.cpp)

target_compile_options(x2f_monero PRIVATE -Wall -Wextra -Werror -fvisibility=hidden)

# Future: when X2F_MONERO_C_DIR points at a prebuilt monero_c for ${ANDROID_ABI},
# import libwallet2_api_c.so here, define X2F_HAVE_MONERO_C, and link it. Until then
# nothing is linked and the stub reports NOT_BUILT.
if(DEFINED X2F_MONERO_C_DIR)
    message(FATAL_ERROR
        "X2F_MONERO_C_DIR is set but linking monero_c is not implemented yet "
        "(Stage-2 scaffold). See app/src/main/cpp/README.md.")
endif()

find_library(log-lib log)
target_link_libraries(x2f_monero ${log-lib})
