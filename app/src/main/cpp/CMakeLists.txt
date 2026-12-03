# libx2f_monero.so: JNI bridge for NativeMoneroWalletEngine (core/escrow/).
#
# Only configured when the app is built with -Px2f.nativeMonero=true; the default
# assembleDebug / CI build never runs CMake and does not need the NDK.
#
# x2f_monero_jni.cpp implements JNI contract v2; see README.md here.
cmake_minimum_required(VERSION 3.22.1)
project(x2f_monero LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(x2f_monero SHARED x2f_monero_jni.cpp)

target_compile_options(x2f_monero PRIVATE -Wall -Wextra -Werror -fvisibility=hidden)

# Contract v2. Without X2F_MONERO_DIR (the default for -Px2f.nativeMonero=true) nothing of Monero is linked and
# every wallet call answers NOT_BUILT. With -Px2f.moneroDir=<dir> (passed here as X2F_MONERO_DIR) the session
# calls are compiled against tools::wallet2 of a monero v0.18.5.1 build for ${ANDROID_ABI}, laid out as:
#   <dir>/<abi>/include/   monero's src/, contrib/epee/include/, external/easylogging++/, external/rapidjson/include/
#                          and the boost headers, all as include roots (see README.md)
#   <dir>/<abi>/lib/*.a    every static library of that build (wallet, multisig, cryptonote_*, ringct*, device,
#                          common, cncrypto, epee, easylogging, randomx, ...) plus boost, OpenSSL, libsodium, unbound
# UNVERIFIED: no such build exists in this repository or its CI; see README.md "What is verified".
if(DEFINED X2F_MONERO_C_DIR)
    message(FATAL_ERROR "X2F_MONERO_C_DIR is gone: contract v2 links wallet2 itself, pass X2F_MONERO_DIR (README.md).")
endif()

if(DEFINED X2F_MONERO_DIR)
    set(X2F_MONERO_ABI_DIR "${X2F_MONERO_DIR}/${ANDROID_ABI}")
    if(NOT EXISTS "${X2F_MONERO_ABI_DIR}/include/wallet/wallet2.h")
        message(FATAL_ERROR "X2F_MONERO_DIR: no include/wallet/wallet2.h under ${X2F_MONERO_ABI_DIR}")
    endif()
    file(GLOB X2F_MONERO_LIBS "${X2F_MONERO_ABI_DIR}/lib/*.a")
    if(NOT X2F_MONERO_LIBS)
        message(FATAL_ERROR "X2F_MONERO_DIR: no static libraries under ${X2F_MONERO_ABI_DIR}/lib")
    endif()
    target_compile_definitions(x2f_monero PRIVATE X2F_HAVE_WALLET2 AUTO_INITIALIZE_EASYLOGGINGPP)
    # Monero's own headers are not -Werror clean: SYSTEM keeps their warnings out of this target's -Werror.
    target_include_directories(x2f_monero SYSTEM PRIVATE "${X2F_MONERO_ABI_DIR}/include")
    target_link_libraries(x2f_monero -Wl,--start-group ${X2F_MONERO_LIBS} -Wl,--end-group)
endif()

find_library(log-lib log)
target_link_libraries(x2f_monero ${log-lib})
